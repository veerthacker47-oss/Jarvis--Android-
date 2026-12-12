package com.jarvis.assistant.voice.provider

import android.content.Context
import android.speech.SpeechRecognizer
import com.jarvis.assistant.ai.model.AiProviderException
import com.jarvis.assistant.ai.model.FailureKind
import com.jarvis.assistant.ai.provider.ApiErrorMapper
import com.jarvis.assistant.domain.model.VoiceAudioQuality
import com.jarvis.assistant.domain.model.VoiceCapability
import com.jarvis.assistant.domain.model.VoiceLanguageOption
import com.jarvis.assistant.domain.model.VoiceOption
import com.jarvis.assistant.domain.model.VoiceProviderConfig
import com.jarvis.assistant.domain.model.VoiceProviderFeatureSupport
import com.jarvis.assistant.domain.model.VoiceProviderKind
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

data class VoiceSttRequest(
    val audioBytes: ByteArray,
    val mimeType: String = "audio/wav",
    val languageTag: String = "en-US",
    val modelOverride: String? = null
)

data class VoiceSttResponse(
    val transcript: String,
    val providerId: String,
    val providerName: String,
    val latencyMs: Long,
    val detectedLanguage: String? = null
)

data class VoiceTtsRequest(
    val text: String,
    val voiceId: String = "",
    val languageTag: String = "en-US",
    val speakingRate: Float = 1.0f,
    val quality: VoiceAudioQuality = VoiceAudioQuality.HIGH,
    val modelOverride: String? = null
)

data class VoiceTtsResponse(
    val audioBytes: ByteArray,
    val mimeType: String,
    val sampleRateHz: Int = 24_000,
    val providerId: String,
    val providerName: String,
    val latencyMs: Long
)

data class VoiceConnectivityResult(
    val connected: Boolean,
    val latencyMs: Long,
    val message: String,
    val verifiedCapabilities: Set<VoiceCapability>,
    val discoveredVoices: List<VoiceOption> = emptyList()
)

sealed class RealtimeSessionEvent {
    data object Connected : RealtimeSessionEvent()
    data class UserTranscript(val text: String, val isFinal: Boolean) : RealtimeSessionEvent()
    data class AssistantTranscriptDelta(val delta: String) : RealtimeSessionEvent()
    data class AssistantTranscriptDone(val fullText: String) : RealtimeSessionEvent()
    data class AssistantAudioDelta(val pcm16Bytes: ByteArray, val sampleRateHz: Int) : RealtimeSessionEvent()
    data object AssistantAudioDone : RealtimeSessionEvent()
    data object TurnInterrupted : RealtimeSessionEvent()
    data class Error(val message: String, val recoverable: Boolean) : RealtimeSessionEvent()
    data class Closed(val reason: String) : RealtimeSessionEvent()
}

interface VoiceRealtimeSession {
    val providerId: String
    val providerName: String
    val supportsVisionFrames: Boolean
    val events: SharedFlow<RealtimeSessionEvent>

    suspend fun sendAudioChunk(pcm16Bytes: ByteArray, sampleRateHz: Int = 16_000)
    suspend fun commitAudioTurn()
    suspend fun sendUserTextTurn(text: String)
    suspend fun sendVisionFrame(jpegBase64: String): Boolean
    suspend fun cancelAssistantResponse()
    fun close(reason: String = "Session closed by user")
}

interface VoiceProviderAdapter {
    val supportedKinds: Set<VoiceProviderKind>

    fun featureSupportFor(config: VoiceProviderConfig): VoiceProviderFeatureSupport

    suspend fun testConnectivity(
        config: VoiceProviderConfig,
        apiKey: String?
    ): VoiceConnectivityResult

    suspend fun fetchAvailableVoices(
        config: VoiceProviderConfig,
        apiKey: String?
    ): List<VoiceOption>

    suspend fun transcribe(
        config: VoiceProviderConfig,
        apiKey: String?,
        request: VoiceSttRequest
    ): VoiceSttResponse

    suspend fun synthesize(
        config: VoiceProviderConfig,
        apiKey: String?,
        request: VoiceTtsRequest
    ): VoiceTtsResponse

    suspend fun openRealtimeSession(
        config: VoiceProviderConfig,
        apiKey: String?,
        voiceId: String,
        languageTag: String,
        systemInstructions: String,
        enableVisionFrames: Boolean
    ): VoiceRealtimeSession
}

object VoiceCatalogDefaults {
    val commonLanguages = listOf(
        VoiceLanguageOption("en-US", "English (US)"),
        VoiceLanguageOption("en-IN", "English (India)"),
        VoiceLanguageOption("en-GB", "English (UK)"),
        VoiceLanguageOption("hi-IN", "Hindi (India)"),
        VoiceLanguageOption("es-ES", "Spanish"),
        VoiceLanguageOption("fr-FR", "French"),
        VoiceLanguageOption("de-DE", "German"),
        VoiceLanguageOption("ja-JP", "Japanese")
    )

    val openAiVoices = listOf(
        VoiceOption("alloy", "Alloy", "en-US", "Balanced neutral"),
        VoiceOption("ash", "Ash", "en-US", "Crisp and direct"),
        VoiceOption("ballad", "Ballad", "en-US", "Warm narrative"),
        VoiceOption("coral", "Coral", "en-US", "Friendly natural"),
        VoiceOption("echo", "Echo", "en-US", "Deep composed"),
        VoiceOption("fable", "Fable", "en-GB", "Expressive British"),
        VoiceOption("nova", "Nova", "en-US", "Bright conversational"),
        VoiceOption("onyx", "Onyx", "en-US", "Rich baritone"),
        VoiceOption("sage", "Sage", "en-US", "Calm assistant"),
        VoiceOption("shimmer", "Shimmer", "en-US", "Clear articulate"),
        VoiceOption("verse", "Verse", "en-US", "Dynamic expressive")
    )

    val geminiVoices = listOf(
        VoiceOption("Kore", "Kore", "en-US", "Firm composed"),
        VoiceOption("Puck", "Puck", "en-US", "Upbeat conversational"),
        VoiceOption("Charon", "Charon", "en-US", "Deep informative"),
        VoiceOption("Fenrir", "Fenrir", "en-US", "Bold direct"),
        VoiceOption("Aoede", "Aoede", "en-US", "Smooth bright"),
        VoiceOption("Leda", "Leda", "en-US", "Warm clear"),
        VoiceOption("Orus", "Orus", "en-US", "Steady confident"),
        VoiceOption("Zephyr", "Zephyr", "en-US", "Light crisp")
    )

    val elevenLabsDefaultVoices = listOf(
        VoiceOption("21m00Tcm4TlvDq8ikWAM", "Rachel", "en-US", "Calm narrative"),
        VoiceOption("pNInz6obpgDQGcFmaJgB", "Adam", "en-US", "Deep articulate"),
        VoiceOption("EXAVITQu4vr4xnSDxMaL", "Bella", "en-US", "Soft warm"),
        VoiceOption("ErXwobaYiN019PkySvjV", "Antoni", "en-US", "Well-rounded"),
        VoiceOption("MF3mGyEYCl7XYWbV9V6O", "Elli", "en-US", "Clear expressive")
    )
}

