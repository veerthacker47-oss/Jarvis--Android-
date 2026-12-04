package com.jarvis.assistant.automation

import android.app.KeyguardManager
import android.content.Context
import com.jarvis.assistant.security.SecretRedactor

/**
 * Security guardrails for device automation: lock-state checks, OTP/credential scrubbing,
 * and detection of auth/CAPTCHA/payment screens that automation must never bypass.
 */
object DeviceSecurityGuard {

    private val otpPhrasePattern = Regex(
        """(?i)\b(otp|one[\s-]*time[\s-]*password|verification[\s-]*code|security[\s-]*code|pin|passcode|2fa|cvv)\b([^0-9\n]{0,20})(\d{4,8})\b"""
    )
    private val cardPattern = Regex("""\b(?:\d[ -]*?){13,19}\b""")

    private val authOrChallengeKeywords = listOf(
        "verify you are human",
        "complete the captcha",
        "i am not a robot",
        "enter verification code",
        "enter otp",
        "two-factor authentication",
        "2-step verification",
        "enter your password",
        "confirm your pin"
    )

    private val authPhrasePattern = Regex(
        """(?i)\b(enter|input|confirm|verify)\b.{0,24}\b(otp|verification[\s-]*code|security[\s-]*code|passcode|password)\b"""
    )

    fun isDeviceLocked(context: Context): Boolean {
        val km = context.getSystemService(KeyguardManager::class.java) ?: return false
        return km.isDeviceLocked || km.isKeyguardLocked
    }

    fun redactSensitiveText(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var scrubbed = SecretRedactor.redact(raw)
        scrubbed = otpPhrasePattern.replace(scrubbed) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}[REDACTED_CODE]"
        }
        scrubbed = cardPattern.replace(scrubbed, "[REDACTED_NUMBER]")
        return scrubbed
    }

    fun containsRestrictedAuthOrChallenge(text: String): String? {
        val lower = text.lowercase()
        authOrChallengeKeywords.firstOrNull { lower.contains(it) }?.let { return it }
        return authPhrasePattern.find(text)?.value
    }

    fun validateSafeRelativeFileName(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 120) return null
        if (trimmed.contains("..") || trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains('\u0000')) {
            return null
        }
        return trimmed
    }
}
