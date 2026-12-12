package com.jarvis.assistant.ai.provider

import com.jarvis.assistant.ai.model.AiProviderException
import com.jarvis.assistant.ai.model.FailureKind
import com.jarvis.assistant.domain.model.ProviderHealthStatus
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

object ApiErrorMapper {

    private val json = Json { ignoreUnknownKeys = true }

    fun fromHttpStatus(
        providerName: String,
        statusCode: Int,
        rawBody: String?
    ): AiProviderException {
        val parsedDetail = extractMessage(rawBody)
        val safeDetail = SecretRedactor.redact(parsedDetail)
        val lower = safeDetail.lowercase()

        val kind = when {
            statusCode == 429 || lower.contains("rate limit") || lower.contains("too many requests") ->
                FailureKind.RATE_LIMIT
            statusCode == 402 ||
                lower.contains("quota") ||
                lower.contains("insufficient_quota") ||
                lower.contains("billing") ||
                lower.contains("credit") ||
                lower.contains("exhausted") ->
                FailureKind.QUOTA_EXHAUSTED
            statusCode == 401 || statusCode == 403 || lower.contains("invalid api key") || lower.contains("unauthorized") ->
                FailureKind.AUTH_ERROR
            (statusCode == 400 || statusCode == 404 || statusCode == 422) && (
                lower.contains("does not support tool") ||
                    lower.contains("tool use is not supported") ||
                    lower.contains("tools are not supported") ||
                    lower.contains("function calling is not") ||
                    lower.contains("does not support function") ||
                    lower.contains("no endpoints found that support tool") ||
                    lower.contains("support image input") ||
                    lower.contains("does not support vision") ||
                    lower.contains("multimodal") ||
                    lower.contains("response_format") ||
                    lower.contains("json_object") ||
                    lower.contains("json_schema") ||
                    lower.contains("unknown parameter: tools")
                ) ->
                FailureKind.CAPABILITY_MISMATCH
            statusCode in 500..599 || statusCode == 408 ->
                FailureKind.SERVICE_ERROR
            else ->
                FailureKind.CLIENT_ERROR
        }

        val message = when (kind) {
            FailureKind.RATE_LIMIT -> "$providerName rate limit reached (HTTP $statusCode). Switching to backup key/provider."
            FailureKind.QUOTA_EXHAUSTED -> "$providerName quota exhausted (HTTP $statusCode). Switching to backup key/provider."
            FailureKind.AUTH_ERROR -> "$providerName rejected API credentials (HTTP $statusCode). Check your API key."
            FailureKind.CAPABILITY_MISMATCH -> "$providerName model reported unsupported capability (tools/vision) (HTTP $statusCode)${if (safeDetail.isNotBlank()) ": $safeDetail" else "."}"
            FailureKind.SERVICE_ERROR -> "$providerName service temporarily unavailable (HTTP $statusCode)."
            else -> "$providerName request failed (HTTP $statusCode)${if (safeDetail.isNotBlank()) ": $safeDetail" else "."}"
        }
        return AiProviderException(kind = kind, httpStatus = statusCode, message = message)
    }

    fun fromException(providerName: String, error: Throwable): AiProviderException {
        if (error is kotlinx.coroutines.CancellationException) throw error
        if (error is AiProviderException) return error
        val safeMsg = SecretRedactor.redact(error.message ?: error.javaClass.simpleName)
        if (error is IOException && error.message?.contains("Canceled", ignoreCase = true) == true) {
            return AiProviderException(
                kind = FailureKind.CANCELLED,
                message = "Request to $providerName was cancelled."
            )
        }
        return when (error) {
            is SocketTimeoutException -> AiProviderException(
                kind = FailureKind.NETWORK_ERROR,
                message = "$providerName timed out. Checking fallback providers."
            )
            is UnknownHostException -> AiProviderException(
                kind = FailureKind.NETWORK_ERROR,
                message = "Unable to reach $providerName host. Check internet connection or endpoint URL."
            )
            is IOException -> AiProviderException(
                kind = FailureKind.NETWORK_ERROR,
                message = "Network error communicating with $providerName: $safeMsg"
            )
            else -> AiProviderException(
                kind = FailureKind.CLIENT_ERROR,
                message = "$providerName error: $safeMsg"
            )
        }
    }

    fun toHealthStatus(kind: FailureKind): ProviderHealthStatus = when (kind) {
        FailureKind.RATE_LIMIT -> ProviderHealthStatus.RATE_LIMITED
        FailureKind.QUOTA_EXHAUSTED -> ProviderHealthStatus.QUOTA_EXHAUSTED
        FailureKind.SERVICE_ERROR,
        FailureKind.NETWORK_ERROR,
        FailureKind.AUTH_ERROR,
        FailureKind.CLIENT_ERROR -> ProviderHealthStatus.ERROR
        FailureKind.CAPABILITY_MISMATCH,
        FailureKind.CANCELLED -> ProviderHealthStatus.READY
    }

    private fun extractMessage(rawBody: String?): String {
        if (rawBody.isNullOrBlank()) return ""
        return runCatching {
            val root = json.parseToJsonElement(rawBody).jsonObject
            val errObj = root["error"]?.jsonObject
            errObj?.get("message")?.jsonPrimitive?.content
                ?: root["message"]?.jsonPrimitive?.content
                ?: rawBody.take(180)
        }.getOrElse { rawBody.take(180) }
    }
}
