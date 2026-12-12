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
 * Native Google Gemini REST/SSE client. Passes key via x-goog-api-key header (never in URL).
 */
class GeminiClient(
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
        val base = provider.endpointUrl.trim().trimEnd('/')
        val url = "$base/models/$modelId:streamGenerateContent?alt=sse"
        val payload = buildPayload(request)

        val req = try {
            Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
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
                val toolCalls = mutableListOf<AiToolCall>()
                var tokenUsage: TokenUsage? = null

                BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val trimmed = line?.trim().orEmpty()
                        if (!trimmed.startsWith("data:")) continue
                        val data = trimmed.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue

                        val root = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                        root["usageMetadata"]?.jsonObject?.let { um ->
                            val prompt = um["promptTokenCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                            val completion = um["candidatesTokenCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                            val total = um["totalTokenCount"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: (prompt + completion)
                            if (prompt > 0 || completion > 0 || total > 0) {
                                tokenUsage = TokenUsage(prompt, completion, total)
                            }
                        }

                        val candidates = root["candidates"]?.jsonArray ?: continue
                        val parts = candidates.firstOrNull()?.jsonObject
                            ?.get("content")?.jsonObject
                            ?.get("parts")?.jsonArray ?: continue

                        for (partElem in parts) {
                            val part = partElem.jsonObject
                            val textChunk = part["text"]?.jsonPrimitive?.contentOrNull
                            if (!textChunk.isNullOrEmpty()) {
                                textBuilder.append(textChunk)
                                onDelta(textChunk)
                            }
                            val fnCall = part["functionCall"]?.jsonObject
                            if (fnCall != null) {
                                val fnName = fnCall["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                val args = fnCall["args"]?.toString() ?: "{}"
                                if (fnName.isNotBlank()) {
                                    toolCalls.add(
                                        AiToolCall(
                                            id = UUID.randomUUID().toString(),
                                            name = fnName,
                                            argumentsJson = args
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                AiCompletionResponse(
                    text = textBuilder.toString(),
                    toolCalls = toolCalls,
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
        val base = provider.endpointUrl.trim().trimEnd('/')
        val url = "$base/models/$modelId:generateContent"
        val payload = buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray { add(buildJsonObject { put("text", "Reply OK.") }) })
                        }
                    )
                }
            )
            put("generationConfig", buildJsonObject { put("maxOutputTokens", 8) })
        }
        try {
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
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

    private fun buildPayload(request: AiChatRequest): JsonObject = buildJsonObject {
        if (request.systemPrompt.isNotBlank()) {
            put(
                "systemInstruction",
                buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", request.systemPrompt) }) })
                }
            )
        }

        put(
            "contents",
            buildJsonArray {
                request.messages.forEach { msg ->
                    val role = when (msg.role) {
                        AiRole.ASSISTANT -> "model"
                        AiRole.TOOL -> "user"
                        AiRole.USER, AiRole.SYSTEM -> "user"
                    }
                    add(
                        buildJsonObject {
                            put("role", role)
                            put(
                                "parts",
                                buildJsonArray {
                                    if (msg.role == AiRole.TOOL && !msg.toolName.isNullOrBlank()) {
                                        add(
                                            buildJsonObject {
                                                put(
                                                    "functionResponse",
                                                    buildJsonObject {
                                                        put("name", msg.toolName)
                                                        put(
                                                            "response",
                                                            buildJsonObject {
                                                                put("result", msg.content)
                                                            }
                                                        )
                                                    }
                                                )
                                            }
                                        )
                                    } else {
                                        if (msg.content.isNotBlank()) {
                                            add(buildJsonObject { put("text", msg.content) })
                                        }
                                        msg.toolCalls.forEach { tc ->
                                            val parsedArgs = runCatching {
                                                json.parseToJsonElement(tc.argumentsJson).jsonObject
                                            }.getOrElse { buildJsonObject {} }
                                            add(
                                                buildJsonObject {
                                                    put(
                                                        "functionCall",
                                                        buildJsonObject {
                                                            put("name", tc.name)
                                                            put("args", parsedArgs)
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                        msg.allImagesBase64().forEach { b64 ->
                                            add(
                                                buildJsonObject {
                                                    put(
                                                        "inlineData",
                                                        buildJsonObject {
                                                            put("mimeType", "image/jpeg")
                                                            put("data", b64)
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                    }
                                }
                            )
                        }
                    )
                }
            }
        )

        if (request.tools.isNotEmpty()) {
            put(
                "tools",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put(
                                "functionDeclarations",
                                buildJsonArray {
                                    request.tools.forEach { tool ->
                                        add(
                                            buildJsonObject {
                                                put("name", tool.name)
                                                put("description", tool.description)
                                                put("parameters", tool.parametersSchema)
                                            }
                                        )
                                    }
                                }
                            )
                        }
                    )
                }
            )
        }

        put(
            "generationConfig",
            buildJsonObject {
                put("temperature", request.temperature)
                put("maxOutputTokens", request.maxTokens)
                if (request.requireStructuredJsonOutput && request.tools.isEmpty()) {
                    put("responseMimeType", "application/json")
                }
            }
        )
    }
}
