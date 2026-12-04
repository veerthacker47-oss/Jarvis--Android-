package com.jarvis.assistant.ai.provider

import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiCompletionResponse
import com.jarvis.assistant.ai.model.ConnectionTestResult
import com.jarvis.assistant.domain.model.ProviderConfig

interface AiProviderClient {
    suspend fun complete(
        provider: ProviderConfig,
        modelId: String,
        keyId: String,
        apiKey: String,
        request: AiChatRequest,
        onDelta: (String) -> Unit
    ): AiCompletionResponse

    suspend fun testConnection(
        provider: ProviderConfig,
        modelId: String,
        apiKey: String
    ): ConnectionTestResult
}
