package com.jarvis.assistant.security

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Redacts API credentials, bearer tokens, and registered secrets from logs,
 * error messages, transcripts, and diagnostics.
 */
object SecretRedactor {

    private val registeredSecrets = CopyOnWriteArraySet<String>()

    private val knownKeyPatterns = listOf(
        Regex("""sk-ant-[A-Za-z0-9\-_]{12,}"""),
        Regex("""sk-or-v1-[A-Za-z0-9\-_]{12,}"""),
        Regex("""sk-proj-[A-Za-z0-9\-_]{12,}"""),
        Regex("""sk-[A-Za-z0-9\-_]{16,}"""),
        Regex("""AIza[0-9A-Za-z\-_]{20,}"""),
        Regex("""gsk_[A-Za-z0-9\-_]{16,}"""),
        Regex("""xai-[A-Za-z0-9\-_]{16,}"""),
        Regex("""Bearer\s+[A-Za-z0-9\-._~+/]+=*""", RegexOption.IGNORE_CASE),
        Regex("""([?&](?:key|api_key|token)=)[^&\s]+""", RegexOption.IGNORE_CASE),
        Regex("""("(?:api_key|apiKey|x-api-key|x-goog-api-key|authorization)"\s*:\s*")[^"]+(")""", RegexOption.IGNORE_CASE)
    )

    fun registerSecret(secret: String) {
        val trimmed = secret.trim()
        if (trimmed.length >= 6) {
            registeredSecrets.add(trimmed)
        }
    }

    fun unregisterSecret(secret: String) {
        registeredSecrets.remove(secret.trim())
    }

    fun clearRegistered() {
        registeredSecrets.clear()
    }

    fun redact(input: String?): String {
        val text = input ?: return ""
        if (text.isEmpty()) return ""
        var output: String = text
        for (secret in registeredSecrets) {
            if (secret.isNotEmpty() && output.contains(secret)) {
                output = output.replace(secret, "[REDACTED_KEY]")
            }
        }
        for (pattern in knownKeyPatterns) {
            output = when (pattern.pattern) {
                """([?&](?:key|api_key|token)=)[^&\s]+""" ->
                    pattern.replace(output) { "${it.groupValues[1]}[REDACTED]" }
                """("(?:api_key|apiKey|x-api-key|x-goog-api-key|authorization)"\s*:\s*")[^"]+(")""" ->
                    pattern.replace(output) { "${it.groupValues[1]}[REDACTED]${it.groupValues[2]}" }
                else -> pattern.replace(output, "[REDACTED_KEY]")
            }
        }
        return output
    }
}
