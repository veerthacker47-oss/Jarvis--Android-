package com.jarvis.assistant.scheduling

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.time.IstTime
import java.util.concurrent.TimeUnit

data class TaskScheduleOutcome(
    val task: ScheduledTask,
    val exactAlarmUsed: Boolean,
    val userNotice: String
)

data class TaskBootRecoverySummary(
    val interruptedRecoveredCount: Int,
    val rescheduledFutureCount: Int,
    val dueReadyCount: Int
)

/**
 * Coordinates AlarmManager timed wakeups and WorkManager unique jobs for persistent
 * autonomous background task execution, network-reconnect wakeups, and reboot recovery.
 */
class AutonomousTaskScheduler(
    private val context: Context
) {
    private val appContext = context.applicationContext

    fun scheduleTask(
        task: ScheduledTask,
        nowMs: Long = System.currentTimeMillis()
    ): TaskScheduleOutcome {
        if (task.status.isTerminal || task.status == AutonomousTaskStatus.PAUSED) {
            cancelTaskSchedule(task.id)
            return TaskScheduleOutcome(task, exactAlarmUsed = false, userNotice = "Task is ${task.status.label}.")
        }

        val delayMs = (task.scheduledStartMs - nowMs).coerceAtLeast(1_000L)
        val triggerAt = nowMs + delayMs
        val alarmManager = appContext.getSystemService(AlarmManager::class.java)
        var exactUsed = false

        if (alarmManager != null) {
            val pi = buildTriggerPendingIntent(task.id)
            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alarmManager.canScheduleExactAlarms()
            } else {
                true
            }
            runCatching {
                if (canExact) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    exactUsed = true
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            }.onFailure {
                runCatching {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            }
        }

        // Register a unique WorkManager timed backup with exponential backoff so Doze/process exit recovers cleanly
        runCatching {
            val data = Data.Builder()
                .putString(AutonomousTaskWorker.KEY_TASK_ID, task.id)
                .build()
            val work = OneTimeWorkRequestBuilder<AutonomousTaskWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .setInputData(data)
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                uniqueTaskWorkName(task.id),
                ExistingWorkPolicy.REPLACE,
                work
            )
        }

        val istFormatted = IstTime.formatShort(task.scheduledStartMs)
        val notice = if (exactUsed) {
            "Exact schedule set for $istFormatted"
        } else {
            "Scheduled for $istFormatted (WorkManager + inexact alarm backup)"
        }
        return TaskScheduleOutcome(task, exactUsed, notice)
    }

    fun enqueueUniqueSweepWorker(triggerTaskId: String? = null) {
        runCatching {
            val builder = OneTimeWorkRequestBuilder<AutonomousTaskWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            if (!triggerTaskId.isNullOrBlank()) {
                builder.setInputData(
                    Data.Builder().putString(AutonomousTaskWorker.KEY_TASK_ID, triggerTaskId).build()
                )
            }
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                SWEEP_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                builder.build()
            )
        }
    }

    /**
     * Enqueues a unique WorkManager job constrained to NetworkType.CONNECTED so even if the
     * app process is terminated while offline, Android wakes J.A.R.V.I.S. when connectivity returns.
     */
    fun enqueueOnlineRetryWorker() {
        runCatching {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val work = OneTimeWorkRequestBuilder<AutonomousTaskWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                SWEEP_ONLINE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                work
            )
        }
    }

    /**
     * Registers periodic WorkManager recovery so interrupted or stranded due tasks recover safely
     * across process kills or aggressive battery management on Android 16.
     */
    fun enqueuePeriodicRecoveryWorker() {
        runCatching {
            val work = PeriodicWorkRequestBuilder<AutonomousTaskWorker>(15L, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                PERIODIC_RECOVERY_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                work
            )
        }
    }

    fun cancelTaskSchedule(taskId: String) {
        val alarmManager = appContext.getSystemService(AlarmManager::class.java)
        if (alarmManager != null) {
            val pi = buildTriggerPendingIntent(taskId)
            alarmManager.cancel(pi)
            pi.cancel()
        }
        runCatching {
            WorkManager.getInstance(appContext).cancelUniqueWork(uniqueTaskWorkName(taskId))
        }
    }

    suspend fun sweepAndRescheduleAfterBootOrRestart(
        repository: AssistantPersistenceRepository,
        nowMs: Long = System.currentTimeMillis()
    ): TaskBootRecoverySummary {
        val recoveredCount = repository.recoverInterruptedRunningTasks(
            reason = "Interrupted by device/app restart at ${IstTime.formatShort(nowMs)} — queued for recovery."
        )

        val all = repository.loadScheduledTasks()
        var rescheduled = 0
        var dueReady = 0
        var waitingNetworkCount = 0

        for (task in all) {
            when (task.status) {
                AutonomousTaskStatus.SCHEDULED -> {
                    if (task.scheduledStartMs <= nowMs) {
                        repository.upsertScheduledTask(
                            task.copy(
                                status = AutonomousTaskStatus.PENDING,
                                updatedAtMs = nowMs
                            )
                        )
                        dueReady++
                    } else {
                        scheduleTask(task, nowMs)
                        rescheduled++
                    }
                }

                AutonomousTaskStatus.WAITING_NETWORK -> {
                    dueReady++
                    waitingNetworkCount++
                }

                AutonomousTaskStatus.PENDING,
                AutonomousTaskStatus.INTERRUPTED,
                AutonomousTaskStatus.WAITING_RESOURCE,
                AutonomousTaskStatus.WAITING_DEPENDENCY -> {
                    dueReady++
                }

                else -> Unit
            }
        }

        if (dueReady > 0) {
            enqueueUniqueSweepWorker()
        }
        if (waitingNetworkCount > 0) {
            enqueueOnlineRetryWorker()
        }
        enqueuePeriodicRecoveryWorker()

        return TaskBootRecoverySummary(
            interruptedRecoveredCount = recoveredCount,
            rescheduledFutureCount = rescheduled,
            dueReadyCount = dueReady
        )
    }

    private fun buildTriggerPendingIntent(taskId: String): PendingIntent {
        val intent = Intent(appContext, TaskTriggerReceiver::class.java).apply {
            action = TaskTriggerReceiver.ACTION_TRIGGER_TASK
            putExtra(TaskTriggerReceiver.EXTRA_TASK_ID, taskId)
        }
        val requestCode = 70_000 + (taskId.hashCode() and 0x7FFF)
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val SWEEP_WORK_NAME = "jarvis_autonomous_task_sweep_v1"
        const val SWEEP_ONLINE_WORK_NAME = "jarvis_autonomous_task_online_sweep_v1"
        const val PERIODIC_RECOVERY_WORK_NAME = "jarvis_autonomous_task_periodic_recovery_v1"
        private fun uniqueTaskWorkName(taskId: String) = "jarvis_autonomous_task_$taskId"
    }
}
