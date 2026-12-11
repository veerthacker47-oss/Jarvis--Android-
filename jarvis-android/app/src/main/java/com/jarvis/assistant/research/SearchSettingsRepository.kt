package com.jarvis.assistant.research

import android.content.Context
import com.jarvis.assistant.security.EncryptedKeyVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SearchConfigSnapshot(
    val tavilyConfigured: Boolean = false,
    val braveConfigured: Boolean = false,
    val tavilyEnabled: Boolean = true,
    val braveEnabled: Boolean = true
) {
    fun activeSummary(): String {
        val active = buildList {
            if (tavilyConfigured && tavilyEnabled) add("Tavily Search API")
            if (braveConfigured && braveEnabled) add("Brave Search API")
            add("DuckDuckGo HTML / Jsoup fallback")
        }
        return active.joinToString(" -> ")
    }
}

/**
 * Stores encrypted web-search provider API keys (Tavily & Brave Search) inside EncryptedKeyVault
 * while keeping only non-secret toggle flags in SharedPreferences.
 */
class SearchSettingsRepository(
    context: Context,
    private val keyVault: EncryptedKeyVault
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _snapshot = MutableStateFlow(readSnapshot())
    val snapshot: StateFlow<SearchConfigSnapshot> = _snapshot.asStateFlow()

    fun currentSnapshot(): SearchConfigSnapshot = _snapshot.value

    fun getTavilyApiKey(): String? {
        if (!prefs.getBoolean(KEY_TAVILY_ENABLED, true)) return null
        return keyVault.getKey(VAULT_TAVILY_KEY)?.takeIf { it.isNotBlank() }
    }

    fun getBraveApiKey(): String? {
        if (!prefs.getBoolean(KEY_BRAVE_ENABLED, true)) return null
        return keyVault.getKey(VAULT_BRAVE_KEY)?.takeIf { it.isNotBlank() }
    }

    fun saveTavilyKey(rawKey: String): Boolean {
        val clean = rawKey.trim()
        if (clean.isEmpty()) return false
        keyVault.putKey(VAULT_TAVILY_KEY, clean)
        prefs.edit().putBoolean(KEY_TAVILY_ENABLED, true).apply()
        refresh()
        return true
    }

    fun clearTavilyKey() {
        keyVault.removeKey(VAULT_TAVILY_KEY)
        refresh()
    }

    fun setTavilyEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TAVILY_ENABLED, enabled).apply()
        refresh()
    }

    fun saveBraveKey(rawKey: String): Boolean {
        val clean = rawKey.trim()
        if (clean.isEmpty()) return false
        keyVault.putKey(VAULT_BRAVE_KEY, clean)
        prefs.edit().putBoolean(KEY_BRAVE_ENABLED, true).apply()
        refresh()
        return true
    }

    fun clearBraveKey() {
        keyVault.removeKey(VAULT_BRAVE_KEY)
        refresh()
    }

    fun setBraveEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BRAVE_ENABLED, enabled).apply()
        refresh()
    }

    fun refresh() {
        _snapshot.value = readSnapshot()
    }

    private fun readSnapshot(): SearchConfigSnapshot {
        val hasTavily = !keyVault.getKey(VAULT_TAVILY_KEY).isNullOrBlank()
        val hasBrave = !keyVault.getKey(VAULT_BRAVE_KEY).isNullOrBlank()
        return SearchConfigSnapshot(
            tavilyConfigured = hasTavily,
            braveConfigured = hasBrave,
            tavilyEnabled = prefs.getBoolean(KEY_TAVILY_ENABLED, true),
            braveEnabled = prefs.getBoolean(KEY_BRAVE_ENABLED, true)
        )
    }

    companion object {
        private const val PREFS_NAME = "jarvis_search_settings_v1"
        private const val KEY_TAVILY_ENABLED = "tavily_enabled"
        private const val KEY_BRAVE_ENABLED = "brave_enabled"
        private const val VAULT_TAVILY_KEY = "search_tavily_api_key"
        private const val VAULT_BRAVE_KEY = "search_brave_api_key"
    }
}
