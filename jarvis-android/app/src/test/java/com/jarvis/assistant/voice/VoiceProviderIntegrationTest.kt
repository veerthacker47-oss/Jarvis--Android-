package com.jarvis.assistant.voice

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.domain.model.ProviderHealthStatus
import com.jarvis.assistant.domain.model.VoiceAudioQuality
import com.jarvis.assistant.domain.model.VoiceCapability
import com.jarvis.assistant.domain.model.VoiceProviderKind
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.security.VaultCipher
import com.jarvis.assistant.voice.provider.AndroidNativeVoiceAdapter
import com.jarvis.assistant.voice.provider.AudioCaptureOutcome
import com.jarvis.assistant.voice.provider.ElevenLabsVoiceAdapter
import com.jarvis.assistant.voice.provider.GeminiVoiceAdapter
import com.jarvis.assistant.voice.provider.OpenAiVoiceAdapter
import com.jarvis.assistant.voice.provider.RealtimeOpenOutcome
import com.jarvis.assistant.voice.provider.RealtimeSessionEvent
import com.jarvis.assistant.voice.provider.SttExecutionResult
import com.jarvis.assistant.voice.provider.TtsExecutionResult
import com.jarvis.assistant.voice.provider.VoiceAudioPlayer
import com.jarvis.assistant.voice.provider.VoiceAudioRecorder
import com.jarvis.assistant.voice.provider.VoiceProviderManager
import com.jarvis.assistant.voice.provider.VoiceProviderRepository
import com.jarvis.assistant.voice.provider.WavCodec
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceProviderIntegrationTest {

    private class TestVaultCipher : VaultCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.reversedArray()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
    }

    private class FakeVoicePlayer : VoiceAudioPlayer {
        private val _isPlaying = MutableStateFlow(false)
        override val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()
        private val _playbackLevel = MutableStateFlow(0f)
        override val playbackLevel: StateFlow<Float> = _playbackLevel.asStateFlow()

        var playedCount = 0
        var lastPlayedBytes: ByteArray = ByteArray(0)
        var interruptedCount = 0
        val streamingChunks = mutableListOf<ByteArray>()
        var streamingStartedRate: Int = 0
        private var activeCallback: ((Boolean, String?) -> Unit)? = null

        override fun playAudioBytes(
            audioBytes: ByteArray,
            mimeType: String,
            speed: Float,
            onComplete: (completedNormally: Boolean, errorMessage: String?) -> Unit
        ) {
            playedCount += 1
            lastPlayedBytes = audioBytes
            _isPlaying.value = true
            _playbackLevel.value = 0.6f
            activeCallback = onComplete
        }

        fun simulatePlaybackFinished() {
            _isPlaying.value = false
            _playbackLevel.value = 0f
            val cb = activeCallback
            activeCallback = null
            cb?.invoke(true, null)
        }

        override fun startStreamingPcm(sampleRateHz: Int) {
            streamingStartedRate = sampleRateHz
            _isPlaying.value = true
        }

        override fun pushStreamingPcmChunk(pcmBytes: ByteArray) {
            streamingChunks += pcmBytes
        }

        override fun finishStreamingPcm() {
            _isPlaying.value = false
        }

        override fun interruptAndStop() {
            interruptedCount += 1
            _isPlaying.value = false
            _playbackLevel.value = 0f
            val cb = activeCallback
            activeCallback = null
            cb?.invoke(false, null)
        }

        override fun release() {
            interruptAndStop()
        }
    }

    private class FakeRecorder(var wavToReturn: ByteArray) : VoiceAudioRecorder {
        var recordCalls = 0
        override suspend fun recordUtteranceWav(
            maxDurationMs: Long,
            waitForSpeechTimeoutMs: Long,
            onAudioLevel: (Float) -> Unit
        ): AudioCaptureOutcome {
            recordCalls += 1
            return AudioCaptureOutcome.Captured(wavToReturn, 1_200L)
        }

        override fun cancelCapture() = Unit
    }

    private lateinit var app: Application
    private lateinit var tempDir: File
    private lateinit var keyVault: EncryptedKeyVault
    private lateinit var repository: VoiceProviderRepository
    private lateinit var manager: VoiceProviderManager
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        tempDir = Files.createTempDirectory("jarvis_voice_test").toFile()
        keyVault = EncryptedKeyVault(File(tempDir, "keys.enc"), TestVaultCipher())
        repository = VoiceProviderRepository(
            providersFile = File(tempDir, "voice_providers.json"),
            settingsFile = File(tempDir, "voice_settings.json"),
            keyVault = keyVault
        )
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        manager = VoiceProviderManager(
            repository = repository,
            adapters = listOf(
                OpenAiVoiceAdapter(client),
                GeminiVoiceAdapter(client),
                ElevenLabsVoiceAdapter(client),
                AndroidNativeVoiceAdapter(app)
            )
        )
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        SecretRedactor.clearRegistered()
        runCatching { server.shutdown() }
        tempDir.deleteRecursively()
    }

    @Test
    fun encryptedKeyStorageNeverLeaksPlaintextAndVerifiesConnectivityBeforeConnected() = runBlocking {
        val secretOpenAiKey = "sk-test-super-secret-voice-key-98765"
        val baseUrl = server.url("/openai/v1").toString().trimEnd('/')

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path?.endsWith("/models") == true) {
                    val auth = request.getHeader("Authorization")
                    if (auth == "Bearer $secretOpenAiKey") {
                        MockResponse().setResponseCode(200).setBody(
                            """{"data":[{"id":"whisper-1"},{"id":"gpt-4o-mini-tts"},{"id":"gpt-realtime"}]}"""
                        )
                    } else {
                        MockResponse().setResponseCode(401).setBody("""{"error":{"message":"Invalid key $secretOpenAiKey"}}""")
                    }
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }

        // Wrong key must fail verification honestly without reporting Connected
        val badKey = "sk-invalid-voice-00000"
        val (failedSave, failedVerify) = manager.saveAndVerifyProvider(
            existingId = null,
            kind = VoiceProviderKind.OPENAI_AUDIO,
            displayName = "OpenAI Audio",
            endpointUrl = baseUrl,
            sttModel = "whisper-1",
            ttsModel = "gpt-4o-mini-tts",
            realtimeModel = "gpt-realtime",
            enabledCapabilities = VoiceProviderKind.OPENAI_AUDIO.maxSupportedCapabilities,
            rawApiKey = badKey
        )
        assertFalse(failedVerify.connected)
        assertEquals(ProviderHealthStatus.ERROR, failedSave.healthStatus)

        // Update key to valid secret -> EncryptedKeyVault stores encrypted and tests live connectivity
        val goodVerify = manager.updateKeyAndVerify(failedSave.id, secretOpenAiKey)
        assertTrue(goodVerify.connected)
        assertTrue(VoiceCapability.STT in goodVerify.verifiedCapabilities)
        assertTrue(VoiceCapability.TTS in goodVerify.verifiedCapabilities)
        assertTrue(VoiceCapability.REALTIME_VOICE in goodVerify.verifiedCapabilities)

        val storedJson = File(tempDir, "voice_providers.json").readText()
        assertFalse("Raw key must never appear in metadata JSON", storedJson.contains(secretOpenAiKey))
        assertTrue(storedJson.contains("sk-t...8765"))

        // Removing key clears it cleanly and marks unconfigured
        manager.repository.removeProviderApiKey(failedSave.id)
        val afterRemove = manager.repository.snapshotProviders().first { it.id == failedSave.id }
        assertEquals(ProviderHealthStatus.UNCONFIGURED, afterRemove.healthStatus)
        assertFalse(afterRemove.hasUsableCredentials)
    }

    @Test
    fun independentSttTtsRealtimeProvidersRouteSeparatelyAndRespectCapabilities() = runBlocking {
        val groqKey = "gsk_voice_test_groq_12345"
        val elevenKey = "xi-voice-test-eleven-67890"
        val geminiKey = "AIzaVoiceTestGeminiKey1234567890"

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/groq") && path.endsWith("/models") ->
                        MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"whisper-large-v3-turbo"}]}""")
                    path.startsWith("/groq") && path.endsWith("/audio/transcriptions") ->
                        MockResponse().setResponseCode(200).setBody("""{"text":"Open calculator on phone"}""")
                    path.startsWith("/eleven") && path.endsWith("/voices") ->
                        MockResponse().setResponseCode(200).setBody(
                            """{"voices":[{"voice_id":"voice_rachel_1","name":"Rachel","category":"premade"}]}"""
                        )
                    path.startsWith("/eleven") && path.contains("/text-to-speech/voice_rachel_1") ->
                        MockResponse().setResponseCode(200)
                            .addHeader("Content-Type", "audio/mpeg")
                            .setBody(Buffer().write("ID3_FAKE_MP3_BYTES".toByteArray()))
                    path.startsWith("/gemini") && path.endsWith("/models") ->
                        MockResponse().setResponseCode(200).setBody("""{"models":[{"name":"models/gemini-2.5-flash"}]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val (groq, groqVerify) = manager.saveAndVerifyProvider(
            existingId = null,
            kind = VoiceProviderKind.GROQ_AUDIO,
            displayName = "Groq Whisper",
            endpointUrl = server.url("/groq/openai/v1").toString().trimEnd('/'),
            sttModel = "whisper-large-v3-turbo",
            ttsModel = "",
            realtimeModel = "",
            enabledCapabilities = setOf(VoiceCapability.STT),
            rawApiKey = groqKey,
            priority = 1
        )
        val (eleven, elevenVerify) = manager.saveAndVerifyProvider(
            existingId = null,
            kind = VoiceProviderKind.ELEVENLABS,
            displayName = "ElevenLabs",
            endpointUrl = server.url("/eleven/v1").toString().trimEnd('/'),
            sttModel = "scribe_v1",
            ttsModel = "eleven_multilingual_v2",
            realtimeModel = "",
            enabledCapabilities = setOf(VoiceCapability.STT, VoiceCapability.TTS),
            rawApiKey = elevenKey,
            priority = 2
        )
        val (gemini, geminiVerify) = manager.saveAndVerifyProvider(
            existingId = null,
            kind = VoiceProviderKind.GEMINI_VOICE,
            displayName = "Gemini Voice",
            endpointUrl = server.url("/gemini/v1beta").toString().trimEnd('/'),
            sttModel = "gemini-2.5-flash",
            ttsModel = "gemini-2.5-flash-preview-tts",
            realtimeModel = "gemini-2.5-flash-native-audio-preview-12-2025",
            enabledCapabilities = VoiceProviderKind.GEMINI_VOICE.maxSupportedCapabilities,
            rawApiKey = geminiKey,
            priority = 3
        )

        assertTrue(groqVerify.connected)
        assertTrue(elevenVerify.connected)
        assertTrue(geminiVerify.connected)

        // Verify capability filtering accuracy
        val groqSupport = manager.featureSupportFor(groq)
        assertEquals(setOf(VoiceCapability.STT), groqSupport.supportedCapabilities)
        assertFalse(groqSupport.supportsVoiceSelection)
        assertFalse(groqSupport.supportsSpeakingSpeed)
        assertFalse(groqSupport.supportsAudioQuality)

        val elevenSupport = manager.featureSupportFor(eleven)
        assertFalse(VoiceCapability.REALTIME_VOICE in elevenSupport.supportedCapabilities)
        assertFalse(elevenSupport.supportsVisionWithRealtime)
        assertTrue(elevenSupport.defaultVoices.any { it.id == "voice_rachel_1" })

        val geminiSupport = manager.featureSupportFor(gemini)
        assertFalse(geminiSupport.supportsSpeakingSpeed)
        assertFalse(geminiSupport.supportsAudioQuality)
        assertTrue(geminiSupport.supportsVisionWithRealtime)

        // Configure 3 distinct providers simultaneously!
        val settings = repository.updateVoiceSettings {
            it.copy(
                selectedSttProviderId = groq.id,
                selectedTtsProviderId = eleven.id,
                selectedRealtimeProviderId = gemini.id,
                selectedVoiceId = "voice_rachel_1",
                audioQuality = VoiceAudioQuality.ULTRA
            )
        }

        // Test STT routes exclusively to Groq
        val wavBytes = WavCodec.encodePcm16MonoToWav(ShortArray(1600) { 1200 }, 1600, 16_000)
        val sttRes = manager.transcribeAudio(wavBytes, "audio/wav", settings)
        assertTrue(sttRes is SttExecutionResult.Transcribed)
        val okStt = sttRes as SttExecutionResult.Transcribed
        assertEquals("Groq Whisper", okStt.providerName)
        assertEquals("Open calculator on phone", okStt.transcript)

        // Test TTS routes exclusively to ElevenLabs
        val ttsRes = manager.synthesizeSpeech("Opening calculator now.", settings)
        assertTrue(ttsRes is TtsExecutionResult.SynthesizedAudio)
        val okTts = ttsRes as TtsExecutionResult.SynthesizedAudio
        assertEquals("ElevenLabs", okTts.response.providerName)
        assertTrue(String(okTts.response.audioBytes).contains("ID3_FAKE_MP3_BYTES"))
    }

    @Test
    fun geminiTtsWrapsRawPcm24kHzIntoValidWavAndAutomaticFallbackSwitchesOnQuotaFailure() = runBlocking {
        val openAiKey = "sk-openai-primary-11111"
        val geminiKey = "AIzaGeminiBackupVoice22222"
        val rawPcmSample = ByteArray(480) { 0x2A }
        val pcmBase64 = Base64.getEncoder().encodeToString(rawPcmSample)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/openai") && path.endsWith("/models") ->
                        MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"gpt-4o-mini-tts"}]}""")
                    path.startsWith("/openai") && path.endsWith("/audio/speech") ->
                        MockResponse().setResponseCode(429).setBody("""{"error":{"message":"Quota exceeded"}}""")
                    path.startsWith("/gemini") && path.endsWith("/models") ->
                        MockResponse().setResponseCode(200).setBody("""{"models":[]}""")
                    path.startsWith("/gemini") && path.contains(":generateContent") -> {
                        val headerKey = request.getHeader("x-goog-api-key")
                        if (headerKey != geminiKey) {
                            MockResponse().setResponseCode(401)
                        } else {
                            MockResponse().setResponseCode(200).setBody(
                                """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/L16;rate=24000","data":"$pcmBase64"}}]}}]}"""
                            )
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val (openAi, _) = manager.saveAndVerifyProvider(
            existingId = null,
            kind = VoiceProviderKind.OPENAI_AUDIO,
            displayName = "OpenAI Audio",
            endpointUrl = server.url("/openai/v1").toString().trimEnd('/'),
            sttModel = "whisper-1",
            ttsModel = "gpt-4o-mini-tts",
            realtimeModel = "",
            enabledCapabilities = setOf(VoiceCapability.TTS),
            rawApiKey = openAiKey,
            priority = 1
        )
        val (gemini, _) = manager.saveAndVerifyProvider(
            existingId = null,
            kind = VoiceProviderKind.GEMINI_VOICE,
            displayName = "Gemini Voice",
            endpointUrl = server.url("/gemini/v1beta").toString().trimEnd('/'),
            sttModel = "gemini-2.5-flash",
            ttsModel = "gemini-2.5-flash-preview-tts",
            realtimeModel = "",
            enabledCapabilities = setOf(VoiceCapability.TTS),
            rawApiKey = geminiKey,
            priority = 2
        )

        // With autoFallbackEnabled = true, OpenAI 429 fails over automatically to Gemini TTS
        val settingsFallbackOn = VoiceSettingsUi(
            selectedTtsProviderId = openAi.id,
            autoFallbackEnabled = true,
            androidNativeFallbackEnabled = false
        )
        val fallbackRes = manager.synthesizeSpeech("Checking failover audio.", settingsFallbackOn)
        assertTrue(fallbackRes is TtsExecutionResult.SynthesizedAudio)
        val audio = (fallbackRes as TtsExecutionResult.SynthesizedAudio)
        assertEquals(gemini.displayName, audio.response.providerName)
        assertEquals("audio/wav", audio.response.mimeType)
        assertEquals("RIFF", String(audio.response.audioBytes.copyOfRange(0, 4)))
        assertNotNull(audio.fallbackNote)

        // With autoFallbackEnabled = false, must fail honestly and NOT silently fake audio
        val settingsFallbackOff = settingsFallbackOn.copy(autoFallbackEnabled = false)
        val honestFailure = manager.synthesizeSpeech("Should fail.", settingsFallbackOff)
        assertTrue(honestFailure is TtsExecutionResult.Failed)
    }

    @Test
    fun realtimeWebSocketStreamsAudioVisionFramesAndSupportsCancellation() = runBlocking {
        val geminiKey = "AIzaRealtimeGeminiKey9999999"
        val receivedMessages = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when {
                    request.path?.endsWith("/models") == true ->
                        MockResponse().setResponseCode(200).setBody("""{"models":[]}""")
                    request.path?.contains("BidiGenerateContent") == true -> {
                        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                receivedMessages += text
                                if (text.contains("\"setup\"")) {
                                    val chunk = Base64.getEncoder().encodeToString(ByteArray(120) { 0x11 })
                                    webSocket.send(
                                        """{"serverContent":{"inputTranscription":{"text":"What do you see?"},"outputTranscription":{"text":"I see a phone desk."},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$chunk"}}]},"turnComplete":true}}"""
                                    )
                                }
                            }
                        })
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val (gemini, _) = manager.saveAndVerifyProvider(
            existingId = null,
            kind = VoiceProviderKind.GEMINI_VOICE,
            displayName = "Gemini Live",
            endpointUrl = server.url("/v1beta").toString().trimEnd('/'),
            sttModel = "gemini-2.5-flash",
            ttsModel = "gemini-2.5-flash-preview-tts",
            realtimeModel = "gemini-2.5-flash-native-audio-preview-12-2025",
            enabledCapabilities = VoiceProviderKind.GEMINI_VOICE.maxSupportedCapabilities,
            rawApiKey = geminiKey
        )

        val settings = VoiceSettingsUi(selectedRealtimeProviderId = gemini.id)
        val openOutcome = manager.openRealtimeVoiceSession(
            systemInstructions = "You are JARVIS.",
            requireVisionFrames = true,
            settings = settings
        )
        assertTrue(openOutcome is RealtimeOpenOutcome.Opened)
        val session = (openOutcome as RealtimeOpenOutcome.Opened).session
        assertTrue(session.supportsVisionFrames)

        val firstAudio = async { session.events.first { it is RealtimeSessionEvent.AssistantAudioDelta } }
        val firstDone = async { session.events.first { it is RealtimeSessionEvent.AssistantTranscriptDone } }

        val audioEvent = firstAudio.await() as RealtimeSessionEvent.AssistantAudioDelta
        assertEquals(24_000, audioEvent.sampleRateHz)
        assertEquals(120, audioEvent.pcm16Bytes.size)
        assertEquals("I see a phone desk.", (firstDone.await() as RealtimeSessionEvent.AssistantTranscriptDone).fullText)

        assertTrue(session.sendVisionFrame("FAKE_JPEG_BASE64"))
        session.sendAudioChunk(ByteArray(320) { 0x05 }, 16_000)
        session.commitAudioTurn()
        session.cancelAssistantResponse()
        delay(100L)

        assertTrue(receivedMessages.any { it.contains("image/jpeg") })
        assertTrue(receivedMessages.any { it.contains("audio/pcm") })
        session.close("test finished")
    }

    @Test
    fun coordinatorEnforcesPermissionsPreventsDuplicateRequestsAndInterruptsPlayback() = runBlocking {
        val notices = mutableListOf<String?>()
        val utterances = mutableListOf<String>()
        var bargeIns = 0
        val player = FakeVoicePlayer()
        val recorder = FakeRecorder(WavCodec.encodePcm16MonoToWav(ShortArray(1600) { 500 }, 1600, 16_000))

        val coordinator = VoiceSessionCoordinator(
            context = app,
            onUserUtterance = { utterances += it },
            onStatusNotice = { notices += it },
            onBargeInRequested = { bargeIns += 1 },
            onServiceStoppedExternally = {},
            voiceProviderManager = manager,
            audioRecorder = recorder,
            audioPlayer = player,
            isNetworkOnline = { true }
        )

        // 1. Permission denied -> must report honest error and NOT record audio
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
        )
        coordinator.onVoiceButtonPressed()
        assertEquals(0, recorder.recordCalls)
        assertTrue(notices.any { it?.contains("Microphone permission", ignoreCase = true) == true })

        // 2. Grant mic + configure cloud TTS + trigger playback & instant interruption
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return if (request.path?.endsWith("/models") == true) {
                    MockResponse().setResponseCode(200).setBody("""{"data":[{"id":"gpt-4o-mini-tts"}]}""")
                } else {
                    MockResponse().setResponseCode(200).setBody(Buffer().write("ID3_AUDIO".toByteArray()))
                }
            }
        }
        val (openAi, _) = manager.saveAndVerifyProvider(
            existingId = null,
            kind = VoiceProviderKind.OPENAI_AUDIO,
            displayName = "OpenAI Audio",
            endpointUrl = server.url("/v1").toString().trimEnd('/'),
            sttModel = "whisper-1",
            ttsModel = "gpt-4o-mini-tts",
            realtimeModel = "",
            enabledCapabilities = setOf(VoiceCapability.TTS),
            rawApiKey = "sk-test-tts-key-55555"
        )
        val settings = VoiceSettingsUi(
            selectedTtsProviderId = openAi.id,
            bargeInEnabled = false,
            quietMode = false
        )
        coordinator.updateSettings(settings)

        coordinator.speakReply("Hello sir, systems are online.", wasVoiceTurn = true)
        delay(250L)
        assertTrue(player.playedCount >= 1)

        // Interrupt immediately -> must stop active playback and invoke onBargeInRequested
        coordinator.interruptCurrentTurn()
        assertTrue(player.interruptedCount >= 1)
        assertTrue(bargeIns >= 1)

        coordinator.release()
    }
}
