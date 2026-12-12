package com.jarvis.assistant.voice

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.jarvis.assistant.domain.model.BackgroundVoiceServiceState
import com.jarvis.assistant.domain.model.VoiceDiagnosticsSnapshot
import com.jarvis.assistant.domain.model.WakeWordEngineState
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thread-safe persistent store for background voice diagnostics, service states, wake engine status,
 * listening history, and unlock greeting cooldown/dedup timestamps across process restarts.
 */
class VoiceRuntimeDiagnosticsStore(
    context: Context
) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private val _snapshot = MutableStateFlow(loadInitial())
    val snapshot: StateFlow<VoiceDiagnosticsSnapshot> = _snapshot.asStateFlow()

    fun current(): VoiceDiagnosticsSnapshot = _snapshot.value

    fun refreshEnvironment(offlineSpeechAvailable: Boolean? = null) {
        synchronized(lock) {
            val micGranted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val pm = appContext.getSystemService(PowerManager::class.java)
            val ignoringBattery = pm?.isIgnoringBatteryOptimizations(appContext.packageName) == true
            val offlineReady = offlineSpeechAvailable ?: _snapshot.value.offlineSpeechAvailable

            val next = _snapshot.value.copy(
                micPermissionGranted = micGranted,
                ignoringBatteryOptimizations = ignoringBattery,
                offlineSpeechAvailable = offlineReady
            )
            _snapshot.value = next
        }
    }

    fun updateServiceState(
        serviceState: BackgroundVoiceServiceState,
        pausedByUser: Boolean? = null,
        diagnosticEvent: String? = null
    ) {
        synchronized(lock) {
            val paused = pausedByUser ?: _snapshot.value.pausedByUser
            val safeEvent = diagnosticEvent?.let { SecretRedactor.redact(it).take(220) }
                ?: _snapshot.value.lastDiagnosticEvent
            prefs.edit()
                .putString(KEY_SERVICE_STATE, serviceState.name)
                .putBoolean(KEY_PAUSED_BY_USER, paused)
                .putString(KEY_LAST_EVENT, safeEvent)
                .apply()

            _snapshot.value = _snapshot.value.copy(
                serviceState = serviceState,
                pausedByUser = paused,
                lastDiagnosticEvent = safeEvent
            )
        }
    }

    fun updateWakeEngineState(
        state: WakeWordEngineState,
        detail: String,
        offlineSpeechAvailable: Boolean? = null
    ) {
        synchronized(lock) {
            val cleanDetail = SecretRedactor.redact(detail).take(220)
            val offlineReady = offlineSpeechAvailable ?: _snapshot.value.offlineSpeechAvailable
            prefs.edit()
                .putString(KEY_WAKE_STATE, state.name)
                .putString(KEY_WAKE_DETAIL, cleanDetail)
                .putBoolean(KEY_OFFLINE_SPEECH, offlineReady)
                .apply()

            _snapshot.value = _snapshot.value.copy(
                wakeEngineState = state,
                wakeEngineDetail = cleanDetail,
                offlineSpeechAvailable = offlineReady,
                lastDiagnosticEvent = cleanDetail
            )
        }
    }

    fun recordListeningSession(outcome: String, timestampMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val safeOutcome = SecretRedactor.redact(outcome).take(220)
            prefs.edit()
                .putLong(KEY_LAST_LISTEN_MS, timestampMs)
                .putString(KEY_LAST_LISTEN_OUTCOME, safeOutcome)
                .putString(KEY_LAST_EVENT, safeOutcome)
                .apply()

            _snapshot.value = _snapshot.value.copy(
                lastListeningSessionMs = timestampMs,
                lastListeningOutcome = safeOutcome,
                lastDiagnosticEvent = safeOutcome
            )
        }
    }

    fun recordUnlockGreetingAttempt(
        spoken: Boolean,
        statusMessage: String,
        wallClockMs: Long = System.currentTimeMillis(),
        elapsedRealtimeMs: Long = 0L
    ) {
        synchronized(lock) {
            val safeStatus = SecretRedactor.redact(statusMessage).take(220)
            val edit = prefs.edit()
                .putString(KEY_LAST_GREETING_STATUS, safeStatus)
                .putString(KEY_LAST_EVENT, "Unlock greeting: $safeStatus")
            if (spoken) {
                edit.putLong(KEY_LAST_GREETING_MS, wallClockMs)
                if (elapsedRealtimeMs > 0L) {
                    edit.putLong(KEY_LAST_GREETING_ELAPSED_MS, elapsedRealtimeMs)
                }
            }
            edit.apply()

            _snapshot.value = _snapshot.value.copy(
                lastUnlockGreetingMs = if (spoken) wallClockMs else _snapshot.value.lastUnlockGreetingMs,
                lastUnlockGreetingStatus = safeStatus,
                lastDiagnosticEvent = "Unlock greeting: $safeStatus"
            )
        }
    }

    fun recordBroadcastElapsed(elapsedMs: Long) {
        synchronized(lock) {
            prefs.edit().putLong(KEY_LAST_UNLOCK_BROADCAST_ELAPSED_MS, elapsedMs).apply()
        }
    }

    fun lastUnlockBroadcastElapsedMs(): Long =
        prefs.getLong(KEY_LAST_UNLOCK_BROADCAST_ELAPSED_MS, -1L)

    fun lastGreetingWallClockMs(): Long =
        prefs.getLong(KEY_LAST_GREETING_MS, 0L)

    fun setRebootRecoveryNotice(notice: String?) {
        synchronized(lock) {
            val safe = notice?.let { SecretRedactor.redact(it).take(220) }
            if (safe == null) {
                prefs.edit().remove(KEY_REBOOT_NOTICE).apply()
            } else {
                prefs.edit()
                    .putString(KEY_REBOOT_NOTICE, safe)
                    .putString(KEY_LAST_EVENT, safe)
                    .apply()
            }
            _snapshot.value = _snapshot.value.copy(
                rebootRecoveryNotice = safe,
                lastDiagnosticEvent = safe ?: _snapshot.value.lastDiagnosticEvent
            )
        }
    }

    fun isPausedByUser(): Boolean = prefs.getBoolean(KEY_PAUSED_BY_USER, false)

    private fun loadInitial(): VoiceDiagnosticsSnapshot {
        val micGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val pm = appContext.getSystemService(PowerManager::class.java)
        val ignoringBattery = pm?.isIgnoringBatteryOptimizations(appContext.packageName) == true

        val svcState = runCatching {
            BackgroundVoiceServiceState.valueOf(
                prefs.getString(KEY_SERVICE_STATE, BackgroundVoiceServiceState.STOPPED.name)
                    ?: BackgroundVoiceServiceState.STOPPED.name
            )
        }.getOrDefault(BackgroundVoiceServiceState.STOPPED)

        val wakeState = runCatching {
            WakeWordEngineState.valueOf(
                prefs.getString(KEY_WAKE_STATE, WakeWordEngineState.INACTIVE.name)
                    ?: WakeWordEngineState.INACTIVE.name
            )
        }.getOrDefault(WakeWordEngineState.INACTIVE)

        val listenMs = prefs.getLong(KEY_LAST_LISTEN_MS, -1L).takeIf { it > 0L }
        val greetMs = prefs.getLong(KEY_LAST_GREETING_MS, -1L).takeIf { it > 0L }

        return VoiceDiagnosticsSnapshot(
            serviceState = svcState,
            wakeEngineState = wakeState,
            wakeEngineDetail = prefs.getString(KEY_WAKE_DETAIL, "Background assistant disabled.").orEmpty(),
            offlineSpeechAvailable = prefs.getBoolean(KEY_OFFLINE_SPEECH, false),
            micPermissionGranted = micGranted,
            ignoringBatteryOptimizations = ignoringBattery,
            pausedByUser = prefs.getBoolean(KEY_PAUSED_BY_USER, false),
            lastListeningSessionMs = listenMs,
            lastListeningOutcome = prefs.getString(KEY_LAST_LISTEN_OUTCOME, "No background listening session recorded yet.").orEmpty(),
            lastUnlockGreetingMs = greetMs,
            lastUnlockGreetingStatus = prefs.getString(KEY_LAST_GREETING_STATUS, "No unlock greeting triggered yet.").orEmpty(),
            lastDiagnosticEvent = prefs.getString(KEY_LAST_EVENT, "Ready").orEmpty(),
            rebootRecoveryNotice = prefs.getString(KEY_REBOOT_NOTICE, null)
        )
    }

    companion object {
        private const val PREFS_NAME = "jarvis_voice_runtime_diag_v1"
        private const val KEY_SERVICE_STATE = "service_state"
        private const val KEY_PAUSED_BY_USER = "paused_by_user"
        private const val KEY_WAKE_STATE = "wake_state"
        private const val KEY_WAKE_DETAIL = "wake_detail"
        private const val KEY_OFFLINE_SPEECH = "offline_speech"
        private const val KEY_LAST_LISTEN_MS = "last_listen_ms"
        private const val KEY_LAST_LISTEN_OUTCOME = "last_listen_outcome"
        private const val KEY_LAST_GREETING_MS = "last_greeting_ms"
        private const val KEY_LAST_GREETING_ELAPSED_MS = "last_greeting_elapsed_ms"
        private const val KEY_LAST_UNLOCK_BROADCAST_ELAPSED_MS = "last_unlock_broadcast_elapsed_ms"
        private const val KEY_LAST_GREETING_STATUS = "last_greeting_status"
        private const val KEY_LAST_EVENT = "last_event"
        private const val KEY_REBOOT_NOTICE = "reboot_notice"
    }
}
