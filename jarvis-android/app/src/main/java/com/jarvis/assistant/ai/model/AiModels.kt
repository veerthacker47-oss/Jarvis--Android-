package com.jarvis.assistant.ai.model

import com.jarvis.assistant.domain.model.ModelCapability
import kotlinx.serialization.json.JsonObject

enum class AiRole {
    SYSTEM,
    USER,
    ASSISTANT,
    TOOL
}

data class AiToolSpec(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject
)

data class AiToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String
)

data class AiChatMessage(
    val role: AiRole,
    val content: String,
    val toolCallId: String? = null,
    val toolCalls: List<AiToolCall> = emptyList(),
    val imageBase64Jpeg: String? = null,
    val imageBase64List: List<String> = emptyList(),
    val toolName: String? = null
) {
    fun allImagesBase64(): List<String> =
        (listOfNotNull(imageBase64Jpeg) + imageBase64List)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
}

data class AiChatRequest(
    val systemPrompt: String,
    val messages: List<AiChatMessage>,
    val tools: List<AiToolSpec> = emptyList(),
    val requiredCapabilities: Set<ModelCapability> = setOf(ModelCapability.CHAT),
    val preferFastVoice: Boolean = false,
    val preferReasoning: Boolean = false,
    val preferImageGeneration: Boolean = false,
    val temperature: Double = 0.4,
    val maxTokens: Int = 2048
)

data class AiCompletionResponse(
    val text: String,
    val toolCalls: List<AiToolCall> = emptyList(),
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val keyId: String,
    val latencyMs: Long
)

enum class FailureKind(val shouldFallback: Boolean) {
    RATE_LIMIT(true),
    QUOTA_EXHAUSTED(true),
    SERVICE_ERROR(true),
    NETWORK_ERROR(true),
    AUTH_ERROR(true),
    CAPABILITY_MISMATCH(true),
    CLIENT_ERROR(false),
    CANCELLED(false)
}

class AiProviderException(
    val kind: FailureKind,
    val httpStatus: Int? = null,
    override val message: String
) : Exception(message)

data class ProviderAttemptFailure(
    val providerId: String,
    val providerName: String,
    val keyId: String,
    val modelId: String,
    val kind: FailureKind,
    val userMessage: String
)

data class ConnectionTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val message: String
)
