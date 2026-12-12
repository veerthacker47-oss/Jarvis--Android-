package com.jarvis.assistant.ai.routing

import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiCompletionResponse
import com.jarvis.assistant.ai.model.AiProviderException
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.model.ConnectionTestResult
import com.jarvis.assistant.ai.model.FailureKind
import com.jarvis.assistant.ai.model.ModelSelectionPolicy
import com.jarvis.assistant.ai.model.ProviderAttemptFailure
import com.jarvis.assistant.ai.model.RoutingDiagnostics
import com.jarvis.assistant.ai.provider.AiProviderClient
import com.jarvis.assistant.ai.provider.AnthropicClient
import com.jarvis.assistant.ai.provider.ApiErrorMapper
import com.jarvis.assistant.ai.provider.GeminiClient
import com.jarvis.assistant.ai.provider.OpenAiCompatibleClient
import com.jarvis.assistant.domain.model.AgentTaskClass
import com.jarvis.assistant.domain.model.ApiKeyEntry
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ModelCostPolicy
import com.jarvis.assistant.domain.model.ModelCostTier
import com.jarvis.assistant.domain.model.PrivacyLevel
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ProviderHealthStatus
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.domain.model.SelectionMode
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Policy-controlled, capability-aware multi-provider and multi-key adaptive router.
 * Enforces privacy/budget guardrails, latency EMA ranking, failure-streak exponential cooldowns,
 * bounded transient retry, cross-provider failover, and Vision-to-Reasoning relay when needed.
 */
