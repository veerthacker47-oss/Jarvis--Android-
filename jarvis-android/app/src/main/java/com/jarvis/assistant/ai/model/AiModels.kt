package com.jarvis.assistant.ai.model

import com.jarvis.assistant.domain.model.AgentTaskClass
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ModelCostPolicy
import com.jarvis.assistant.domain.model.PrivacyLevel
import com.jarvis.assistant.domain.model.SelectionMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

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
) {
    constructor(
        name: String,
        description: String,
        parametersJsonSchema: String
    ) : this(
        name = name,
        description = description,
        parametersSchema = parseParametersSchema(parametersJsonSchema)
    )

    companion object {
        fun parseParametersSchema(rawJson: String): JsonObject =
            kotlin.runCatching {
                Json.parseToJsonElement(rawJson).jsonObject
            }.getOrElse { buildJsonObject {} }
    }
}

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

data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = promptTokens + completionTokens
)

data class ModelSelectionPolicy(
    val mode: SelectionMode = SelectionMode.AUTO_ADAPTIVE,
    val preferredProviderId: String? = null,
    val costPolicy: ModelCostPolicy = ModelCostPolicy.ANY_COST,
    val privacyPolicy: PrivacyLevel = PrivacyLevel.STANDARD,
    val allowFallbackOnTransient: Boolean = true
)

data class RoutingDiagnostics(
    val selectedProviderId: String,
    val selectedProviderName: String,
    val selectedModelId: String,
    val selectionReason: String,
    val taskClass: AgentTaskClass = AgentTaskClass.SIMPLE_CHAT,
    val fallbackCount: Int = 0,
    val usedVisionRelay: Boolean = false,
    val visionObserverProviderName: String? = null,
    val latencyMs: Long = 0L,
    val tokenUsage: TokenUsage? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

data class AiChatRequest(
    val systemPrompt: String,
    val messages: List<AiChatMessage>,
    val tools: List<AiToolSpec> = emptyList(),
    val requiredCapabilities: Set<ModelCapability> = setOf(ModelCapability.CHAT),
    val preferFastVoice: Boolean = false,
    val preferReasoning: Boolean = false,
    val preferImageGeneration: Boolean = false,
    val temperature: Double = 0.4,
    val maxTokens: Int = 2048,
    val taskClass: AgentTaskClass = AgentTaskClass.SIMPLE_CHAT,
    val requireStructuredJsonOutput: Boolean = false,
    val jsonSchemaName: String? = null,
    val selectionPolicy: ModelSelectionPolicy = ModelSelectionPolicy()
)

data class AiCompletionResponse(
    val text: String,
    val toolCalls: List<AiToolCall> = emptyList(),
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val keyId: String,
    val latencyMs: Long,
    val usage: TokenUsage? = null,
    val routingDiagnostics: RoutingDiagnostics? = null
)

enum class FailureKind(
    val shouldFallback: Boolean,
    val isTransient: Boolean = false,
    val retrySameEndpoint: Boolean = false,
    val isPermanentConfigOrClient: Boolean = false
) {
    RATE_LIMIT(shouldFallback = true, isTransient = true, retrySameEndpoint = true, isPermanentConfigOrClient = false),
    QUOTA_EXHAUSTED(shouldFallback = true, isTransient = false, retrySameEndpoint = false, isPermanentConfigOrClient = true),
    SERVICE_ERROR(shouldFallback = true, isTransient = true, retrySameEndpoint = true, isPermanentConfigOrClient = false),
    NETWORK_ERROR(shouldFallback = true, isTransient = true, retrySameEndpoint = true, isPermanentConfigOrClient = false),
    AUTH_ERROR(shouldFallback = true, isTransient = false, retrySameEndpoint = false, isPermanentConfigOrClient = true),
    CAPABILITY_MISMATCH(shouldFallback = true, isTransient = false, retrySameEndpoint = false, isPermanentConfigOrClient = false),
    CLIENT_ERROR(shouldFallback = false, isTransient = false, retrySameEndpoint = false, isPermanentConfigOrClient = true),
    CANCELLED(shouldFallback = false, isTransient = false, retrySameEndpoint = false, isPermanentConfigOrClient = false)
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
