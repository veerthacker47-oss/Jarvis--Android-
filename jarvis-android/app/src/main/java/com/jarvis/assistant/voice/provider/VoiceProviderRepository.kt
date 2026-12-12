package com.jarvis.assistant.voice.provider

import android.content.Context
import com.jarvis.assistant.domain.model.ProviderHealthStatus
import com.jarvis.assistant.domain.model.VoiceAudioQuality
import com.jarvis.assistant.domain.model.VoiceCapability
import com.jarvis.assistant.domain.model.VoiceOption
import com.jarvis.assistant.domain.model.VoiceProviderConfig
import com.jarvis.assistant.domain.model.VoiceProviderKind
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Persists Voice API provider configurations and VoiceSettingsUi locally in JSON metadata
 * while isolating all raw Voice API credentials inside EncryptedKeyVault (Android Keystore AES-256-GCM).
 */
class VoiceProviderRepository(
    private val providersFile: File,
    private val settingsFile: File,
    private val keyVault: EncryptedKeyVault
) {
    constructor(context: Context, keyVault: EncryptedKeyVault) : this(
        providersFile = File(File(context.applicationContext.filesDir, "vault").apply { mkdirs() }, "voice_providers.json"),
        settingsFile = File(File(context.applicationContext.filesDir, "vault").apply { mkdirs() }, "voice_settings.json"),
        keyVault = keyVault
    )

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    private val _providers = MutableStateFlow(loadProvidersInitial())
    val providers: StateFlow<List<VoiceProviderConfig>> = _providers.asStateFlow()

    private val _voiceSettings = MutableStateFlow(loadSettingsInitial())
    val voiceSettings: StateFlow<VoiceSettingsUi> = _voiceSettings.asStateFlow()

    fun snapshotProviders(): List<VoiceProviderConfig> = _providers.value

    fun snapshotSettings(): VoiceSettingsUi = _voiceSettings.value

    fun getDecryptedKey(keyId: String?): String? {
        if (keyId.isNullOrBlank()) return null
        return keyVault.getKey(keyId)
    }

    fun updateVoiceSettings(transform: (VoiceSettingsUi) -> VoiceSettingsUi): VoiceSettingsUi {
        lateinit var updated: VoiceSettingsUi
        synchronized(lock) {
            val rawNext = transform(_voiceSettings.value)
            updated = rawNext.copy(
                speechRate = rawNext.speechRate.coerceIn(0.5f, 2.0f),
                wakePhrase = rawNext.wakePhrase.ifBlank { "Hey JARVIS" },
                unlockGreetingText = SecretRedactor.redact(rawNext.unlockGreetingText).take(160),
                unlockGreetingCooldownMinutes = rawNext.unlockGreetingCooldownMinutes.coerceIn(0, 1_440)
            )
            persistSettingsLocked(updated)
            _voiceSettings.value = updated
        }
        return updated
    }

    fun saveProvider(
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
    ): VoiceProviderConfig {
        require(kind != VoiceProviderKind.ANDROID_NATIVE) {
            "Use toggleAndroidNativeProviderEnabled() to control built-in Android Native speech."
        }
        val cleanName = displayName.trim().ifEmpty { kind.displayTitle }
        val cleanEndpoint = endpointUrl.trim().ifEmpty { kind.defaultEndpoint }
        val allowedCaps = enabledCapabilities.intersect(kind.maxSupportedCapabilities)
            .ifEmpty { kind.maxSupportedCapabilities }

        val cleanStt = sttModel.trim()
        val cleanTts = ttsModel.trim()
        val cleanRealtime = realtimeModel.trim()
        val cleanKey = rawApiKey?.trim().orEmpty()

        lateinit var result: VoiceProviderConfig
        mutateProvidersLocked { current ->
            val existing = existingId?.let { id -> current.firstOrNull { it.id == id } }
            if (existing != null) {
                val resolvedKeyId: String?
                val resolvedPreview: String
                if (cleanKey.isNotEmpty()) {
                    val newId = existing.keyId ?: "voice_${UUID.randomUUID()}"
                    keyVault.putKey(newId, cleanKey)
                    resolvedKeyId = newId
                    resolvedPreview = maskKey(cleanKey)
                } else {
                    resolvedKeyId = existing.keyId
                    resolvedPreview = existing.maskedKeyPreview
                }

                val hasCreds = !kind.requiresApiKey || (!resolvedKeyId.isNullOrBlank() && resolvedPreview.isNotBlank())
                result = existing.copy(
                    kind = kind,
                    displayName = cleanName,
                    endpointUrl = cleanEndpoint,
                    sttModel = cleanStt,
                    ttsModel = cleanTts,
                    realtimeModel = cleanRealtime,
                    supportedCapabilities = allowedCaps,
                    keyId = resolvedKeyId,
                    maskedKeyPreview = resolvedPreview,
                    priority = priority.coerceAtLeast(1),
                    healthStatus = if (cleanKey.isNotEmpty()) {
                        ProviderHealthStatus.READY
                    } else if (!hasCreds) {
                        ProviderHealthStatus.UNCONFIGURED
                    } else {
                        existing.healthStatus
                    },
                    lastStatusMessage = if (cleanKey.isNotEmpty()) "API key saved encrypted — run Test Connection to verify." else existing.lastStatusMessage,
                    supportsVisionWithRealtime = kind.supportsVisionInRealtime && VoiceCapability.REALTIME_VOICE in allowedCaps
                )
                ensureNativeEntryLast(current.map { if (it.id == existing.id) result else it })
            } else {
                val keyId = if (cleanKey.isNotEmpty()) "voice_${UUID.randomUUID()}" else null
                if (keyId != null) {
                    keyVault.putKey(keyId, cleanKey)
                }
                val preview = if (cleanKey.isNotEmpty()) maskKey(cleanKey) else ""
                result = VoiceProviderConfig(
                    kind = kind,
                    displayName = cleanName,
                    endpointUrl = cleanEndpoint,
                    sttModel = cleanStt,
                    ttsModel = cleanTts,
                    realtimeModel = cleanRealtime,
                    supportedCapabilities = allowedCaps,
                    priority = priority.coerceAtLeast(1),
                    enabled = true,
                    keyId = keyId,
                    maskedKeyPreview = preview,
                    healthStatus = if (!kind.requiresApiKey || keyId != null) {
                        ProviderHealthStatus.READY
                    } else {
                        ProviderHealthStatus.UNCONFIGURED
                    },
                    lastStatusMessage = if (keyId != null) "API key saved encrypted — testing required before reporting connected." else "No API key configured.",
                    supportsVisionWithRealtime = kind.supportsVisionInRealtime && VoiceCapability.REALTIME_VOICE in allowedCaps
                )
                ensureNativeEntryLast(current + result)
            }
        }
        return result
    }

    fun updateProviderApiKey(providerId: String, newRawKey: String): VoiceProviderConfig? {
        val clean = newRawKey.trim()
        if (clean.isEmpty()) return null
        var updated: VoiceProviderConfig? = null
        mutateProvidersLocked { current ->
            current.map { p ->
                if (p.id == providerId && !p.isBuiltInNative) {
                    val keyId = p.keyId ?: "voice_${UUID.randomUUID()}"
                    keyVault.putKey(keyId, clean)
                    p.copy(
                        keyId = keyId,
                        maskedKeyPreview = maskKey(clean),
                        healthStatus = ProviderHealthStatus.READY,
                        lastStatusMessage = "API key updated — verifying connectivity..."
                    ).also { updated = it }
                } else {
                    p
                }
            }
        }
        return updated
    }

    fun removeProviderApiKey(providerId: String) {
        mutateProvidersLocked { current ->
            current.map { p ->
                if (p.id == providerId && !p.isBuiltInNative) {
                    p.keyId?.let { keyVault.removeKey(it) }
                    p.copy(
                        keyId = null,
                        maskedKeyPreview = "",
                        healthStatus = if (p.kind.requiresApiKey) ProviderHealthStatus.UNCONFIGURED else ProviderHealthStatus.READY,
                        lastStatusMessage = "API key removed from encrypted vault."
                    )
                } else {
                    p
                }
            }
        }
    }

    fun toggleProviderEnabled(providerId: String) {
        mutateProvidersLocked { current ->
            current.map { p ->
                if (p.id == providerId) p.copy(enabled = !p.enabled) else p
            }
        }
    }

    fun setProviderEnabled(providerId: String, enabled: Boolean) {
        mutateProvidersLocked { current ->
            current.map { p ->
                if (p.id == providerId) p.copy(enabled = enabled) else p
            }
        }
    }

    fun deleteProvider(providerId: String) {
        if (providerId == VoiceSettingsUi.VOICE_PROVIDER_ANDROID_NATIVE_ID) return
        mutateProvidersLocked { current ->
            val target = current.firstOrNull { it.id == providerId }
            target?.keyId?.let { keyVault.removeKey(it) }
            ensureNativeEntryLast(current.filterNot { it.id == providerId })
        }
        // Reset voice selections pointing to deleted provider back to safe default
        updateVoiceSettings { s ->
            s.copy(
                selectedSttProviderId = if (s.selectedSttProviderId == providerId) {
                    if (s.androidNativeFallbackEnabled) VoiceSettingsUi.VOICE_PROVIDER_ANDROID_NATIVE_ID else ""
                } else s.selectedSttProviderId,
                selectedTtsProviderId = if (s.selectedTtsProviderId == providerId) {
                    if (s.androidNativeFallbackEnabled) VoiceSettingsUi.VOICE_PROVIDER_ANDROID_NATIVE_ID else ""
                } else s.selectedTtsProviderId,
                selectedRealtimeProviderId = if (s.selectedRealtimeProviderId == providerId) "" else s.selectedRealtimeProviderId
            )
        }
    }

    fun moveProviderPriority(providerId: String, delta: Int) {
        if (providerId == VoiceSettingsUi.VOICE_PROVIDER_ANDROID_NATIVE_ID) return
        mutateProvidersLocked { current ->
            val cloud = current.filterNot { it.isBuiltInNative }.sortedBy { it.priority }.toMutableList()
            val native = current.filter { it.isBuiltInNative }
            val idx = cloud.indexOfFirst { it.id == providerId }
            if (idx == -1) return@mutateProvidersLocked current
            val targetIdx = (idx + delta).coerceIn(0, cloud.lastIndex)
            if (idx == targetIdx) return@mutateProvidersLocked current
            val item = cloud.removeAt(idx)
            cloud.add(targetIdx, item)
            val reindexed = cloud.mapIndexed { i, p -> p.copy(priority = i + 1) }
            reindexed + native.map { it.copy(priority = reindexed.size + 100) }
        }
    }

    fun recordVerificationResult(
        providerId: String,
        result: VoiceConnectivityResult
    ) {
        val safeMsg = SecretRedactor.redact(result.message)
        mutateProvidersLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    p.copy(
                        healthStatus = if (result.connected) ProviderHealthStatus.HEALTHY else ProviderHealthStatus.ERROR,
                        lastLatencyMs = result.latencyMs,
                        lastStatusMessage = safeMsg,
                        cachedVoices = if (result.discoveredVoices.isNotEmpty()) result.discoveredVoices else p.cachedVoices,
                        supportedCapabilities = if (result.connected && result.verifiedCapabilities.isNotEmpty() && !p.isBuiltInNative) {
                            result.verifiedCapabilities
                        } else {
                            p.supportedCapabilities
                        }
                    )
                } else {
                    p
                }
            }
        }
    }

    fun updateCachedVoices(providerId: String, voices: List<VoiceOption>) {
        if (voices.isEmpty()) return
        mutateProvidersLocked { current ->
            current.map { p ->
                if (p.id == providerId) p.copy(cachedVoices = voices) else p
            }
        }
    }

    fun recordRuntimeSuccess(providerId: String, latencyMs: Long, statusMessage: String) {
        val safeMsg = SecretRedactor.redact(statusMessage)
        mutateProvidersLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    p.copy(
                        healthStatus = ProviderHealthStatus.HEALTHY,
                        lastLatencyMs = latencyMs,
                        lastStatusMessage = safeMsg
                    )
                } else {
                    p
                }
            }
        }
    }

    fun recordRuntimeFailure(
        providerId: String,
        healthStatus: ProviderHealthStatus,
        errorMessage: String
    ) {
        val safeMsg = SecretRedactor.redact(errorMessage)
        mutateProvidersLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    p.copy(
                        healthStatus = healthStatus,
                        lastStatusMessage = safeMsg
                    )
                } else {
                    p
                }
            }
        }
    }

    private fun ensureNativeEntryLast(list: List<VoiceProviderConfig>): List<VoiceProviderConfig> {
        val cloud = list.filterNot { it.isBuiltInNative }
            .sortedBy { it.priority }
            .mapIndexed { idx, item -> item.copy(priority = idx + 1) }
        val existingNative = list.firstOrNull { it.isBuiltInNative }
        val nativeEntry = existingNative?.copy(priority = cloud.size + 100) ?: defaultAndroidNativeConfig(cloud.size + 100)
        return cloud + nativeEntry
    }

    private fun defaultAndroidNativeConfig(priority: Int = 100): VoiceProviderConfig {
        return VoiceProviderConfig(
            id = VoiceSettingsUi.VOICE_PROVIDER_ANDROID_NATIVE_ID,
            kind = VoiceProviderKind.ANDROID_NATIVE,
            displayName = "Android Native Speech (Device Fallback)",
            endpointUrl = VoiceProviderKind.ANDROID_NATIVE.defaultEndpoint,
            sttModel = VoiceProviderKind.ANDROID_NATIVE.defaultSttModel,
            ttsModel = VoiceProviderKind.ANDROID_NATIVE.defaultTtsModel,
            realtimeModel = "",
            supportedCapabilities = setOf(VoiceCapability.STT, VoiceCapability.TTS),
            priority = priority,
            enabled = true,
            keyId = null,
            maskedKeyPreview = "",
            healthStatus = ProviderHealthStatus.READY,
            lastStatusMessage = "Built-in device SpeechRecognizer & TextToSpeech fallback.",
            supportsVisionWithRealtime = false
        )
    }

    private inline fun mutateProvidersLocked(transform: (List<VoiceProviderConfig>) -> List<VoiceProviderConfig>) {
        synchronized(lock) {
            val next = ensureNativeEntryLast(transform(_providers.value))
            persistProvidersLocked(next)
            _providers.value = next
        }
    }

    private fun loadProvidersInitial(): List<VoiceProviderConfig> {
        if (!providersFile.exists()) {
            return listOf(defaultAndroidNativeConfig(100))
        }
        val parsed = runCatching {
            val raw = providersFile.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) emptyList()
            else json.decodeFromString<List<VoiceProviderConfigDto>>(raw).map { it.toDomain() }
        }.getOrDefault(emptyList())
        return ensureNativeEntryLast(parsed)
    }

    private fun loadSettingsInitial(): VoiceSettingsUi {
        if (!settingsFile.exists()) return VoiceSettingsUi()
        return runCatching {
            val raw = settingsFile.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) VoiceSettingsUi()
            else json.decodeFromString<VoiceSettingsDto>(raw).toDomain()
        }.getOrDefault(VoiceSettingsUi())
    }

    private fun persistProvidersLocked(list: List<VoiceProviderConfig>) {
        providersFile.parentFile?.mkdirs()
        val encoded = json.encodeToString(list.map { VoiceProviderConfigDto.fromDomain(it) })
        val tmp = File(providersFile.parentFile, "${providersFile.name}.tmp")
        tmp.writeText(encoded, Charsets.UTF_8)
        if (!tmp.renameTo(providersFile)) {
            tmp.copyTo(providersFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun persistSettingsLocked(settings: VoiceSettingsUi) {
        settingsFile.parentFile?.mkdirs()
        val encoded = json.encodeToString(VoiceSettingsDto.fromDomain(settings))
        val tmp = File(settingsFile.parentFile, "${settingsFile.name}.tmp")
        tmp.writeText(encoded, Charsets.UTF_8)
        if (!tmp.renameTo(settingsFile)) {
            tmp.copyTo(settingsFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun maskKey(raw: String): String {
        val t = raw.trim()
        if (t.length <= 8) return "****"
        return "${t.take(4)}...${t.takeLast(4)}"
    }
}

@Serializable
private data class VoiceOptionDto(
    val id: String,
    val name: String,
    val languageTag: String = "en-US",
    val description: String = ""
) {
    fun toDomain() = VoiceOption(id = id, name = name, languageTag = languageTag, description = description)
    companion object {
        fun fromDomain(o: VoiceOption) = VoiceOptionDto(o.id, o.name, o.languageTag, o.description)
    }
}

@Serializable
private data class VoiceProviderConfigDto(
    val id: String,
    val kind: String,
    val displayName: String,
    val endpointUrl: String,
    val sttModel: String,
    val ttsModel: String,
    val realtimeModel: String,
    val supportedCapabilities: List<String>,
    val priority: Int,
    val enabled: Boolean,
    val keyId: String? = null,
    val maskedKeyPreview: String = "",
    val healthStatus: String = ProviderHealthStatus.UNCONFIGURED.name,
    val lastLatencyMs: Long? = null,
    val lastStatusMessage: String? = null,
    val cachedVoices: List<VoiceOptionDto> = emptyList(),
    val supportsVisionWithRealtime: Boolean = false
) {
    fun toDomain(): VoiceProviderConfig {
        val parsedKind = runCatching { VoiceProviderKind.valueOf(kind) }.getOrDefault(VoiceProviderKind.CUSTOM_VOICE_API)
        val parsedCaps = supportedCapabilities
            .mapNotNull { runCatching { VoiceCapability.valueOf(it) }.getOrNull() }
            .toSet()
            .ifEmpty { parsedKind.maxSupportedCapabilities }
        val parsedHealth = runCatching { ProviderHealthStatus.valueOf(healthStatus) }.getOrDefault(ProviderHealthStatus.READY)
        return VoiceProviderConfig(
            id = id,
            kind = parsedKind,
            displayName = displayName,
            endpointUrl = endpointUrl,
            sttModel = sttModel,
            ttsModel = ttsModel,
            realtimeModel = realtimeModel,
            supportedCapabilities = parsedCaps,
            priority = priority,
            enabled = enabled,
            keyId = keyId,
            maskedKeyPreview = maskedKeyPreview,
            healthStatus = parsedHealth,
            lastLatencyMs = lastLatencyMs,
            lastStatusMessage = lastStatusMessage,
            cachedVoices = cachedVoices.map { it.toDomain() },
            supportsVisionWithRealtime = supportsVisionWithRealtime
        )
    }

    companion object {
        fun fromDomain(c: VoiceProviderConfig) = VoiceProviderConfigDto(
            id = c.id,
            kind = c.kind.name,
            displayName = c.displayName,
            endpointUrl = c.endpointUrl,
            sttModel = c.sttModel,
            ttsModel = c.ttsModel,
            realtimeModel = c.realtimeModel,
            supportedCapabilities = c.supportedCapabilities.map { it.name },
            priority = c.priority,
            enabled = c.enabled,
            keyId = c.keyId,
            maskedKeyPreview = c.maskedKeyPreview,
            healthStatus = c.healthStatus.name,
            lastLatencyMs = c.lastLatencyMs,
            lastStatusMessage = c.lastStatusMessage,
            cachedVoices = c.cachedVoices.map { VoiceOptionDto.fromDomain(it) },
            supportsVisionWithRealtime = c.supportsVisionWithRealtime
        )
    }
}

@Serializable
private data class VoiceSettingsDto(
    val handsFreeEnabled: Boolean = false,
    val wakePhrase: String = "Hey JARVIS",
    val bargeInEnabled: Boolean = true,
    val autoListenAfterReply: Boolean = true,
    val quietMode: Boolean = false,
    val speechRate: Float = 1.0f,
    val selectedSttProviderId: String = VoiceSettingsUi.VOICE_PROVIDER_ANDROID_NATIVE_ID,
    val selectedTtsProviderId: String = VoiceSettingsUi.VOICE_PROVIDER_ANDROID_NATIVE_ID,
    val selectedRealtimeProviderId: String = "",
    val selectedVoiceId: String = "",
    val languageTag: String = "en-US",
    val audioQuality: String = VoiceAudioQuality.HIGH.name,
    val autoFallbackEnabled: Boolean = true,
    val androidNativeFallbackEnabled: Boolean = true,
    val backgroundAssistantEnabled: Boolean = false,
    val wakeWordEnabled: Boolean = false,
    val unlockGreetingEnabled: Boolean = false,
    val unlockGreetingText: String = VoiceSettingsUi.DEFAULT_UNLOCK_GREETING,
    val unlockGreetingCooldownMinutes: Int = 15
) {
    fun toDomain(): VoiceSettingsUi {
        val parsedQuality = runCatching { VoiceAudioQuality.valueOf(audioQuality) }.getOrDefault(VoiceAudioQuality.HIGH)
        return VoiceSettingsUi(
            handsFreeEnabled = handsFreeEnabled,
            wakePhrase = wakePhrase,
            bargeInEnabled = bargeInEnabled,
            autoListenAfterReply = autoListenAfterReply,
            quietMode = quietMode,
            speechRate = speechRate.coerceIn(0.5f, 2.0f),
            selectedSttProviderId = selectedSttProviderId,
            selectedTtsProviderId = selectedTtsProviderId,
            selectedRealtimeProviderId = selectedRealtimeProviderId,
            selectedVoiceId = selectedVoiceId,
            languageTag = languageTag.ifBlank { "en-US" },
            audioQuality = parsedQuality,
            autoFallbackEnabled = autoFallbackEnabled,
            androidNativeFallbackEnabled = androidNativeFallbackEnabled,
            backgroundAssistantEnabled = backgroundAssistantEnabled,
            wakeWordEnabled = wakeWordEnabled,
            unlockGreetingEnabled = unlockGreetingEnabled,
            unlockGreetingText = unlockGreetingText,
            unlockGreetingCooldownMinutes = unlockGreetingCooldownMinutes.coerceIn(0, 1_440)
        )
    }

    companion object {
        fun fromDomain(s: VoiceSettingsUi) = VoiceSettingsDto(
            handsFreeEnabled = s.handsFreeEnabled,
            wakePhrase = s.wakePhrase,
            bargeInEnabled = s.bargeInEnabled,
            autoListenAfterReply = s.autoListenAfterReply,
            quietMode = s.quietMode,
            speechRate = s.speechRate,
            selectedSttProviderId = s.selectedSttProviderId,
            selectedTtsProviderId = s.selectedTtsProviderId,
            selectedRealtimeProviderId = s.selectedRealtimeProviderId,
            selectedVoiceId = s.selectedVoiceId,
            languageTag = s.languageTag,
            audioQuality = s.audioQuality.name,
            autoFallbackEnabled = s.autoFallbackEnabled,
            androidNativeFallbackEnabled = s.androidNativeFallbackEnabled,
            backgroundAssistantEnabled = s.backgroundAssistantEnabled,
            wakeWordEnabled = s.wakeWordEnabled,
            unlockGreetingEnabled = s.unlockGreetingEnabled,
            unlockGreetingText = s.unlockGreetingText,
            unlockGreetingCooldownMinutes = s.unlockGreetingCooldownMinutes
        )
    }
}
