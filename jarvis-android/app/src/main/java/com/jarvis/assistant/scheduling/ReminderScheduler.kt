package com.jarvis.assistant.scheduling

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry
import java.util.concurrent.TimeUnit

data class ScheduleOutcome(
    val reminder: ReminderEntry,
    val exactAlarmUsed: Boolean,
    val notificationPermissionGranted: Boolean,
    val userNotice: String
)

data class RecoverySummary(
    val rescheduledCount: Int,
    val missedCount: Int
)

/**
 * Coordinates AlarmManager scheduling (with honest exact/inexact fallback for Android 12–16)
 * and periodic WorkManager maintenance for missed or recurring reminders.
 */
class ReminderScheduler(
    private val context: Context
) {
    private val appContext = context.applicationContext

    fun scheduleReminder(
        reminder: ReminderEntry,
        nowMs: Long = System.currentTimeMillis()
    ): ScheduleOutcome {
        if (reminder.completed || reminder.cancelled) {
            cancelAlarm(reminder.id)
            return ScheduleOutcome(
                reminder = reminder,
                exactAlarmUsed = false,
                notificationPermissionGranted = ReminderNotificationHelper.canPostNotifications(appContext),
                userNotice = if (reminder.cancelled) "Reminder cancelled." else "Reminder marked complete."
            )
        }

        val triggerAt = reminder.scheduledEpochMs.coerceAtLeast(nowMs + 1_000L)
        val alarmManager = appContext.getSystemService(AlarmManager::class.java)
        val canNotify = ReminderNotificationHelper.canPostNotifications(appContext)

        if (alarmManager == null) {
            val updated = reminder.copy(statusNote = "Saved in database (AlarmManager unavailable on device)")
            return ScheduleOutcome(updated, exactAlarmUsed = false, canNotify, updated.statusNote)
        }

        val pendingIntent = buildTriggerPendingIntent(reminder.id)
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

        var exactUsed = false
        var scheduleError: String? = null
        try {
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
                exactUsed = true
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }
        } catch (se: SecurityException) {
            runCatching {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }.onFailure { err ->
                scheduleError = err.message ?: "OS rejected alarm scheduling"
            }
        } catch (e: Exception) {
            scheduleError = e.message ?: "Alarm scheduling failed"
        }

        val note = when {
            scheduleError != null -> "Saved, but AlarmManager failed: $scheduleError"
            exactUsed && canNotify -> "Exact alarm scheduled (${reminder.recurrenceRule.label})"
            exactUsed && !canNotify -> "Exact alarm scheduled, but notification permission is denied"
            !exactUsed && canNotify -> "Scheduled with OS inexact window (exact alarm permission not granted)"
            else -> "Scheduled inexact; grant Notifications & Alarms permissions for reliable alerts"
        }

        val updated = reminder.copy(
            missed = false,
            statusNote = note
        )
        runCatching { ensurePeriodicMaintenance() }

        return ScheduleOutcome(
            reminder = updated,
            exactAlarmUsed = exactUsed,
            notificationPermissionGranted = canNotify,
            userNotice = note
        )
    }

    fun cancelAlarm(reminderId: String) {
        val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val pendingIntent = buildTriggerPendingIntent(reminderId)
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
        ReminderNotificationHelper.cancelNotification(appContext, reminderId)
    }

    fun ensurePeriodicMaintenance() {
        val workRequest = PeriodicWorkRequestBuilder<ReminderMaintenanceWorker>(6, TimeUnit.HOURS)
            .build()
        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
            MAINTENANCE_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            workRequest
        )
    }

    /**
     * Evaluates all persisted active reminders against [nowMs], flagging overdue non-recurring
     * reminders as missed (never silently discarding them) and rescheduling future or recurring ones.
     */
    suspend fun sweepAndReschedule(
        repository: AssistantPersistenceRepository,
        nowMs: Long = System.currentTimeMillis()
    ): RecoverySummary {
        val active = repository.getActiveReminders()
        var rescheduled = 0
        var missed = 0

        for (reminder in active) {
            val alreadyTriggeredThisWindow = reminder.lastTriggeredMs != null &&
                reminder.lastTriggeredMs >= reminder.scheduledEpochMs
            if (alreadyTriggeredThisWindow && reminder.recurrenceRule == RecurrenceRule.NONE) {
                continue
            }

            if (reminder.scheduledEpochMs < nowMs - MISSED_GRACE_MS) {
                if (reminder.recurrenceRule == RecurrenceRule.NONE) {
                    missed++
                    val formatted = NaturalLanguageReminderParser.formatForDisplay(
                        reminder.scheduledEpochMs,
                        reminder.timezoneId
                    )
                    repository.upsertReminder(
                        reminder.copy(
                            missed = true,
                            statusNote = "Missed (was due $formatted while device was off, force-stopped, or asleep)"
                        )
                    )
                } else {
                    missed++
                    val nextMs = NaturalLanguageReminderParser.computeNextOccurrenceMillis(
                        currentScheduledMs = reminder.scheduledEpochMs,
                        recurrenceRule = reminder.recurrenceRule,
                        recurrenceDayOfWeek = reminder.recurrenceDayOfWeek,
                        timezoneId = reminder.timezoneId,
                        referenceNowMs = nowMs
                    )
                    if (nextMs != null) {
                        val advanced = reminder.copy(
                            scheduledEpochMs = nextMs,
                            missed = true,
                            statusNote = "Previous recurring slot missed; next scheduled for ${
                                NaturalLanguageReminderParser.formatForDisplay(nextMs, reminder.timezoneId)
                            }"
                        )
                        val outcome = scheduleReminder(advanced, nowMs)
                        repository.upsertReminder(outcome.reminder.copy(missed = true, statusNote = advanced.statusNote))
                        rescheduled++
                    }
                }
            } else {
                val outcome = scheduleReminder(reminder, nowMs)
                repository.upsertReminder(outcome.reminder)
                rescheduled++
            }
        }
        return RecoverySummary(rescheduledCount = rescheduled, missedCount = missed)
    }

    private fun buildTriggerPendingIntent(reminderId: String): PendingIntent {
        val intent = Intent(appContext, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_TRIGGER_REMINDER
            putExtra(ReminderReceiver.EXTRA_REMINDER_ID, reminderId)
        }
        val requestCode = (reminderId.hashCode() and 0x7FFFFFFF)
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val MAINTENANCE_WORK_NAME = "jarvis_reminder_maintenance_v1"
        private const val MISSED_GRACE_MS = 60_000L
    }
}
