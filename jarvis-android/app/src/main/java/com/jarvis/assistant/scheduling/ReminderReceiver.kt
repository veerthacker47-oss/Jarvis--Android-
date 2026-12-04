package com.jarvis.assistant.scheduling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.RecurrenceRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives AlarmManager reminder triggers and notification quick-complete actions.
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                handleIntent(
                    context = appContext,
                    intent = intent,
                    repository = AssistantPersistenceRepository(appContext),
                    scheduler = ReminderScheduler(appContext)
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_TRIGGER_REMINDER = "com.jarvis.assistant.scheduling.TRIGGER_REMINDER"
        const val ACTION_MARK_COMPLETE = "com.jarvis.assistant.scheduling.COMPLETE_REMINDER"
        const val EXTRA_REMINDER_ID = "extra_reminder_id"

        internal suspend fun handleIntent(
            context: Context,
            intent: Intent,
            repository: AssistantPersistenceRepository,
            scheduler: ReminderScheduler,
            nowMs: Long = System.currentTimeMillis()
        ) {
            val reminderId = intent.getStringExtra(EXTRA_REMINDER_ID) ?: return
            val reminder = repository.findReminderById(reminderId) ?: return

            when (intent.action) {
                ACTION_MARK_COMPLETE -> {
                    scheduler.cancelAlarm(reminderId)
                    repository.upsertReminder(
                        reminder.copy(
                            completed = true,
                            missed = false,
                            statusNote = "Completed from notification"
                        )
                    )
                }

                ACTION_TRIGGER_REMINDER -> {
                    if (reminder.completed || reminder.cancelled) {
                        scheduler.cancelAlarm(reminderId)
                        return
                    }

                    val notified = ReminderNotificationHelper.showReminderNotification(context, reminder)

                    if (reminder.recurrenceRule == RecurrenceRule.NONE) {
                        val note = if (notified) {
                            "Triggered & notified"
                        } else {
                            "Triggered, but notification permission was denied"
                        }
                        repository.upsertReminder(
                            reminder.copy(
                                lastTriggeredMs = nowMs,
                                missed = false,
                                statusNote = note
                            )
                        )
                    } else {
                        val nextMs = NaturalLanguageReminderParser.computeNextOccurrenceMillis(
                            currentScheduledMs = reminder.scheduledEpochMs,
                            recurrenceRule = reminder.recurrenceRule,
                            recurrenceDayOfWeek = reminder.recurrenceDayOfWeek,
                            timezoneId = reminder.timezoneId,
                            referenceNowMs = nowMs
                        )
                        if (nextMs != null) {
                            val nextReminder = reminder.copy(
                                scheduledEpochMs = nextMs,
                                lastTriggeredMs = nowMs,
                                missed = false
                            )
                            val outcome = scheduler.scheduleReminder(nextReminder, nowMs)
                            val statusPrefix = if (notified) "Notified; next" else "Triggered (notifications denied); next"
                            val formattedNext = NaturalLanguageReminderParser.formatForDisplay(nextMs, reminder.timezoneId)
                            repository.upsertReminder(
                                outcome.reminder.copy(
                                    lastTriggeredMs = nowMs,
                                    statusNote = "$statusPrefix: $formattedNext"
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}
