package com.jarvis.assistant

import android.app.Application
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.scheduling.AutonomousTaskCoordinator
import com.jarvis.assistant.scheduling.AutonomousTaskScheduler
import com.jarvis.assistant.scheduling.ReminderNotificationHelper
import com.jarvis.assistant.scheduling.ReminderScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class JarvisApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        ReminderNotificationHelper.ensureChannel(this)
        runCatching {
            ReminderScheduler(this).ensurePeriodicMaintenance()
        }
        runCatching {
            AutonomousTaskCoordinator.shared(this)
        }
        appScope.launch {
            runCatching {
                val repo = AssistantPersistenceRepository(this@JarvisApplication)
                com.jarvis.assistant.scheduling.TimerScheduler(this@JarvisApplication).sweepAndRecoverTimers(repo)
                val taskScheduler = AutonomousTaskScheduler(this@JarvisApplication)
                taskScheduler.enqueuePeriodicRecoveryWorker()
                taskScheduler.sweepAndRescheduleAfterBootOrRestart(repo)
            }
        }
    }
}
