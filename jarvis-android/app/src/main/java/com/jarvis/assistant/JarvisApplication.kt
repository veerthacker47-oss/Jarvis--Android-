package com.jarvis.assistant

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.jarvis.assistant.runtime.JarvisRuntimeContainer
import com.jarvis.assistant.scheduling.ReminderNotificationHelper
import com.jarvis.assistant.time.IstTime
import com.jarvis.assistant.voice.UnlockGreetingReceiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class JarvisApplication : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var unlockReceiver: UnlockGreetingReceiver? = null

    override fun onCreate() {
        super.onCreate()
        ReminderNotificationHelper.ensureChannel(this)

        // Initialize unified headless runtime container shared across UI, service, and receivers
        val runtime = JarvisRuntimeContainer.getInstance(this)
        registerDynamicUnlockReceiver()

        runCatching {
            runtime.reminderScheduler.ensurePeriodicMaintenance()
        }
        runCatching {
            runtime.taskCoordinator
        }
        appScope.launch {
            runCatching {
                val repo = runtime.persistenceRepo
                runtime.timerScheduler.sweepAndRecoverTimers(repo)
                runtime.taskScheduler.enqueuePeriodicRecoveryWorker()
                runtime.taskScheduler.sweepAndRescheduleAfterBootOrRestart(repo)
                repo.recoverInterruptedAgentCheckpointsAfterRestart(
                    reason = "Interrupted by previous process termination at ${IstTime.formatShort(System.currentTimeMillis())}"
                )
            }
        }
    }

    private fun registerDynamicUnlockReceiver() {
        if (unlockReceiver != null) return
        val receiver = UnlockGreetingReceiver()
        unlockReceiver = receiver
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
        runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }
}
