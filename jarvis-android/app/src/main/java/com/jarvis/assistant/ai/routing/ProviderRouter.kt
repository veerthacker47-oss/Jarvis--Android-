package com.jarvis.assistant.ai.routing

import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiCompletionResponse
import com.jarvis.assistant.ai.model.AiProviderException
import com.jarvis.assistant.ai.model.ConnectionTestResult
import com.jarvis.assistant.ai.model.FailureKind
import com.jarvis.assistant.ai.model.ProviderAttemptFailure
import com.jarvis.assistant.ai.provider.AiProviderClient
import com.jarvis.assistant.ai.provider.AnthropicClient
import com.jarvis.assistant.ai.provider.ApiErrorMapper
import com.jarvis.assistant.ai.provider.GeminiClient
import com.jarvis.assistant.ai.provider.OpenAiCompatibleClient
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Capability-aware multi-provider and multi-key router with automatic fallback on
 * rate limits, quota exhaustion, auth rejection, service errors, and network failures.
 */
class ProviderRouter(
    private val repository: ProviderRepository,
    httpClient: OkHttpClient = defaultHttpClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val openAiClient: AiProviderClient = OpenAiCompatibleClient(httpClient)
    private val geminiClient: AiProviderClient = GeminiClient(httpClient)
    private val anthropicClient: AiProviderClient = AnthropicClient(httpClient)

    // Key-level cooldown timestamps (keyId -> resumeAfterEpochMs)
    private val cooldowns = ConcurrentHashMap<String, Long>()
    // Round-robin offset per provider so multi-key pools distribute load
    private val keyRotationCursor = ConcurrentHashMap<String, AtomicInteger>()

    sealed class RoutingOutcome {
        data class Success(
            val response: AiCompletionResponse,
            val fallbackNotes: List<String>
        ) : RoutingOutcome()

        data class Failure(
            val userMessage: String,
            val attempts: List<ProviderAttemptFailure>
        ) : RoutingOutcome()
    }

    suspend fun routeAndComplete(
        request: AiChatRequest,
        onDelta: (String) -> Unit
    ): RoutingOutcome {
        val allProviders = repository.snapshot()
            .filter { it.enabled }
            .sortedBy { it.priority }

        if (allProviders.isEmpty()) {
            return RoutingOutcome.Failure(
                userMessage = "No enabled AI provider is configured. Open Settings -> AI & Routing to add an API key.",
                attempts = emptyList()
            )
        }

        val compatibleProviders = allProviders.filter { provider ->
            provider.capabilities.containsAll(request.requiredCapabilities)
        }

        if (compatibleProviders.isEmpty()) {
            val needed = request.requiredCapabilities.joinToString(", ") { it.label }
            return RoutingOutcome.Failure(
                userMessage = "No enabled provider supports the required capabilities ($needed). Check model capabilities in Settings -> AI & Routing.",
                attempts = emptyList()
            )
        }

        val candidates = buildAttemptOrder(compatibleProviders, request)
        if (candidates.isEmpty()) {
            return RoutingOutcome.Failure(
                userMessage = "Compatible AI providers exist, but none have an enabled API key stored in the vault.",
                attempts = emptyList()
            )
        }

        val failures = mutableListOf<ProviderAttemptFailure>()
        val fallbackNotes = mutableListOf<String>()

        for (candidate in candidates) {
            val provider = candidate.provider
            val keyEntry = candidate.keyEntry
            val rawKey = repository.getDecryptedKey(keyEntry.id)
            if (rawKey.isNullOrBlank()) {
                val msg = "Missing decrypted API key for ${provider.displayName} (${keyEntry.label})."
                repository.recordFailure(
                    providerId = provider.id,
                    keyId = keyEntry.id,
                    healthStatus = com.jarvis.assistant.domain.model.ProviderHealthStatus.ERROR,
                    errorMessage = msg
                )
                failures.add(
                    ProviderAttemptFailure(
                        providerId = provider.id,
                        providerName = provider.displayName,
                        keyId = keyEntry.id,
                        modelId = candidate.modelId,
                        kind = FailureKind.AUTH_ERROR,
                        userMessage = msg
                    )
                )
                continue
            }

            val client = selectClient(provider.kind)
            var emittedAnyDelta = false
            val streamedBuffer = StringBuilder()

            try {
                val response = client.complete(
                    provider = provider,
                    modelId = candidate.modelId,
                    keyId = keyEntry.id,
                    apiKey = rawKey,
                    request = request
                ) { delta ->
                    if (delta.isNotEmpty()) {
                        emittedAnyDelta = true
                        streamedBuffer.append(delta)
                        onDelta(delta)
                    }
                }

                cooldowns.remove(keyEntry.id)
                repository.recordSuccess(
                    providerId = provider.id,
                    keyId = keyEntry.id,
                    latencyMs = response.latencyMs,
                    statusMessage = "Responded in ${response.latencyMs}ms via ${candidate.modelId}"
                )
                return RoutingOutcome.Success(response = response, fallbackNotes = fallbackNotes)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: AiProviderException) {
                if (e.kind == FailureKind.CANCELLED) {
                    throw CancellationException("Provider call cancelled")
                }

                val safeMsg = SecretRedactor.redact(e.message)
                repository.recordFailure(
                    providerId = provider.id,
                    keyId = keyEntry.id,
                    healthStatus = ApiErrorMapper.toHealthStatus(e.kind),
                    errorMessage = safeMsg
                )

                val cooldownMs = cooldownDurationFor(e.kind)
                if (cooldownMs > 0L) {
                    cooldowns[keyEntry.id] = clockMs() + cooldownMs
                }

                failures.add(
                    ProviderAttemptFailure(
                        providerId = provider.id,
                        providerName = provider.displayName,
                        keyId = keyEntry.id,
                        modelId = candidate.modelId,
                        kind = e.kind,
                        userMessage = safeMsg
                    )
                )

                // If stream failed mid-flight after emitting partial tokens, do not silently concatenate two providers
                if (emittedAnyDelta) {
                    return RoutingOutcome.Failure(
                        userMessage = "$safeMsg (interrupted after partial response).",
                        attempts = failures
                    )
                }

                if (!e.kind.shouldFallback) {
                    return RoutingOutcome.Failure(
                        userMessage = safeMsg,
                        attempts = failures
                    )
                }

                fallbackNotes.add("${provider.displayName} (${keyEntry.label}) failed: $safeMsg")
            }
        }

        val summary = buildString {
            append("All configured AI providers failed. ")
            val last = failures.lastOrNull()
            if (last != null) {
                append("Last error: ${last.userMessage}")
            }
        }
        return RoutingOutcome.Failure(userMessage = SecretRedactor.redact(summary), attempts = failures)
    }

    suspend fun testConnection(providerId: String): ConnectionTestResult {
        val provider = repository.snapshot().firstOrNull { it.id == providerId }
            ?: return ConnectionTestResult(false, 0L, "Provider configuration no longer exists.")

        val enabledKey = provider.keys.firstOrNull { it.enabled }
            ?: return ConnectionTestResult(false, 0L, "No enabled API key configured for ${provider.displayName}.")

        val rawKey = repository.getDecryptedKey(enabledKey.id)
            ?: return ConnectionTestResult(false, 0L, "API key could not be decrypted from keystore.")

        val result = selectClient(provider.kind).testConnection(
            provider = provider,
            modelId = provider.defaultModel,
            apiKey = rawKey
        )

        repository.recordHealthCheck(
            providerId = provider.id,
            success = result.success,
            latencyMs = result.latencyMs,
            statusMessage = result.message
        )
        return result
    }

    private data class RouteCandidate(
        val provider: ProviderConfig,
        val keyEntry: com.jarvis.assistant.domain.model.ApiKeyEntry,
        val modelId: String,
        val inCooldown: Boolean
    )

    private fun buildAttemptOrder(
        providers: List<ProviderConfig>,
        request: AiChatRequest
    ): List<RouteCandidate> {
        val now = clockMs()
        val warm = mutableListOf<RouteCandidate>()
        val cooledDown = mutableListOf<RouteCandidate>()

        for (provider in providers) {
            val enabledKeys = provider.keys.filter { it.enabled }
            if (enabledKeys.isEmpty()) continue

            val cursor = keyRotationCursor.getOrPut(provider.id) { AtomicInteger(0) }
            val startIdx = Math.floorMod(cursor.getAndIncrement(), enabledKeys.size)
            val rotatedKeys = List(enabledKeys.size) { offset ->
                enabledKeys[(startIdx + offset) % enabledKeys.size]
            }

            val selectedModel = selectModelForRequest(provider, request)
            for (key in rotatedKeys) {
                val until = cooldowns[key.id] ?: 0L
                val isCooling = until > now
                val candidate = RouteCandidate(provider, key, selectedModel, isCooling)
                if (isCooling) cooledDown.add(candidate) else warm.add(candidate)
            }
        }

        // Try healthy/warm candidates first in priority order, then cooled-down backups if all else failed
        return warm + cooledDown
    }

    private fun selectModelForCapabilities(provider: ProviderConfig): String {
        // Default model selection already validated against provider.capabilities; pick specialized model IDs if configured
        return provider.defaultModel
    }

    data class ImageGenCandidate(
        val provider: ProviderConfig,
        val modelId: String,
        val keyId: String,
        val apiKey: String
    )

    fun resolveImageGenerationCandidates(): List<ImageGenCandidate> {
        val enabled = repository.snapshot()
            .filter { it.enabled && ModelCapability.IMAGE_GENERATION in it.capabilities }
            .sortedBy { it.priority }
        val candidates = mutableListOf<ImageGenCandidate>()
        for (provider in enabled) {
            val model = provider.imageGenerationModel.ifBlank { provider.defaultModel }
            for (key in provider.keys.filter { it.enabled }) {
                val rawKey = repository.getDecryptedKey(key.id) ?: continue
                candidates.add(ImageGenCandidate(provider, model, key.id, rawKey))
            }
        }
        return candidates
    }

    fun inspectActiveCapabilities(): Set<ModelCapability> =
        repository.snapshot()
            .filter { it.enabled && it.keys.any { k -> k.enabled } }
            .flatMap { it.capabilities }
            .toSet()

    fun primaryActiveProviderSummary(): Pair<String, String>? {
        val primary = repository.snapshot()
            .filter { it.enabled && it.keys.any { k -> k.enabled } }
            .minByOrNull { it.priority } ?: return null
        return primary.displayName to primary.defaultModel
    }

    fun recordExternalSuccess(providerId: String, keyId: String, latencyMs: Long, statusMessage: String) {
        repository.recordSuccess(providerId, keyId, latencyMs, statusMessage)
    }

    fun recordExternalFailure(
        providerId: String,
        keyId: String,
        kind: FailureKind,
        message: String
    ) {
        repository.recordFailure(
            providerId = providerId,
            keyId = keyId,
            healthStatus = ApiErrorMapper.toHealthStatus(kind),
            errorMessage = SecretRedactor.redact(message)
        )
    }

    fun selectModelForRequest(provider: ProviderConfig, request: AiChatRequest): String {
        return when {
            (ModelCapability.IMAGE_GENERATION in request.requiredCapabilities || request.preferImageGeneration) &&
                provider.imageGenerationModel.isNotBlank() ->
                provider.imageGenerationModel
            ModelCapability.VISION in request.requiredCapabilities && provider.visionModel.isNotBlank() ->
                provider.visionModel
            request.preferReasoning && provider.reasoningModel.isNotBlank() ->
                provider.reasoningModel
            request.preferFastVoice && provider.voiceModel.isNotBlank() ->
                provider.voiceModel
            else -> provider.defaultModel
        }
    }

    private fun selectClient(kind: ProviderKind): AiProviderClient = when (kind) {
        ProviderKind.GEMINI -> geminiClient
        ProviderKind.ANTHROPIC -> anthropicClient
        ProviderKind.OPENAI,
        ProviderKind.GROQ,
        ProviderKind.OPENROUTER,
        ProviderKind.XAI_GROK,
        ProviderKind.OMNIROUTE,
        ProviderKind.CUSTOM_OPENAI -> openAiClient
    }

    private fun cooldownDurationFor(kind: FailureKind): Long = when (kind) {
        FailureKind.RATE_LIMIT -> 30_000L
        FailureKind.QUOTA_EXHAUSTED -> 300_000L
        FailureKind.SERVICE_ERROR -> 15_000L
        FailureKind.AUTH_ERROR -> 600_000L
        FailureKind.NETWORK_ERROR -> 10_000L
        FailureKind.CAPABILITY_MISMATCH,
        FailureKind.CLIENT_ERROR,
        FailureKind.CANCELLED -> 0L
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
