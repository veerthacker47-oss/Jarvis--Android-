package com.jarvis.assistant.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.R
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.BackgroundVoiceServiceState
import com.jarvis.assistant.domain.model.WakeWordEngineState
import com.jarvis.assistant.runtime.JarvisRuntimeContainer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

object JarvisVoiceServiceBus {

    enum class ServiceEvent {
        INTERRUPT_OR_TALK_PRESSED,
        PAUSE_LISTENING_PRESSED,
        RESUME_LISTENING_PRESSED,
        STOP_HANDS_FREE_PRESSED,
        SERVICE_TERMINATED
    }

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _events = MutableSharedFlow<ServiceEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<ServiceEvent> = _events.asSharedFlow()

    internal fun setRunning(running: Boolean) {
        _isRunning.value = running
    }

    internal fun emitEvent(event: ServiceEvent) {
        _events.tryEmit(event)
    }
}

/**
 * Android 16-compatible persistent microphone foreground service for J.A.R.V.I.S.
 * Operates independently of MainActivity / UI via JarvisRuntimeContainer:
 * - Drives on-device two-stage wake-word detection when explicitly enabled
 * - Executes voice commands via VoiceSessionCoordinator + ConversationEngine + Agents even while closed
 * - Exposes Pause/Resume, Talk/Interrupt, and Stop controls in a persistent transparent notification
 * - Handles OS process recreation (`START_STICKY` / null intent) and mic restrictions honestly
 */
class JarvisVoiceService : Service() {

    private val runtime: JarvisRuntimeContainer by lazy {
        JarvisRuntimeContainer.getInstance(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Initialize runtime lazily inside foreground lifecycle so headless voice commands work with UI closed
        val settings = runtime.voiceProviderRepository.snapshotSettings()
        val diagStore = runtime.voiceDiagnosticsStore
        diagStore.refreshEnvironment(offlineSpeechAvailable = runtime.wakeWordDetector.isOfflineRecognitionAvailable())

        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                diagStore.updateServiceState(
                    BackgroundVoiceServiceState.STOPPED,
                    pausedByUser = false,
                    diagnosticEvent = "User stopped Background Voice Assistant."
                )
                runtime.wakeWordDetector.stop()
                JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.STOP_HANDS_FREE_PRESSED)
                stopSafely()
                return START_NOT_STICKY
            }

