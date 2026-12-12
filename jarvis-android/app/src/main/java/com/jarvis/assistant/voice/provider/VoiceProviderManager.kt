package com.jarvis.assistant.voice.provider

import android.content.Context
import com.jarvis.assistant.ai.model.AiProviderException
import com.jarvis.assistant.ai.model.FailureKind
import com.jarvis.assistant.ai.provider.ApiErrorMapper
import com.jarvis.assistant.domain.model.ProviderHealthStatus
import com.jarvis.assistant.domain.model.VoiceCapability
import com.jarvis.assistant.domain.model.VoiceOption
import com.jarvis.assistant.domain.model.VoiceProviderConfig
import com.jarvis.assistant.domain.model.VoiceProviderFeatureSupport
import com.jarvis.assistant.domain.model.VoiceProviderKind
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

sealed class SttExecutionResult {
    data class Transcribed(
        val transcript: String,
        val providerId: String,
        val providerName: String,
        val latencyMs: Long,
        val fallbackNote: String? = null
    ) : SttExecutionResult()

    data object ShouldUseAndroidNative : SttExecutionResult()

    data class Failed(
        val userMessage: String
    ) : SttExecutionResult()
}

sealed class TtsExecutionResult {
    data class SynthesizedAudio(
        val response: VoiceTtsResponse,
        val fallbackNote: String? = null
    ) : TtsExecutionResult()

    data class UseAndroidNativeTts(
        val fallbackNote: String? = null
    ) : TtsExecutionResult()

    data class Failed(
        val userMessage: String
    ) : TtsExecutionResult()
}

sealed class RealtimeOpenOutcome {
    data class Opened(
        val session: VoiceRealtimeSession,
        val provider: VoiceProviderConfig,
        val fallbackNote: String? = null
    ) : RealtimeOpenOutcome()

    data class Failed(
        val userMessage: String
    ) : RealtimeOpenOutcome()
}

/**
 * Central Voice Provider Manager coordinating three independent voice capabilities:
 * - Speech-to-Text (STT)
 * - Text-to-Speech (TTS)
 * - Real-Time Voice Conversation
 *
 * Handles provider discovery, connectivity testing, capability-aware UI option filtering,
 * encrypted credential lookup, automatic compatible provider fallback, and honest error reporting.
 */
