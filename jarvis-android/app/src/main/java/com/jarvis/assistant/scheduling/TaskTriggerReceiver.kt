package com.jarvis.assistant.scheduling

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives scheduled AlarmManager triggers for autonomous tasks, updates Room state
 * if scheduled, and hands off bounded work cleanly to WorkManager without duplicates.
 */
class TaskTriggerReceiver : BroadcastReceiver() {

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
                    scheduler = AutonomousTaskScheduler(appContext)
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_TRIGGER_TASK = "com.jarvis.assistant.scheduling.TRIGGER_AUTONOMOUS_TASK"
        const val EXTRA_TASK_ID = "extra_task_id"

        internal suspend fun handleIntent(
            context: Context,
            intent: Intent,
            repository: AssistantPersistenceRepository,
            scheduler: AutonomousTaskScheduler,
            nowMs: Long = System.currentTimeMillis()
        ) {
            if (intent.action != ACTION_TRIGGER_TASK) return
            val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return
            val task = repository.findScheduledTaskById(taskId) ?: return
            if (task.status.isTerminal || task.status == AutonomousTaskStatus.PAUSED) return

            if (task.status == AutonomousTaskStatus.SCHEDULED) {
                repository.upsertScheduledTask(
                    task.copy(
                        status = AutonomousTaskStatus.PENDING,
                        updatedAtMs = nowMs
                    )
                )
            }
            scheduler.enqueueUniqueSweepWorker(triggerTaskId = taskId)
        }
    }
}