            ACTION_PAUSE_LISTENING -> {
                if (!hasMicPermission()) {
                    handlePermissionMissing()
                    return START_NOT_STICKY
                }
                val pauseMsg = "Listening paused — tap Resume or Talk Now"
                if (!promoteToForegroundSafely(pauseMsg, paused = true)) {
                    return START_NOT_STICKY
                }
                diagStore.updateServiceState(
                    BackgroundVoiceServiceState.PAUSED,
                    pausedByUser = true,
                    diagnosticEvent = "Background listening paused by user (mic released)."
                )
                runtime.wakeWordDetector.pauseByUser()
                JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.PAUSE_LISTENING_PRESSED)
                return START_STICKY
            }

            ACTION_RESUME_LISTENING -> {
                if (!hasMicPermission()) {
                    handlePermissionMissing()
                    return START_NOT_STICKY
                }
                val wakeEnabled = settings.wakeWordEnabled || settings.handsFreeEnabled
                val resumeMsg = if (wakeEnabled) {
                    "Listening for \"${settings.wakePhrase}\""
                } else {
                    "Standby — tap Talk Now to speak"
                }
                if (!promoteToForegroundSafely(resumeMsg, paused = false)) {
                    return START_NOT_STICKY
                }
                diagStore.updateServiceState(
                    BackgroundVoiceServiceState.RUNNING,
                    pausedByUser = false,
                    diagnosticEvent = "Background listening resumed."
                )
                diagStore.setRebootRecoveryNotice(null)
                if (wakeEnabled) {
                    runtime.wakeWordDetector.resumeFromUserPause()
                }
                JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.RESUME_LISTENING_PRESSED)
                return START_STICKY
            }

            ACTION_NOTIFICATION_TALK_OR_INTERRUPT -> {
                if (!hasMicPermission()) {
                    handlePermissionMissing()
                    return START_NOT_STICKY
                }
                // Ensure runtime coordinator + foreground state are active even if triggered while paused
                promoteToForegroundSafely("Listening for command...", paused = false)
                diagStore.updateServiceState(
                    BackgroundVoiceServiceState.RUNNING,
                    pausedByUser = false,
                    diagnosticEvent = "Manual Talk / Interrupt triggered from notification."
                )
                // Accessing runtime.voiceCoordinator ensures collector & coordinator exist in headless mode
                runtime.voiceCoordinator.onVoiceButtonPressed()
                return START_STICKY
            }

            ACTION_UPDATE_STATUS -> {
                val label = intent.getStringExtra(EXTRA_PHASE_LABEL) ?: AssistantPhase.IDLE.label
                if (hasMicPermission() && JarvisVoiceServiceBus.isRunning.value) {
                    val isPaused = diagStore.isPausedByUser()
                    val manager = getSystemService(NotificationManager::class.java)
                    manager?.notify(NOTIFICATION_ID, buildNotification(label, paused = isPaused))
                }
                return START_STICKY
            }

            else -> {
                // Both explicit ACTION_START_SERVICE and Android START_STICKY process recreation (intent == null)
                val persistentWanted = settings.backgroundAssistantEnabled || settings.handsFreeEnabled
                if (intent == null && !persistentWanted) {
                    diagStore.updateServiceState(
                        BackgroundVoiceServiceState.STOPPED,
                        pausedByUser = false,
                        diagnosticEvent = "Service skipped sticky restart (background assistant disabled)."
                    )
                    stopSafely()
                    return START_NOT_STICKY
                }

                if (!hasMicPermission()) {
                    handlePermissionMissing()
                    return START_NOT_STICKY
                }

                val isPaused = if (intent?.action == ACTION_START_SERVICE) {
                    false
                } else {
                    diagStore.isPausedByUser()
                }
                val wakeEnabled = settings.wakeWordEnabled || settings.handsFreeEnabled
                val initialPhase = intent?.getStringExtra(EXTRA_PHASE_LABEL)
                    ?: when {
                        isPaused -> "Listening paused — tap Resume or Talk Now"
                        wakeEnabled -> "Listening for \"${settings.wakePhrase}\""
                        else -> "Standby — tap Talk Now to speak"
                    }

                if (!promoteToForegroundSafely(initialPhase, paused = isPaused)) {
                    return START_NOT_STICKY
                }

                // Touch runtime.voiceCoordinator so headless voice service handles commands cleanly
                runtime.voiceCoordinator.updateSettings(settings)
                diagStore.setRebootRecoveryNotice(null)

                if (isPaused) {
                    diagStore.updateServiceState(
                        BackgroundVoiceServiceState.PAUSED,
                        pausedByUser = true,
                        diagnosticEvent = "Service restored in paused state."
                    )
                    runtime.wakeWordDetector.pauseByUser()
                } else {
                    diagStore.updateServiceState(
                        BackgroundVoiceServiceState.RUNNING,
                        pausedByUser = false,
                        diagnosticEvent = if (wakeEnabled) {
                            "Foreground voice service active — wake detector running."
                        } else {
                            "Foreground voice service active (manual Talk standby)."
                        }
                    )
                    if (wakeEnabled) {
                        runtime.wakeWordDetector.start()
                    } else {
                        runtime.wakeWordDetector.stop()
                        diagStore.updateWakeEngineState(
                            WakeWordEngineState.INACTIVE,
                            "Wake-word disabled; use notification Talk Now or open J.A.R.V.I.S."
                        )
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val settings = runtime.voiceProviderRepository.snapshotSettings()
        if (settings.backgroundAssistantEnabled || settings.handsFreeEnabled) {
            // Preserve background assistant operation when user navigates away or closes the UI card
            runtime.voiceDiagnosticsStore.updateServiceState(
                if (runtime.voiceDiagnosticsStore.isPausedByUser()) BackgroundVoiceServiceState.PAUSED else BackgroundVoiceServiceState.RUNNING,
                diagnosticEvent = "App UI closed; persistent voice service remains active."
            )
            super.onTaskRemoved(rootIntent)
            return
        }

        JarvisVoiceServiceBus.setRunning(false)
        JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.SERVICE_TERMINATED)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runtime.wakeWordDetector.stop()
        JarvisVoiceServiceBus.setRunning(false)
        val settings = runtime.voiceProviderRepository.snapshotSettings()
        if (!settings.backgroundAssistantEnabled && !settings.handsFreeEnabled) {
            runtime.voiceDiagnosticsStore.updateServiceState(
                BackgroundVoiceServiceState.STOPPED,
                pausedByUser = false,
                diagnosticEvent = "Voice service stopped."
            )
        }
        super.onDestroy()
    }

    private fun promoteToForegroundSafely(statusText: String, paused: Boolean): Boolean {
        val notification = buildNotification(statusText, paused)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            JarvisVoiceServiceBus.setRunning(true)
            true
        } catch (err: SecurityException) {
            handleForegroundStartBlocked("Foreground microphone permission blocked: ${err.message ?: "SecurityException"}")
            false
        } catch (err: IllegalStateException) {
            handleForegroundStartBlocked("Android restricted background microphone FGS start: ${err.message ?: "IllegalStateException"}")
            false
        }
    }

    private fun handlePermissionMissing() {
        runtime.voiceDiagnosticsStore.updateServiceState(
            BackgroundVoiceServiceState.BLOCKED,
            pausedByUser = false,
            diagnosticEvent = "Stopped: Microphone permission was revoked or not granted."
        )
        runtime.voiceDiagnosticsStore.updateWakeEngineState(
            WakeWordEngineState.UNAVAILABLE,
            "Grant RECORD_AUDIO permission to run background voice."
        )
        JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.STOP_HANDS_FREE_PRESSED)
        stopSafely()
    }

    private fun handleForegroundStartBlocked(reason: String) {
        runtime.voiceDiagnosticsStore.updateServiceState(
            BackgroundVoiceServiceState.BLOCKED,
            pausedByUser = false,
            diagnosticEvent = reason
        )
        JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.SERVICE_TERMINATED)
        stopSafely()
    }

    private fun stopSafely() {
        JarvisVoiceServiceBus.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "J.A.R.V.I.S. Active Voice",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status while background or hands-free microphone listening is explicitly enabled."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String, paused: Boolean): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val talkIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, JarvisVoiceService::class.java).apply {
                action = ACTION_NOTIFICATION_TALK_OR_INTERRUPT
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseOrResumeIntent = PendingIntent.getService(
            this,
            if (paused) 103 else 104,
            Intent(this, JarvisVoiceService::class.java).apply {
                action = if (paused) ACTION_RESUME_LISTENING else ACTION_PAUSE_LISTENING
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, JarvisVoiceService::class.java).apply {
                action = ACTION_STOP_SERVICE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (paused) "J.A.R.V.I.S. Voice (Paused)" else "J.A.R.V.I.S. Voice Active"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Talk Now", talkIntent)
            .addAction(0, if (paused) "Resume" else "Pause", pauseOrResumeIntent)
            .addAction(0, "Stop", stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "jarvis_voice_channel_v1"
        private const val NOTIFICATION_ID = 4001

        const val ACTION_START_SERVICE = "com.jarvis.assistant.voice.START"
        const val ACTION_PAUSE_LISTENING = "com.jarvis.assistant.voice.PAUSE"
        const val ACTION_RESUME_LISTENING = "com.jarvis.assistant.voice.RESUME"
        const val ACTION_STOP_SERVICE = "com.jarvis.assistant.voice.STOP"
        const val ACTION_UPDATE_STATUS = "com.jarvis.assistant.voice.UPDATE_STATUS"
        const val ACTION_NOTIFICATION_TALK_OR_INTERRUPT = "com.jarvis.assistant.voice.TALK_OR_INTERRUPT"
        const val EXTRA_PHASE_LABEL = "phase_label"

        fun start(context: Context, statusLabel: String): Result<Unit> {
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_START_SERVICE
                putExtra(EXTRA_PHASE_LABEL, statusLabel)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun pauseListening(context: Context) {
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_PAUSE_LISTENING
            }
            runCatching { context.startService(intent) }
        }

        fun resumeListening(context: Context) {
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_RESUME_LISTENING
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun updateStatus(context: Context, statusLabel: String) {
            if (!JarvisVoiceServiceBus.isRunning.value) return
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_PHASE_LABEL, statusLabel)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, JarvisVoiceService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            runCatching { context.startService(intent) }
        }
    }
}
