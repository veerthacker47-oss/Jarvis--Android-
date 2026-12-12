package com.jarvis.assistant.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import androidx.core.content.ContextCompat
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.VoiceCapability
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.voice.provider.AndroidVoiceAudioPlayer
import com.jarvis.assistant.voice.provider.AndroidVoiceAudioRecorder
import com.jarvis.assistant.voice.provider.AudioCaptureOutcome
import com.jarvis.assistant.voice.provider.RealtimeOpenOutcome
import com.jarvis.assistant.voice.provider.RealtimeSessionEvent
import com.jarvis.assistant.voice.provider.SttExecutionResult
import com.jarvis.assistant.voice.provider.TtsExecutionResult
import com.jarvis.assistant.voice.provider.VoiceAudioPlayer
import com.jarvis.assistant.voice.provider.VoiceAudioRecorder
import com.jarvis.assistant.voice.provider.VoiceProviderManager
import com.jarvis.assistant.voice.provider.VoiceRealtimeSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates end-to-end voice interactions across:
 * - Modular external Voice APIs (OpenAI Audio, Google Gemini Voice/Live, ElevenLabs, Groq/Custom) via VoiceProviderManager
 * - Optional Android Native SpeechRecognizer & TextToSpeech fallback
 * - Real-Time duplex WebSocket voice + live camera conversations when enabled & supported
 * - Duplicate request prevention, wake-phrase VAD monitoring, and instant barge-in interruption
 */
