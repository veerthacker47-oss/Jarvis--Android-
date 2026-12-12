package com.jarvis.assistant.scheduling

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.MainActivity
import com.jarvis.assistant.R
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.time.IstTime

object ReminderNotificationHelper {

    const val CHANNEL_ID = "jarvis_reminders_channel_v1"
    const val TASK_CHANNEL_ID = "jarvis_task_reports_channel_v1"
    const val TASK_PROGRESS_CHANNEL_ID = "jarvis_task_progress_channel_v1"

    fun canPostNotifications(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "J.A.R.V.I.S. Reminders",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Scheduled personal reminders and recurring task alerts."
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }
        if (manager.getNotificationChannel(TASK_CHANNEL_ID) == null) {
            val taskChannel = NotificationChannel(
                TASK_CHANNEL_ID,
                "J.A.R.V.I.S. Autonomous Reports",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Completion and status alerts for scheduled and background tasks."
            }
            manager.createNotificationChannel(taskChannel)
        }
        if (manager.getNotificationChannel(TASK_PROGRESS_CHANNEL_ID) == null) {
            val progressChannel = NotificationChannel(
                TASK_PROGRESS_CHANNEL_ID,
                "J.A.R.V.I.S. Background Task Progress",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Live progress while autonomous background tasks are processing."
                setShowBadge(false)
            }
            manager.createNotificationChannel(progressChannel)
        }
    }

    fun showReminderNotification(context: Context, reminder: ReminderEntry): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        val openAppIntent = PendingIntent.getActivity(
            context,
            requestCode(reminder.id, 1),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val completeIntent = PendingIntent.getBroadcast(
            context,
            requestCode(reminder.id, 2),
            Intent(context, ReminderReceiver::class.java).apply {
                action = ReminderReceiver.ACTION_MARK_COMPLETE
                putExtra(ReminderReceiver.EXTRA_REMINDER_ID, reminder.id)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val bodyText = buildString {
            if (reminder.description.isNotBlank()) {
                append(reminder.description)
            } else {
                append(NaturalLanguageReminderParser.formatForDisplay(reminder.scheduledEpochMs, reminder.timezoneId))
            }
            if (reminder.recurrenceRule != RecurrenceRule.NONE) {
                append(" • ${reminder.recurrenceRule.label}")
            }
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(reminder.title)
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Mark Done", completeIntent)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        return runCatching {
            manager.notify(notificationId(reminder.id), notification)
            true
        }.getOrDefault(false)
    }

    fun showTaskCompletedNotification(context: Context, task: ScheduledTask): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        val openAppIntent = PendingIntent.getActivity(
            context,
            requestCode("task-${task.id}", 3),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val completedAt = IstTime.formatClock(task.actualEndMs ?: task.updatedAtMs)
        val body = buildString {
            append("Completed at $completedAt")
            if (task.resultSummary.isNotBlank()) {
                append(" — ${task.resultSummary}")
            }
        }

        val notification = NotificationCompat.Builder(context, TASK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Task Complete: ${task.title}")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        return runCatching {
            manager.notify(40_000 + (task.id.hashCode() and 0x7FFF), notification)
            true
        }.getOrDefault(false)
    }

    fun showTaskProgressNotification(
        context: Context,
        task: ScheduledTask,
        stepDescription: String,
        progressPercent: Int? = null
    ): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        val openAppIntent = PendingIntent.getActivity(
            context,
            requestCode("task-prog-${task.id}", 11),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, TASK_PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Background Task: ${task.title}")
            .setContentText(stepDescription)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${task.assignedAgentName}: $stepDescription"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (progressPercent != null) {
            builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
        } else {
            builder.setProgress(100, 0, true)
        }

        return runCatching {
            manager.notify(taskProgressNotificationId(task.id), builder.build())
            true
        }.getOrDefault(false)
    }

    fun cancelTaskProgressNotification(context: Context, taskId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(taskProgressNotificationId(taskId))
    }

    fun showTaskInterruptedOrFailedNotification(
        context: Context,
        task: ScheduledTask,
        statusLabel: String,
        reason: String
    ): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        val openAppIntent = PendingIntent.getActivity(
            context,
            requestCode("task-err-${task.id}", 12),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, TASK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Task $statusLabel: ${task.title}")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        return runCatching {
            manager.notify(40_000 + (task.id.hashCode() and 0x7FFF), notification)
            true
        }.getOrDefault(false)
    }

    fun buildWorkerForegroundNotification(
        context: Context,
        statusText: String
    ): android.app.Notification {
        ensureChannel(context)
        val openAppIntent = PendingIntent.getActivity(
            context,
            519,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, TASK_PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("J.A.R.V.I.S. Autonomous Background Runner")
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, 0, true)
            .setContentIntent(openAppIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    fun showWhatsAppAwarenessNotification(
        context: Context,
        senderOrGroup: String,
        summary: String,
        autoReplied: Boolean
    ): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        val openAppIntent = PendingIntent.getActivity(
            context,
            requestCode("wa-$senderOrGroup", 5),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (autoReplied) {
            "WhatsApp Auto-Replied: $senderOrGroup"
        } else {
            "WhatsApp Note & Draft: $senderOrGroup"
        }

        val notification = NotificationCompat.Builder(context, TASK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        return runCatching {
            manager.notify(50_000 + (senderOrGroup.hashCode() and 0x7FFF), notification)
            true
        }.getOrDefault(false)
    }

    fun showTimerCompletedNotification(context: Context, timer: com.jarvis.assistant.domain.model.TimerEntry): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        val openAppIntent = PendingIntent.getActivity(
            context,
            requestCode("timer-${timer.id}", 7),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = PendingIntent.getBroadcast(
            context,
            requestCode("timer-${timer.id}", 8),
            Intent(context, TimerReceiver::class.java).apply {
                action = TimerReceiver.ACTION_DISMISS_TIMER
                putExtra(TimerReceiver.EXTRA_TIMER_ID, timer.id)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val durationLabel = formatDurationLabel(timer.durationMs)
        val body = "${timer.label} ($durationLabel) finished at ${IstTime.formatClock(System.currentTimeMillis())}."

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Timer Finished: ${timer.label}")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop / Done", dismissIntent)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        return runCatching {
            manager.notify(timerNotificationId(timer.id), notification)
            true
        }.getOrDefault(false)
    }

    fun cancelTimerNotification(context: Context, timerId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(timerNotificationId(timerId))
    }

    fun showVoiceRebootRecoveryNotification(context: Context, reason: String): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        val openAppIntent = PendingIntent.getActivity(
            context,
            8801,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("jarvis_action", "resume_voice_service")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, TASK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("J.A.R.V.I.S. Ready After Restart")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        return runCatching {
            manager.notify(VOICE_REBOOT_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun showPendingApprovalNotification(
        context: Context,
        request: com.jarvis.assistant.domain.model.SensitiveActionRequest
    ): Boolean {
        if (!canPostNotifications(context)) {
            return false
        }
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        val openAppIntent = PendingIntent.getActivity(
            context,
            requestCode("approval-${request.id}", 19),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("jarvis_action", "review_pending_approval")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val body = "${request.category.label}: ${request.summary}"
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Approval Required (${request.agentName})")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$body\n\nOpen J.A.R.V.I.S. to approve or reject before execution."))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        return runCatching {
            manager.notify(PENDING_APPROVAL_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun cancelPendingApprovalNotification(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(PENDING_APPROVAL_NOTIFICATION_ID)
    }

    private fun formatDurationLabel(durationMs: Long): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(1L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return buildString {
            if (hours > 0) append("${hours}h ")
            if (mins > 0) append("${mins}m ")
            if (secs > 0 || (hours == 0L && mins == 0L)) append("${secs}s")
        }.trim()
    }

    fun cancelNotification(context: Context, reminderId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(notificationId(reminderId))
    }

    private const val VOICE_REBOOT_NOTIFICATION_ID = 4098
    private const val PENDING_APPROVAL_NOTIFICATION_ID = 4099

    private fun notificationId(reminderId: String): Int =
        30_000 + (reminderId.hashCode() and 0x7FFF)

    private fun taskProgressNotificationId(taskId: String): Int =
        45_000 + (taskId.hashCode() and 0x7FFF)

    private fun timerNotificationId(timerId: String): Int =
        60_000 + (timerId.hashCode() and 0x7FFF)

    private fun requestCode(reminderId: String, salt: Int): Int =
        ((reminderId.hashCode() * 31) + salt) and 0x7FFFFFFF
}
