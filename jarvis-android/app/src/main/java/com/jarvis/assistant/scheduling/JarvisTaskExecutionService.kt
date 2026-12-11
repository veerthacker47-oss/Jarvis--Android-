package com.jarvis.assistant.scheduling

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object JarvisTaskServiceState {
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    internal fun setRunning(value: Boolean) {
        _running.value = value
    }
}

/**
 * Android 16-compatible dataSync foreground service displaying transparent active task
 * status while autonomous scheduled tasks are executing in the background.
 */
class JarvisTaskExecutionService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSafely()
                return START_NOT_STICKY
            }

            ACTION_UPDATE -> {
                val summary = intent.getStringExtra(EXTRA_STATUS_TEXT) ?: "Executing scheduled task..."
                if (JarvisTaskServiceState.running.value && ReminderNotificationHelper.canPostNotifications(this)) {
                    val manager = getSystemService(NotificationManager::class.java)
                    manager?.notify(NOTIFICATION_ID, buildNotification(summary))
                }
                return START_NOT_STICKY
            }

            else -> {
                val summary = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: "Autonomous task runner active"
                return try {
                    val notification = buildNotification(summary)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                    JarvisTaskServiceState.setRunning(true)
                    START_STICKY
                } catch (_: SecurityException) {
                    stopSafely()
                    START_NOT_STICKY
                } catch (_: IllegalStateException) {
                    // Handles ForegroundServiceStartNotAllowedException on Android 12-16 cleanly
                    stopSafely()
                    START_NOT_STICKY
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Hand off safely to WorkManager unique worker so closing UI/Recents never kills eligible tasks
        runCatching {
            AutonomousTaskScheduler(applicationContext).enqueueUniqueSweepWorker()
        }
        JarvisTaskServiceState.setRunning(false)
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        JarvisTaskServiceState.setRunning(false)
        super.onDestroy()
    }

    private fun stopSafely() {
        JarvisTaskServiceState.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "J.A.R.V.I.S. Autonomous Tasks",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active status while autonomous scheduled tasks are running."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            510,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            511,
            Intent(this, JarvisTaskExecutionService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("J.A.R.V.I.S. Autonomous Runner")
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop Runner", stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "jarvis_autonomous_tasks_fgs_v1"
        private const val NOTIFICATION_ID = 4101

        const val ACTION_START = "com.jarvis.assistant.tasks.START_FGS"
        const val ACTION_UPDATE = "com.jarvis.assistant.tasks.UPDATE_FGS"
        const val ACTION_STOP = "com.jarvis.assistant.tasks.STOP_FGS"
        const val EXTRA_STATUS_TEXT = "extra_status_text"

        fun start(context: Context, statusText: String): Result<Unit> {
            val intent = Intent(context, JarvisTaskExecutionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            return runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun update(context: Context, statusText: String) {
            if (!JarvisTaskServiceState.running.value) return
            val intent = Intent(context, JarvisTaskExecutionService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            if (!JarvisTaskServiceState.running.value) return
            val intent = Intent(context, JarvisTaskExecutionService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
