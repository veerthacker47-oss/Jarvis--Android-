package com.jarvis.assistant.voice

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.SystemClock
import com.jarvis.assistant.automation.DeviceSecurityGuard
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class UnlockEnvironmentSnapshot(
    val deviceLocked: Boolean,
    val ringerMode: Int,
    val interruptionFilter: Int,
    val audioMode: Int,
    val musicActive: Boolean,
    val otherAudioPlaybackActive: Boolean
)

fun interface UnlockEnvironmentInspector {
    fun inspect(): UnlockEnvironmentSnapshot
}

fun interface UnlockGreetingSpeaker {
    suspend fun speak(text: String, settings: VoiceSettingsUi): Boolean
}

sealed interface UnlockGreetingOutcome {
    data class Spoken(val spokenText: String, val reason: String) : UnlockGreetingOutcome
    data class Skipped(val reason: String) : UnlockGreetingOutcome
}

class AndroidUnlockEnvironmentInspector(
    context: Context
) : UnlockEnvironmentInspector {
    private val appContext = context.applicationContext
    private val keyguardManager = appContext.getSystemService(KeyguardManager::class.java)
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)

    override fun inspect(): UnlockEnvironmentSnapshot {
        val locked = keyguardManager?.let { it.isDeviceLocked || it.isKeyguardLocked } ?: false
        val ringer = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        val dndFilter = notificationManager?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        val music = audioManager?.isMusicActive == true
        val otherPlayback = runCatching {
            audioManager?.activePlaybackConfigurations?.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA ||
                    usage == AudioAttributes.USAGE_GAME ||
                    usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
            } == true
        }.getOrDefault(false)

        return UnlockEnvironmentSnapshot(
            deviceLocked = locked,
            ringerMode = ringer,
            interruptionFilter = dndFilter,
            audioMode = mode,
            musicActive = music,
            otherAudioPlaybackActive = otherPlayback
        )
    }
}

/**
 * Handles post-unlock greeting (`ACTION_USER_PRESENT`) safely and respectfully:
 * - Duplicate broadcast suppression
 * - Configurable cooldown enforcement
 * - Silent / Vibrate / DND suppression
 * - Active call & media playback suppression
 * - Never speaks notifications, personal messages, or credentials
 * - Acquires & abandons transient ducking audio focus cleanly
 */
