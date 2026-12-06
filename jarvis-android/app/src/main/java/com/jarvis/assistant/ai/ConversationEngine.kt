package com.jarvis.assistant.ai

import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.time.IstTime

/**
 * Shared online-only conversational AI engine used identically by both text chat and voice turns.
 */
class ConversationEngine(
    private val router: ProviderRouter
) {
    sealed class TurnResult {
        data class Completed(
            val text: String,
            val providerName: String,
            val modelId: String,
            val latencyMs: Long,
            val fallbackNotes: List<String>
        ) : TurnResult()

        data class Failed(
            val errorMessage: String
        ) : TurnResult()
    }

    suspend fun generateReply(
        history: List<ChatMessage>,
        memories: List<MemoryEntry>,
        viaVoice: Boolean,
        onPartialText: (String) -> Unit
    ): TurnResult {
        val memoryContext = if (memories.isEmpty()) {
            ""
        } else {
            val bullets = memories.take(15).joinToString("\n") {
                "- [${SecretRedactor.redact(it.category)}] ${SecretRedactor.redact(it.content)}"
            }
            "\n\nSaved persistent user memories (maintained separately from conversation transcript):\n$bullets"
        }

        val voiceFormattingRule = if (viaVoice) {
            " The user is interacting by voice: keep spoken responses concise, clear, and free of raw markdown tables or symbols."
        } else {
            ""
        }

        val istClockContext = " Current reference time: ${IstTime.formatFull(System.currentTimeMillis())} (${IstTime.DISPLAY_LABEL}). Always interpret schedules, reminders, and dates in IST unless the user explicitly specifies another timezone."

        val systemPrompt = buildString {
            append(BASE_SYSTEM_PROMPT)
            append(istClockContext)
            append(voiceFormattingRule)
            append(memoryContext)
        }

        val contextMessages = history
            .filter { it.sender != MessageSender.SYSTEM && it.content.isNotBlank() }
            .takeLast(MAX_CONTEXT_MESSAGES)
            .map { msg ->
                AiChatMessage(
                    role = if (msg.sender == MessageSender.USER) AiRole.USER else AiRole.ASSISTANT,
                    content = msg.content
                )
            }

        val requiredCaps = if (viaVoice) {
            setOf(ModelCapability.CHAT)
        } else {
            setOf(ModelCapability.CHAT)
        }

        val request = AiChatRequest(
            systemPrompt = systemPrompt,
            messages = contextMessages,
            requiredCapabilities = requiredCaps,
            preferFastVoice = viaVoice,
            temperature = if (viaVoice) 0.35 else 0.4,
            maxTokens = if (viaVoice) 800 else 2048
        )

        val accumulated = StringBuilder()
        return when (
            val outcome = router.routeAndComplete(request) { delta ->
                accumulated.append(delta)
                onPartialText(SecretRedactor.redact(accumulated.toString()))
            }
        ) {
            is ProviderRouter.RoutingOutcome.Success -> {
                val finalClean = SecretRedactor.redact(
                    outcome.response.text.ifBlank { accumulated.toString() }.trim()
                )
                TurnResult.Completed(
                    text = finalClean.ifBlank { "I received an empty response from ${outcome.response.providerName}." },
                    providerName = outcome.response.providerName,
                    modelId = outcome.response.modelId,
                    latencyMs = outcome.response.latencyMs,
                    fallbackNotes = outcome.fallbackNotes.map { SecretRedactor.redact(it) }
                )
            }

            is ProviderRouter.RoutingOutcome.Failure -> {
                TurnResult.Failed(SecretRedactor.redact(outcome.userMessage))
            }
        }
    }

    companion object {
        private const val MAX_CONTEXT_MESSAGES = 20
        private const val BASE_SYSTEM_PROMPT =
            "You are J.A.R.V.I.S., a disciplined, precise personal Android assistant. " +
                "Be direct, accurate, and honest. Never fabricate actions, permissions, or tool results. " +
                "Never include API keys, passwords, or secrets in your output."
    }
}
