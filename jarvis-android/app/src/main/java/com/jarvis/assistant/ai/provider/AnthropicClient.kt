package com.jarvis.assistant.ai.provider

import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiCompletionResponse
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.model.AiToolCall
import com.jarvis.assistant.ai.model.ConnectionTestResult
import com.jarvis.assistant.ai.model.TokenUsage
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID

/**
 * Native Anthropic Messages API client (v1/messages) with SSE streaming and tool-use parsing.
 */
class AnthropicClient(
    private val httpClient: OkHttpClient
) : AiProviderClient {

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    override suspend fun complete(
        provider: ProviderConfig,
        modelId: String,
        keyId: String,
        apiKey: String,
        request: AiChatRequest,
        onDelta: (String) -> Unit
    ): AiCompletionResponse = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val url = resolveMessagesUrl(provider.endpointUrl)
        val payload = buildPayload(modelId, request, stream = true)

        val req = try {
            Request.Builder()
                .url(url)
                .header("x-api-key", apiKey)
                .header("anthropic-version", ANTHROPIC_VERSION)
                .header("Accept", "text/event-stream")
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(provider.displayName, e)
        }

        val call = httpClient.newCall(req)
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw ApiErrorMapper.fromHttpStatus(provider.displayName, response.code, response.body?.string())
                }

                val body = response.body
                    ?: throw ApiErrorMapper.fromHttpStatus(provider.displayName, response.code, "Empty response")

                val textBuilder = StringBuilder()
                val activeTools = sortedMapOf<Int, MutableToolState>()
                var inputTokens = 0
                var outputTokens = 0

                BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line?.trim().orEmpty()
                        if (!trimmed.startsWith("data:")) continue
                        val data = trimmed.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue

                        val eventObj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                        when (eventObj["type"]?.jsonPrimitive?.contentOrNull) {
                            "message_start" -> {
                                val usageObj = eventObj["message"]?.jsonObject?.get("usage")?.jsonObject
                                usageObj?.get("input_tokens")?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.let { inputTokens = it }
                            }
                            "message_delta" -> {
                                val usageObj = eventObj["usage"]?.jsonObject
                                usageObj?.get("output_tokens")?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.let { outputTokens = it }
                            }
                            "content_block_start" -> {
                                val index = eventObj["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                                val block = eventObj["content_block"]?.jsonObject
                                if (block?.get("type")?.jsonPrimitive?.contentOrNull == "tool_use") {
                                    activeTools[index] = MutableToolState(
                                        id = block["id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString(),
                                        name = block["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                    )
                                }
                            }
                            "content_block_delta" -> {
                                val index = eventObj["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                                val delta = eventObj["delta"]?.jsonObject ?: continue
                                when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                                    "text_delta" -> {
                                        val chunk = delta["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                        if (chunk.isNotEmpty()) {
                                            textBuilder.append(chunk)
                                            onDelta(chunk)
                                        }
                                    }
                                    "input_json_delta" -> {
                                        val partial = delta["partial_json"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                        activeTools[index]?.let { it.jsonArgs += partial }
                                    }
                                }
                            }
                            "error" -> {
                                throw ApiErrorMapper.fromHttpStatus(provider.displayName, 502, eventObj.toString())
                            }
                        }
                    }
                }

                val calls = activeTools.values
                    .filter { it.name.isNotBlank() }
                    .map { AiToolCall(it.id, it.name, it.jsonArgs.ifBlank { "{}" }) }

                val usage = if (inputTokens > 0 || outputTokens > 0) {
                    TokenUsage(inputTokens, outputTokens, inputTokens + outputTokens)
                } else null

                AiCompletionResponse(
                    text = textBuilder.toString(),
                    toolCalls = calls,
                    providerId = provider.id,
                    providerName = provider.displayName,
                    modelId = modelId,
                    keyId = keyId,
                    latencyMs = System.currentTimeMillis() - started,
                    usage = usage
                )
            }
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(provider.displayName, e)
        } finally {
            cancelHandle?.dispose()
        }
    }

    override suspend fun testConnection(
        provider: ProviderConfig,
        modelId: String,
        apiKey: String
    ): ConnectionTestResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val url = resolveMessagesUrl(provider.endpointUrl)
        val payload = buildJsonObject {
            put("model", modelId)
            put("max_tokens", 8)
            put("stream", false)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", "Reply OK.")
                        }
                    )
                }
            )
        }
        try {
            val req = Request.Builder()
                .url(url)
                .header("x-api-key", apiKey)
                .header("anthropic-version", ANTHROPIC_VERSION)
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
            httpClient.newCall(req).execute().use { res ->
                val elapsed = System.currentTimeMillis() - started
                if (res.isSuccessful) {
                    ConnectionTestResult(true, elapsed, "Connected to ${provider.displayName} ($modelId) in ${elapsed}ms")
                } else {
                    val mapped = ApiErrorMapper.fromHttpStatus(provider.displayName, res.code, res.body?.string())
                    ConnectionTestResult(false, elapsed, SecretRedactor.redact(mapped.message))
                }
            }
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - started
            val mapped = ApiErrorMapper.fromException(provider.displayName, e)
            ConnectionTestResult(false, elapsed, SecretRedactor.redact(mapped.message))
        }
    }

    private fun buildPayload(
        modelId: String,
        request: AiChatRequest,
        stream: Boolean
    ): JsonObject = buildJsonObject {
        put("model", modelId)
        put("max_tokens", request.maxTokens)
        put("temperature", request.temperature)
        put("stream", stream)
        if (request.systemPrompt.isNotBlank()) {
            put("system", request.systemPrompt)
        }
        put(
            "messages",
            buildJsonArray {
                request.messages.forEach { msg ->
                    val role = when (msg.role) {
                        AiRole.ASSISTANT -> "assistant"
                        AiRole.USER, AiRole.TOOL, AiRole.SYSTEM -> "user"
                    }
                    val images = msg.allImagesBase64()
                    add(
                        buildJsonObject {
                            put("role", role)
                            when {
                                msg.role == AiRole.TOOL && !msg.toolCallId.isNullOrBlank() -> {
                                    put(
                                        "content",
                                        buildJsonArray {
                                            add(
                                                buildJsonObject {
                                                    put("type", "tool_result")
                                                    put("tool_use_id", msg.toolCallId)
                                                    put("content", msg.content)
                                                }
                                            )
                                        }
                                    )
                                }
                                msg.role == AiRole.ASSISTANT && msg.toolCalls.isNotEmpty() -> {
                                    put(
                                        "content",
                                        buildJsonArray {
                                            if (msg.content.isNotBlank()) {
                                                add(
                                                    buildJsonObject {
                                                        put("type", "text")
                                                        put("text", msg.content)
                                                    }
                                                )
                                            }
                                            msg.toolCalls.forEach { tc ->
                                                val parsedInput = runCatching {
                                                    json.parseToJsonElement(tc.argumentsJson).jsonObject
                                                }.getOrElse { buildJsonObject {} }
                                                add(
                                                    buildJsonObject {
                                                        put("type", "tool_use")
                                                        put("id", tc.id)
                                                        put("name", tc.name)
                                                        put("input", parsedInput)
                                                    }
                                                )
                                            }
                                        }
                                    )
                                }
                                images.isNotEmpty() && msg.role == AiRole.USER -> {
                                    put(
                                        "content",
                                        buildJsonArray {
                                            images.forEach { b64 ->
                                                add(
                                                    buildJsonObject {
                                                        put("type", "image")
                                                        put(
                                                            "source",
                                                            buildJsonObject {
                                                                put("type", "base64")
                                                                put("media_type", "image/jpeg")
                                                                put("data", b64)
                                                            }
                                                        )
                                                    }
                                                )
                                            }
                                            add(
                                                buildJsonObject {
                                                    put("type", "text")
                                                    put("text", msg.content.ifBlank { "Analyze attached image(s)." })
                                                }
                                            )
                                        }
                                    )
                                }
                                else -> put("content", msg.content)
                            }
                        }
                    )
                }
            }
        )
        if (request.tools.isNotEmpty()) {
            put(
                "tools",
                buildJsonArray {
                    request.tools.forEach { tool ->
                        add(
                            buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("input_schema", tool.parametersSchema)
                            }
                        )
                    }
                }
            )
        }
    }

    private fun resolveMessagesUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/messages")) trimmed else "$trimmed/messages"
    }

    private class MutableToolState(
        val id: String,
        val name: String,
        var jsonArgs: String = ""
    )

    companion object {
        private const val ANTHROPIC_VERSION = "2023-06-01"
    }
}
