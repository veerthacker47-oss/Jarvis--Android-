package com.jarvis.assistant.scheduling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Restores active AlarmManager reminders, recovers interrupted autonomous tasks, and reschedules
 * due jobs after device reboot, app update, or timezone/clock adjustments.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                handleSystemEvent(
                    action = action,
                    repository = AssistantPersistenceRepository(appContext),
                    scheduler = ReminderScheduler(appContext),
                    taskScheduler = AutonomousTaskScheduler(appContext),
                    timerScheduler = TimerScheduler(appContext)
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED
        )

        internal suspend fun handleSystemEvent(
            action: String,
            repository: AssistantPersistenceRepository,
            scheduler: ReminderScheduler,
            nowMs: Long = System.currentTimeMillis(),
            taskScheduler: AutonomousTaskScheduler? = null,
            timerScheduler: TimerScheduler? = null
        ): RecoverySummary? {
            if (action !in SUPPORTED_ACTIONS) return null
            val summary = scheduler.sweepAndReschedule(repository, nowMs)
            runCatching { scheduler.ensurePeriodicMaintenance() }
            runCatching {
                taskScheduler?.sweepAndRescheduleAfterBootOrRestart(repository, nowMs)
            }
            runCatching {
                timerScheduler?.sweepAndRecoverTimers(repository, nowMs)
            }
            return summary
        }
    }
}
