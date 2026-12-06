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
                description = "Completion updates for scheduled autonomous tasks."
            }
            manager.createNotificationChannel(taskChannel)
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

    fun cancelNotification(context: Context, reminderId: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel(notificationId(reminderId))
    }

    private fun notificationId(reminderId: String): Int =
        30_000 + (reminderId.hashCode() and 0x7FFF)

    private fun requestCode(reminderId: String, salt: Int): Int =
        ((reminderId.hashCode() * 31) + salt) and 0x7FFFFFFF
}