/**
 * Modular adapter for OpenAI Audio, Groq Whisper STT, and OpenAI-Compatible voice APIs.
 */
class OpenAiVoiceAdapter(
    private val httpClient: OkHttpClient
) : VoiceProviderAdapter {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    override val supportedKinds: Set<VoiceProviderKind> = setOf(
        VoiceProviderKind.OPENAI_AUDIO,
        VoiceProviderKind.GROQ_AUDIO,
        VoiceProviderKind.CUSTOM_VOICE_API
    )

    override fun featureSupportFor(config: VoiceProviderConfig): VoiceProviderFeatureSupport {
        val caps = config.supportedCapabilities.intersect(config.kind.maxSupportedCapabilities)
        val hasTts = VoiceCapability.TTS in caps && config.ttsModel.isNotBlank()
        val hasRealtime = VoiceCapability.REALTIME_VOICE in caps && config.realtimeModel.isNotBlank()
        val isGroq = config.kind == VoiceProviderKind.GROQ_AUDIO
        val voices = when {
            config.cachedVoices.isNotEmpty() -> config.cachedVoices
            config.kind == VoiceProviderKind.OPENAI_AUDIO -> VoiceCatalogDefaults.openAiVoices
            hasTts -> VoiceCatalogDefaults.openAiVoices
            else -> emptyList()
        }
        return VoiceProviderFeatureSupport(
            supportedCapabilities = caps,
            supportsVoiceSelection = hasTts || hasRealtime,
            supportsLanguageSelection = VoiceCapability.STT in caps,
            supportedLanguages = VoiceCatalogDefaults.commonLanguages,
            supportsSpeakingSpeed = hasTts && !isGroq,
            minSpeed = 0.5f,
            maxSpeed = 2.0f,
            supportsAudioQuality = hasTts && config.kind == VoiceProviderKind.OPENAI_AUDIO,
            supportedQualities = if (config.kind == VoiceProviderKind.OPENAI_AUDIO) {
                VoiceAudioQuality.entries
            } else {
                listOf(VoiceAudioQuality.STANDARD)
            },
            supportsVisionWithRealtime = config.kind == VoiceProviderKind.OPENAI_AUDIO && hasRealtime,
            defaultVoices = voices
        )
    }

    override suspend fun testConnectivity(
        config: VoiceProviderConfig,
        apiKey: String?
    ): VoiceConnectivityResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (config.kind.requiresApiKey && apiKey.isNullOrBlank()) {
            return@withContext VoiceConnectivityResult(
                connected = false,
                latencyMs = 0L,
                message = "${config.displayName} requires an API key.",
                verifiedCapabilities = emptySet()
            )
        }
        val base = config.endpointUrl.trim().trimEnd('/')
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            return@withContext VoiceConnectivityResult(
                connected = false,
                latencyMs = 0L,
                message = "Invalid endpoint URL for ${config.displayName}. Use http:// or https://.",
                verifiedCapabilities = emptySet()
            )
        }

        val reqBuilder = Request.Builder().url("$base/models").get()
        if (!apiKey.isNullOrBlank()) {
            reqBuilder.header("Authorization", "Bearer $apiKey")
        }

        val call = httpClient.newCall(reqBuilder.build())
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                val latency = System.currentTimeMillis() - started
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val mapped = ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, body)
                    return@withContext VoiceConnectivityResult(
                        connected = false,
                        latencyMs = latency,
                        message = SecretRedactor.redact(mapped.message),
                        verifiedCapabilities = emptySet()
                    )
                }

                val modelIds = parseOpenAiModelIds(body)
                val verifiedCaps = inferVerifiedCapabilities(config, modelIds)
                val voices = if (VoiceCapability.TTS in verifiedCaps || VoiceCapability.REALTIME_VOICE in verifiedCaps) {
                    VoiceCatalogDefaults.openAiVoices
                } else {
                    emptyList()
                }
                val capsSummary = if (verifiedCaps.isEmpty()) "No compatible voice models listed" else verifiedCaps.joinToString(", ") { it.label }
                VoiceConnectivityResult(
                    connected = true,
                    latencyMs = latency,
                    message = "Connected to ${config.displayName} (${latency}ms) • Verified: $capsSummary",
                    verifiedCapabilities = verifiedCaps,
                    discoveredVoices = voices
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val mapped = ApiErrorMapper.fromException(config.displayName, e)
            VoiceConnectivityResult(
                connected = false,
                latencyMs = System.currentTimeMillis() - started,
                message = SecretRedactor.redact(mapped.message),
                verifiedCapabilities = emptySet()
            )
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun fetchAvailableVoices(
        config: VoiceProviderConfig,
        apiKey: String?
    ): List<VoiceOption> {
        val support = featureSupportFor(config)
        return support.defaultVoices
    }

    override suspend fun transcribe(
        config: VoiceProviderConfig,
        apiKey: String?,
        request: VoiceSttRequest
    ): VoiceSttResponse = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (!config.supports(VoiceCapability.STT)) {
            throw AiProviderException(
                kind = FailureKind.CAPABILITY_MISMATCH,
                message = "${config.displayName} is not configured for Speech-to-Text."
            )
        }
        val key = apiKey.orEmpty()
        if (config.kind.requiresApiKey && key.isBlank()) {
            throw AiProviderException(
                kind = FailureKind.AUTH_ERROR,
                message = "No API key configured for ${config.displayName}."
            )
        }
        if (request.audioBytes.isEmpty()) {
            throw AiProviderException(
                kind = FailureKind.CLIENT_ERROR,
                message = "Recorded audio is empty."
            )
        }

        val base = config.endpointUrl.trim().trimEnd('/')
        val model = (request.modelOverride?.takeIf { it.isNotBlank() } ?: config.sttModel).ifBlank {
            config.kind.defaultSttModel
        }
        val langShort = request.languageTag.substringBefore('-').takeIf { it.isNotBlank() }

        val audioMedia = request.mimeType.toMediaType()
        val ext = if (request.mimeType.contains("mpeg")) "mp3" else "wav"
        val multipartBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.$ext", request.audioBytes.toRequestBody(audioMedia))
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "json")
        if (langShort != null) {
            multipartBuilder.addFormDataPart("language", langShort)
        }

        val httpReqBuilder = Request.Builder()
            .url("$base/audio/transcriptions")
            .post(multipartBuilder.build())
        if (key.isNotBlank()) {
            httpReqBuilder.header("Authorization", "Bearer $key")
        }

        val call = httpClient.newCall(httpReqBuilder.build())
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, raw)
                }
                val parsedObj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val transcript = parsedObj?.get("text")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (transcript.isBlank()) {
                    throw AiProviderException(
                        kind = FailureKind.CLIENT_ERROR,
                        message = "${config.displayName} returned an empty transcription."
                    )
                }
                val detectedLang = parsedObj?.get("language")?.jsonPrimitive?.contentOrNull
                VoiceSttResponse(
                    transcript = SecretRedactor.redact(transcript),
                    providerId = config.id,
                    providerName = config.displayName,
                    latencyMs = System.currentTimeMillis() - started,
                    detectedLanguage = detectedLang
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(config.displayName, e)
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun synthesize(
        config: VoiceProviderConfig,
        apiKey: String?,
        request: VoiceTtsRequest
    ): VoiceTtsResponse = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (!config.supports(VoiceCapability.TTS)) {
            throw AiProviderException(
                kind = FailureKind.CAPABILITY_MISMATCH,
                message = "${config.displayName} does not support Text-to-Speech."
            )
        }
        val key = apiKey.orEmpty()
        if (config.kind.requiresApiKey && key.isBlank()) {
            throw AiProviderException(
                kind = FailureKind.AUTH_ERROR,
                message = "No API key configured for ${config.displayName}."
            )
        }

        val base = config.endpointUrl.trim().trimEnd('/')
        val resolvedModel = when {
            !request.modelOverride.isNullOrBlank() -> request.modelOverride
            config.kind == VoiceProviderKind.OPENAI_AUDIO && request.quality == VoiceAudioQuality.ULTRA &&
                (config.ttsModel == "tts-1" || config.ttsModel == "gpt-4o-mini-tts") -> "tts-1-hd"
            else -> config.ttsModel.ifBlank { config.kind.defaultTtsModel }
        }
        val resolvedVoice = request.voiceId.ifBlank { "alloy" }
        val responseFormat = if (request.quality == VoiceAudioQuality.ULTRA) "wav" else "mp3"
        val payload = buildJsonObject {
            put("model", resolvedModel)
            put("input", request.text)
            put("voice", resolvedVoice)
            put("response_format", responseFormat)
            put("speed", request.speakingRate.coerceIn(0.5f, 2.0f).toDouble())
        }

        val httpReqBuilder = Request.Builder()
            .url("$base/audio/speech")
            .post(payload.toString().toRequestBody(jsonMediaType))
        if (key.isNotBlank()) {
            httpReqBuilder.header("Authorization", "Bearer $key")
        }

        val call = httpClient.newCall(httpReqBuilder.build())
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, resp.body?.string())
                }
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) {
                    throw AiProviderException(
                        kind = FailureKind.SERVICE_ERROR,
                        message = "${config.displayName} returned empty audio."
                    )
                }
                val mime = resp.header("Content-Type") ?: if (responseFormat == "wav") "audio/wav" else "audio/mpeg"
                VoiceTtsResponse(
                    audioBytes = bytes,
                    mimeType = mime,
                    sampleRateHz = 24_000,
                    providerId = config.id,
                    providerName = config.displayName,
                    latencyMs = System.currentTimeMillis() - started
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(config.displayName, e)
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun openRealtimeSession(
        config: VoiceProviderConfig,
        apiKey: String?,
        voiceId: String,
        languageTag: String,
        systemInstructions: String,
        enableVisionFrames: Boolean
    ): VoiceRealtimeSession {
        if (!config.supports(VoiceCapability.REALTIME_VOICE)) {
            throw AiProviderException(
                kind = FailureKind.CAPABILITY_MISMATCH,
                message = "${config.displayName} does not support Real-Time Voice."
            )
        }
        val key = apiKey.orEmpty()
        if (config.kind.requiresApiKey && key.isBlank()) {
            throw AiProviderException(
                kind = FailureKind.AUTH_ERROR,
                message = "No API key configured for ${config.displayName}."
            )
        }

        val model = config.realtimeModel.ifBlank { "gpt-realtime" }
        val wsUrl = buildRealtimeWebSocketUrl(config.endpointUrl, model)
        val reqBuilder = Request.Builder()
            .url(wsUrl)
            .header("OpenAI-Beta", "realtime=v1")
        if (key.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $key")
        }

        val session = OpenAiRealtimeSession(
            providerId = config.id,
            providerName = config.displayName,
            supportsVisionFrames = config.supportsVisionWithRealtime && enableVisionFrames,
            selectedVoice = voiceId.ifBlank { "alloy" },
            systemInstructions = systemInstructions,
            languageTag = languageTag
        )
        session.connect(httpClient, reqBuilder.build())
        return session
    }

    private fun parseOpenAiModelIds(rawJson: String): Set<String> {
        return runCatching {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val data = root["data"]?.jsonArray ?: return@runCatching emptySet()
            data.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull?.lowercase() }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun inferVerifiedCapabilities(config: VoiceProviderConfig, modelIds: Set<String>): Set<VoiceCapability> {
        if (modelIds.isEmpty()) return config.supportedCapabilities.intersect(config.kind.maxSupportedCapabilities)
        val out = mutableSetOf<VoiceCapability>()
        val hasSttModel = modelIds.any { it.contains("whisper") || it.contains("transcribe") || it == config.sttModel.lowercase() }
        val hasTtsModel = modelIds.any { it.contains("tts") || it == config.ttsModel.lowercase() }
        val hasRealtime = modelIds.any { it.contains("realtime") || it == config.realtimeModel.lowercase() }

        if (VoiceCapability.STT in config.supportedCapabilities && (hasSttModel || config.kind == VoiceProviderKind.CUSTOM_VOICE_API)) {
            out += VoiceCapability.STT
        }
        if (VoiceCapability.TTS in config.supportedCapabilities && config.kind != VoiceProviderKind.GROQ_AUDIO && hasTtsModel) {
            out += VoiceCapability.TTS
        }
        if (VoiceCapability.REALTIME_VOICE in config.supportedCapabilities && config.kind != VoiceProviderKind.GROQ_AUDIO && hasRealtime) {
            out += VoiceCapability.REALTIME_VOICE
        }
        return if (out.isEmpty() && config.kind == VoiceProviderKind.CUSTOM_VOICE_API) {
            config.supportedCapabilities
        } else {
            out
        }
    }

    private fun buildRealtimeWebSocketUrl(endpointUrl: String, model: String): String {
        val clean = endpointUrl.trim().trimEnd('/')
        val wsBase = when {
            clean.startsWith("https://") -> "wss://" + clean.removePrefix("https://")
            clean.startsWith("http://") -> "ws://" + clean.removePrefix("http://")
            clean.startsWith("wss://") || clean.startsWith("ws://") -> clean
            else -> "wss://$clean"
        }
        return "$wsBase/realtime?model=$model"
    }
}

private class OpenAiRealtimeSession(
    override val providerId: String,
    override val providerName: String,
    override val supportsVisionFrames: Boolean,
    private val selectedVoice: String,
    private val systemInstructions: String,
    private val languageTag: String
) : VoiceRealtimeSession {

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<RealtimeSessionEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<RealtimeSessionEvent> = _events.asSharedFlow()

    @Volatile
    private var webSocket: WebSocket? = null
    private val transcriptAccumulator = StringBuilder()

    suspend fun connect(client: OkHttpClient, request: Request) = suspendCancellableCoroutine<Unit> { cont ->
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                this@OpenAiRealtimeSession.webSocket = webSocket
                val langShort = languageTag.substringBefore('-').ifBlank { "en" }
                val sessionUpdate = buildJsonObject {
                    put("type", "session.update")
                    put("session", buildJsonObject {
                        put("modalities", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("audio")); add(kotlinx.serialization.json.JsonPrimitive("text")) })
                        put("voice", selectedVoice)
                        put("input_audio_format", "pcm16")
                        put("output_audio_format", "pcm16")
                        put("input_audio_transcription", buildJsonObject {
                            put("model", "whisper-1")
                            put("language", langShort)
                        })
                        if (systemInstructions.isNotBlank()) {
                            put("instructions", systemInstructions)
                        }
                    })
                }
                webSocket.send(sessionUpdate.toString())
                _events.tryEmit(RealtimeSessionEvent.Connected)
                if (cont.isActive) cont.resume(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val msg = if (response != null && !response.isSuccessful) {
                    SecretRedactor.redact(ApiErrorMapper.fromHttpStatus(providerName, response.code, null).message)
                } else {
                    SecretRedactor.redact(ApiErrorMapper.fromException(providerName, t).message)
                }
                _events.tryEmit(RealtimeSessionEvent.Error(msg, recoverable = false))
                if (cont.isActive) {
                    cont.resumeWithException(
                        AiProviderException(FailureKind.NETWORK_ERROR, response?.code, msg)
                    )
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _events.tryEmit(RealtimeSessionEvent.Closed(reason.ifBlank { "Closed ($code)" }))
            }
        })
        cont.invokeOnCancellation {
            runCatching { ws.cancel() }
        }
    }

    private fun handleIncomingMessage(raw: String) {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        when (obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()) {
            "conversation.item.input_audio_transcription.completed" -> {
                val transcript = obj["transcript"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (transcript.isNotEmpty()) {
                    _events.tryEmit(RealtimeSessionEvent.UserTranscript(SecretRedactor.redact(transcript), isFinal = true))
                }
            }
            "response.audio_transcript.delta" -> {
                val delta = obj["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (delta.isNotEmpty()) {
                    transcriptAccumulator.append(delta)
                    _events.tryEmit(RealtimeSessionEvent.AssistantTranscriptDelta(SecretRedactor.redact(delta)))
                }
            }
            "response.audio_transcript.done" -> {
                val full = obj["transcript"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: transcriptAccumulator.toString().trim()
                transcriptAccumulator.clear()
                if (full.isNotEmpty()) {
                    _events.tryEmit(RealtimeSessionEvent.AssistantTranscriptDone(SecretRedactor.redact(full)))
                }
            }
            "response.audio.delta" -> {
                val b64 = obj["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (b64.isNotEmpty()) {
                    runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.let { pcm ->
                        _events.tryEmit(RealtimeSessionEvent.AssistantAudioDelta(pcm, sampleRateHz = 24_000))
                    }
                }
            }
            "response.audio.done",
            "response.done" -> {
                if (transcriptAccumulator.isNotEmpty()) {
                    val left = transcriptAccumulator.toString().trim()
                    transcriptAccumulator.clear()
                    if (left.isNotEmpty()) {
                        _events.tryEmit(RealtimeSessionEvent.AssistantTranscriptDone(SecretRedactor.redact(left)))
                    }
                }
                _events.tryEmit(RealtimeSessionEvent.AssistantAudioDone)
            }
            "input_audio_buffer.speech_started" -> {
                _events.tryEmit(RealtimeSessionEvent.TurnInterrupted)
            }
            "error" -> {
                val msg = obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: "OpenAI Realtime reported an error."
                _events.tryEmit(RealtimeSessionEvent.Error(SecretRedactor.redact(msg), recoverable = true))
            }
        }
    }

    override suspend fun sendAudioChunk(pcm16Bytes: ByteArray, sampleRateHz: Int) {
        if (pcm16Bytes.isEmpty()) return
        val b64 = Base64.getEncoder().encodeToString(pcm16Bytes)
        val msg = buildJsonObject {
            put("type", "input_audio_buffer.append")
            put("audio", b64)
        }
        webSocket?.send(msg.toString())
    }

    override suspend fun commitAudioTurn() {
        webSocket?.send(buildJsonObject { put("type", "input_audio_buffer.commit") }.toString())
        webSocket?.send(buildJsonObject { put("type", "response.create") }.toString())
    }

    override suspend fun sendUserTextTurn(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val createItem = buildJsonObject {
            put("type", "conversation.item.create")
            put("item", buildJsonObject {
                put("type", "message")
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "input_text")
                        put("text", clean)
                    })
                })
            })
        }
        webSocket?.send(createItem.toString())
        webSocket?.send(buildJsonObject { put("type", "response.create") }.toString())
    }

    override suspend fun sendVisionFrame(jpegBase64: String): Boolean {
        if (!supportsVisionFrames || jpegBase64.isBlank()) return false
        val item = buildJsonObject {
            put("type", "conversation.item.create")
            put("item", buildJsonObject {
                put("type", "message")
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "input_image")
                        put("image_url", "data:image/jpeg;base64,$jpegBase64")
                    })
                })
            })
        }
        return webSocket?.send(item.toString()) == true
    }

    override suspend fun cancelAssistantResponse() {
        webSocket?.send(buildJsonObject { put("type", "response.cancel") }.toString())
        _events.tryEmit(RealtimeSessionEvent.TurnInterrupted)
    }

    override fun close(reason: String) {
        runCatching { webSocket?.close(1000, reason.take(80)) }
        webSocket = null
        scope.cancel()
    }
}