class ProviderRouter(
    private val repository: ProviderRepository,
    httpClient: OkHttpClient = defaultHttpClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val backoffBaseDelayMs: Long = 250L
) {
    private val openAiClient: AiProviderClient = OpenAiCompatibleClient(httpClient)
    private val geminiClient: AiProviderClient = GeminiClient(httpClient)
    private val anthropicClient: AiProviderClient = AnthropicClient(httpClient)

    // Key-level cooldown timestamps (keyId -> resumeAfterEpochMs)
    private val cooldowns = ConcurrentHashMap<String, Long>()
    // Key-level consecutive failure streaks for exponential backoff
    private val failureStreaks = ConcurrentHashMap<String, Int>()
    // Provider-level rolling latency EMA (ms)
    private val latencyEmaMs = ConcurrentHashMap<String, Double>()
    // Round-robin offset per provider so multi-key pools distribute load
    private val keyRotationCursor = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    private var defaultPolicy: ModelSelectionPolicy = ModelSelectionPolicy()

    private val _recentDiagnostics = MutableStateFlow<List<RoutingDiagnostics>>(emptyList())
    val recentDiagnostics: StateFlow<List<RoutingDiagnostics>> = _recentDiagnostics.asStateFlow()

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

    data class RouteSelectionPreview(
        val provider: ProviderConfig,
        val modelId: String,
        val selectionReason: String,
        val score: Double
    )

    fun updateDefaultSelectionPolicy(policy: ModelSelectionPolicy) {
        defaultPolicy = policy
    }

    fun currentDefaultPolicy(): ModelSelectionPolicy = defaultPolicy

    fun selectBestRoutePreview(request: AiChatRequest): RouteSelectionPreview? {
        val mergedRequest = mergeWithDefaultPolicy(request)
        val enabled = repository.snapshot().filter { it.enabled && it.keys.any { k -> k.enabled } }
        val filtered = filterEligibleProviders(enabled, mergedRequest)
        val ranked = rankProviders(filtered, mergedRequest)
        val top = ranked.firstOrNull() ?: return null
        val model = selectModelForRequest(top.provider, mergedRequest)
        return RouteSelectionPreview(
            provider = top.provider,
            modelId = model,
            selectionReason = top.reason,
            score = top.score
        )
    }

    suspend fun routeAndComplete(
        request: AiChatRequest,
        onDelta: (String) -> Unit
    ): RoutingOutcome = executeRoutingInternal(
        request = mergeWithDefaultPolicy(request),
        usedVisionRelay = false,
        visionObserverProviderName = null,
        onDelta = onDelta
    )

    /**
     * Enables a non-vision reasoning/action model to stay active when screen visual context exists:
     * if the best reasoning/action route lacks VISION, delegates screenshot understanding to an
     * active VISION provider first and relays the grounded visual description into the reasoning prompt.
     */
    suspend fun routeWithVisionRelayIfNeeded(
        request: AiChatRequest,
        screenImageBase64: String?,
        screenContextNote: String,
        onDelta: (String) -> Unit
    ): RoutingOutcome {
        val merged = mergeWithDefaultPolicy(request)
        if (screenImageBase64.isNullOrBlank()) {
            return executeRoutingInternal(merged, usedVisionRelay = false, visionObserverProviderName = null, onDelta = onDelta)
        }

        // First see whether top reasoning/action candidate natively supports VISION
        val reasoningCaps = merged.requiredCapabilities - ModelCapability.VISION
        val reasoningPreview = selectBestRoutePreview(merged.copy(requiredCapabilities = reasoningCaps))
        if (reasoningPreview != null && ModelCapability.VISION in reasoningPreview.provider.capabilities) {
            val nativeVisionReq = attachImageToLastUserMessage(
                merged.copy(requiredCapabilities = reasoningCaps + ModelCapability.VISION),
                screenImageBase64
            )
            return executeRoutingInternal(nativeVisionReq, usedVisionRelay = false, visionObserverProviderName = null, onDelta = onDelta)
        }

        // Primary reasoning model lacks VISION -> use active VISION provider as visual observer
        val visionProviders = filterEligibleProviders(
            providers = repository.snapshot().filter { it.enabled && it.keys.any { k -> k.enabled } },
            request = merged.copy(requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.VISION))
        )

        var visualSummary: String? = null
        var visionObserverName: String? = null
        if (visionProviders.isNotEmpty()) {
            val observationReq = AiChatRequest(
                systemPrompt = "You are a factual Android UI visual observer. Describe only visible UI controls, coordinates, enabled/disabled state, active focus, dialogs, and text from the screenshot without guessing unseen elements or executing actions.",
                messages = listOf(
                    AiChatMessage(
                        role = AiRole.USER,
                        content = "Summarize key visible controls, layout sections, and any warnings/dialogs grounded in this screen alongside the Accessibility summary:\n$screenContextNote",
                        imageBase64Jpeg = screenImageBase64
                    )
                ),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.VISION),
                taskClass = AgentTaskClass.SCREEN_UNDERSTANDING,
                temperature = 0.1,
                maxTokens = 700,
                selectionPolicy = merged.selectionPolicy.copy(mode = SelectionMode.AUTO_ADAPTIVE, preferredProviderId = null)
            )
            val obsOutcome = executeRoutingInternal(observationReq, usedVisionRelay = false, visionObserverProviderName = null) {}
            if (obsOutcome is RoutingOutcome.Success) {
                visualSummary = SecretRedactor.redact(obsOutcome.response.text.trim())
                visionObserverName = obsOutcome.response.providerName
            }
        }

        val relayedMessages = merged.messages.toMutableList()
        if (!visualSummary.isNullOrBlank()) {
            val lastIdx = relayedMessages.indexOfLast { it.role == AiRole.USER }
            val relayBlock = "\n\n[Grounded Visual Observation from $visionObserverName]:\n$visualSummary"
            if (lastIdx >= 0) {
                val cur = relayedMessages[lastIdx]
                relayedMessages[lastIdx] = cur.copy(
                    content = cur.content + relayBlock,
                    imageBase64Jpeg = null,
                    imageBase64List = emptyList()
                )
            } else {
                relayedMessages.add(AiChatMessage(AiRole.USER, relayBlock))
            }
        } else {
            // Strip images before sending to non-vision model
            for (i in relayedMessages.indices) {
                if (relayedMessages[i].allImagesBase64().isNotEmpty()) {
                    relayedMessages[i] = relayedMessages[i].copy(imageBase64Jpeg = null, imageBase64List = emptyList())
                }
            }
        }

        val textOnlyReasoningReq = merged.copy(
            messages = relayedMessages,
            requiredCapabilities = reasoningCaps
        )
        return executeRoutingInternal(
            request = textOnlyReasoningReq,
            usedVisionRelay = visualSummary != null,
            visionObserverProviderName = visionObserverName,
            onDelta = onDelta
        )
    }

    private suspend fun executeRoutingInternal(
        request: AiChatRequest,
        usedVisionRelay: Boolean,
        visionObserverProviderName: String?,
        onDelta: (String) -> Unit
    ): RoutingOutcome {
        val allEnabled = repository.snapshot()
            .filter { it.enabled }
            .sortedBy { it.priority }

        if (allEnabled.isEmpty()) {
            return RoutingOutcome.Failure(
                userMessage = "No enabled AI provider is configured. Open Settings -> AI & Routing to add an API key.",
                attempts = emptyList()
            )
        }

        val policyCompatible = filterEligibleProviders(allEnabled, request)
        if (policyCompatible.isEmpty()) {
            val needed = request.requiredCapabilities.joinToString(", ") { it.label }
            val policyNote = buildString {
                if (request.selectionPolicy.privacyPolicy != PrivacyLevel.STANDARD) {
                    append(" Privacy=${request.selectionPolicy.privacyPolicy.label}.")
                }
                if (request.selectionPolicy.costPolicy == ModelCostPolicy.LOW_COST_ONLY) {
                    append(" Cost=${request.selectionPolicy.costPolicy.label}.")
                }
            }
            return RoutingOutcome.Failure(
                userMessage = "No enabled provider satisfies required capabilities ($needed) and routing policy.$policyNote Check Settings -> AI & Routing.",
                attempts = emptyList()
            )
        }

        val ranked = rankProviders(policyCompatible, request)
        val candidates = buildAttemptOrder(ranked, request)
        if (candidates.isEmpty()) {
            return RoutingOutcome.Failure(
                userMessage = "Compatible AI providers exist, but none have an enabled API key stored in the vault.",
                attempts = emptyList()
            )
        }

        val failures = mutableListOf<ProviderAttemptFailure>()
        val fallbackNotes = mutableListOf<String>()

        for ((candIdx, candidate) in candidates.withIndex()) {
            val provider = candidate.provider
            val keyEntry = candidate.keyEntry
            val rawKey = repository.getDecryptedKey(keyEntry.id)
            if (rawKey.isNullOrBlank()) {
                val msg = "Missing decrypted API key for ${provider.displayName} (${keyEntry.label})."
                repository.recordFailure(
                    providerId = provider.id,
                    keyId = keyEntry.id,
                    healthStatus = ProviderHealthStatus.ERROR,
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
                if (!request.selectionPolicy.allowFallbackOnTransient) {
                    return RoutingOutcome.Failure(msg, failures)
                }
                continue
            }

            val client = selectClient(provider.kind)
            var emittedAnyDelta = false
            val maxSameEndpointTries = 1 // Initial try; bounded transient retry allowed only if there is no warm backup candidate

            var attempt = 0
            while (attempt < 2) {
                attempt++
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
                            onDelta(delta)
                        }
                    }

                    cooldowns.remove(keyEntry.id)
                    failureStreaks.remove(keyEntry.id)
                    updateLatencyEma(provider.id, response.latencyMs)

                    val diag = RoutingDiagnostics(
                        selectedProviderId = provider.id,
                        selectedProviderName = provider.displayName,
                        selectedModelId = candidate.modelId,
                        selectionReason = candidate.selectionReason,
                        taskClass = request.taskClass,
                        fallbackCount = fallbackNotes.size,
                        usedVisionRelay = usedVisionRelay,
                        visionObserverProviderName = visionObserverProviderName,
                        latencyMs = response.latencyMs,
                        tokenUsage = response.usage
                    )
                    recordDiagnostics(diag)

                    repository.recordSuccess(
                        providerId = provider.id,
                        keyId = keyEntry.id,
                        latencyMs = response.latencyMs,
                        statusMessage = "Responded in ${response.latencyMs}ms via ${candidate.modelId} (${candidate.selectionReason})"
                    )
                    return RoutingOutcome.Success(
                        response = response.copy(routingDiagnostics = diag),
                        fallbackNotes = fallbackNotes
                    )
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: AiProviderException) {
                    if (e.kind == FailureKind.CANCELLED) {
                        throw CancellationException("Provider call cancelled")
                    }

                    val safeMsg = SecretRedactor.redact(e.message)

                    // Bounded exponential backoff retry on transient errors only when no next warm candidate exists and nothing was streamed yet
                    val hasAnotherWarmCandidate = candidates.drop(candIdx + 1).any { !it.inCooldown }
                    val canRetryTransientSameKey =
                        attempt <= maxSameEndpointTries &&
                            !emittedAnyDelta &&
                            e.kind.isTransient &&
                            e.kind.retrySameEndpoint &&
                            request.selectionPolicy.allowFallbackOnTransient &&
                            !hasAnotherWarmCandidate

                    if (canRetryTransientSameKey) {
                        val backoffMs = computeExponentialBackoffMs(attempt)
                        if (backoffMs > 0L) delay(backoffMs)
                        continue
                    }

                    val streak = (failureStreaks[keyEntry.id] ?: 0) + 1
                    failureStreaks[keyEntry.id] = streak

                    repository.recordFailure(
                        providerId = provider.id,
                        keyId = keyEntry.id,
                        healthStatus = ApiErrorMapper.toHealthStatus(e.kind),
                        errorMessage = safeMsg
                    )

                    val cooldownMs = cooldownDurationFor(e.kind, streak)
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

                    // Never concatenate partial streams from two providers
                    if (emittedAnyDelta) {
                        return RoutingOutcome.Failure(
                            userMessage = "$safeMsg (interrupted after partial response).",
                            attempts = failures
                        )
                    }

                    // Client errors / disabled fallback never retry or cascade
                    if (!e.kind.shouldFallback || (!request.selectionPolicy.allowFallbackOnTransient && e.kind != FailureKind.CAPABILITY_MISMATCH)) {
                        return RoutingOutcome.Failure(
                            userMessage = safeMsg,
                            attempts = failures
                        )
                    }

                    // Single-provider single-key AUTH_ERROR reports exact credential failure immediately (no blind retries)
                    fallbackNotes.add("${provider.displayName} (${keyEntry.label}) failed: $safeMsg")
                    break
                }
            }
        }

        val summary = buildString {
            append("All eligible AI providers failed. ")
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

    private fun mergeWithDefaultPolicy(request: AiChatRequest): AiChatRequest {
        val policy = request.selectionPolicy
        val merged = if (
            policy.mode == SelectionMode.AUTO_ADAPTIVE &&
            policy.preferredProviderId == null &&
            policy.costPolicy == ModelCostPolicy.ANY_COST &&
            policy.privacyPolicy == PrivacyLevel.STANDARD &&
            policy.allowFallbackOnTransient
        ) {
            defaultPolicy
        } else {
            policy
        }
        return request.copy(selectionPolicy = merged)
    }

    private fun filterEligibleProviders(
        providers: List<ProviderConfig>,
        request: AiChatRequest
    ): List<ProviderConfig> {
        val policy = request.selectionPolicy
        return providers.filter { provider ->
            val effectiveCaps = provider.capabilities + if (provider.supportsJsonMode) setOf(ModelCapability.STRUCTURED_OUTPUT) else emptySet()
            if (!effectiveCaps.containsAll(request.requiredCapabilities)) return@filter false

            // Privacy policy enforcement (strict: never fall back outside allowed privacy boundary)
            val privacyAllowed = when (policy.privacyPolicy) {
                PrivacyLevel.STANDARD -> true
                PrivacyLevel.PRIVATE_ONLY ->
                    provider.privacyLevel == PrivacyLevel.PRIVATE_ONLY ||
                        provider.privacyLevel == PrivacyLevel.LOCAL_OR_TRUSTED ||
                        provider.isTrustedPrivate
                PrivacyLevel.LOCAL_OR_TRUSTED ->
                    provider.privacyLevel == PrivacyLevel.LOCAL_OR_TRUSTED ||
                        provider.isTrustedPrivate ||
                        provider.kind == ProviderKind.OMNIROUTE ||
                        provider.kind == ProviderKind.CUSTOM_OPENAI
            }
            if (!privacyAllowed) return@filter false

            // Budget / cost policy enforcement
            val effectiveCostTier = inferEffectiveCostTier(provider)
            val costAllowed = when (policy.costPolicy) {
                ModelCostPolicy.ANY_COST -> true
                ModelCostPolicy.BALANCED -> effectiveCostTier != ModelCostTier.PREMIUM || policy.mode == SelectionMode.PREFERRED_PROVIDER
                ModelCostPolicy.LOW_COST_ONLY -> effectiveCostTier == ModelCostTier.LOW
            }
            costAllowed
        }
    }

    private fun inferEffectiveCostTier(provider: ProviderConfig): ModelCostTier {
        if (provider.costTier == ModelCostTier.LOW) return ModelCostTier.LOW
        val m = provider.defaultModel.lowercase()
        return when {
            m.endsWith(":free") || m.contains("mini") || m.contains("flash") || m.contains("haiku") ||
                provider.kind == ProviderKind.GROQ || provider.kind == ProviderKind.DEEPSEEK ->
                if (provider.costTier == ModelCostTier.PREMIUM) ModelCostTier.BALANCED else provider.costTier
            else -> provider.costTier
        }
    }

    private data class RankedProvider(
        val provider: ProviderConfig,
        val score: Double,
        val reason: String
    )

    private fun rankProviders(
        providers: List<ProviderConfig>,
        request: AiChatRequest
    ): List<RankedProvider> {
        val policy = request.selectionPolicy
        return providers.map { provider ->
            var score = (100 - (provider.priority.coerceAtLeast(1) * 10)).toDouble()
            val reasons = mutableListOf<String>()

            if (policy.mode == SelectionMode.PREFERRED_PROVIDER &&
                !policy.preferredProviderId.isNullOrBlank() &&
                provider.id == policy.preferredProviderId
            ) {
                score += 1000.0
                reasons.add("User preferred provider")
            }

            when (request.taskClass) {
                AgentTaskClass.COMPLEX_REASONING,
                AgentTaskClass.RESEARCH_SYNTHESIS -> {
                    if (ModelCapability.REASONING in provider.capabilities || request.preferReasoning) {
                        score += 28.0
                        reasons.add("Reasoning-capable")
                    }
                    if (provider.reasoningModel.isNotBlank() && provider.reasoningModel != provider.defaultModel) {
                        score += 10.0
                    }
                }
                AgentTaskClass.SCREEN_UNDERSTANDING,
                AgentTaskClass.LIVE_VISION_VOICE -> {
                    if (ModelCapability.VISION in provider.capabilities) {
                        score += 30.0
                        reasons.add("Multimodal vision")
                    }
                    if (request.preferFastVoice && ModelCapability.FAST_VOICE in provider.capabilities) {
                        score += 18.0
                        reasons.add("Low-latency voice")
                    }
                }
                AgentTaskClass.STRUCTURED_ACTION -> {
                    if (provider.supportsJsonMode || ModelCapability.STRUCTURED_OUTPUT in provider.capabilities) {
                        score += 22.0
                        reasons.add("JSON action schema")
                    }
                    if (ModelCapability.REASONING in provider.capabilities) {
                        score += 12.0
                    }
                }
                AgentTaskClass.SIMPLE_CHAT -> {
                    if (request.preferFastVoice && ModelCapability.FAST_VOICE in provider.capabilities) {
                        score += 18.0
                        reasons.add("Fast voice")
                    }
                }
            }

            if (request.requireStructuredJsonOutput && provider.supportsJsonMode) {
                score += 10.0
            }

            // Latency EMA bonus (fast providers rank slightly higher when priority is close)
            val ema = latencyEmaMs[provider.id] ?: provider.lastLatencyMs?.toDouble()
            if (ema != null && ema > 0.0) {
                val speedBonus = ((3000.0 - ema.coerceIn(100.0, 3000.0)) / 3000.0) * 12.0
                score += speedBonus
            }

            // Cost policy weighting
            val costTier = inferEffectiveCostTier(provider)
            if (policy.costPolicy == ModelCostPolicy.BALANCED) {
                score += when (costTier) {
                    ModelCostTier.LOW -> 14.0
                    ModelCostTier.BALANCED -> 8.0
                    ModelCostTier.PREMIUM -> -10.0
                }
            }

            if (reasons.isEmpty()) {
                reasons.add("Priority #${provider.priority} (${request.taskClass.label})")
            }

            RankedProvider(provider = provider, score = score, reason = reasons.joinToString(", "))
        }.sortedWith(compareByDescending<RankedProvider> { it.score }.thenBy { it.provider.priority })
    }

    private data class RouteCandidate(
        val provider: ProviderConfig,
        val keyEntry: ApiKeyEntry,
        val modelId: String,
        val selectionReason: String,
        val inCooldown: Boolean
    )

    private fun buildAttemptOrder(
        rankedProviders: List<RankedProvider>,
        request: AiChatRequest
    ): List<RouteCandidate> {
        val now = clockMs()
        val warm = mutableListOf<RouteCandidate>()
        val cooledDown = mutableListOf<RouteCandidate>()

        for (ranked in rankedProviders) {
            val provider = ranked.provider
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
                val candidate = RouteCandidate(
                    provider = provider,
                    keyEntry = key,
                    modelId = selectedModel,
                    selectionReason = ranked.reason,
                    inCooldown = isCooling
                )
                if (isCooling) cooledDown.add(candidate) else warm.add(candidate)
            }
        }

        return warm + cooledDown
    }

    private fun attachImageToLastUserMessage(request: AiChatRequest, imageBase64: String): AiChatRequest {
        val updated = request.messages.toMutableList()
        val idx = updated.indexOfLast { it.role == AiRole.USER }
        if (idx >= 0) {
            val cur = updated[idx]
            if (imageBase64 !in cur.allImagesBase64()) {
                updated[idx] = cur.copy(imageBase64Jpeg = imageBase64)
            }
        } else {
            updated.add(AiChatMessage(role = AiRole.USER, content = "Analyze current screen.", imageBase64Jpeg = imageBase64))
        }
        return request.copy(messages = updated)
    }

    private fun updateLatencyEma(providerId: String, sampleMs: Long) {
        val cleanSample = sampleMs.coerceAtLeast(1L).toDouble()
        latencyEmaMs.compute(providerId) { _, prev ->
            if (prev == null) cleanSample else (prev * 0.7) + (cleanSample * 0.3)
        }
    }

    private fun recordDiagnostics(diag: RoutingDiagnostics) {
        val sanitized = diag.copy(
            selectionReason = SecretRedactor.redact(diag.selectionReason),
            visionObserverProviderName = diag.visionObserverProviderName?.let { SecretRedactor.redact(it) }
        )
        _recentDiagnostics.value = (_recentDiagnostics.value + sanitized).takeLast(25)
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
            .flatMap { provider ->
                provider.capabilities + if (provider.supportsJsonMode) setOf(ModelCapability.STRUCTURED_OUTPUT) else emptySet()
            }
            .toSet()

    fun primaryActiveProviderSummary(): Pair<String, String>? {
        val primary = repository.snapshot()
            .filter { it.enabled && it.keys.any { k -> k.enabled } }
            .minByOrNull { it.priority } ?: return null
        return primary.displayName to primary.defaultModel
    }

    fun recordExternalSuccess(providerId: String, keyId: String, latencyMs: Long, statusMessage: String) {
        updateLatencyEma(providerId, latencyMs)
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
            (request.preferReasoning ||
                request.taskClass == AgentTaskClass.COMPLEX_REASONING ||
                request.taskClass == AgentTaskClass.STRUCTURED_ACTION ||
                request.taskClass == AgentTaskClass.RESEARCH_SYNTHESIS) &&
                provider.reasoningModel.isNotBlank() ->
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
        ProviderKind.DEEPSEEK,
        ProviderKind.OPENROUTER,
        ProviderKind.XAI_GROK,
        ProviderKind.OMNIROUTE,
        ProviderKind.CUSTOM_OPENAI -> openAiClient
    }

    private fun cooldownDurationFor(kind: FailureKind, streak: Int): Long {
        val base = when (kind) {
            FailureKind.RATE_LIMIT -> 30_000L
            FailureKind.QUOTA_EXHAUSTED -> 300_000L
            FailureKind.SERVICE_ERROR -> 15_000L
            FailureKind.AUTH_ERROR -> 600_000L
            FailureKind.NETWORK_ERROR -> 10_000L
            FailureKind.CAPABILITY_MISMATCH,
            FailureKind.CLIENT_ERROR,
            FailureKind.CANCELLED -> 0L
        }
        if (base <= 0L) return 0L
        val shift = (streak - 1).coerceIn(0, 4)
        return (base shl shift).coerceAtMost(900_000L)
    }

    private fun computeExponentialBackoffMs(attempt: Int): Long {
        if (backoffBaseDelayMs <= 0L) return 0L
        val mult = 1L shl (attempt - 1).coerceIn(0, 3)
        val jitter = Random.nextLong(0L, (backoffBaseDelayMs / 2).coerceAtLeast(1L))
        return (backoffBaseDelayMs * mult + jitter).coerceAtMost(3_000L)
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
