package com.jarvis.assistant.scheduling

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.time.IstTime

data class TimerScheduleOutcome(
    val timer: TimerEntry,
    val exactAlarmUsed: Boolean,
    val userNotice: String
)

/**
 * Schedules real Android countdown timers using AlarmManager (exact when permitted,
 * with honest inexact fallback) and recovers active timers after restarts or reboots.
 */
class TimerScheduler(
    private val context: Context
) {
    private val appContext = context.applicationContext

    fun scheduleTimer(
        timer: TimerEntry,
        nowMs: Long = System.currentTimeMillis()
    ): TimerScheduleOutcome {
        if (timer.completed || timer.cancelled) {
            cancelTimerAlarm(timer.id)
            return TimerScheduleOutcome(
                timer = timer,
                exactAlarmUsed = false,
                userNotice = if (timer.cancelled) "Timer cancelled." else "Timer completed."
            )
        }

        val triggerAt = timer.targetEpochMs.coerceAtLeast(nowMs + 1_000L)
        val alarmManager = appContext.getSystemService(AlarmManager::class.java)
        val canNotify = ReminderNotificationHelper.canPostNotifications(appContext)
        if (alarmManager == null) {
            val saved = timer.copy(statusNote = "Saved locally (AlarmManager unavailable)")
            return TimerScheduleOutcome(saved, exactAlarmUsed = false, userNotice = saved.statusNote)
        }

        val pendingIntent = buildTriggerPendingIntent(timer.id)
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

        var exactUsed = false
        var errorNote: String? = null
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
                errorNote = err.message ?: "OS rejected timer alarm"
            }
        } catch (e: Exception) {
            errorNote = e.message ?: "Timer scheduling failed"
        }

        val endsAt = IstTime.formatClock(triggerAt)
        val note = when {
            errorNote != null -> "Saved, but AlarmManager failed: $errorNote"
            exactUsed && canNotify -> "Running until $endsAt (exact alarm)"
            exactUsed && !canNotify -> "Exact timer running until $endsAt, but notification permission is denied"
            !exactUsed && canNotify -> "Running until $endsAt (inexact OS window; grant Exact Alarms for precision)"
            else -> "Running until $endsAt (grant Notifications & Exact Alarms for reliable alerts)"
        }
        val updated = timer.copy(statusNote = note)
        return TimerScheduleOutcome(updated, exactUsed, note)
    }

    fun cancelTimerAlarm(timerId: String) {
        val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val pendingIntent = buildTriggerPendingIntent(timerId)
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
        ReminderNotificationHelper.cancelTimerNotification(appContext, timerId)
    }

    suspend fun sweepAndRecoverTimers(
        repository: AssistantPersistenceRepository,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val active = repository.getActiveTimers()
        for (timer in active) {
            if (timer.targetEpochMs <= nowMs) {
                ReminderNotificationHelper.showTimerCompletedNotification(appContext, timer)
                repository.upsertTimer(
                    timer.copy(
                        completed = true,
                        statusNote = "Finished at ${IstTime.formatClock(timer.targetEpochMs)} (notified on recovery)"
                    )
                )
            } else {
                val outcome = scheduleTimer(timer, nowMs)
                repository.upsertTimer(outcome.timer)
            }
        }
    }

    private fun buildTriggerPendingIntent(timerId: String): PendingIntent {
        val intent = Intent(appContext, TimerReceiver::class.java).apply {
            action = TimerReceiver.ACTION_TRIGGER_TIMER
            putExtra(TimerReceiver.EXTRA_TIMER_ID, timerId)
        }
        val requestCode = (("timer-$timerId").hashCode() and 0x7FFFFFFF)
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
