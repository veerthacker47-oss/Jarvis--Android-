package com.jarvis.assistant.ai

import android.content.Context
import android.util.Base64
import com.jarvis.assistant.ai.model.FailureKind
import com.jarvis.assistant.ai.provider.ApiErrorMapper
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.domain.model.GeneratedImageArtifact
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Executes real online image generation requests across configured IMAGE_GENERATION providers
 * (OpenAI Images API, OpenRouter modalities=["image","text"], Gemini image-generation models,
 * xAI / OmniRoute / Custom OpenAI-compatible image endpoints) and persists generated PNG/JPEG
 * outputs inside app-private files storage.
 */
class ImageGenerationClient(
    private val context: Context,
    private val router: ProviderRouter,
    private val httpClient: OkHttpClient = defaultImageClient()
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private val outputDir = File(context.applicationContext.filesDir, "generated_images").apply { mkdirs() }

    sealed class GenerationOutcome {
        data class Success(val artifact: GeneratedImageArtifact) : GenerationOutcome()
        data class Failure(val userMessage: String) : GenerationOutcome()
    }

    suspend fun generateImage(
        prompt: String,
        aspectRatio: String = "1:1"
    ): GenerationOutcome = withContext(Dispatchers.IO) {
        val cleanPrompt = SecretRedactor.redact(prompt.trim())
        if (cleanPrompt.isEmpty()) {
            return@withContext GenerationOutcome.Failure("Image generation prompt cannot be empty.")
        }

        val candidates = router.resolveImageGenerationCandidates()
        if (candidates.isEmpty()) {
            return@withContext GenerationOutcome.Failure(
                "No enabled provider is configured with 'Image Generation' capability. Open Settings -> AI & Routing, enable 'Image Generation' on an OpenRouter, OpenAI, or Gemini provider, and specify an image model ID (e.g., openai/gpt-image-1 or black-forest-labs/flux.2-pro)."
            )
        }

        var lastError = "Image generation failed across configured providers."
        for (candidate in candidates) {
            val started = System.currentTimeMillis()
            val attempt = runCatching {
                when (candidate.provider.kind) {
                    ProviderKind.OPENROUTER -> requestOpenRouterImage(candidate, cleanPrompt)
                    ProviderKind.GEMINI -> requestGeminiImage(candidate, cleanPrompt, aspectRatio)
                    ProviderKind.OPENAI,
                    ProviderKind.XAI_GROK,
                    ProviderKind.OMNIROUTE,
                    ProviderKind.CUSTOM_OPENAI -> requestOpenAiImagesEndpoint(candidate, cleanPrompt, aspectRatio)
                    ProviderKind.ANTHROPIC,
                    ProviderKind.DEEPSEEK,
                    ProviderKind.GROQ -> throw IllegalStateException("${candidate.provider.kind.displayTitle} does not support native image generation endpoints.")
                }
            }

            if (attempt.isSuccess) {
                val artifact = attempt.getOrThrow()
                val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                router.recordExternalSuccess(
                    providerId = candidate.provider.id,
                    keyId = candidate.keyId,
                    latencyMs = elapsed,
                    statusMessage = "Generated image via ${candidate.modelId} in ${elapsed}ms"
                )
                return@withContext GenerationOutcome.Success(artifact)
            } else {
                val errMsg = SecretRedactor.redact(attempt.exceptionOrNull()?.message ?: "Image generation request failed")
                router.recordExternalFailure(
                    providerId = candidate.provider.id,
                    keyId = candidate.keyId,
                    kind = FailureKind.SERVICE_ERROR,
                    message = errMsg
                )
                lastError = "${candidate.provider.displayName} (${candidate.modelId}): $errMsg"
            }
        }

        GenerationOutcome.Failure(lastError)
    }

    private fun requestOpenAiImagesEndpoint(
        candidate: ProviderRouter.ImageGenCandidate,
        prompt: String,
        aspectRatio: String
    ): GeneratedImageArtifact {
        val base = candidate.provider.endpointUrl.ifBlank { candidate.provider.kind.defaultEndpoint }.trimEnd('/')
        val endpoint = if (base.endsWith("/images/generations")) base else "$base/images/generations"
        val size = when (aspectRatio.trim()) {
            "16:9", "landscape" -> "1536x1024"
            "9:16", "portrait" -> "1024x1536"
            else -> "1024x1024"
        }

        val bodyObj = buildJsonObject {
            put("model", candidate.modelId)
            put("prompt", prompt)
            put("n", 1)
            put("size", size)
        }

        val req = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${candidate.apiKey}")
            .header("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(mediaType))
            .build()

        httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw ApiErrorMapper.fromHttpStatus(candidate.provider.displayName, res.code, raw)
            }
            val parsed = json.parseToJsonElement(raw).jsonObject
            val dataArr = parsed["data"]?.jsonArray ?: throw IllegalStateException("Response missing 'data' image array.")
            val first = dataArr.firstOrNull()?.jsonObject ?: throw IllegalStateException("No generated image returned.")
            val b64 = first["b64_json"]?.jsonPrimitive?.contentOrNull
            val remoteUrl = first["url"]?.jsonPrimitive?.contentOrNull
            val file = when {
                !b64.isNullOrBlank() -> saveBase64BytesToFile(b64)
                !remoteUrl.isNullOrBlank() -> downloadRemoteImageSafe(remoteUrl)
                else -> throw IllegalStateException("Image payload contained neither b64_json nor image URL.")
            }
            return GeneratedImageArtifact(
                prompt = prompt,
                localFilePath = file.absolutePath,
                providerName = candidate.provider.displayName,
                modelId = candidate.modelId
            )
        }
    }

    private fun requestOpenRouterImage(
        candidate: ProviderRouter.ImageGenCandidate,
        prompt: String
    ): GeneratedImageArtifact {
        val base = candidate.provider.endpointUrl.ifBlank { ProviderKind.OPENROUTER.defaultEndpoint }.trimEnd('/')
        val endpoint = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"

        val bodyObj = buildJsonObject {
            put("model", candidate.modelId)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", prompt)
                        }
                    )
                }
            )
            put(
                "modalities",
                buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("image"))
                    add(kotlinx.serialization.json.JsonPrimitive("text"))
                }
            )
        }

        val req = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${candidate.apiKey}")
            .header("Content-Type", "application/json")
            .header("HTTP-Referer", "https://jarvis.local")
            .header("X-Title", "J.A.R.V.I.S.")
            .post(bodyObj.toString().toRequestBody(mediaType))
            .build()

        httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw ApiErrorMapper.fromHttpStatus(candidate.provider.displayName, res.code, raw)
            }
            val root = json.parseToJsonElement(raw).jsonObject
            val message = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
                ?: throw IllegalStateException("OpenRouter response missing choices[0].message.")

            // Check OpenRouter `images` array first
            val imagesArr: JsonArray? = message["images"]?.jsonArray
            val imageUrlFromImages = imagesArr?.firstOrNull()?.jsonObject
                ?.get("image_url")?.jsonObject
                ?.get("url")?.jsonPrimitive?.contentOrNull

            val inlineContentUrl = if (imageUrlFromImages.isNullOrBlank()) {
                extractImageDataOrUrlFromContent(message["content"])
            } else {
                imageUrlFromImages
            }

            if (inlineContentUrl.isNullOrBlank()) {
                val textFallback = message["content"]?.jsonPrimitive?.contentOrNull?.take(180).orEmpty()
                throw IllegalStateException(
                    "Model '${candidate.modelId}' returned no image attachment. Choose an image-output model on OpenRouter (e.g., openai/gpt-image-1 or black-forest-labs/flux.2-pro). ${if (textFallback.isNotBlank()) "Reply: $textFallback" else ""}".trim()
                )
            }

            val file = persistDataUriOrUrl(inlineContentUrl)
            return GeneratedImageArtifact(
                prompt = prompt,
                localFilePath = file.absolutePath,
                providerName = candidate.provider.displayName,
                modelId = candidate.modelId
            )
        }
    }

    private fun requestGeminiImage(
        candidate: ProviderRouter.ImageGenCandidate,
        prompt: String,
        aspectRatio: String
    ): GeneratedImageArtifact {
        val base = candidate.provider.endpointUrl.ifBlank { ProviderKind.GEMINI.defaultEndpoint }.trimEnd('/')
        val cleanModel = candidate.modelId.removePrefix("models/")
        val isImagen = cleanModel.contains("imagen", ignoreCase = true)

        val endpoint = if (isImagen) {
            "$base/models/$cleanModel:predict?key=${candidate.apiKey}"
        } else {
            "$base/models/$cleanModel:generateContent?key=${candidate.apiKey}"
        }

        val payload = if (isImagen) {
            buildJsonObject {
                put(
                    "instances",
                    buildJsonArray {
                        add(buildJsonObject { put("prompt", prompt) })
                    }
                )
                put(
                    "parameters",
                    buildJsonObject {
                        put("sampleCount", 1)
                        put("aspectRatio", aspectRatio)
                    }
                )
            }
        } else {
            buildJsonObject {
                put(
                    "contents",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("role", "user")
                                put("parts", buildJsonArray { add(buildJsonObject { put("text", prompt) }) })
                            }
                        )
                    }
                )
                put(
                    "generationConfig",
                    buildJsonObject {
                        put(
                            "responseModalities",
                            buildJsonArray {
                                add(kotlinx.serialization.json.JsonPrimitive("TEXT"))
                                add(kotlinx.serialization.json.JsonPrimitive("IMAGE"))
                            }
                        )
                    }
                )
            }
        }

        val req = Request.Builder()
            .url(endpoint)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(mediaType))
            .build()

        httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw ApiErrorMapper.fromHttpStatus(candidate.provider.displayName, res.code, raw)
            }
            val root = json.parseToJsonElement(raw).jsonObject
            val b64: String? = if (isImagen) {
                root["predictions"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("bytesBase64Encoded")?.jsonPrimitive?.contentOrNull
            } else {
                val parts = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray
                var found: String? = null
                if (parts != null) {
                    for (el in parts) {
                        val inline = el.jsonObject["inlineData"]?.jsonObject
                        val data = inline?.get("data")?.jsonPrimitive?.contentOrNull
                        if (!data.isNullOrBlank()) {
                            found = data
                            break
                        }
                    }
                }
                found
            }

            if (b64.isNullOrBlank()) {
                throw IllegalStateException("Gemini model '${candidate.modelId}' returned no inline image bytes.")
            }

            val file = saveBase64BytesToFile(b64)
            return GeneratedImageArtifact(
                prompt = prompt,
                localFilePath = file.absolutePath,
                providerName = candidate.provider.displayName,
                modelId = candidate.modelId
            )
        }
    }

    private fun extractImageDataOrUrlFromContent(contentEl: kotlinx.serialization.json.JsonElement?): String? {
        val arr = (contentEl as? JsonArray) ?: return null
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val url = obj["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            if (!url.isNullOrBlank()) return url
        }
        return null
    }

    private fun persistDataUriOrUrl(dataOrUrl: String): File {
        if (dataOrUrl.startsWith("data:image", ignoreCase = true) && dataOrUrl.contains("base64,")) {
            val b64 = dataOrUrl.substringAfter("base64,").trim()
            return saveBase64BytesToFile(b64)
        }
        return downloadRemoteImageSafe(dataOrUrl)
    }

    private fun saveBase64BytesToFile(rawBase64: String): File {
        val clean = rawBase64.replace(Regex("\\s+"), "")
        val bytes = Base64.decode(clean, Base64.DEFAULT)
        if (bytes.isEmpty()) throw IllegalStateException("Decoded image bytes were empty.")
        val file = File(outputDir, "gen_${UUID.randomUUID()}.png")
        FileOutputStream(file).use { it.write(bytes) }
        return file
    }

    private fun downloadRemoteImageSafe(url: String): File {
        val uri = runCatching { URI(url) }.getOrNull() ?: throw IllegalStateException("Malformed image URL.")
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            throw IllegalStateException("Disallowed image URL scheme.")
        }
        val host = uri.host?.lowercase() ?: throw IllegalStateException("Invalid image host.")
        val addrs = InetAddress.getAllByName(host)
        for (addr in addrs) {
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress) {
                throw IllegalStateException("Blocked private network image download URL.")
            }
        }
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("Failed downloading generated image (HTTP ${res.code}).")
            val bytes = res.body?.bytes() ?: throw IllegalStateException("Empty image download body.")
            val file = File(outputDir, "gen_${UUID.randomUUID()}.png")
            FileOutputStream(file).use { it.write(bytes) }
            return file
        }
    }

    companion object {
        fun defaultImageClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
