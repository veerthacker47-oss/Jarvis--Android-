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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

object JarvisVoiceServiceBus {

    enum class ServiceEvent {
        INTERRUPT_OR_TALK_PRESSED,
        STOP_HANDS_FREE_PRESSED,
        SERVICE_TERMINATED
    }

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _events = MutableSharedFlow<ServiceEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<ServiceEvent> = _events.asSharedFlow()

    internal fun setRunning(running: Boolean) {
        _isRunning.value = running
    }

    internal fun emitEvent(event: ServiceEvent) {
        _events.tryEmit(event)
    }
}

/**
 * Android 16-compatible microphone foreground service for hands-free listening
 * and continuous voice mode when explicitly enabled by the user.
 */
class JarvisVoiceService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.STOP_HANDS_FREE_PRESSED)
                stopSafely()
                return START_NOT_STICKY
            }

            ACTION_NOTIFICATION_TALK_OR_INTERRUPT -> {
                JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.INTERRUPT_OR_TALK_PRESSED)
                return START_STICKY
            }

            ACTION_UPDATE_STATUS -> {
                val label = intent.getStringExtra(EXTRA_PHASE_LABEL) ?: AssistantPhase.IDLE.label
                if (hasMicPermission() && JarvisVoiceServiceBus.isRunning.value) {
                    val manager = getSystemService(NotificationManager::class.java)
                    manager.notify(NOTIFICATION_ID, buildNotification(label))
                }
                return START_STICKY
            }

            else -> {
                if (!hasMicPermission()) {
                    JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.STOP_HANDS_FREE_PRESSED)
                    stopSafely()
                    return START_NOT_STICKY
                }
                val initialPhase = intent?.getStringExtra(EXTRA_PHASE_LABEL) ?: "Hands-free standby"
                return try {
                    val notification = buildNotification(initialPhase)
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
                    START_STICKY
                } catch (_: SecurityException) {
                    JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.STOP_HANDS_FREE_PRESSED)
                    stopSafely()
                    START_NOT_STICKY
                } catch (_: IllegalStateException) {
                    JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.STOP_HANDS_FREE_PRESSED)
                    stopSafely()
                    START_NOT_STICKY
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Respect Android termination cleanly and keep status honest
        JarvisVoiceServiceBus.setRunning(false)
        JarvisVoiceServiceBus.emitEvent(JarvisVoiceServiceBus.ServiceEvent.SERVICE_TERMINATED)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        JarvisVoiceServiceBus.setRunning(false)
        super.onDestroy()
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
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "J.A.R.V.I.S. Active Voice",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status while hands-free microphone listening is explicitly enabled."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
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

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, JarvisVoiceService::class.java).apply {
                action = ACTION_STOP_SERVICE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("J.A.R.V.I.S. Voice Active")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Talk / Interrupt", talkIntent)
            .addAction(0, "Stop Voice", stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "jarvis_voice_channel_v1"
        private const val NOTIFICATION_ID = 4001

        const val ACTION_START_SERVICE = "com.jarvis.assistant.voice.START"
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
