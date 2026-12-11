package com.jarvis.assistant.ai

import com.jarvis.assistant.agents.ChatToolExecutor
import com.jarvis.assistant.agents.DeepResearchEngine
import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.model.FailureKind
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.GeneratedImageArtifact
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ResearchActivitySummary
import com.jarvis.assistant.domain.model.SourceCitation
import com.jarvis.assistant.security.SecretRedactor

/**
 * Shared online-only conversational AI engine used identically by text chat, voice turns,
 * multimodal image/video queries, and Live Camera + Voice sessions.
 */
class ConversationEngine(
    private val router: ProviderRouter,
    private val deepResearchEngine: DeepResearchEngine? = null,
    private val chatToolExecutor: ChatToolExecutor? = null,
    private val capabilitySnapshotProvider: (() -> JarvisCapabilitySnapshot)? = null
) {
    sealed class TurnResult {
        data class Completed(
            val text: String,
            val providerName: String,
            val modelId: String,
            val latencyMs: Long,
            val fallbackNotes: List<String>,
            val citations: List<SourceCitation> = emptyList(),
            val researchActivity: ResearchActivitySummary? = null,
            val generatedImages: List<GeneratedImageArtifact> = emptyList()
        ) : TurnResult()

        data class Failed(
            val errorMessage: String
        ) : TurnResult()
    }

    suspend fun generateReply(
        history: List<ChatMessage>,
        memories: List<MemoryEntry>,
        viaVoice: Boolean,
        liveVisionMode: Boolean = false,
        currentAttachmentBase64List: List<String> = emptyList(),
        onPartialText: (String) -> Unit = {},
        onResearchProgress: (ResearchActivitySummary) -> Unit = {},
        onImageGenStatus: (String?) -> Unit = {}
    ): TurnResult {
        val snapshot = capabilitySnapshotProvider?.invoke()
        val hasMediaAttachments = currentAttachmentBase64List.isNotEmpty()

        // Fail clearly if media/live-camera is attached without any VISION-enabled provider
        val activeCaps = router.inspectActiveCapabilities()
        if (hasMediaAttachments && ModelCapability.VISION !in activeCaps) {
            return TurnResult.Failed(
                "No enabled AI provider has the 'Vision' capability enabled. Open Settings -> AI & Routing, enable 'Vision', and assign a multimodal vision model (such as gemini-2.5-flash, gpt-4o-mini, or an OpenRouter vision model)."
            )
        }

        val lastUserMessage = history.lastOrNull { it.sender == MessageSender.USER }?.content.orEmpty()
        val collectedCitations = linkedMapOf<String, SourceCitation>()
        var collectedResearchActivity: ResearchActivitySummary? = null
        val collectedImages = mutableListOf<GeneratedImageArtifact>()
        val extraNotices = mutableListOf<String>()

        // Preserve any citations from prior assistant turn so follow-up questions about sources keep context
        val previousCitations = history
            .filter { it.sender == MessageSender.ASSISTANT && it.citations.isNotEmpty() }
            .takeLast(2)
            .flatMap { it.citations }

        val canUseNativeTools = chatToolExecutor != null &&
            !liveVisionMode &&
            (snapshot?.supportsToolCalling ?: (ModelCapability.TOOL_CALLING in activeCaps))

        // If active models lack native tool calling and the user clearly needs live web grounding, pre-ground automatically
        var preGroundedSearchContext: String? = null
        if (!canUseNativeTools && deepResearchEngine != null && DeepResearchEngine.shouldTriggerWebSearch(lastUserMessage)) {
            val deep = DeepResearchEngine.shouldUseDeepMode(lastUserMessage)
            val research = deepResearchEngine.executeResearch(
                topic = lastUserMessage,
                deepMode = deep,
                onLiveActivityUpdate = onResearchProgress
            )
            collectedResearchActivity = research.activitySummary
            for (c in research.citations) {
                collectedCitations[c.url] = c
            }
            preGroundedSearchContext = research.structuredContextBlock
            extraNotices.add("Active model route does not advertise native tool calling; J.A.R.V.I.S. pre-fetched verified web sources instead.")
        }

        val dynamicPrompt = if (snapshot != null) {
            JarvisSystemProfile.buildDynamicSystemPrompt(
                snapshot = snapshot,
                memories = memories,
                viaVoice = viaVoice,
                liveVisionMode = liveVisionMode,
                extraToolLimitationNotice = extraNotices.firstOrNull()
            )
        } else {
            buildFallbackSystemPrompt(memories, viaVoice)
        }

        val baseMessages = buildAiMessageHistory(
            history = history,
            currentAttachmentBase64List = currentAttachmentBase64List,
            previousCitations = previousCitations,
            preGroundedSearchContext = preGroundedSearchContext
        )

        val workingMessages = baseMessages.toMutableList()
        val toolSpecs = if (canUseNativeTools) chatToolExecutor?.chatToolSpecs().orEmpty() else emptyList()
        val baseRequiredCaps = buildSet {
            add(ModelCapability.CHAT)
            if (hasMediaAttachments || liveVisionMode) add(ModelCapability.VISION)
        }

        val seenToolSignatures = mutableSetOf<String>()
        var round = 0
        var toolsDisabledForFallback = !canUseNativeTools
        var lastProviderName = snapshot?.activeProviderName ?: "AI Router"
        var lastModelId = snapshot?.activeModelId ?: ""
        var totalLatencyMs = 0L
        val allFallbackNotes = mutableListOf<String>()

        while (round < MAX_TOOL_ROUNDS) {
            round++
            val activeToolsForRound = if (toolsDisabledForFallback) emptyList() else toolSpecs
            val reqCaps = if (activeToolsForRound.isNotEmpty() && ModelCapability.TOOL_CALLING in activeCaps) {
                baseRequiredCaps + ModelCapability.TOOL_CALLING
            } else {
                baseRequiredCaps
            }

            val accumulated = StringBuilder()
            val request = AiChatRequest(
                systemPrompt = dynamicPrompt,
                messages = workingMessages,
                tools = activeToolsForRound,
                requiredCapabilities = reqCaps,
                preferFastVoice = viaVoice || liveVisionMode,
                temperature = when {
                    liveVisionMode -> 0.3
                    viaVoice -> 0.35
                    else -> 0.4
                },
                maxTokens = when {
                    liveVisionMode -> 600
                    viaVoice -> 900
                    else -> 2400
                }
            )

            val outcome = router.routeAndComplete(request) { delta ->
                accumulated.append(delta)
                onPartialText(SecretRedactor.redact(accumulated.toString()))
            }

            when (outcome) {
                is ProviderRouter.RoutingOutcome.Failure -> {
                    val hadCapabilityRejection = outcome.attempts.any {
                        it.kind == FailureKind.CAPABILITY_MISMATCH
                    }
                    // Automatic graceful OpenRouter/Custom model fallback when native tools or params were rejected
                    if (!toolsDisabledForFallback && (hadCapabilityRejection || outcome.attempts.isEmpty())) {
                        toolsDisabledForFallback = true
                        extraNotices.add("Selected model did not support native tool-calling; completed response in compatible chat mode.")
                        allFallbackNotes.add("Switched to non-tool fallback after model capability mismatch.")
                        if (preGroundedSearchContext == null &&
                            deepResearchEngine != null &&
                            DeepResearchEngine.shouldTriggerWebSearch(lastUserMessage)
                        ) {
                            val research = deepResearchEngine.executeResearch(
                                topic = lastUserMessage,
                                deepMode = DeepResearchEngine.shouldUseDeepMode(lastUserMessage),
                                onLiveActivityUpdate = onResearchProgress
                            )
                            collectedResearchActivity = research.activitySummary
                            for (c in research.citations) {
                                collectedCitations[c.url] = c
                            }
                            workingMessages.add(
                                AiChatMessage(
                                    role = AiRole.USER,
                                    content = "Verified Web Research Context:\n${research.structuredContextBlock}"
                                )
                            )
                        }
                        continue
                    }

                    return TurnResult.Failed(SecretRedactor.redact(outcome.userMessage))
                }

                is ProviderRouter.RoutingOutcome.Success -> {
                    val response = outcome.response
                    lastProviderName = response.providerName
                    lastModelId = response.modelId
                    totalLatencyMs += response.latencyMs
                    allFallbackNotes.addAll(outcome.fallbackNotes.map { SecretRedactor.redact(it) })

                    if (response.toolCalls.isEmpty() || chatToolExecutor == null) {
                        val rawText = response.text.ifBlank { accumulated.toString() }.trim()
                        val finalText = buildFinalDisplayText(
                            rawText = rawText,
                            extraNotices = extraNotices,
                            providerName = lastProviderName
                        )
                        return TurnResult.Completed(
                            text = SecretRedactor.redact(finalText),
                            providerName = lastProviderName,
                            modelId = lastModelId,
                            latencyMs = totalLatencyMs,
                            fallbackNotes = allFallbackNotes.distinct(),
                            citations = collectedCitations.values.toList(),
                            researchActivity = collectedResearchActivity,
                            generatedImages = collectedImages.toList()
                        )
                    }

                    workingMessages.add(
                        AiChatMessage(
                            role = AiRole.ASSISTANT,
                            content = response.text,
                            toolCalls = response.toolCalls
                        )
                    )

                    var stopLooping = false
                    for (tc in response.toolCalls) {
                        val sig = "${tc.name}:${tc.argumentsJson}"
                        if (!seenToolSignatures.add(sig)) {
                            stopLooping = true
                            workingMessages.add(
                                AiChatMessage(
                                    role = AiRole.TOOL,
                                    toolCallId = tc.id,
                                    toolName = tc.name,
                                    content = "Repeated identical tool call stopped. Summarize what was already retrieved and respond clearly."
                                )
                            )
                            continue
                        }

                        onPartialText("Using ${tc.name.lowercase().replace('_', ' ')}...")
                        val toolOutcome = chatToolExecutor.invokeTool(
                            toolName = tc.name,
                            rawArgumentsJson = tc.argumentsJson,
                            onResearchProgress = { summary ->
                                collectedResearchActivity = summary
                                onResearchProgress(summary)
                            },
                            onImageGenStatus = onImageGenStatus
                        )

                        for (c in toolOutcome.sideEffects.citations) {
                            collectedCitations[c.url] = c
                        }
                        toolOutcome.sideEffects.researchActivity?.let { collectedResearchActivity = it }
                        collectedImages.addAll(toolOutcome.sideEffects.generatedImages)

                        workingMessages.add(
                            AiChatMessage(
                                role = AiRole.TOOL,
                                toolCallId = tc.id,
                                toolName = tc.name,
                                content = SecretRedactor.redact(toolOutcome.output)
                            )
                        )
                    }

                    if (stopLooping) {
                        toolsDisabledForFallback = true
                    }
                }
            }
        }

        // Final synthesis if tool loop exhausted MAX_TOOL_ROUNDS
        return TurnResult.Completed(
            text = SecretRedactor.redact(
                "Completed tool steps (${seenToolSignatures.size} call(s)) via $lastProviderName, but reached the step limit before final synthesis."
            ),
            providerName = lastProviderName,
            modelId = lastModelId,
            latencyMs = totalLatencyMs,
            fallbackNotes = allFallbackNotes.distinct(),
            citations = collectedCitations.values.toList(),
            researchActivity = collectedResearchActivity,
            generatedImages = collectedImages.toList()
        )
    }

    private fun buildAiMessageHistory(
        history: List<ChatMessage>,
        currentAttachmentBase64List: List<String>,
        previousCitations: List<SourceCitation>,
        preGroundedSearchContext: String?
    ): List<AiChatMessage> {
        val filtered = history
            .filter { it.sender != MessageSender.SYSTEM && (it.content.isNotBlank() || it.attachments.isNotEmpty()) }
            .takeLast(MAX_CONTEXT_MESSAGES)

        val mapped = filtered.mapIndexed { index, msg ->
            val isLatestUser = index == filtered.lastIndex && msg.sender == MessageSender.USER
            val images = if (isLatestUser) currentAttachmentBase64List else emptyList()
            val attachmentSummary = if (msg.attachments.isNotEmpty() && !isLatestUser) {
                val names = msg.attachments.joinToString(", ") { "${it.kind}: ${it.displayName}" }
                "\n[Attached earlier: $names]"
            } else {
                ""
            }
            AiChatMessage(
                role = if (msg.sender == MessageSender.USER) AiRole.USER else AiRole.ASSISTANT,
                content = msg.content.ifBlank { "Please analyze the attached media." } + attachmentSummary,
                imageBase64List = images
            )
        }.toMutableList()

        if (previousCitations.isNotEmpty()) {
            val citationContext = previousCitations.distinctBy { it.url }.take(6).joinToString("\n") {
                "- ${it.title}: ${it.url}"
            }
            mapped.add(
                0,
                AiChatMessage(
                    role = AiRole.USER,
                    content = "Previously retrieved web citations from this conversation (available for follow-up questions):\n$citationContext"
                )
            )
        }

        if (!preGroundedSearchContext.isNullOrBlank()) {
            mapped.add(
                AiChatMessage(
                    role = AiRole.USER,
                    content = "Verified web sources retrieved for your question:\n$preGroundedSearchContext"
                )
            )
        }

        return mapped
    }

    private fun buildFinalDisplayText(
        rawText: String,
        extraNotices: List<String>,
        providerName: String
    ): String {
        val core = rawText.ifBlank { "I received an empty response from $providerName." }
        return if (extraNotices.isEmpty()) {
            core
        } else {
            val notes = extraNotices.distinct().joinToString("\n") { "_Note: ${it}_" }
            "$core\n\n$notes"
        }
    }

    private fun buildFallbackSystemPrompt(memories: List<MemoryEntry>, viaVoice: Boolean): String = buildString {
        append(
            "You are J.A.R.V.I.S., a disciplined, precise, context-aware personal Android assistant running on Samsung Galaxy A17 (Android 16). " +
                "Never fabricate actions, permissions, or tool results. Never expose secrets."
        )
        if (viaVoice) {
            append(" Keep spoken responses concise and clear.")
        }
        if (memories.isNotEmpty()) {
            append("\n\nPersistent memories:\n")
            memories.take(12).forEach {
                appendLine("- [${SecretRedactor.redact(it.canonicalCategory.label)}] ${SecretRedactor.redact(it.content)}")
            }
        }
    }

    companion object {
        private const val MAX_CONTEXT_MESSAGES = 20
        private const val MAX_TOOL_ROUNDS = 5
    }
}
