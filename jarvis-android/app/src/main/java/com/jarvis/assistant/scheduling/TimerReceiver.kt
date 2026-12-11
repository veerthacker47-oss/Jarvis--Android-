package com.jarvis.assistant.scheduling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.time.IstTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives AlarmManager countdown timer expiration broadcasts and notification Stop/Done actions.
 */
class TimerReceiver : BroadcastReceiver() {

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
                    scheduler = TimerScheduler(appContext)
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_TRIGGER_TIMER = "com.jarvis.assistant.scheduling.TRIGGER_TIMER"
        const val ACTION_DISMISS_TIMER = "com.jarvis.assistant.scheduling.DISMISS_TIMER"
        const val EXTRA_TIMER_ID = "extra_timer_id"

        internal suspend fun handleIntent(
            context: Context,
            intent: Intent,
            repository: AssistantPersistenceRepository,
            scheduler: TimerScheduler,
            nowMs: Long = System.currentTimeMillis()
        ) {
            val timerId = intent.getStringExtra(EXTRA_TIMER_ID) ?: return
            val timer = repository.findTimerById(timerId) ?: return

            when (intent.action) {
                ACTION_DISMISS_TIMER -> {
                    scheduler.cancelTimerAlarm(timerId)
                    repository.upsertTimer(
                        timer.copy(
                            completed = true,
                            statusNote = "Dismissed at ${IstTime.formatClock(nowMs)}"
                        )
                    )
                }

                ACTION_TRIGGER_TIMER -> {
                    if (timer.completed || timer.cancelled) {
                        scheduler.cancelTimerAlarm(timerId)
                        return
                    }
                    val notified = ReminderNotificationHelper.showTimerCompletedNotification(context, timer)
                    val note = if (notified) {
                        "Finished & notified at ${IstTime.formatClock(nowMs)}"
                    } else {
                        "Finished at ${IstTime.formatClock(nowMs)} (notification permission denied)"
                    }
                    repository.upsertTimer(
                        timer.copy(
                            completed = true,
                            statusNote = note
                        )
                    )
                }
            }
        }
    }
}