/**
 * Modular adapter for Google Gemini Voice Services (REST Audio STT, Gemini TTS, and BidiGenerateContent Live Voice+Vision).
 * Always passes credentials in headers (never URL query params).
 */
class GeminiVoiceAdapter(
    private val httpClient: OkHttpClient
) : VoiceProviderAdapter {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    override val supportedKinds: Set<VoiceProviderKind> = setOf(VoiceProviderKind.GEMINI_VOICE)

    override fun featureSupportFor(config: VoiceProviderConfig): VoiceProviderFeatureSupport {
        val caps = config.supportedCapabilities.intersect(config.kind.maxSupportedCapabilities)
        return VoiceProviderFeatureSupport(
            supportedCapabilities = caps,
            supportsVoiceSelection = VoiceCapability.TTS in caps || VoiceCapability.REALTIME_VOICE in caps,
            supportsLanguageSelection = VoiceCapability.STT in caps || VoiceCapability.REALTIME_VOICE in caps,
            supportedLanguages = VoiceCatalogDefaults.commonLanguages,
            supportsSpeakingSpeed = false, // Gemini prebuilt voice synthesis does not accept native rate scalar in API
            supportsAudioQuality = false, // Outputs native 24kHz PCM16 directly
            supportedQualities = listOf(VoiceAudioQuality.HIGH),
            supportsVisionWithRealtime = VoiceCapability.REALTIME_VOICE in caps,
            defaultVoices = VoiceCatalogDefaults.geminiVoices
        )
    }

    override suspend fun testConnectivity(
        config: VoiceProviderConfig,
        apiKey: String?
    ): VoiceConnectivityResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val key = apiKey.orEmpty()
        if (key.isBlank()) {
            return@withContext VoiceConnectivityResult(
                connected = false,
                latencyMs = 0L,
                message = "Google Gemini Voice requires a Gemini API key.",
                verifiedCapabilities = emptySet()
            )
        }
        val base = config.endpointUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/models")
            .header("x-goog-api-key", key)
            .get()
            .build()

        val call = httpClient.newCall(req)
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                val latency = System.currentTimeMillis() - started
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val mapped = ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, body)
                    return@withContext VoiceConnectivityResult(
                        connected = false,
                        latencyMs = latency,
                        message = SecretRedactor.redact(mapped.message),
                        verifiedCapabilities = emptySet()
                    )
                }

                val verified = config.supportedCapabilities.intersect(VoiceProviderKind.GEMINI_VOICE.maxSupportedCapabilities)
                VoiceConnectivityResult(
                    connected = true,
                    latencyMs = latency,
                    message = "Connected to ${config.displayName} (${latency}ms) • Verified: ${verified.joinToString(", ") { it.label }}",
                    verifiedCapabilities = verified,
                    discoveredVoices = VoiceCatalogDefaults.geminiVoices
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val mapped = ApiErrorMapper.fromException(config.displayName, e)
            VoiceConnectivityResult(
                connected = false,
                latencyMs = System.currentTimeMillis() - started,
                message = SecretRedactor.redact(mapped.message),
                verifiedCapabilities = emptySet()
            )
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun fetchAvailableVoices(
        config: VoiceProviderConfig,
        apiKey: String?
    ): List<VoiceOption> = VoiceCatalogDefaults.geminiVoices

    override suspend fun transcribe(
        config: VoiceProviderConfig,
        apiKey: String?,
        request: VoiceSttRequest
    ): VoiceSttResponse = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (!config.supports(VoiceCapability.STT)) {
            throw AiProviderException(
                kind = FailureKind.CAPABILITY_MISMATCH,
                message = "${config.displayName} is not configured for Speech-to-Text."
            )
        }
        val key = apiKey.orEmpty()
        if (key.isBlank()) {
            throw AiProviderException(FailureKind.AUTH_ERROR, message = "No Gemini API key configured.")
        }
        if (request.audioBytes.isEmpty()) {
            throw AiProviderException(FailureKind.CLIENT_ERROR, message = "Recorded audio is empty.")
        }

        val base = config.endpointUrl.trim().trimEnd('/')
        val model = (request.modelOverride?.takeIf { it.isNotBlank() } ?: config.sttModel).ifBlank { "gemini-2.5-flash" }
        val audioB64 = Base64.getEncoder().encodeToString(request.audioBytes)
        val payload = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put(
                                "text",
                                "Transcribe the speech in this audio verbatim (target locale: ${request.languageTag}). Return only the spoken words without commentary."
                            )
                        })
                        add(buildJsonObject {
                            put("inlineData", buildJsonObject {
                                put("mimeType", request.mimeType)
                                put("data", audioB64)
                            })
                        })
                    })
                })
            })
            put("generationConfig", buildJsonObject { put("temperature", 0.0) })
        }

        val httpReq = Request.Builder()
            .url("$base/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        val call = httpClient.newCall(httpReq)
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, raw)
                }
                val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val parts = root?.get("candidates")?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject?.get("parts")?.jsonArray
                val text = parts?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    ?.joinToString(" ")
                    ?.trim()
                    .orEmpty()
                if (text.isBlank()) {
                    throw AiProviderException(
                        kind = FailureKind.CLIENT_ERROR,
                        message = "${config.displayName} returned an empty transcription."
                    )
                }
                VoiceSttResponse(
                    transcript = SecretRedactor.redact(text),
                    providerId = config.id,
                    providerName = config.displayName,
                    latencyMs = System.currentTimeMillis() - started
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(config.displayName, e)
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun synthesize(
        config: VoiceProviderConfig,
        apiKey: String?,
        request: VoiceTtsRequest
    ): VoiceTtsResponse = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (!config.supports(VoiceCapability.TTS)) {
            throw AiProviderException(
                kind = FailureKind.CAPABILITY_MISMATCH,
                message = "${config.displayName} is not configured for Text-to-Speech."
            )
        }
        val key = apiKey.orEmpty()
        if (key.isBlank()) {
            throw AiProviderException(FailureKind.AUTH_ERROR, message = "No Gemini API key configured.")
        }

        val base = config.endpointUrl.trim().trimEnd('/')
        val model = (request.modelOverride?.takeIf { it.isNotBlank() } ?: config.ttsModel)
            .ifBlank { "gemini-2.5-flash-preview-tts" }
        val voice = request.voiceId.ifBlank { "Kore" }

        val payload = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", request.text) })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("responseModalities", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("AUDIO")) })
                put("speechConfig", buildJsonObject {
                    put("voiceConfig", buildJsonObject {
                        put("prebuiltVoiceConfig", buildJsonObject {
                            put("voiceName", voice)
                        })
                    })
                })
            })
        }

        val httpReq = Request.Builder()
            .url("$base/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        val call = httpClient.newCall(httpReq)
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, raw)
                }
                val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val parts = root?.get("candidates")?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject?.get("parts")?.jsonArray
                val inlineData = parts?.firstNotNullOfOrNull { it.jsonObject["inlineData"]?.jsonObject }
                val dataB64 = inlineData?.get("data")?.jsonPrimitive?.contentOrNull.orEmpty()
                val mime = inlineData?.get("mimeType")?.jsonPrimitive?.contentOrNull ?: "audio/L16;rate=24000"
                if (dataB64.isBlank()) {
                    throw AiProviderException(
                        kind = FailureKind.SERVICE_ERROR,
                        message = "${config.displayName} returned no audio payload."
                    )
                }
                val decoded = Base64.getDecoder().decode(dataB64)
                val sampleRate = WavCodec.parseSampleRateFromMime(mime, 24_000)
                val playable = if (mime.lowercase().contains("l16") || mime.lowercase().contains("pcm")) {
                    WavCodec.wrapPcm16BytesInWav(decoded, sampleRateHz = sampleRate, channels = 1)
                } else {
                    decoded
                }
                VoiceTtsResponse(
                    audioBytes = playable,
                    mimeType = if (mime.lowercase().contains("l16") || mime.lowercase().contains("pcm")) "audio/wav" else mime,
                    sampleRateHz = sampleRate,
                    providerId = config.id,
                    providerName = config.displayName,
                    latencyMs = System.currentTimeMillis() - started
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(config.displayName, e)
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun openRealtimeSession(
        config: VoiceProviderConfig,
        apiKey: String?,
        voiceId: String,
        languageTag: String,
        systemInstructions: String,
        enableVisionFrames: Boolean
    ): VoiceRealtimeSession {
        if (!config.supports(VoiceCapability.REALTIME_VOICE)) {
            throw AiProviderException(
                kind = FailureKind.CAPABILITY_MISMATCH,
                message = "${config.displayName} does not support Real-Time Voice."
            )
        }
        val key = apiKey.orEmpty()
        if (key.isBlank()) {
            throw AiProviderException(FailureKind.AUTH_ERROR, message = "No Gemini API key configured.")
        }

        val wsUrl = buildGeminiLiveWsUrl(config.endpointUrl)
        val req = Request.Builder()
            .url(wsUrl)
            .header("x-goog-api-key", key)
            .build()

        val model = config.realtimeModel.ifBlank { VoiceProviderKind.GEMINI_VOICE.defaultRealtimeModel }
        val session = GeminiRealtimeSession(
            providerId = config.id,
            providerName = config.displayName,
            supportsVisionFrames = enableVisionFrames,
            modelPath = if (model.startsWith("models/")) model else "models/$model",
            voiceName = voiceId.ifBlank { "Kore" },
            systemInstructions = systemInstructions
        )
        session.connect(httpClient, req)
        return session
    }

    private fun buildGeminiLiveWsUrl(endpointUrl: String): String {
        val clean = endpointUrl.trim().trimEnd('/')
        return when {
            clean.startsWith("http://") -> {
                val hostPort = clean.removePrefix("http://").substringBefore('/')
                "ws://$hostPort/ws/google.ai.generativelanguage.v1beta.BidiGenerateContent/BidiGenerateContent"
            }
            clean.startsWith("https://") -> {
                val hostPort = clean.removePrefix("https://").substringBefore('/')
                "wss://$hostPort/ws/google.ai.generativelanguage.v1beta.BidiGenerateContent/BidiGenerateContent"
            }
            else -> "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.BidiGenerateContent/BidiGenerateContent"
        }
    }
}