class VoiceSessionCoordinator(
    context: Context,
    private val onUserUtterance: (String) -> Unit,
    private val onStatusNotice: (String?) -> Unit,
    private val onBargeInRequested: () -> Unit,
    private val onServiceStoppedExternally: () -> Unit,
    private val voiceProviderManager: VoiceProviderManager? = null,
    private val audioRecorder: VoiceAudioRecorder = AndroidVoiceAudioRecorder(context.applicationContext),
    private val audioPlayer: VoiceAudioPlayer = AndroidVoiceAudioPlayer(context.applicationContext),
    private val onRealtimeUserTranscript: (String) -> Unit = {},
    private val onRealtimeAssistantReply: (String, providerName: String) -> Unit = { _, _ -> },
    private val systemInstructionsProvider: () -> String = { "" },
    private val isNetworkOnline: () -> Boolean = { true },
    private val externalWakeWordActiveProvider: () -> Boolean = { false },
    private val onPauseExternalWakeWord: (Boolean) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val ttsPlayer = JarvisTtsPlayer(appContext)
    private val sttTranscriber = AndroidSttTranscriber(appContext)
    private val vad = VoiceActivityDetector()

    private val _phase = MutableStateFlow(AssistantPhase.IDLE)
    val phase: StateFlow<AssistantPhase> = _phase.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _realtimeSessionActive = MutableStateFlow(false)
    val realtimeSessionActive: StateFlow<Boolean> = _realtimeSessionActive.asStateFlow()

    private val _realtimeSessionSupportsVision = MutableStateFlow(false)
    val realtimeSessionSupportsVision: StateFlow<Boolean> = _realtimeSessionSupportsVision.asStateFlow()

    private var settings = voiceProviderManager?.repository?.snapshotSettings() ?: VoiceSettingsUi()
    private var monitorJob: Job? = null
    private var sttCaptureJob: Job? = null
    private var ttsJob: Job? = null
    private var ttsPulseCollectJob: Job? = null
    private var cloudPulseCollectJob: Job? = null

    private var activeRealtimeSession: VoiceRealtimeSession? = null
    private var realtimeEventsJob: Job? = null
    private var realtimeMicJob: Job? = null
    private val realtimeAssistantText = StringBuilder()

    private val sttTurnInFlight = AtomicBoolean(false)
    @Volatile
    private var lastSubmittedUtterance: String = ""
    @Volatile
    private var lastSubmittedAtMs: Long = 0L

    init {
        ttsPulseCollectJob = scope.launch {
            ttsPlayer.speakingLevel.collect { level ->
                if (_phase.value == AssistantPhase.SPEAKING && ttsPlayer.isSpeaking.value) {
                    _audioLevel.value = level
                }
            }
        }
        cloudPulseCollectJob = scope.launch {
            audioPlayer.playbackLevel.collect { level ->
                if (_phase.value == AssistantPhase.SPEAKING && audioPlayer.isPlaying.value) {
                    _audioLevel.value = level
                }
            }
        }
        scope.launch {
            JarvisVoiceServiceBus.events.collect { event ->
                when (event) {
                    JarvisVoiceServiceBus.ServiceEvent.INTERRUPT_OR_TALK_PRESSED -> {
                        onVoiceButtonPressed()
                    }
                    JarvisVoiceServiceBus.ServiceEvent.PAUSE_LISTENING_PRESSED -> {
                        stopMonitorOnly()
                        cancelAllPlaybackAndStt()
                        setPhase(AssistantPhase.IDLE)
                    }
                    JarvisVoiceServiceBus.ServiceEvent.RESUME_LISTENING_PRESSED -> {
                        if (_phase.value == AssistantPhase.IDLE) {
                            onPauseExternalWakeWord(false)
                        }
                    }
                    JarvisVoiceServiceBus.ServiceEvent.STOP_HANDS_FREE_PRESSED,
                    JarvisVoiceServiceBus.ServiceEvent.SERVICE_TERMINATED -> {
                        stopMonitorOnly()
                        settings = settings.copy(handsFreeEnabled = false, backgroundAssistantEnabled = false)
                        onServiceStoppedExternally()
                    }
                }
            }
        }
    }

    fun updateSettings(newSettings: VoiceSettingsUi) {
        val prevHandsFree = settings.handsFreeEnabled || settings.backgroundAssistantEnabled
        val nextPersistent = newSettings.handsFreeEnabled || newSettings.backgroundAssistantEnabled
        val prevRealtimeId = settings.selectedRealtimeProviderId
        settings = newSettings
        if (nextPersistent && !prevHandsFree) {
            enableHandsFreeMode()
        } else if (!nextPersistent && prevHandsFree) {
            disableHandsFreeMode()
        } else if (nextPersistent && !externalWakeWordActiveProvider() && !newSettings.wakeWordEnabled) {
            // Wake phrase was toggled off while background service remains active
            stopMonitorOnly()
        }
        if (prevRealtimeId != newSettings.selectedRealtimeProviderId && _realtimeSessionActive.value) {
            stopRealtimeVoiceSession("Voice configuration updated")
        }
    }

    fun onVoiceButtonPressed() {
        if (!hasMicrophonePermission()) {
            onStatusNotice("Microphone permission is required for voice commands. Grant it in Settings -> Permissions.")
            return
        }

        if (_realtimeSessionActive.value) {
            if (_phase.value == AssistantPhase.SPEAKING) {
                scope.launch {
                    audioPlayer.interruptAndStop()
                    activeRealtimeSession?.cancelAssistantResponse()
                    setPhase(AssistantPhase.LISTENING)
                }
            } else {
                stopRealtimeVoiceSession("Stopped real-time voice session.")
            }
            return
        }

        when (_phase.value) {
            AssistantPhase.SPEAKING,
            AssistantPhase.THINKING -> {
                triggerBargeInNow()
            }
            AssistantPhase.LISTENING -> {
                cancelActiveSttOnly()
                setPhase(AssistantPhase.IDLE)
                if (isPersistentStandbyEnabled()) {
                    startWakeWordMonitor()
                }
            }
            AssistantPhase.IDLE -> {
                if (sttTurnInFlight.get()) return
                stopMonitorOnly()
                onPauseExternalWakeWord(true)
                scope.launch {
                    delay(60L)
                    beginCommandListening(expectWakePhrase = false)
                }
            }
        }
    }

    fun beginCommandCaptureAfterWakePhrase() {
        if (!hasMicrophonePermission()) {
            onStatusNotice("Microphone permission is required for voice commands.")
            return
        }
        if (sttTurnInFlight.get()) return
        stopMonitorOnly()
        onPauseExternalWakeWord(true)
        scope.launch {
            delay(80L)
            beginCommandListening(expectWakePhrase = false)
        }
    }

    fun startRealtimeVoiceSession(liveCameraActive: Boolean) {
        if (!hasMicrophonePermission()) {
            onStatusNotice("Microphone permission is required for Real-Time Voice.")
            return
        }
        val manager = voiceProviderManager
        val realtimeConfigured = settings.selectedRealtimeProviderId.isNotBlank() &&
            manager?.resolveSelectedProvider(VoiceCapability.REALTIME_VOICE, settings) != null
        if (manager == null || !realtimeConfigured) {
            onStatusNotice("No Real-Time Voice API provider selected. Configure OpenAI Realtime or Gemini Live in Settings -> Voice, or use Tap-to-Speak turn mode.")
            return
        }
        if (!isNetworkOnline()) {
            onStatusNotice("Real-Time Voice requires an active internet connection.")
            return
        }
        if (_realtimeSessionActive.value) {
            return
        }

        stopMonitorOnly()
        cancelAllPlaybackAndStt()
        setPhase(AssistantPhase.THINKING)
        _partialTranscript.value = "Connecting Real-Time Voice..."

        scope.launch {
            val outcome = manager.openRealtimeVoiceSession(
                systemInstructions = systemInstructionsProvider(),
                requireVisionFrames = liveCameraActive,
                settings = settings
            )
            when (outcome) {
                is RealtimeOpenOutcome.Failed -> {
                    _partialTranscript.value = ""
                    setPhase(AssistantPhase.IDLE)
                    onStatusNotice("${outcome.userMessage} Falling back to Turn-Based Voice when you tap Speak.")
                }
                is RealtimeOpenOutcome.Opened -> {
                    val session = outcome.session
                    activeRealtimeSession = session
                    _realtimeSessionActive.value = true
                    _realtimeSessionSupportsVision.value = session.supportsVisionFrames
                    _partialTranscript.value = outcome.fallbackNote ?: "Real-Time Voice live (${outcome.provider.displayName})"
                    outcome.fallbackNote?.let { onStatusNotice(it) }
                    audioPlayer.startStreamingPcm(24_000)
                    collectRealtimeEvents(session)
                    startRealtimeMicStreaming(session)
                    setPhase(AssistantPhase.LISTENING)
                }
            }
        }
    }

    fun pushRealtimeVisionFrame(jpegBase64: String) {
        val session = activeRealtimeSession ?: return
        if (!_realtimeSessionActive.value || !session.supportsVisionFrames) return
        scope.launch(Dispatchers.IO) {
            runCatching { session.sendVisionFrame(jpegBase64) }
        }
    }

    fun stopRealtimeVoiceSession(reason: String = "Real-time session ended") {
        val session = activeRealtimeSession
        activeRealtimeSession = null
        realtimeMicJob?.cancel()
        realtimeMicJob = null
        realtimeEventsJob?.cancel()
        realtimeEventsJob = null
        session?.close(reason)
        audioPlayer.finishStreamingPcm()
        audioPlayer.interruptAndStop()
        _realtimeSessionActive.value = false
        _realtimeSessionSupportsVision.value = false
        _partialTranscript.value = ""
        _audioLevel.value = 0f
        setPhase(AssistantPhase.IDLE)
    }

    fun interruptCurrentTurn() {
        ttsJob?.cancel()
        ttsJob = null
        cancelAllPlaybackAndStt()
        if (_realtimeSessionActive.value) {
            scope.launch { activeRealtimeSession?.cancelAssistantResponse() }
            audioPlayer.interruptAndStop()
        }
        stopMonitorOnly()
        _partialTranscript.value = ""
        _audioLevel.value = 0f
        setPhase(AssistantPhase.IDLE)
        onBargeInRequested()
        if (isPersistentStandbyEnabled() && hasMicrophonePermission() && !_realtimeSessionActive.value) {
            startWakeWordMonitor()
        }
    }

    fun markThinking() {
        stopMonitorOnly()
        onPauseExternalWakeWord(true)
        cancelActiveSttOnly()
        _partialTranscript.value = ""
        _audioLevel.value = 0f
        setPhase(AssistantPhase.THINKING)
    }

    fun speakReply(text: String, wasVoiceTurn: Boolean) {
        val shouldSpeak = (wasVoiceTurn || settings.handsFreeEnabled || settings.backgroundAssistantEnabled) && !settings.quietMode
        if (!shouldSpeak) {
            setPhase(AssistantPhase.IDLE)
            if (isPersistentStandbyEnabled() && hasMicrophonePermission()) {
                startWakeWordMonitor()
            }
            return
        }

        if (text.isBlank()) {
            setPhase(AssistantPhase.IDLE)
            if (isPersistentStandbyEnabled() && hasMicrophonePermission()) {
                startWakeWordMonitor()
            }
            return
        }

        onPauseExternalWakeWord(true)

        ttsJob?.cancel()
        audioPlayer.interruptAndStop()
        ttsPlayer.interruptAndClear()
        setPhase(AssistantPhase.SPEAKING)

        if (settings.bargeInEnabled && hasMicrophonePermission()) {
            startBargeInMonitor()
        }

        val manager = voiceProviderManager
        if (manager == null) {
            speakViaAndroidNative(text, wasVoiceTurn)
            return
        }

        ttsJob = scope.launch {
            when (val res = manager.synthesizeSpeech(text, settings)) {
                is TtsExecutionResult.SynthesizedAudio -> {
                    res.fallbackNote?.let { onStatusNotice(it) }
                    audioPlayer.playAudioBytes(
                        audioBytes = res.response.audioBytes,
                        mimeType = res.response.mimeType,
                        speed = settings.speechRate
                    ) { completedNormally, errorMsg ->
                        if (errorMsg != null) {
                            onStatusNotice(errorMsg)
                        }
                        handlePlaybackFinished(completedNormally, wasVoiceTurn)
                    }
                }
                is TtsExecutionResult.UseAndroidNativeTts -> {
                    res.fallbackNote?.let { onStatusNotice(it) }
                    speakViaAndroidNative(text, wasVoiceTurn)
                }
                is TtsExecutionResult.Failed -> {
                    stopMonitorOnly()
                    _audioLevel.value = 0f
                    setPhase(AssistantPhase.IDLE)
                    onStatusNotice(res.userMessage)
                    if (isPersistentStandbyEnabled() && hasMicrophonePermission()) {
                        startWakeWordMonitor()
                    }
                }
            }
        }
    }

    private fun speakViaAndroidNative(text: String, wasVoiceTurn: Boolean) {
        ttsPlayer.speak(
            text = text,
            speechRate = settings.speechRate,
            languageTag = settings.languageTag
        ) { completedNormally ->
            handlePlaybackFinished(completedNormally, wasVoiceTurn)
        }
    }

    private fun handlePlaybackFinished(completedNormally: Boolean, wasVoiceTurn: Boolean) {
        stopMonitorOnly()
        _audioLevel.value = 0f
        if (!completedNormally) {
            return
        }
        if ((wasVoiceTurn && settings.autoListenAfterReply) || isPersistentStandbyEnabled()) {
            scope.launch {
                delay(120L)
                if (hasMicrophonePermission()) {
                    if (wasVoiceTurn && settings.autoListenAfterReply) {
                        beginCommandListening(expectWakePhrase = false)
                    } else if (isPersistentStandbyEnabled()) {
                        setPhase(AssistantPhase.IDLE)
                        startWakeWordMonitor()
                    }
                } else {
                    setPhase(AssistantPhase.IDLE)
                }
            }
        } else {
            setPhase(AssistantPhase.IDLE)
        }
    }

    fun onTurnFailed(wasVoiceTurn: Boolean) {
        stopMonitorOnly()
        _audioLevel.value = 0f
        setPhase(AssistantPhase.IDLE)
        if (isPersistentStandbyEnabled() && hasMicrophonePermission()) {
            startWakeWordMonitor()
        }
    }

    fun release() {
        stopRealtimeVoiceSession("Released")
        stopMonitorOnly()
        ttsJob?.cancel()
        sttCaptureJob?.cancel()
        ttsPulseCollectJob?.cancel()
        cloudPulseCollectJob?.cancel()
        audioRecorder.cancelCapture()
        audioPlayer.release()
        sttTranscriber.cancel()
        ttsPlayer.release()
        JarvisVoiceService.stop(appContext)
        scope.cancel()
    }

    private fun enableHandsFreeMode() {
        if (!hasMicrophonePermission()) {
            settings = settings.copy(handsFreeEnabled = false, backgroundAssistantEnabled = false)
            onStatusNotice("Grant Microphone permission first before enabling Background Voice Assistant.")
            onServiceStoppedExternally()
            return
        }
        val statusMsg = if (settings.wakeWordEnabled || settings.handsFreeEnabled) {
            "Listening for \"${settings.wakePhrase}\""
        } else {
            "Standby — tap Talk Now to speak"
        }
        val startResult = JarvisVoiceService.start(appContext, statusMsg)
        if (startResult.isFailure) {
            settings = settings.copy(handsFreeEnabled = false, backgroundAssistantEnabled = false)
            onStatusNotice("Android prevented background microphone service start from the current state. Open app to activate background voice.")
            onServiceStoppedExternally()
            return
        }
        if (_phase.value == AssistantPhase.IDLE) {
            startWakeWordMonitor()
        }
    }

    private fun disableHandsFreeMode() {
        stopMonitorOnly()
        onPauseExternalWakeWord(true)
        JarvisVoiceService.stop(appContext)
        if (_phase.value == AssistantPhase.IDLE) {
            _audioLevel.value = 0f
        }
    }

    private fun isPersistentStandbyEnabled(): Boolean =
        settings.handsFreeEnabled || (settings.backgroundAssistantEnabled && settings.wakeWordEnabled)

    private fun triggerBargeInNow() {
        stopMonitorOnly()
        ttsJob?.cancel()
        ttsJob = null
        audioPlayer.interruptAndStop()
        ttsPlayer.interruptAndClear()
        onBargeInRequested()
        _partialTranscript.value = ""
        _audioLevel.value = 0f
        scope.launch {
            delay(80L)
            if (hasMicrophonePermission()) {
                beginCommandListening(expectWakePhrase = false)
            } else {
                setPhase(AssistantPhase.IDLE)
            }
        }
    }

    private fun beginCommandListening(expectWakePhrase: Boolean) {
        if (!hasMicrophonePermission()) {
            setPhase(AssistantPhase.IDLE)
            onStatusNotice("Microphone permission is not granted.")
            return
        }
        if (!sttTurnInFlight.compareAndSet(false, true)) {
            return
        }

        stopMonitorOnly()
        setPhase(AssistantPhase.LISTENING)
        _partialTranscript.value = ""

        val manager = voiceProviderManager
        val useCloudStt = !expectWakePhrase &&
            manager != null &&
            !manager.activeSttUsesAndroidNative(settings)

        if (!useCloudStt) {
            beginAndroidNativeStt(expectWakePhrase)
            return
        }

        val resolvedProvider = manager?.resolveSelectedProvider(VoiceCapability.STT, settings)
        _partialTranscript.value = "Listening (${resolvedProvider?.displayName ?: "Cloud STT"})..."

        sttCaptureJob?.cancel()
        sttCaptureJob = scope.launch {
            try {
                if (!isNetworkOnline()) {
                    if (manager?.sttFallbackNativeCandidateAvailable(settings) == true) {
                        sttTurnInFlight.set(false)
                        onStatusNotice("Device offline — switched STT to Android Native Speech.")
                        beginAndroidNativeStt(expectWakePhrase = false)
                        return@launch
                    }
                    sttTurnInFlight.set(false)
                    _partialTranscript.value = ""
                    _audioLevel.value = 0f
                    setPhase(AssistantPhase.IDLE)
                    onStatusNotice("No internet connection for ${resolvedProvider?.displayName ?: "Cloud STT"}.")
                    return@launch
                }

                when (val capture = audioRecorder.recordUtteranceWav(
                    maxDurationMs = 16_000L,
                    waitForSpeechTimeoutMs = 6_000L,
                    onAudioLevel = { lvl ->
                        if (_phase.value == AssistantPhase.LISTENING) {
                            _audioLevel.value = lvl
                        }
                    }
                )) {
                    is AudioCaptureOutcome.NoSpeech -> {
                        sttTurnInFlight.set(false)
                        _partialTranscript.value = ""
                        _audioLevel.value = 0f
                        setPhase(AssistantPhase.IDLE)
                        onStatusNotice(capture.reason)
                        if (isPersistentStandbyEnabled() && hasMicrophonePermission()) {
                            startWakeWordMonitor()
                        }
                    }
                    is AudioCaptureOutcome.Failed -> {
                        sttTurnInFlight.set(false)
                        _partialTranscript.value = ""
                        _audioLevel.value = 0f
                        setPhase(AssistantPhase.IDLE)
                        onStatusNotice(capture.reason)
                    }
                    is AudioCaptureOutcome.Captured -> {
                        _audioLevel.value = 0f
                        setPhase(AssistantPhase.THINKING)
                        _partialTranscript.value = "Transcribing audio..."
                        when (val sttRes = manager!!.transcribeAudio(capture.wavBytes, "audio/wav", settings)) {
                            is SttExecutionResult.Transcribed -> {
                                sttTurnInFlight.set(false)
                                _partialTranscript.value = ""
                                sttRes.fallbackNote?.let { onStatusNotice(it) }
                                dispatchRecognizedText(sttRes.transcript, expectWakePhrase)
                            }
                            is SttExecutionResult.ShouldUseAndroidNative -> {
                                sttTurnInFlight.set(false)
                                onStatusNotice("Cloud STT failed — using Android Native SpeechRecognizer fallback.")
                                beginAndroidNativeStt(expectWakePhrase = false)
                            }
                            is SttExecutionResult.Failed -> {
                                sttTurnInFlight.set(false)
                                _partialTranscript.value = ""
                                setPhase(AssistantPhase.IDLE)
                                onStatusNotice(sttRes.userMessage)
                                if (isPersistentStandbyEnabled() && hasMicrophonePermission()) {
                                    startWakeWordMonitor()
                                }
                            }
                        }
                    }
                }
            } catch (_: CancellationException) {
                sttTurnInFlight.set(false)
                _partialTranscript.value = ""
                _audioLevel.value = 0f
            }
        }
    }

    private fun beginAndroidNativeStt(expectWakePhrase: Boolean) {
        sttTurnInFlight.set(true)
        sttTranscriber.startListening(
            callbacks = SttCallbacks(
                onRmsChanged = { level ->
                    if (_phase.value == AssistantPhase.LISTENING) {
                        _audioLevel.value = level
                    }
                },
                onPartialText = { partial ->
                    _partialTranscript.value = partial
                },
                onFinalText = { spokenText ->
                    sttTurnInFlight.set(false)
                    _partialTranscript.value = ""
                    _audioLevel.value = 0f
                    dispatchRecognizedText(spokenText, expectWakePhrase)
                },
                onError = { message, recoverableSilence ->
                    sttTurnInFlight.set(false)
                    _partialTranscript.value = ""
                    _audioLevel.value = 0f
                    setPhase(AssistantPhase.IDLE)
                    if (!recoverableSilence) {
                        onStatusNotice(message)
                    } else if (!expectWakePhrase && !isPersistentStandbyEnabled()) {
                        onStatusNotice(message)
                    }
                    if (isPersistentStandbyEnabled() && hasMicrophonePermission()) {
                        startWakeWordMonitor()
                    }
                }
            ),
            languageTag = settings.languageTag
        )
    }

    private fun dispatchRecognizedText(spokenText: String, expectWakePhrase: Boolean) {
        val clean = spokenText.trim()
        if (clean.isEmpty()) {
            setPhase(AssistantPhase.IDLE)
            return
        }
        val now = System.currentTimeMillis()
        if (!expectWakePhrase && clean.equals(lastSubmittedUtterance, ignoreCase = true) && now - lastSubmittedAtMs < 1_800L) {
            // Prevent duplicate identical voice submission bursts
            setPhase(AssistantPhase.IDLE)
            return
        }

        if (expectWakePhrase) {
            val match = WakePhraseMatcher.match(clean, settings.wakePhrase)
            if (match.matched) {
                if (match.extractedCommand.isNotBlank()) {
                    lastSubmittedUtterance = match.extractedCommand
                    lastSubmittedAtMs = now
                    onUserUtterance(match.extractedCommand)
                } else {
                    scope.launch {
                        delay(70L)
                        beginCommandListening(expectWakePhrase = false)
                    }
                }
            } else {
                setPhase(AssistantPhase.IDLE)
                if (isPersistentStandbyEnabled()) {
                    startWakeWordMonitor()
                }
            }
        } else {
            lastSubmittedUtterance = clean
            lastSubmittedAtMs = now
            onUserUtterance(clean)
        }
    }

    private fun collectRealtimeEvents(session: VoiceRealtimeSession) {
        realtimeEventsJob?.cancel()
        realtimeEventsJob = scope.launch {
            session.events.collect { event ->
                when (event) {
                    is RealtimeSessionEvent.Connected -> {
                        _partialTranscript.value = "Connected (${session.providerName})"
                    }
                    is RealtimeSessionEvent.UserTranscript -> {
                        _partialTranscript.value = event.text
                        if (event.isFinal) {
                            onRealtimeUserTranscript(event.text)
                        }
                    }
                    is RealtimeSessionEvent.AssistantTranscriptDelta -> {
                        setPhase(AssistantPhase.SPEAKING)
                        realtimeAssistantText.append(event.delta)
                        _partialTranscript.value = realtimeAssistantText.toString().takeLast(220)
                    }
                    is RealtimeSessionEvent.AssistantTranscriptDone -> {
                        val reply = event.fullText.ifBlank { realtimeAssistantText.toString().trim() }
                        realtimeAssistantText.clear()
                        if (reply.isNotBlank()) {
                            onRealtimeAssistantReply(reply, session.providerName)
                        }
                    }
                    is RealtimeSessionEvent.AssistantAudioDelta -> {
                        setPhase(AssistantPhase.SPEAKING)
                        audioPlayer.pushStreamingPcmChunk(event.pcm16Bytes)
                    }
                    is RealtimeSessionEvent.AssistantAudioDone -> {
                        _partialTranscript.value = ""
                        if (_realtimeSessionActive.value) {
                            setPhase(AssistantPhase.LISTENING)
                        } else {
                            setPhase(AssistantPhase.IDLE)
                        }
                    }
                    is RealtimeSessionEvent.TurnInterrupted -> {
                        realtimeAssistantText.clear()
                        audioPlayer.interruptAndStop()
                        audioPlayer.startStreamingPcm(24_000)
                        setPhase(AssistantPhase.LISTENING)
                    }
                    is RealtimeSessionEvent.Error -> {
                        onStatusNotice(event.message)
                        if (!event.recoverable) {
                            stopRealtimeVoiceSession(event.message)
                        }
                    }
                    is RealtimeSessionEvent.Closed -> {
                        if (_realtimeSessionActive.value) {
                            stopRealtimeVoiceSession(event.reason)
                            onStatusNotice("Real-Time Voice disconnected: ${event.reason}")
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRealtimeMicStreaming(session: VoiceRealtimeSession) {
        realtimeMicJob?.cancel()
        if (!hasMicrophonePermission()) return

        realtimeMicJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 16_000
            val frameSamples = 1_600
            val minBufBytes = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(frameSamples * 4)

            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufBytes
                )
            }.getOrNull() ?: return@launch

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                return@launch
            }

            val aec = if (AcousticEchoCanceler.isAvailable()) {
                runCatching {
                    AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            } else null

            val liveVad = VoiceActivityDetector(baseThreshold = 0.03f, bargeInThreshold = 0.07f)
            val buffer = ShortArray(frameSamples)

            try {
                recorder.startRecording()
                while (isActive && _realtimeSessionActive.value) {
                    val read = recorder.read(buffer, 0, frameSamples)
                    if (read > 0) {
                        val frameMs = ((read * 1000L) / sampleRate).coerceAtLeast(20L)
                        val vadRes = liveVad.processPcm16Frame(
                            samples = buffer,
                            sampleCount = read,
                            frameDurationMs = frameMs,
                            duringAssistantSpeech = _phase.value == AssistantPhase.SPEAKING
                        )
                        _audioLevel.value = (vadRes.rmsNormalized * 1.6f).coerceIn(0f, 1f)

                        if (_phase.value == AssistantPhase.SPEAKING && vadRes.signal == VadSignal.SPEECH_STARTED) {
                            session.cancelAssistantResponse()
                        }

                        if (vadRes.isSpeechActive || vadRes.signal == VadSignal.SPEECH_STARTED) {
                            val bytes = ByteArray(read * 2)
                            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(buffer, 0, read)
                            session.sendAudioChunk(bytes, sampleRate)
                        } else if (vadRes.signal == VadSignal.SPEECH_ENDED) {
                            session.commitAudioTurn()
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { aec?.release() }
                runCatching { recorder.release() }
            }
        }
    }

    private fun startWakeWordMonitor() {
        if (externalWakeWordActiveProvider()) {
            onPauseExternalWakeWord(false)
            return
        }
        startVadLoop(duringAssistantSpeech = false) {
            scope.launch {
                stopMonitorOnly()
                delay(70L)
                beginCommandListening(expectWakePhrase = true)
            }
        }
    }

    private fun startBargeInMonitor() {
        startVadLoop(duringAssistantSpeech = true) {
            scope.launch {
                triggerBargeInNow()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startVadLoop(
        duringAssistantSpeech: Boolean,
        onSpeechOnset: () -> Unit
    ) {
        stopMonitorOnly()
        if (!hasMicrophonePermission()) return

        vad.reset()
        monitorJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 16_000
            val frameSamples = 1_600
            val minBufBytes = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(frameSamples * 4)

            val audioSource = if (duringAssistantSpeech) {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                MediaRecorder.AudioSource.MIC
            }

            val recorder = runCatching {
                AudioRecord(
                    audioSource,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufBytes
                )
            }.getOrNull() ?: return@launch

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return@launch
            }

            val aec = if (AcousticEchoCanceler.isAvailable()) {
                runCatching {
                    AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            } else {
                null
            }

            val buffer = ShortArray(frameSamples)
            try {
                recorder.startRecording()
                while (isActive) {
                    val read = recorder.read(buffer, 0, frameSamples)
                    if (read > 0) {
                        val frameDurationMs = ((read * 1000L) / sampleRate).coerceAtLeast(20L)
                        val result = vad.processPcm16Frame(
                            samples = buffer,
                            sampleCount = read,
                            frameDurationMs = frameDurationMs,
                            duringAssistantSpeech = duringAssistantSpeech
                        )
                        if (!duringAssistantSpeech && _phase.value == AssistantPhase.IDLE) {
                            _audioLevel.value = (result.rmsNormalized * 1.4f).coerceIn(0f, 0.35f)
                        }
                        if (result.signal == VadSignal.SPEECH_STARTED) {
                            onSpeechOnset()
                            break
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { aec?.release() }
                runCatching { recorder.release() }
            }
        }
    }

    private fun cancelActiveSttOnly() {
        sttCaptureJob?.cancel()
        sttCaptureJob = null
        audioRecorder.cancelCapture()
        sttTranscriber.cancel()
        sttTurnInFlight.set(false)
        _partialTranscript.value = ""
    }

    private fun cancelAllPlaybackAndStt() {
        ttsPlayer.interruptAndClear()
        audioPlayer.interruptAndStop()
        cancelActiveSttOnly()
    }

    private fun stopMonitorOnly() {
        monitorJob?.cancel()
        monitorJob = null
    }

    private fun setPhase(next: AssistantPhase) {
        _phase.value = next
        if (settings.handsFreeEnabled || settings.backgroundAssistantEnabled) {
            val statusLabel = when (next) {
                AssistantPhase.IDLE -> if (settings.wakeWordEnabled || settings.handsFreeEnabled) {
                    "Listening for \"${settings.wakePhrase}\""
                } else {
                    "Standby — tap Talk Now"
                }
                AssistantPhase.LISTENING -> "Listening to your command..."
                AssistantPhase.THINKING -> "Thinking..."
                AssistantPhase.SPEAKING -> "Speaking (speak anytime to interrupt)"
            }
            JarvisVoiceService.updateStatus(appContext, statusLabel)
        }
    }

    private fun hasMicrophonePermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
}
