package com.jarvis.assistant.scheduling

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.jarvis.assistant.data.local.AssistantPersistenceRepository

/**
 * Deferrable battery-conscious periodic WorkManager task verifying active reminder integrity,
 * advancing recurring reminders, and surfacing missed reminders honestly.
 */
class ReminderMaintenanceWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            val repository = AssistantPersistenceRepository(applicationContext)
            val scheduler = ReminderScheduler(applicationContext)
            scheduler.sweepAndReschedule(repository)
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