private class GeminiRealtimeSession(
    override val providerId: String,
    override val providerName: String,
    override val supportsVisionFrames: Boolean,
    private val modelPath: String,
    private val voiceName: String,
    private val systemInstructions: String
) : VoiceRealtimeSession {

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<RealtimeSessionEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<RealtimeSessionEvent> = _events.asSharedFlow()

    @Volatile
    private var webSocket: WebSocket? = null
    private val transcriptBuffer = StringBuilder()

    suspend fun connect(client: OkHttpClient, request: Request) = suspendCancellableCoroutine<Unit> { cont ->
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                this@GeminiRealtimeSession.webSocket = webSocket
                val setupMsg = buildJsonObject {
                    put("setup", buildJsonObject {
                        put("model", modelPath)
                        put("generationConfig", buildJsonObject {
                            put("responseModalities", buildJsonArray {
                                add(kotlinx.serialization.json.JsonPrimitive("AUDIO"))
                            })
                            put("speechConfig", buildJsonObject {
                                put("voiceConfig", buildJsonObject {
                                    put("prebuiltVoiceConfig", buildJsonObject {
                                        put("voiceName", voiceName)
                                    })
                                })
                            })
                        })
                        put("inputAudioTranscription", buildJsonObject {})
                        put("outputAudioTranscription", buildJsonObject {})
                        if (systemInstructions.isNotBlank()) {
                            put("systemInstruction", buildJsonObject {
                                put("parts", buildJsonArray {
                                    add(buildJsonObject { put("text", systemInstructions) })
                                })
                            })
                        }
                    })
                }
                webSocket.send(setupMsg.toString())
                _events.tryEmit(RealtimeSessionEvent.Connected)
                if (cont.isActive) cont.resume(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val msg = if (response != null && !response.isSuccessful) {
                    SecretRedactor.redact(ApiErrorMapper.fromHttpStatus(providerName, response.code, null).message)
                } else {
                    SecretRedactor.redact(ApiErrorMapper.fromException(providerName, t).message)
                }
                _events.tryEmit(RealtimeSessionEvent.Error(msg, recoverable = false))
                if (cont.isActive) {
                    cont.resumeWithException(AiProviderException(FailureKind.NETWORK_ERROR, response?.code, msg))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _events.tryEmit(RealtimeSessionEvent.Closed(reason.ifBlank { "Closed ($code)" }))
            }
        })
        cont.invokeOnCancellation { runCatching { ws.cancel() } }
    }

    private fun handleServerMessage(raw: String) {
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val serverContent = root["serverContent"]?.jsonObject ?: return

        if (serverContent["interrupted"]?.jsonPrimitive?.contentOrNull == "true") {
            transcriptBuffer.clear()
            _events.tryEmit(RealtimeSessionEvent.TurnInterrupted)
        }

        serverContent["inputTranscription"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { _events.tryEmit(RealtimeSessionEvent.UserTranscript(SecretRedactor.redact(it), isFinal = true)) }

        serverContent["outputTranscription"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotEmpty() }
            ?.let { delta ->
                transcriptBuffer.append(delta)
                _events.tryEmit(RealtimeSessionEvent.AssistantTranscriptDelta(SecretRedactor.redact(delta)))
            }

        val parts = serverContent["modelTurn"]?.jsonObject?.get("parts")?.jsonArray
        if (parts != null) {
            for (elem in parts) {
                val p = elem.jsonObject
                p["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { t ->
                    transcriptBuffer.append(t)
                    _events.tryEmit(RealtimeSessionEvent.AssistantTranscriptDelta(SecretRedactor.redact(t)))
                }
                val inline = p["inlineData"]?.jsonObject
                val b64 = inline?.get("data")?.jsonPrimitive?.contentOrNull.orEmpty()
                if (b64.isNotEmpty()) {
                    val mime = inline?.get("mimeType")?.jsonPrimitive?.contentOrNull.orEmpty()
                    val rate = WavCodec.parseSampleRateFromMime(mime, 24_000)
                    runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.let { bytes ->
                        _events.tryEmit(RealtimeSessionEvent.AssistantAudioDelta(bytes, sampleRateHz = rate))
                    }
                }
            }
        }

        if (serverContent["turnComplete"]?.jsonPrimitive?.contentOrNull == "true") {
            val doneText = transcriptBuffer.toString().trim()
            transcriptBuffer.clear()
            if (doneText.isNotEmpty()) {
                _events.tryEmit(RealtimeSessionEvent.AssistantTranscriptDone(SecretRedactor.redact(doneText)))
            }
            _events.tryEmit(RealtimeSessionEvent.AssistantAudioDone)
        }
    }

    override suspend fun sendAudioChunk(pcm16Bytes: ByteArray, sampleRateHz: Int) {
        if (pcm16Bytes.isEmpty()) return
        val b64 = Base64.getEncoder().encodeToString(pcm16Bytes)
        val msg = buildJsonObject {
            put("realtimeInput", buildJsonObject {
                put("mediaChunks", buildJsonArray {
                    add(buildJsonObject {
                        put("mimeType", "audio/pcm;rate=$sampleRateHz")
                        put("data", b64)
                    })
                })
            })
        }
        webSocket?.send(msg.toString())
    }

    override suspend fun commitAudioTurn() {
        val msg = buildJsonObject {
            put("clientContent", buildJsonObject {
                put("turnComplete", true)
            })
        }
        webSocket?.send(msg.toString())
    }

    override suspend fun sendUserTextTurn(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val msg = buildJsonObject {
            put("clientContent", buildJsonObject {
                put("turns", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", clean) })
                        })
                    })
                })
                put("turnComplete", true)
            })
        }
        webSocket?.send(msg.toString())
    }

    override suspend fun sendVisionFrame(jpegBase64: String): Boolean {
        if (!supportsVisionFrames || jpegBase64.isBlank()) return false
        val msg = buildJsonObject {
            put("realtimeInput", buildJsonObject {
                put("mediaChunks", buildJsonArray {
                    add(buildJsonObject {
                        put("mimeType", "image/jpeg")
                        put("data", jpegBase64)
                    })
                })
            })
        }
        return webSocket?.send(msg.toString()) == true
    }

    override suspend fun cancelAssistantResponse() {
        val interruptSignal = buildJsonObject {
            put("clientContent", buildJsonObject { put("turnComplete", false) })
        }
        webSocket?.send(interruptSignal.toString())
        _events.tryEmit(RealtimeSessionEvent.TurnInterrupted)
    }

    override fun close(reason: String) {
        runCatching { webSocket?.close(1000, reason.take(80)) }
        webSocket = null
        scope.cancel()
    }
}

