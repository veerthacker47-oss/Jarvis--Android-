package com.jarvis.assistant.scheduling

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * WorkManager worker that safely processes due, queued, waiting, and interrupted
 * autonomous scheduled tasks in the background while honoring Android 16 policies.
 */
class AutonomousTaskWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val triggerTaskId = inputData.getString(KEY_TASK_ID)
        return try {
            val coordinator = AutonomousTaskCoordinator.shared(applicationContext)
            coordinator.processDueAndRecoverableTasks(specificTaskId = triggerTaskId)
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val KEY_TASK_ID = "key_task_id"
    }
}