class VoiceProviderManager(
    val repository: VoiceProviderRepository,
    adapters: List<VoiceProviderAdapter>
) {
    private val adapterByKind: Map<VoiceProviderKind, VoiceProviderAdapter> =
        adapters.flatMap { adapter -> adapter.supportedKinds.map { kind -> kind to adapter } }.toMap()

    fun featureSupportFor(config: VoiceProviderConfig): VoiceProviderFeatureSupport {
        val adapter = adapterByKind[config.kind]
        return adapter?.featureSupportFor(config) ?: VoiceProviderFeatureSupport(
            supportedCapabilities = config.supportedCapabilities,
            supportsVoiceSelection = false,
            supportsLanguageSelection = true,
            supportedLanguages = VoiceCatalogDefaults.commonLanguages,
            supportsSpeakingSpeed = true,
            supportsAudioQuality = false
        )
    }

    fun featureSupportForProviderId(providerId: String?): VoiceProviderFeatureSupport? {
        if (providerId.isNullOrBlank()) return null
        val config = repository.snapshotProviders().firstOrNull { it.id == providerId } ?: return null
        return featureSupportFor(config)
    }

    fun availableProvidersFor(capability: VoiceCapability): List<VoiceProviderConfig> {
        return repository.snapshotProviders()
            .filter { p ->
                p.enabled && p.supports(capability) && (p.isBuiltInNative || p.hasUsableCredentials)
            }
            .sortedBy { it.priority }
    }

    fun resolveSelectedProvider(capability: VoiceCapability, settings: VoiceSettingsUi): VoiceProviderConfig? {
        val providers = repository.snapshotProviders()
        val selectedId = when (capability) {
            VoiceCapability.STT -> settings.selectedSttProviderId
            VoiceCapability.TTS -> settings.selectedTtsProviderId
            VoiceCapability.REALTIME_VOICE -> settings.selectedRealtimeProviderId
        }
        val explicit = selectedId.takeIf { it.isNotBlank() }?.let { id ->
            providers.firstOrNull { it.id == id && it.enabled && it.supports(capability) && it.hasUsableCredentials }
        }
        if (explicit != null) return explicit

        if (capability == VoiceCapability.REALTIME_VOICE) {
            // Do not silently force Realtime if user selected "Turn-Based Pipeline" ("")
            return null
        }

        // Fall back to first available provider if explicit selection is missing or deleted
        val candidates = availableProvidersFor(capability)
        return candidates.firstOrNull { !it.isBuiltInNative }
            ?: if (settings.androidNativeFallbackEnabled) {
                candidates.firstOrNull { it.isBuiltInNative }
            } else {
                null
            }
    }

    suspend fun saveAndVerifyProvider(
        existingId: String?,
        kind: VoiceProviderKind,
        displayName: String,
        endpointUrl: String,
        sttModel: String,
        ttsModel: String,
        realtimeModel: String,
        enabledCapabilities: Set<VoiceCapability>,
        rawApiKey: String?,
        priority: Int = 1
    ): Pair<VoiceProviderConfig, VoiceConnectivityResult> {
        val saved = repository.saveProvider(
            existingId = existingId,
            kind = kind,
            displayName = displayName,
            endpointUrl = endpointUrl,
            sttModel = sttModel,
            ttsModel = ttsModel,
            realtimeModel = realtimeModel,
            enabledCapabilities = enabledCapabilities,
            rawApiKey = rawApiKey,
            priority = priority
        )
        val verify = testProviderConnection(saved.id)
        val refreshed = repository.snapshotProviders().firstOrNull { it.id == saved.id } ?: saved
        return refreshed to verify
    }

    suspend fun updateKeyAndVerify(providerId: String, newRawKey: String): VoiceConnectivityResult {
        val updated = repository.updateProviderApiKey(providerId, newRawKey)
            ?: return VoiceConnectivityResult(
                connected = false,
                latencyMs = 0L,
                message = "Unable to update API key for provider.",
                verifiedCapabilities = emptySet()
            )
        return testProviderConnection(updated.id)
    }

    suspend fun testProviderConnection(providerId: String): VoiceConnectivityResult {
        val config = repository.snapshotProviders().firstOrNull { it.id == providerId }
            ?: return VoiceConnectivityResult(
                connected = false,
                latencyMs = 0L,
                message = "Voice provider not found.",
                verifiedCapabilities = emptySet()
            )
        val adapter = adapterByKind[config.kind]
            ?: return VoiceConnectivityResult(
                connected = false,
                latencyMs = 0L,
                message = "No voice adapter registered for ${config.kind.displayTitle}.",
                verifiedCapabilities = emptySet()
            )

        val apiKey = repository.getDecryptedKey(config.keyId)
        val result = adapter.testConnectivity(config, apiKey)
        repository.recordVerificationResult(config.id, result)
        return result
    }

    suspend fun refreshVoicesForProvider(providerId: String): List<VoiceOption> {
        val config = repository.snapshotProviders().firstOrNull { it.id == providerId } ?: return emptyList()
        val adapter = adapterByKind[config.kind] ?: return emptyList()
        val key = repository.getDecryptedKey(config.keyId)
        val voices = runCatching { adapter.fetchAvailableVoices(config, key) }.getOrDefault(emptyList())
        if (voices.isNotEmpty()) {
            repository.updateCachedVoices(config.id, voices)
        }
        return voices
    }

    fun activeSttUsesAndroidNative(settings: VoiceSettingsUi = repository.snapshotSettings()): Boolean {
        val selected = resolveSelectedProvider(VoiceCapability.STT, settings)
        return selected?.isBuiltInNative == true
    }

    fun sttFallbackNativeCandidateAvailable(settings: VoiceSettingsUi = repository.snapshotSettings()): Boolean {
        if (!settings.autoFallbackEnabled || !settings.androidNativeFallbackEnabled) return false
        return repository.snapshotProviders().any { it.isBuiltInNative && it.enabled }
    }

    suspend fun transcribeAudio(
        audioBytes: ByteArray,
        mimeType: String = "audio/wav",
        settings: VoiceSettingsUi = repository.snapshotSettings()
    ): SttExecutionResult {
        val candidates = buildOrderedCandidates(VoiceCapability.STT, settings)
        if (candidates.isEmpty()) {
            return SttExecutionResult.Failed(
                "No Speech-to-Text provider is enabled or configured. Open Settings -> Voice to configure one."
            )
        }

        val first = candidates.first()
        if (first.isBuiltInNative) {
            return SttExecutionResult.ShouldUseAndroidNative
        }

        val notes = mutableListOf<String>()
        var lastError = "Speech-to-Text failed."

        for ((index, candidate) in candidates.withIndex()) {
            if (candidate.isBuiltInNative) {
                return SttExecutionResult.ShouldUseAndroidNative
            }
            val adapter = adapterByKind[candidate.kind] ?: continue
            val apiKey = repository.getDecryptedKey(candidate.keyId)
            if (candidate.kind.requiresApiKey && apiKey.isNullOrBlank()) {
                lastError = "Missing encrypted API key for ${candidate.displayName}."
                notes += lastError
                continue
            }

            try {
                val res = adapter.transcribe(
                    config = candidate,
                    apiKey = apiKey,
                    request = VoiceSttRequest(
                        audioBytes = audioBytes,
                        mimeType = mimeType,
                        languageTag = settings.languageTag
                    )
                )
                repository.recordRuntimeSuccess(
                    providerId = candidate.id,
                    latencyMs = res.latencyMs,
                    statusMessage = "Transcribed via ${candidate.displayName} (${res.latencyMs}ms)"
                )
                val fallbackNote = if (index > 0 && notes.isNotEmpty()) {
                    "Switched STT to ${candidate.displayName} after: ${notes.last()}"
                } else {
                    null
                }
                return SttExecutionResult.Transcribed(
                    transcript = res.transcript,
                    providerId = candidate.id,
                    providerName = candidate.displayName,
                    latencyMs = res.latencyMs,
                    fallbackNote = fallbackNote
                )
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                val mapped = ApiErrorMapper.fromException(candidate.displayName, e)
                val safeMsg = SecretRedactor.redact(mapped.message)
                repository.recordRuntimeFailure(
                    providerId = candidate.id,
                    healthStatus = ApiErrorMapper.toHealthStatus(mapped.kind),
                    errorMessage = safeMsg
                )
                lastError = safeMsg
                notes += safeMsg
                if (!settings.autoFallbackEnabled) {
                    return SttExecutionResult.Failed(safeMsg)
                }
            }
        }

        return SttExecutionResult.Failed(
            if (notes.size > 1) {
                "All configured Speech-to-Text providers failed. Last error: $lastError"
            } else {
                lastError
            }
        )
    }

    suspend fun synthesizeSpeech(
        text: String,
        settings: VoiceSettingsUi = repository.snapshotSettings()
    ): TtsExecutionResult {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) {
            return TtsExecutionResult.Failed("Nothing to speak.")
        }

        val candidates = buildOrderedCandidates(VoiceCapability.TTS, settings)
        if (candidates.isEmpty()) {
            return TtsExecutionResult.Failed(
                "No Text-to-Speech provider is enabled or configured. Open Settings -> Voice to configure one."
            )
        }

        val first = candidates.first()
        if (first.isBuiltInNative) {
            return TtsExecutionResult.UseAndroidNativeTts()
        }

        val notes = mutableListOf<String>()
        var lastError = "Speech synthesis failed."

        for ((index, candidate) in candidates.withIndex()) {
            if (candidate.isBuiltInNative) {
                val note = notes.lastOrNull()?.let { "Fell back to Android Native Speech after: $it" }
                return TtsExecutionResult.UseAndroidNativeTts(fallbackNote = note)
            }

            val adapter = adapterByKind[candidate.kind] ?: continue
            val apiKey = repository.getDecryptedKey(candidate.keyId)
            if (candidate.kind.requiresApiKey && apiKey.isNullOrBlank()) {
                lastError = "Missing encrypted API key for ${candidate.displayName}."
                notes += lastError
                continue
            }

            val support = featureSupportFor(candidate)
            val resolvedVoice = resolveVoiceForProvider(candidate, support, settings.selectedVoiceId)

            try {
                val res = adapter.synthesize(
                    config = candidate,
                    apiKey = apiKey,
                    request = VoiceTtsRequest(
                        text = cleanText,
                        voiceId = resolvedVoice,
                        languageTag = settings.languageTag,
                        speakingRate = settings.speechRate.coerceIn(support.minSpeed, support.maxSpeed),
                        quality = settings.audioQuality
                    )
                )
                repository.recordRuntimeSuccess(
                    providerId = candidate.id,
                    latencyMs = res.latencyMs,
                    statusMessage = "Spoken via ${candidate.displayName} (${res.latencyMs}ms)"
                )
                val fallbackNote = if (index > 0 && notes.isNotEmpty()) {
                    "Switched TTS to ${candidate.displayName} after: ${notes.last()}"
                } else {
                    null
                }
                return TtsExecutionResult.SynthesizedAudio(res, fallbackNote = fallbackNote)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                val mapped = ApiErrorMapper.fromException(candidate.displayName, e)
                val safeMsg = SecretRedactor.redact(mapped.message)
                repository.recordRuntimeFailure(
                    providerId = candidate.id,
                    healthStatus = ApiErrorMapper.toHealthStatus(mapped.kind),
                    errorMessage = safeMsg
                )
                lastError = safeMsg
                notes += safeMsg
                if (!settings.autoFallbackEnabled) {
                    return TtsExecutionResult.Failed(safeMsg)
                }
            }
        }

        return TtsExecutionResult.Failed(
            if (notes.size > 1) {
                "All configured Text-to-Speech providers failed. Last error: $lastError"
            } else {
                lastError
            }
        )
    }

    suspend fun openRealtimeVoiceSession(
        systemInstructions: String,
        requireVisionFrames: Boolean,
        settings: VoiceSettingsUi = repository.snapshotSettings()
    ): RealtimeOpenOutcome {
        val candidates = buildOrderedCandidates(VoiceCapability.REALTIME_VOICE, settings)
            .let { list ->
                if (requireVisionFrames) {
                    val visionCapable = list.filter { featureSupportFor(it).supportsVisionWithRealtime }
                    if (visionCapable.isNotEmpty()) visionCapable else list
                } else {
                    list
                }
            }

        if (candidates.isEmpty()) {
            return RealtimeOpenOutcome.Failed(
                "No Real-Time Voice API provider (OpenAI Realtime or Google Gemini Live) is enabled and configured."
            )
        }

        val notes = mutableListOf<String>()
        var lastError = "Failed to start Real-Time Voice session."

        for ((index, candidate) in candidates.withIndex()) {
            val adapter = adapterByKind[candidate.kind] ?: continue
            val apiKey = repository.getDecryptedKey(candidate.keyId)
            if (candidate.kind.requiresApiKey && apiKey.isNullOrBlank()) {
                lastError = "Missing encrypted API key for ${candidate.displayName}."
                notes += lastError
                continue
            }

            val support = featureSupportFor(candidate)
            val resolvedVoice = resolveVoiceForProvider(candidate, support, settings.selectedVoiceId)

            try {
                val started = System.currentTimeMillis()
                val session = adapter.openRealtimeSession(
                    config = candidate,
                    apiKey = apiKey,
                    voiceId = resolvedVoice,
                    languageTag = settings.languageTag,
                    systemInstructions = systemInstructions,
                    enableVisionFrames = requireVisionFrames && support.supportsVisionWithRealtime
                )
                val latency = System.currentTimeMillis() - started
                repository.recordRuntimeSuccess(
                    providerId = candidate.id,
                    latencyMs = latency,
                    statusMessage = "Real-Time Voice active (${candidate.displayName})"
                )
                val note = if (index > 0 && notes.isNotEmpty()) {
                    "Switched Real-Time Voice to ${candidate.displayName} after: ${notes.last()}"
                } else {
                    null
                }
                return RealtimeOpenOutcome.Opened(session, candidate, fallbackNote = note)
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                val mapped = ApiErrorMapper.fromException(candidate.displayName, e)
                val safeMsg = SecretRedactor.redact(mapped.message)
                repository.recordRuntimeFailure(
                    providerId = candidate.id,
                    healthStatus = ApiErrorMapper.toHealthStatus(mapped.kind),
                    errorMessage = safeMsg
                )
                lastError = safeMsg
                notes += safeMsg
                if (!settings.autoFallbackEnabled) {
                    return RealtimeOpenOutcome.Failed(safeMsg)
                }
            }
        }

        return RealtimeOpenOutcome.Failed(lastError)
    }

    internal fun buildOrderedCandidates(
        capability: VoiceCapability,
        settings: VoiceSettingsUi
    ): List<VoiceProviderConfig> {
        val all = repository.snapshotProviders()
        val eligible = all.filter { p ->
            p.enabled && p.supports(capability) && (
                if (p.isBuiltInNative) {
                    settings.androidNativeFallbackEnabled ||
                        (capability == VoiceCapability.STT && settings.selectedSttProviderId == p.id) ||
                        (capability == VoiceCapability.TTS && settings.selectedTtsProviderId == p.id)
                } else {
                    p.hasUsableCredentials
                }
            )
        }

        val selectedId = when (capability) {
            VoiceCapability.STT -> settings.selectedSttProviderId
            VoiceCapability.TTS -> settings.selectedTtsProviderId
            VoiceCapability.REALTIME_VOICE -> settings.selectedRealtimeProviderId
        }

        val primary = selectedId.takeIf { it.isNotBlank() }?.let { id ->
            eligible.firstOrNull { it.id == id }
        }

        if (!settings.autoFallbackEnabled) {
            return if (primary != null) {
                listOf(primary)
            } else if (capability != VoiceCapability.REALTIME_VOICE) {
                eligible.sortedBy { it.priority }.take(1)
            } else {
                emptyList()
            }
        }

        val ordered = linkedSetOf<VoiceProviderConfig>()
        if (primary != null) ordered += primary

        eligible.filterNot { it.isBuiltInNative }
            .sortedBy { it.priority }
            .forEach { ordered += it }

        if (settings.androidNativeFallbackEnabled && capability != VoiceCapability.REALTIME_VOICE) {
            eligible.firstOrNull { it.isBuiltInNative }?.let { ordered += it }
        }
        return ordered.toList()
    }

    private fun resolveVoiceForProvider(
        config: VoiceProviderConfig,
        support: VoiceProviderFeatureSupport,
        preferredVoiceId: String
    ): String {
        val voices = support.defaultVoices
        if (preferredVoiceId.isNotBlank() && voices.any { it.id == preferredVoiceId }) {
            return preferredVoiceId
        }
        return voices.firstOrNull()?.id.orEmpty()
    }

    companion object {
        fun buildDefault(
            context: Context,
            repository: VoiceProviderRepository
        ): VoiceProviderManager {
            val client = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
            return VoiceProviderManager(
                repository = repository,
                adapters = listOf(
                    OpenAiVoiceAdapter(client),
                    GeminiVoiceAdapter(client),
                    ElevenLabsVoiceAdapter(client),
                    AndroidNativeVoiceAdapter(context.applicationContext)
                )
            )
        }
    }
}