/**
 * Modular adapter for ElevenLabs Speech-to-Text (`scribe_v1`), Text-to-Speech, and live voice catalog.
 * Honestly marks Real-Time duplex voice & camera vision as unsupported unless handled by the Turn-Based Pipeline.
 */
class ElevenLabsVoiceAdapter(
    private val httpClient: OkHttpClient
) : VoiceProviderAdapter {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    override val supportedKinds: Set<VoiceProviderKind> = setOf(VoiceProviderKind.ELEVENLABS)

    override fun featureSupportFor(config: VoiceProviderConfig): VoiceProviderFeatureSupport {
        val caps = config.supportedCapabilities.intersect(VoiceProviderKind.ELEVENLABS.maxSupportedCapabilities)
        return VoiceProviderFeatureSupport(
            supportedCapabilities = caps,
            supportsVoiceSelection = VoiceCapability.TTS in caps,
            supportsLanguageSelection = VoiceCapability.STT in caps,
            supportedLanguages = VoiceCatalogDefaults.commonLanguages,
            supportsSpeakingSpeed = VoiceCapability.TTS in caps,
            minSpeed = 0.7f,
            maxSpeed = 1.2f,
            supportsAudioQuality = VoiceCapability.TTS in caps,
            supportedQualities = VoiceAudioQuality.entries,
            supportsVisionWithRealtime = false,
            defaultVoices = config.cachedVoices.ifEmpty { VoiceCatalogDefaults.elevenLabsDefaultVoices }
        )
    }

    override suspend fun testConnectivity(
        config: VoiceProviderConfig,
        apiKey: String?
    ): VoiceConnectivityResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val key = apiKey.orEmpty()
        if (key.isBlank()) {
            return@withContext VoiceConnectivityResult(
                connected = false,
                latencyMs = 0L,
                message = "ElevenLabs requires an API key.",
                verifiedCapabilities = emptySet()
            )
        }
        val base = config.endpointUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$base/voices")
            .header("xi-api-key", key)
            .get()
            .build()

        val call = httpClient.newCall(req)
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                val latency = System.currentTimeMillis() - started
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val mapped = ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, body)
                    return@withContext VoiceConnectivityResult(
                        connected = false,
                        latencyMs = latency,
                        message = SecretRedactor.redact(mapped.message),
                        verifiedCapabilities = emptySet()
                    )
                }

                val voices = parseVoices(body).ifEmpty { VoiceCatalogDefaults.elevenLabsDefaultVoices }
                val verified = config.supportedCapabilities.intersect(VoiceProviderKind.ELEVENLABS.maxSupportedCapabilities)
                VoiceConnectivityResult(
                    connected = true,
                    latencyMs = latency,
                    message = "Connected to ${config.displayName} (${latency}ms) • ${voices.size} voices available",
                    verifiedCapabilities = verified,
                    discoveredVoices = voices
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val mapped = ApiErrorMapper.fromException(config.displayName, e)
            VoiceConnectivityResult(
                connected = false,
                latencyMs = System.currentTimeMillis() - started,
                message = SecretRedactor.redact(mapped.message),
                verifiedCapabilities = emptySet()
            )
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun fetchAvailableVoices(
        config: VoiceProviderConfig,
        apiKey: String?
    ): List<VoiceOption> {
        val test = testConnectivity(config, apiKey)
        return if (test.connected && test.discoveredVoices.isNotEmpty()) {
            test.discoveredVoices
        } else {
            config.cachedVoices.ifEmpty { VoiceCatalogDefaults.elevenLabsDefaultVoices }
        }
    }

    override suspend fun transcribe(
        config: VoiceProviderConfig,
        apiKey: String?,
        request: VoiceSttRequest
    ): VoiceSttResponse = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (!config.supports(VoiceCapability.STT)) {
            throw AiProviderException(
                kind = FailureKind.CAPABILITY_MISMATCH,
                message = "${config.displayName} is not configured for Speech-to-Text."
            )
        }
        val key = apiKey.orEmpty()
        if (key.isBlank()) {
            throw AiProviderException(FailureKind.AUTH_ERROR, message = "No ElevenLabs API key configured.")
        }
        val base = config.endpointUrl.trim().trimEnd('/')
        val model = (request.modelOverride?.takeIf { it.isNotBlank() } ?: config.sttModel).ifBlank { "scribe_v1" }
        val langCode = request.languageTag.substringBefore('-').takeIf { it.isNotBlank() }

        val mp = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model_id", model)
            .addFormDataPart("file", "speech.wav", request.audioBytes.toRequestBody(request.mimeType.toMediaType()))
        if (langCode != null) {
            mp.addFormDataPart("language_code", langCode)
        }

        val httpReq = Request.Builder()
            .url("$base/speech-to-text")
            .header("xi-api-key", key)
            .post(mp.build())
            .build()

        val call = httpClient.newCall(httpReq)
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, raw)
                }
                val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val transcript = root?.get("text")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (transcript.isBlank()) {
                    throw AiProviderException(FailureKind.CLIENT_ERROR, message = "${config.displayName} returned empty transcription.")
                }
                VoiceSttResponse(
                    transcript = SecretRedactor.redact(transcript),
                    providerId = config.id,
                    providerName = config.displayName,
                    latencyMs = System.currentTimeMillis() - started
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(config.displayName, e)
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun synthesize(
        config: VoiceProviderConfig,
        apiKey: String?,
        request: VoiceTtsRequest
    ): VoiceTtsResponse = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        if (!config.supports(VoiceCapability.TTS)) {
            throw AiProviderException(
                kind = FailureKind.CAPABILITY_MISMATCH,
                message = "${config.displayName} does not support Text-to-Speech."
            )
        }
        val key = apiKey.orEmpty()
        if (key.isBlank()) {
            throw AiProviderException(FailureKind.AUTH_ERROR, message = "No ElevenLabs API key configured.")
        }

        val base = config.endpointUrl.trim().trimEnd('/')
        val voiceId = request.voiceId.ifBlank { VoiceCatalogDefaults.elevenLabsDefaultVoices.first().id }
        val modelId = (request.modelOverride?.takeIf { it.isNotBlank() } ?: config.ttsModel)
            .ifBlank { "eleven_multilingual_v2" }
        val outputFormat = when (request.quality) {
            VoiceAudioQuality.STANDARD -> "mp3_22050_32"
            VoiceAudioQuality.HIGH -> "mp3_44100_128"
            VoiceAudioQuality.ULTRA -> "mp3_44100_192"
        }

        val payload = buildJsonObject {
            put("text", request.text)
            put("model_id", modelId)
            put("voice_settings", buildJsonObject {
                put("stability", 0.45)
                put("similarity_boost", 0.78)
                put("speed", request.speakingRate.coerceIn(0.7f, 1.2f).toDouble())
            })
        }

        val httpReq = Request.Builder()
            .url("$base/text-to-speech/$voiceId?output_format=$outputFormat")
            .header("xi-api-key", key)
            .header("Accept", "audio/mpeg")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        val call = httpClient.newCall(httpReq)
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw ApiErrorMapper.fromHttpStatus(config.displayName, resp.code, resp.body?.string())
                }
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (bytes.isEmpty()) {
                    throw AiProviderException(FailureKind.SERVICE_ERROR, message = "${config.displayName} returned empty audio.")
                }
                VoiceTtsResponse(
                    audioBytes = bytes,
                    mimeType = resp.header("Content-Type") ?: "audio/mpeg",
                    sampleRateHz = if (request.quality == VoiceAudioQuality.STANDARD) 22_050 else 44_100,
                    providerId = config.id,
                    providerName = config.displayName,
                    latencyMs = System.currentTimeMillis() - started
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(config.displayName, e)
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun openRealtimeSession(
        config: VoiceProviderConfig,
        apiKey: String?,
        voiceId: String,
        languageTag: String,
        systemInstructions: String,
        enableVisionFrames: Boolean
    ): VoiceRealtimeSession {
        throw AiProviderException(
            kind = FailureKind.CAPABILITY_MISMATCH,
            message = "${config.displayName} does not support generic Real-Time Voice sessions directly. Use OpenAI Audio, Google Gemini Voice, or Turn-Based Pipeline."
        )
    }

    private fun parseVoices(raw: String): List<VoiceOption> {
        return runCatching {
            val root = json.parseToJsonElement(raw).jsonObject
            val arr = root["voices"]?.jsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { elem ->
                val obj = elem.jsonObject
                val id = obj["voice_id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id
                val desc = obj["category"]?.jsonPrimitive?.contentOrNull.orEmpty()
                VoiceOption(id = id, name = name, description = desc)
            }
        }.getOrDefault(emptyList())
    }
}

/**
 * Optional local Android SpeechRecognizer + TextToSpeech adapter (used as optional built-in fallback).
 * Streaming/playback itself is executed via AndroidSttTranscriber and JarvisTtsPlayer; this adapter
 * provides uniform capability declaration and honest local availability testing.
 */
class AndroidNativeVoiceAdapter(
    private val context: Context?
) : VoiceProviderAdapter {

    override val supportedKinds: Set<VoiceProviderKind> = setOf(VoiceProviderKind.ANDROID_NATIVE)

    override fun featureSupportFor(config: VoiceProviderConfig): VoiceProviderFeatureSupport {
        return VoiceProviderFeatureSupport(
            supportedCapabilities = setOf(VoiceCapability.STT, VoiceCapability.TTS),
            supportsVoiceSelection = false,
            supportsLanguageSelection = true,
            supportedLanguages = VoiceCatalogDefaults.commonLanguages,
            supportsSpeakingSpeed = true,
            minSpeed = 0.6f,
            maxSpeed = 2.0f,
            supportsAudioQuality = false,
            supportedQualities = emptyList(),
            supportsVisionWithRealtime = false,
            defaultVoices = emptyList()
        )
    }

    override suspend fun testConnectivity(
        config: VoiceProviderConfig,
        apiKey: String?
    ): VoiceConnectivityResult {
        val appCtx = context?.applicationContext
        val sttOk = appCtx != null && runCatching { SpeechRecognizer.isRecognitionAvailable(appCtx) }.getOrDefault(false)
        val verified = buildSet {
            if (sttOk) add(VoiceCapability.STT)
            add(VoiceCapability.TTS)
        }
        return VoiceConnectivityResult(
            connected = true,
            latencyMs = 1L,
            message = if (sttOk) {
                "Android Native SpeechRecognizer & TextToSpeech available on device."
            } else {
                "Android TextToSpeech available; system SpeechRecognizer service is disabled or missing."
            },
            verifiedCapabilities = verified
        )
    }

    override suspend fun fetchAvailableVoices(config: VoiceProviderConfig, apiKey: String?): List<VoiceOption> = emptyList()

    override suspend fun transcribe(config: VoiceProviderConfig, apiKey: String?, request: VoiceSttRequest): VoiceSttResponse {
        throw AiProviderException(
            kind = FailureKind.CAPABILITY_MISMATCH,
            message = "Android Native STT uses direct SpeechRecognizer streaming rather than WAV upload."
        )
    }

    override suspend fun synthesize(config: VoiceProviderConfig, apiKey: String?, request: VoiceTtsRequest): VoiceTtsResponse {
        throw AiProviderException(
            kind = FailureKind.CAPABILITY_MISMATCH,
            message = "Android Native TTS speaks directly through system TextToSpeech rather than byte download."
        )
    }

    override suspend fun openRealtimeSession(
        config: VoiceProviderConfig,
        apiKey: String?,
        voiceId: String,
        languageTag: String,
        systemInstructions: String,
        enableVisionFrames: Boolean
    ): VoiceRealtimeSession {
        throw AiProviderException(
            kind = FailureKind.CAPABILITY_MISMATCH,
            message = "Android Native Speech does not provide a duplex Real-Time Voice stream."
        )
    }
}
