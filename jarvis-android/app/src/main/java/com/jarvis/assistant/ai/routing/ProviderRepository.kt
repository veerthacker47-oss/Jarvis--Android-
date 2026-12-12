package com.jarvis.assistant.ai.routing

import android.content.Context
import com.jarvis.assistant.domain.model.ApiKeyEntry
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ModelCostTier
import com.jarvis.assistant.domain.model.PrivacyLevel
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ProviderHealthStatus
import com.jarvis.assistant.domain.model.ProviderKind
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
 * Persists AI provider configurations, priorities, model assignments, health status,
 * usage/failure telemetry counters (locally only), while keeping raw API keys isolated
 * inside EncryptedKeyVault.
 */
class ProviderRepository(
    private val metadataFile: File,
    private val keyVault: EncryptedKeyVault
) {
    constructor(context: Context, keyVault: EncryptedKeyVault) : this(
        metadataFile = File(File(context.applicationContext.filesDir, "vault").apply { mkdirs() }, "providers.json"),
        keyVault = keyVault
    )

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    private val _providers = MutableStateFlow(loadInitial())
    val providers: StateFlow<List<ProviderConfig>> = _providers.asStateFlow()

    fun snapshot(): List<ProviderConfig> = _providers.value

    fun getDecryptedKey(keyId: String): String? = keyVault.getKey(keyId)

    fun saveProvider(
        existingId: String?,
        kind: ProviderKind,
        displayName: String,
        endpointUrl: String,
        defaultModel: String,
        voiceModel: String = defaultModel,
        visionModel: String = defaultModel,
        reasoningModel: String = defaultModel,
        imageGenerationModel: String = "",
        capabilities: Set<ModelCapability>,
        priority: Int,
        apiKeyInput: String?,
        apiKeyLabel: String = "Primary Key",
        omniRouteFallback: Boolean = true,
        privacyLevel: PrivacyLevel = PrivacyLevel.STANDARD,
        costTier: ModelCostTier = ModelCostTier.BALANCED,
        supportsJsonMode: Boolean = true,
        isTrustedPrivate: Boolean = (kind == ProviderKind.OMNIROUTE || kind == ProviderKind.CUSTOM_OPENAI)
    ): ProviderConfig {
        val cleanName = displayName.trim().ifEmpty { kind.displayTitle }
        val cleanEndpoint = endpointUrl.trim().ifEmpty { kind.defaultEndpoint }
        val cleanModel = defaultModel.trim().ifEmpty { kind.defaultModel }
        val cleanKey = apiKeyInput?.trim().orEmpty()

        val newKeyEntry = if (cleanKey.isNotEmpty()) {
            val keyId = UUID.randomUUID().toString()
            keyVault.putKey(keyId, cleanKey)
            ApiKeyEntry(
                id = keyId,
                label = apiKeyLabel.trim().ifEmpty { "Key" },
                maskedPreview = maskApiKey(cleanKey),
                enabled = true
            )
        } else {
            null
        }

        lateinit var savedConfig: ProviderConfig
        mutateLocked { current ->
            val existing = existingId?.let { id -> current.firstOrNull { it.id == id } }
            val updated = if (existing != null) {
                current.map { provider ->
                    if (provider.id == existing.id) {
                        val mergedKeys = if (newKeyEntry != null) provider.keys + newKeyEntry else provider.keys
                        provider.copy(
                            kind = kind,
                            displayName = cleanName,
                            endpointUrl = cleanEndpoint,
                            defaultModel = cleanModel,
                            voiceModel = voiceModel.trim().ifEmpty { cleanModel },
                            visionModel = visionModel.trim().ifEmpty { cleanModel },
                            reasoningModel = reasoningModel.trim().ifEmpty { cleanModel },
                            imageGenerationModel = imageGenerationModel.trim(),
                            capabilities = capabilities,
                            priority = priority.coerceAtLeast(1),
                            keys = mergedKeys,
                            healthStatus = deriveHealth(mergedKeys, provider.healthStatus),
                            omniRouteFallbackEnabled = omniRouteFallback,
                            privacyLevel = privacyLevel,
                            costTier = costTier,
                            supportsJsonMode = supportsJsonMode,
                            isTrustedPrivate = isTrustedPrivate
                        ).also { savedConfig = it }
                    } else {
                        provider
                    }
                }
            } else {
                val keys = listOfNotNull(newKeyEntry)
                val created = ProviderConfig(
                    kind = kind,
                    displayName = cleanName,
                    endpointUrl = cleanEndpoint,
                    defaultModel = cleanModel,
                    voiceModel = voiceModel.trim().ifEmpty { cleanModel },
                    visionModel = visionModel.trim().ifEmpty { cleanModel },
                    reasoningModel = reasoningModel.trim().ifEmpty { cleanModel },
                    imageGenerationModel = imageGenerationModel.trim(),
                    capabilities = capabilities,
                    priority = priority.coerceAtLeast(1),
                    enabled = true,
                    keys = keys,
                    healthStatus = if (keys.isNotEmpty()) ProviderHealthStatus.READY else ProviderHealthStatus.UNCONFIGURED,
                    omniRouteFallbackEnabled = omniRouteFallback,
                    privacyLevel = privacyLevel,
                    costTier = costTier,
                    supportsJsonMode = supportsJsonMode,
                    isTrustedPrivate = isTrustedPrivate
                )
                savedConfig = created
                current + created
            }
            updated.sortedBy { it.priority }
        }
        return savedConfig
    }

    fun addKey(providerId: String, label: String, rawKey: String) {
        val cleanKey = rawKey.trim()
        if (cleanKey.isEmpty()) return
        val keyId = UUID.randomUUID().toString()
        keyVault.putKey(keyId, cleanKey)
        val entry = ApiKeyEntry(
            id = keyId,
            label = label.trim().ifEmpty { "Backup Key" },
            maskedPreview = maskApiKey(cleanKey),
            enabled = true
        )
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    val keys = p.keys + entry
                    p.copy(keys = keys, healthStatus = deriveHealth(keys, p.healthStatus))
                } else {
                    p
                }
            }
        }
    }

    fun replaceKeySecret(providerId: String, keyId: String, newRawKey: String) {
        val clean = newRawKey.trim()
        if (clean.isEmpty()) return
        keyVault.putKey(keyId, clean)
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    val keys = p.keys.map { k ->
                        if (k.id == keyId) {
                            k.copy(
                                maskedPreview = maskApiKey(clean),
                                lastError = null,
                                enabled = true
                            )
                        } else {
                            k
                        }
                    }
                    p.copy(keys = keys, healthStatus = ProviderHealthStatus.READY, lastStatusMessage = "API key updated")
                } else {
                    p
                }
            }
        }
    }

    fun toggleKeyEnabled(providerId: String, keyId: String) {
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    val keys = p.keys.map { k -> if (k.id == keyId) k.copy(enabled = !k.enabled) else k }
                    p.copy(keys = keys, healthStatus = deriveHealth(keys, p.healthStatus))
                } else {
                    p
                }
            }
        }
    }

    fun removeKey(providerId: String, keyId: String) {
        keyVault.removeKey(keyId)
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    val keys = p.keys.filterNot { it.id == keyId }
                    p.copy(keys = keys, healthStatus = deriveHealth(keys, p.healthStatus))
                } else {
                    p
                }
            }
        }
    }

    fun toggleProviderEnabled(providerId: String) {
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) p.copy(enabled = !p.enabled) else p
            }
        }
    }

    fun setProviderEnabled(providerId: String, enabled: Boolean) {
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) p.copy(enabled = enabled) else p
            }
        }
    }

    fun deleteProvider(providerId: String) {
        mutateLocked { current ->
            val target = current.firstOrNull { it.id == providerId }
            target?.keys?.forEach { keyVault.removeKey(it.id) }
            current.filterNot { it.id == providerId }
                .sortedBy { it.priority }
                .mapIndexed { index, p -> p.copy(priority = index + 1) }
        }
    }

    fun moveProviderPriority(providerId: String, delta: Int) {
        mutateLocked { current ->
            val sorted = current.sortedBy { it.priority }.toMutableList()
            val idx = sorted.indexOfFirst { it.id == providerId }
            if (idx == -1) return@mutateLocked current
            val targetIdx = (idx + delta).coerceIn(0, sorted.lastIndex)
            if (idx == targetIdx) return@mutateLocked current
            val item = sorted.removeAt(idx)
            sorted.add(targetIdx, item)
            sorted.mapIndexed { index, p -> p.copy(priority = index + 1) }
        }
    }

    fun recordSuccess(
        providerId: String,
        keyId: String,
        latencyMs: Long,
        statusMessage: String
    ) {
        val safeMsg = SecretRedactor.redact(statusMessage)
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    val keys = p.keys.map { k ->
                        if (k.id == keyId) {
                            k.copy(usageCount = k.usageCount + 1, lastError = null)
                        } else {
                            k
                        }
                    }
                    p.copy(
                        keys = keys,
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

    fun recordFailure(
        providerId: String,
        keyId: String,
        healthStatus: ProviderHealthStatus,
        errorMessage: String
    ) {
        val safeMsg = SecretRedactor.redact(errorMessage)
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    val keys = p.keys.map { k ->
                        if (k.id == keyId) {
                            k.copy(failureCount = k.failureCount + 1, lastError = safeMsg)
                        } else {
                            k
                        }
                    }
                    p.copy(
                        keys = keys,
                        healthStatus = healthStatus,
                        lastStatusMessage = safeMsg
                    )
                } else {
                    p
                }
            }
        }
    }

    fun recordHealthCheck(
        providerId: String,
        success: Boolean,
        latencyMs: Long,
        statusMessage: String
    ) {
        val safeMsg = SecretRedactor.redact(statusMessage)
        mutateLocked { current ->
            current.map { p ->
                if (p.id == providerId) {
                    p.copy(
                        healthStatus = if (success) ProviderHealthStatus.HEALTHY else ProviderHealthStatus.ERROR,
                        lastLatencyMs = latencyMs,
                        lastStatusMessage = safeMsg
                    )
                } else {
                    p
                }
            }
        }
    }

    private fun deriveHealth(keys: List<ApiKeyEntry>, current: ProviderHealthStatus): ProviderHealthStatus {
        return if (keys.none { it.enabled }) {
            ProviderHealthStatus.UNCONFIGURED
        } else if (current == ProviderHealthStatus.UNCONFIGURED) {
            ProviderHealthStatus.READY
        } else {
            current
        }
    }

    private inline fun mutateLocked(transform: (List<ProviderConfig>) -> List<ProviderConfig>) {
        synchronized(lock) {
            val next = transform(_providers.value)
            persistLocked(next)
            _providers.value = next
        }
    }

    private fun loadInitial(): List<ProviderConfig> {
        if (!metadataFile.exists()) return emptyList()
        return runCatching {
            val text = metadataFile.readText(Charsets.UTF_8).trim()
            if (text.isEmpty()) return@runCatching emptyList()
            val dtos = json.decodeFromString<List<ProviderConfigDto>>(text)
            dtos.map { it.toDomain() }.sortedBy { it.priority }
        }.getOrElse { emptyList() }
    }

    private fun persistLocked(list: List<ProviderConfig>) {
        metadataFile.parentFile?.mkdirs()
        val dtos = list.map { ProviderConfigDto.fromDomain(it) }
        val encoded = json.encodeToString(dtos)
        val tmp = File(metadataFile.parentFile, "${metadataFile.name}.tmp")
        tmp.writeText(encoded, Charsets.UTF_8)
        if (!tmp.renameTo(metadataFile)) {
            tmp.copyTo(metadataFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun maskApiKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length <= 8) return "****"
        return "${trimmed.take(4)}...${trimmed.takeLast(4)}"
    }
}

