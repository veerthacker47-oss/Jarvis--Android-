package com.jarvis.assistant.automation

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists user consent and per-app filtering controls for NotificationListenerService.
 * Defaults to strict opt-in allowlist mode so unrelated private notifications are not read.
 */
class NotificationAccessPolicy(
    private val prefs: SharedPreferences
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    fun isReaderEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setReaderEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun filterMode(): NotificationFilterMode {
        val raw = prefs.getString(KEY_MODE, NotificationFilterMode.ALLOWLIST_ONLY.name)
        return runCatching { NotificationFilterMode.valueOf(raw.orEmpty()) }
            .getOrDefault(NotificationFilterMode.ALLOWLIST_ONLY)
    }

    fun setFilterMode(mode: NotificationFilterMode) {
        prefs.edit().putString(KEY_MODE, mode.name).apply()
    }

    fun allowedPackages(): Set<String> =
        prefs.getStringSet(KEY_ALLOWED_PACKAGES, DEFAULT_ALLOWED_PACKAGES).orEmpty().toSet()

    fun blockedPackages(): Set<String> =
        prefs.getStringSet(KEY_BLOCKED_PACKAGES, emptySet()).orEmpty().toSet()

    fun setPackageAllowed(packageName: String, allowed: Boolean) {
        val clean = packageName.trim()
        if (clean.isEmpty()) return
        val nextAllowed = allowedPackages().toMutableSet()
        val nextBlocked = blockedPackages().toMutableSet()
        if (allowed) {
            nextAllowed.add(clean)
            nextBlocked.remove(clean)
        } else {
            nextAllowed.remove(clean)
            nextBlocked.add(clean)
        }
        prefs.edit()
            .putStringSet(KEY_ALLOWED_PACKAGES, nextAllowed)
            .putStringSet(KEY_BLOCKED_PACKAGES, nextBlocked)
            .apply()
    }

    fun shouldReadPackage(packageName: String, ownPackageName: String): Boolean {
        if (!isReaderEnabled()) return false
        if (packageName.isBlank() || packageName == ownPackageName) return false
        return when (filterMode()) {
            NotificationFilterMode.ALLOWLIST_ONLY -> packageName in allowedPackages()
            NotificationFilterMode.ALL_EXCEPT_BLOCKED -> packageName !in blockedPackages()
        }
    }

    companion object {
        private const val PREFS_NAME = "jarvis_notification_policy"
        private const val KEY_ENABLED = "reader_enabled"
        private const val KEY_MODE = "filter_mode"
        private const val KEY_ALLOWED_PACKAGES = "allowed_packages"
        private const val KEY_BLOCKED_PACKAGES = "blocked_packages"

        val DEFAULT_ALLOWED_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.instagram.android",
            "com.google.android.apps.messaging"
        )
    }
}
