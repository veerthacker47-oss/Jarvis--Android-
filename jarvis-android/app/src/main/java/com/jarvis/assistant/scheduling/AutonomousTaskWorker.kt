package com.jarvis.assistant.scheduling

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * WorkManager worker that safely executes due, queued, waiting, and interrupted
 * autonomous scheduled tasks in the background while honoring Android 16 policies,
 * battery constraints, permissions, and honest task state reporting.
 */
class AutonomousTaskWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val triggerTaskId = inputData.getString(KEY_TASK_ID)
        val scheduler = AutonomousTaskScheduler(applicationContext)
        val repository = AssistantPersistenceRepository(applicationContext)

        // Promote to dataSync foreground worker only when Android + notification permissions permit
        promoteForegroundSafely("Executing autonomous background tasks...")

        return try {
            val coordinator = AutonomousTaskCoordinator.shared(applicationContext)
            coordinator.processDueAndRecoverableTasks(specificTaskId = triggerTaskId)

            val remaining = repository.loadScheduledTasks()
            if (remaining.any { it.status == AutonomousTaskStatus.WAITING_NETWORK }) {
                scheduler.enqueueOnlineRetryWorker()
            }
            Result.success()
        } catch (c: CancellationException) {
            // If Android/WorkManager stopped or preempted the worker, persist INTERRUPTED honestly so nothing stays stuck as RUNNING
            withContext(NonCancellable) {
                val reason = buildStopReasonLabel()
                repository.recoverInterruptedRunningTasks(reason)
                scheduler.enqueuePeriodicRecoveryWorker()
            }
            throw c
        } catch (e: Exception) {
            val errMsg = e.message ?: "Background task worker encountered an error"
            withContext(NonCancellable) {
                if (runAttemptCount >= MAX_RETRIES) {
                    markStuckRunningTasksFailedOrInterrupted(
                        repository = repository,
                        reason = "Stopped after $MAX_RETRIES background retries: $errMsg",
                        markFailed = true
                    )
                } else {
                    repository.recoverInterruptedRunningTasks(
                        "Retry attempt ${runAttemptCount + 1} queued: $errMsg"
                    )
                }
            }
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    private suspend fun promoteForegroundSafely(statusText: String) {
        if (!ReminderNotificationHelper.canPostNotifications(applicationContext)) return
        runCatching {
            val notification = ReminderNotificationHelper.buildWorkerForegroundNotification(
                context = applicationContext,
                statusText = statusText
            )
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ForegroundInfo(
                    WORKER_FOREGROUND_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                ForegroundInfo(WORKER_FOREGROUND_NOTIFICATION_ID, notification)
            }
            setForeground(info)
        }
    }

    private fun buildStopReasonLabel(): String {
        val stopped = isStopped
        return if (stopped) {
            "Stopped/paused by Android background limits — saved checkpoint to resume."
        } else {
            "Interrupted during background execution — saved checkpoint to resume."
        }
    }

    private suspend fun markStuckRunningTasksFailedOrInterrupted(
        repository: AssistantPersistenceRepository,
        reason: String,
        markFailed: Boolean
    ) {
        val now = System.currentTimeMillis()
        for (task in repository.loadScheduledTasks()) {
            if (task.status == AutonomousTaskStatus.RUNNING) {
                repository.upsertScheduledTask(
                    task.copy(
                        status = if (markFailed) AutonomousTaskStatus.FAILED else AutonomousTaskStatus.INTERRUPTED,
                        errorMessage = if (markFailed) reason else task.errorMessage,
                        interruptionReason = reason,
                        retryCount = task.retryCount + 1,
                        actualEndMs = if (markFailed) now else task.actualEndMs,
                        updatedAtMs = now
                    )
                )
            }
        }
    }

    companion object {
        const val KEY_TASK_ID = "key_task_id"
        private const val MAX_RETRIES = 3
        private const val WORKER_FOREGROUND_NOTIFICATION_ID = 4102
    }
}
