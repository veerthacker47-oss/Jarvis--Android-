package com.jarvis.assistant.automation

import android.content.Context
import android.content.SharedPreferences

/**
 * Manages opt-in consent, authorized foreground app packages (Chrome, WhatsApp, Instagram, etc.),
 * and safety caps for continuous phone awareness and Instagram Reels inspection.
 */
class ContinuousAwarenessPolicy(
    private val prefs: SharedPreferences
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    fun isAwarenessEnabled(): Boolean = prefs.getBoolean(KEY_AWARENESS_ENABLED, false)

    fun setAwarenessEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AWARENESS_ENABLED, enabled).apply()
    }

    fun authorizedPackages(): Set<String> =
        prefs.getStringSet(KEY_AUTHORIZED_PACKAGES, DEFAULT_AUTHORIZED_PACKAGES).orEmpty().toSet()

    fun setPackageAuthorized(packageName: String, authorized: Boolean) {
        val clean = packageName.trim()
        if (clean.isEmpty()) return
        val next = authorizedPackages().toMutableSet()
        if (authorized) next.add(clean) else next.remove(clean)
        prefs.edit().putStringSet(KEY_AUTHORIZED_PACKAGES, next).apply()
    }

    fun isPackageAuthorized(packageName: String, ownPackageName: String): Boolean {
        if (!isAwarenessEnabled()) return false
        if (packageName.isBlank() || packageName == ownPackageName) return false
        return packageName in authorizedPackages()
    }

    fun maxReelsPerSession(): Int = prefs.getInt(KEY_MAX_REELS, DEFAULT_MAX_REELS).coerceIn(1, 20)

    fun maxReelDurationMinutes(): Int = prefs.getInt(KEY_MAX_REEL_MINUTES, DEFAULT_MAX_REEL_MINUTES).coerceIn(1, 15)

    fun setReelLimits(maxReels: Int, maxMinutes: Int) {
        prefs.edit()
            .putInt(KEY_MAX_REELS, maxReels.coerceIn(1, 20))
            .putInt(KEY_MAX_REEL_MINUTES, maxMinutes.coerceIn(1, 15))
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "jarvis_continuous_awareness_policy"
        private const val KEY_AWARENESS_ENABLED = "continuous_awareness_enabled"
        private const val KEY_AUTHORIZED_PACKAGES = "authorized_awareness_packages"
        private const val KEY_MAX_REELS = "max_reels_per_session"
        private const val KEY_MAX_REEL_MINUTES = "max_reel_duration_minutes"

        const val DEFAULT_MAX_REELS = 5
        const val DEFAULT_MAX_REEL_MINUTES = 4

        val KNOWN_AWARENESS_PACKAGES: List<Pair<String, String>> = listOf(
            "com.android.chrome" to "Google Chrome",
            "com.sec.android.app.sbrowser" to "Samsung Internet",
            "org.mozilla.firefox" to "Firefox",
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp Business",
            "com.instagram.android" to "Instagram",
            "com.tradingview.tradingviewapp" to "TradingView",
            "com.google.android.apps.docs" to "Google Docs"
        )

        val DEFAULT_AUTHORIZED_PACKAGES: Set<String> = setOf(
            "com.android.chrome",
            "com.sec.android.app.sbrowser",
            "org.mozilla.firefox",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.instagram.android",
            "com.tradingview.tradingviewapp"
        )
    }
}