class UnlockGreetingManager(
    private val context: Context,
    private val diagnosticsStore: VoiceRuntimeDiagnosticsStore,
    private val settingsProvider: () -> VoiceSettingsUi,
    private val environmentInspector: UnlockEnvironmentInspector = AndroidUnlockEnvironmentInspector(context),
    private val onPauseWakeWordForSpeech: (Boolean) -> Unit = {},
    private val speakerOverride: UnlockGreetingSpeaker? = null,
    private val elapsedClockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private val audioManager by lazy {
        context.applicationContext.getSystemService(AudioManager::class.java)
    }
    private var lazyTtsPlayer: JarvisTtsPlayer? = null

    suspend fun handleUnlockEvent(source: String = "USER_PRESENT"): UnlockGreetingOutcome = mutex.withLock {
        val settings = settingsProvider()
        val nowWall = wallClockMs()
        val nowElapsed = elapsedClockMs()

        if (!settings.unlockGreetingEnabled) {
            val reason = "Unlock greeting is disabled in Settings."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = reason, wallClockMs = nowWall)
            return@withLock UnlockGreetingOutcome.Skipped(reason)
        }

        // Deduplicate rapid duplicate USER_PRESENT broadcasts (some OEMs / launchers emit twice within < 5s)
        val lastBroadcastElapsed = diagnosticsStore.lastUnlockBroadcastElapsedMs()
        if (lastBroadcastElapsed > 0L && (nowElapsed - lastBroadcastElapsed) in 0L until DUPLICATE_WINDOW_MS) {
            val reason = "Duplicate unlock broadcast suppressed."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = reason, wallClockMs = nowWall)
            return@withLock UnlockGreetingOutcome.Skipped(reason)
        }
        diagnosticsStore.recordBroadcastElapsed(nowElapsed)

        val env = environmentInspector.inspect()
        if (env.deviceLocked) {
            val reason = "Device reported still locked; holding greeting."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = reason, wallClockMs = nowWall)
            return@withLock UnlockGreetingOutcome.Skipped(reason)
        }

        val cooldownMs = settings.unlockGreetingCooldownMinutes.coerceAtLeast(0) * 60_000L
        val lastSpokenWall = diagnosticsStore.lastGreetingWallClockMs()
        if (cooldownMs > 0L && lastSpokenWall > 0L && (nowWall - lastSpokenWall) in 0L until cooldownMs) {
            val remMinutes = (((cooldownMs - (nowWall - lastSpokenWall)) + 59_999L) / 60_000L).coerceAtLeast(1L)
            val reason = "Cooldown active (${remMinutes}m remaining)."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = reason, wallClockMs = nowWall)
            return@withLock UnlockGreetingOutcome.Skipped(reason)
        }

        if (env.ringerMode == AudioManager.RINGER_MODE_SILENT || env.ringerMode == AudioManager.RINGER_MODE_VIBRATE) {
            val modeName = if (env.ringerMode == AudioManager.RINGER_MODE_SILENT) "Silent" else "Vibrate"
            val reason = "Suppressed because device is in $modeName mode."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = reason, wallClockMs = nowWall)
            return@withLock UnlockGreetingOutcome.Skipped(reason)
        }

        if (env.interruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL &&
            env.interruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        ) {
            val reason = "Suppressed because Do Not Disturb is active."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = reason, wallClockMs = nowWall)
            return@withLock UnlockGreetingOutcome.Skipped(reason)
        }

        if (env.audioMode == AudioManager.MODE_IN_CALL ||
            env.audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            env.audioMode == AudioManager.MODE_RINGTONE
        ) {
            val reason = "Suppressed during active phone call or ringtone."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = reason, wallClockMs = nowWall)
            return@withLock UnlockGreetingOutcome.Skipped(reason)
        }

        if (env.musicActive || env.otherAudioPlaybackActive) {
            val reason = "Suppressed while media or voice audio is playing."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = reason, wallClockMs = nowWall)
            return@withLock UnlockGreetingOutcome.Skipped(reason)
        }

        val safeGreeting = sanitizeGreetingText(settings.unlockGreetingText)
        onPauseWakeWordForSpeech(true)
        var spokenOk = false
        try {
            spokenOk = speakGreetingWithFocus(safeGreeting, settings)
        } finally {
            onPauseWakeWordForSpeech(false)
        }

        return@withLock if (spokenOk) {
            val msg = "Spoken ($source): \"$safeGreeting\""
            diagnosticsStore.recordUnlockGreetingAttempt(
                spoken = true,
                statusMessage = msg,
                wallClockMs = nowWall,
                elapsedRealtimeMs = nowElapsed
            )
            UnlockGreetingOutcome.Spoken(safeGreeting, msg)
        } else {
            val msg = "Greeting skipped: local TTS engine unavailable."
            diagnosticsStore.recordUnlockGreetingAttempt(spoken = false, statusMessage = msg, wallClockMs = nowWall)
            UnlockGreetingOutcome.Skipped(msg)
        }
    }

    private suspend fun speakGreetingWithFocus(text: String, settings: VoiceSettingsUi): Boolean {
        speakerOverride?.let { custom ->
            return custom.speak(text, settings)
        }

        val focusAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(focusAttrs)
            .build()
        runCatching { audioManager?.requestAudioFocus(focusReq) }

        return try {
            val tts = lazyTtsPlayer ?: JarvisTtsPlayer(context).also { lazyTtsPlayer = it }
            withTimeoutOrNull(8_000L) {
                suspendCancellableCoroutine { cont ->
                    tts.speak(
                        text = text,
                        speechRate = settings.speechRate,
                        languageTag = settings.languageTag
                    ) { completed ->
                        if (cont.isActive) cont.resume(completed)
                    }
                    cont.invokeOnCancellation {
                        tts.interruptAndClear()
                    }
                }
            } ?: false
        } finally {
            runCatching { audioManager?.abandonAudioFocusRequest(focusReq) }
        }
    }

    fun release() {
        lazyTtsPlayer?.release()
        lazyTtsPlayer = null
    }

    companion object {
        const val DUPLICATE_WINDOW_MS = 5_000L

        private val DISALLOWED_PERSONAL_TOKENS = Regex(
            """(?i)(\{\s*(notification|message|otp|sms|email|sender|code|secret)\s*\}|\bunread\s+(messages?|emails?|notifications?)\b)"""
        )

        /**
         * Strictly guarantees the unlock greeting contains zero secrets, OTPs, or personal
         * notification contents—falling back to the neutral default greeting if unsafe.
         */
        fun sanitizeGreetingText(rawText: String?): String {
            val candidate = rawText?.trim().orEmpty()
            if (candidate.isEmpty()) return VoiceSettingsUi.DEFAULT_UNLOCK_GREETING
            val redacted = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(candidate))
            if (redacted != candidate || DISALLOWED_PERSONAL_TOKENS.containsMatchIn(candidate)) {
                return VoiceSettingsUi.DEFAULT_UNLOCK_GREETING
            }
            return redacted.take(160)
        }
    }
}