@Serializable
private data class ApiKeyEntryDto(
    val id: String,
    val label: String,
    val maskedPreview: String,
    val enabled: Boolean = true,
    val usageCount: Int = 0,
    val failureCount: Int = 0,
    val lastError: String? = null
) {
    fun toDomain() = ApiKeyEntry(
        id = id,
        label = label,
        maskedPreview = maskedPreview,
        enabled = enabled,
        usageCount = usageCount,
        failureCount = failureCount,
        lastError = lastError
    )

    companion object {
        fun fromDomain(entry: ApiKeyEntry) = ApiKeyEntryDto(
            id = entry.id,
            label = entry.label,
            maskedPreview = entry.maskedPreview,
            enabled = entry.enabled,
            usageCount = entry.usageCount,
            failureCount = entry.failureCount,
            lastError = entry.lastError
        )
    }
}

@Serializable
private data class ProviderConfigDto(
    val id: String,
    val kind: String,
    val displayName: String,
    val endpointUrl: String,
    val defaultModel: String,
    val voiceModel: String,
    val visionModel: String,
    val reasoningModel: String,
    val imageGenerationModel: String = "",
    val capabilities: List<String>,
    val priority: Int,
    val enabled: Boolean,
    val keys: List<ApiKeyEntryDto>,
    val healthStatus: String,
    val lastLatencyMs: Long? = null,
    val lastStatusMessage: String? = null,
    val omniRouteFallbackEnabled: Boolean = true,
    val privacyLevel: String = PrivacyLevel.STANDARD.name,
    val costTier: String = ModelCostTier.BALANCED.name,
    val supportsJsonMode: Boolean = true,
    val isTrustedPrivate: Boolean? = null
) {
    fun toDomain(): ProviderConfig {
        val parsedKind = runCatching { ProviderKind.valueOf(kind) }.getOrDefault(ProviderKind.CUSTOM_OPENAI)
        val parsedCaps = capabilities.mapNotNull { runCatching { ModelCapability.valueOf(it) }.getOrNull() }.toSet()
        val parsedHealth = runCatching { ProviderHealthStatus.valueOf(healthStatus) }.getOrDefault(ProviderHealthStatus.READY)
        val parsedPrivacy = runCatching { PrivacyLevel.valueOf(privacyLevel) }.getOrDefault(PrivacyLevel.STANDARD)
        val parsedCost = runCatching { ModelCostTier.valueOf(costTier) }.getOrDefault(ModelCostTier.BALANCED)
        val trustedDefault = parsedKind == ProviderKind.OMNIROUTE || parsedKind == ProviderKind.CUSTOM_OPENAI
        return ProviderConfig(
            id = id,
            kind = parsedKind,
            displayName = displayName,
            endpointUrl = endpointUrl,
            defaultModel = defaultModel,
            voiceModel = voiceModel,
            visionModel = visionModel,
            reasoningModel = reasoningModel,
            imageGenerationModel = imageGenerationModel,
            capabilities = if (parsedCaps.isEmpty()) setOf(ModelCapability.CHAT) else parsedCaps,
            priority = priority,
            enabled = enabled,
            keys = keys.map { it.toDomain() },
            healthStatus = parsedHealth,
            lastLatencyMs = lastLatencyMs,
            lastStatusMessage = lastStatusMessage,
            omniRouteFallbackEnabled = omniRouteFallbackEnabled,
            privacyLevel = parsedPrivacy,
            costTier = parsedCost,
            supportsJsonMode = supportsJsonMode,
            isTrustedPrivate = isTrustedPrivate ?: trustedDefault
        )
    }

    companion object {
        fun fromDomain(config: ProviderConfig) = ProviderConfigDto(
            id = config.id,
            kind = config.kind.name,
            displayName = config.displayName,
            endpointUrl = config.endpointUrl,
            defaultModel = config.defaultModel,
            voiceModel = config.voiceModel,
            visionModel = config.visionModel,
            reasoningModel = config.reasoningModel,
            imageGenerationModel = config.imageGenerationModel,
            capabilities = config.capabilities.map { it.name },
            priority = config.priority,
            enabled = config.enabled,
            keys = config.keys.map { ApiKeyEntryDto.fromDomain(it) },
            healthStatus = config.healthStatus.name,
            lastLatencyMs = config.lastLatencyMs,
            lastStatusMessage = config.lastStatusMessage,
            omniRouteFallbackEnabled = config.omniRouteFallbackEnabled,
            privacyLevel = config.privacyLevel.name,
            costTier = config.costTier.name,
            supportsJsonMode = config.supportsJsonMode,
            isTrustedPrivate = config.isTrustedPrivate
        )
    }
}
