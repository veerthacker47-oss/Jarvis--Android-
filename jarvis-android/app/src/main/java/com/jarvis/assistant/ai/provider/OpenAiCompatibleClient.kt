package com.jarvis.assistant.ai.provider

import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiCompletionResponse
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.model.AiToolCall
import com.jarvis.assistant.ai.model.ConnectionTestResult
import com.jarvis.assistant.ai.model.TokenUsage
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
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
 * Handles OpenAI, Groq, OpenRouter, xAI/Grok, OmniRoute Gateway, and Custom OpenAI-compatible endpoints.
 */
class OpenAiCompatibleClient(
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
        val url = resolveChatUrl(provider.endpointUrl)
        val payload = buildChatPayload(provider, modelId, request, stream = true)

        val httpRequest = try {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "text/event-stream")
                .applyProviderHeaders(provider, modelId)
                .post(payload.toString().toRequestBody(jsonMediaType))
                .build()
        } catch (e: Exception) {
            throw ApiErrorMapper.fromException(provider.displayName, e)
        }

        val call = httpClient.newCall(httpRequest)
        val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()
                    throw ApiErrorMapper.fromHttpStatus(provider.displayName, response.code, errBody)
                }

                val body = response.body
                    ?: throw ApiErrorMapper.fromHttpStatus(provider.displayName, response.code, "Empty body")

                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (!contentType.contains("text/event-stream")) {
                    // Graceful handling if a custom/OmniRoute endpoint returns non-stream JSON
                    val raw = body.string()
                    val parsed = parseNonStreamingJson(raw)
                    if (parsed.text.isNotEmpty()) {
                        onDelta(parsed.text)
                    }
                    return@withContext AiCompletionResponse(
                        text = parsed.text,
                        toolCalls = parsed.toolCalls,
                        providerId = provider.id,
                        providerName = provider.displayName,
                        modelId = modelId,
                        keyId = keyId,
                        latencyMs = System.currentTimeMillis() - started,
                        usage = parsed.usage
                    )
                }

                val textBuilder = StringBuilder()
                val toolAccumulators = sortedMapOf<Int, MutableToolAccumulator>()
                var tokenUsage: TokenUsage? = null

                BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line?.trim().orEmpty()
                        if (!trimmed.startsWith("data:")) continue
                        val data = trimmed.removePrefix("data:").trim()
                        if (data == "[DONE]" || data.isEmpty()) continue

                        val chunkObj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull()
                            ?: continue

                        // Some gateways emit inline error object inside SSE stream
                        chunkObj["error"]?.let { errElem ->
                            throw ApiErrorMapper.fromHttpStatus(provider.displayName, 502, errElem.toString())
                        }

                        chunkObj["usage"]?.let { usageElem ->
                            extractUsage(usageElem.jsonObject)?.let { tokenUsage = it }
                        }

                        val choices = chunkObj["choices"]?.jsonArray ?: continue
                        val firstChoice = choices.firstOrNull()?.jsonObject ?: continue
                        val delta = firstChoice["delta"]?.jsonObject ?: continue

                        val contentDelta = delta["content"]?.jsonPrimitive?.contentOrNull
                        if (!contentDelta.isNullOrEmpty()) {
                            textBuilder.append(contentDelta)
                            onDelta(contentDelta)
                        }

                        val deltaTools = delta["tool_calls"]?.jsonArray
                        if (deltaTools != null) {
                            for (tcElem in deltaTools) {
                                val tc = tcElem.jsonObject
                                val idx = tc["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                                val acc = toolAccumulators.getOrPut(idx) { MutableToolAccumulator() }
                                tc["id"]?.jsonPrimitive?.contentOrNull?.let { if (it.isNotBlank()) acc.id = it }
                                val fn = tc["function"]?.jsonObject
                                fn?.get("name")?.jsonPrimitive?.contentOrNull?.let { acc.name += it }
                                fn?.get("arguments")?.jsonPrimitive?.contentOrNull?.let { acc.arguments += it }
                            }
                        }
                    }
                }

                val finalToolCalls = toolAccumulators.values
                    .filter { it.name.isNotBlank() }
                    .map {
                        AiToolCall(
                            id = it.id.ifBlank { UUID.randomUUID().toString() },
                            name = it.name,
                            argumentsJson = it.arguments.ifBlank { "{}" }
                        )
                    }

                AiCompletionResponse(
                    text = textBuilder.toString(),
                    toolCalls = finalToolCalls,
                    providerId = provider.id,
                    providerName = provider.displayName,
                    modelId = modelId,
                    keyId = keyId,
                    latencyMs = System.currentTimeMillis() - started,
                    usage = tokenUsage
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
        val url = resolveChatUrl(provider.endpointUrl)
        val pingPayload = buildJsonObject {
            put("model", modelId)
            put("max_tokens", 8)
            put("stream", false)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", "Reply with OK.")
                        }
                    )
                }
            )
        }
        try {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .applyProviderHeaders(provider, modelId)
                .post(pingPayload.toString().toRequestBody(jsonMediaType))
                .build()
            httpClient.newCall(req).execute().use { res ->
                val elapsed = System.currentTimeMillis() - started
                if (res.isSuccessful) {
                    ConnectionTestResult(
                        success = true,
                        latencyMs = elapsed,
                        message = "Connected to ${provider.displayName} ($modelId) in ${elapsed}ms"
                    )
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

    private fun Request.Builder.applyProviderHeaders(provider: ProviderConfig, modelId: String): Request.Builder {
        if (provider.kind == ProviderKind.OPENROUTER) {
            header("HTTP-Referer", "https://jarvis-android.local")
            header("X-Title", "J.A.R.V.I.S. Android Assistant")
        } else if (provider.kind == ProviderKind.OMNIROUTE) {
            header("X-OmniRoute-Model", modelId)
            header("X-OmniRoute-Fallback", provider.omniRouteFallbackEnabled.toString())
        }
        return this
    }

    private fun buildChatPayload(
        provider: ProviderConfig,
        modelId: String,
        request: AiChatRequest,
        stream: Boolean
    ): JsonObject = buildJsonObject {
        put("model", modelId)
        put("stream", stream)
        put("temperature", request.temperature)
        put("max_tokens", request.maxTokens)

        put(
            "messages",
            buildJsonArray {
                if (request.systemPrompt.isNotBlank()) {
                    add(
                        buildJsonObject {
                            put("role", "system")
                            put("content", request.systemPrompt)
                        }
                    )
                }
                request.messages.forEach { msg ->
                    add(
                        buildJsonObject {
                            put(
                                "role",
                                when (msg.role) {
                                    AiRole.SYSTEM -> "system"
                                    AiRole.USER -> "user"
                                    AiRole.ASSISTANT -> "assistant"
                                    AiRole.TOOL -> "tool"
                                }
                            )
                            val images = msg.allImagesBase64()
                            if (images.isNotEmpty() && msg.role == AiRole.USER) {
                                put(
                                    "content",
                                    buildJsonArray {
                                        add(buildJsonObject {
                                            put("type", "text")
                                            put("text", msg.content.ifBlank { "Analyze these attached image(s)." })
                                        })
                                        images.forEach { b64 ->
                                            add(buildJsonObject {
                                                put("type", "image_url")
                                                put("image_url", buildJsonObject {
                                                    put("url", "data:image/jpeg;base64,$b64")
                                                })
                                            })
                                        }
                                    }
                                )
                            } else {
                                put("content", msg.content)
                            }
                            msg.toolCallId?.let { put("tool_call_id", it) }
                            if (msg.toolCalls.isNotEmpty()) {
                                put(
                                    "tool_calls",
                                    buildJsonArray {
                                        msg.toolCalls.forEach { tc ->
                                            add(
                                                buildJsonObject {
                                                    put("id", tc.id)
                                                    put("type", "function")
                                                    put(
                                                        "function",
                                                        buildJsonObject {
                                                            put("name", tc.name)
                                                            put("arguments", tc.argumentsJson)
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                    }
                                )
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
                                put("type", "function")
                                put(
                                    "function",
                                    buildJsonObject {
                                        put("name", tool.name)
                                        put("description", tool.description)
                                        put("parameters", tool.parametersSchema)
                                    }
                                )
                            }
                        )
                    }
                }
            )
        }

        if (request.requireStructuredJsonOutput && provider.supportsJsonMode && request.tools.isEmpty()) {
            put(
                "response_format",
                buildJsonObject {
                    put("type", "json_object")
                }
            )
        }

        if (provider.kind == ProviderKind.OMNIROUTE) {
            put(
                "omniroute",
                buildJsonObject {
                    put("fallback", provider.omniRouteFallbackEnabled)
                    put("model_routing", true)
                }
            )
        }
    }

    private data class NonStreamingParsed(
        val text: String,
        val toolCalls: List<AiToolCall>,
        val usage: TokenUsage?
    )

    private fun parseNonStreamingJson(raw: String): NonStreamingParsed {
        val root = json.parseToJsonElement(raw).jsonObject
        val msg = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
        val text = msg?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
        val calls = msg?.get("tool_calls")?.jsonArray?.mapNotNull { el ->
            val obj = el.jsonObject
            val fn = obj["function"]?.jsonObject ?: return@mapNotNull null
            val name = fn["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            AiToolCall(
                id = obj["id"]?.jsonPrimitive?.contentOrNull ?: UUID.randomUUID().toString(),
                name = name,
                argumentsJson = fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}"
            )
        }.orEmpty()
        val usage = root["usage"]?.jsonObject?.let { extractUsage(it) }
        return NonStreamingParsed(text = text, toolCalls = calls, usage = usage)
    }

    private fun extractUsage(usageObj: JsonObject): TokenUsage? {
        val prompt = usageObj["prompt_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        val completion = usageObj["completion_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        val total = usageObj["total_tokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: (prompt + completion)
        return if (prompt == 0 && completion == 0 && total == 0) null else TokenUsage(prompt, completion, total)
    }

    private fun resolveChatUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/chat/completions")) trimmed else "$trimmed/chat/completions"
    }

    private class MutableToolAccumulator(
        var id: String = "",
        var name: String = "",
        var arguments: String = ""
    )
}
