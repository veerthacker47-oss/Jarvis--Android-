package com.jarvis.assistant.scheduling

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.BackgroundVoiceServiceState
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.runtime.JarvisRuntimeContainer
import com.jarvis.assistant.time.IstTime
import com.jarvis.assistant.voice.JarvisVoiceService
import com.jarvis.assistant.voice.VoiceRuntimeDiagnosticsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Restores active AlarmManager reminders, recovers interrupted autonomous tasks & Room v6
 * agent checkpoints (strictly preserving pending approvals), and handles honest Android 16
 * background voice recovery after device reboot, app update, or timezone/clock changes.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val runtime = JarvisRuntimeContainer.getInstance(appContext)
                handleSystemEvent(
                    action = action,
                    repository = runtime.persistenceRepo,
                    scheduler = runtime.reminderScheduler,
                    taskScheduler = runtime.taskScheduler,
                    timerScheduler = runtime.timerScheduler
                )
                if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    handleVoiceRecoveryAfterBoot(
                        context = appContext,
                        settings = runtime.voiceProviderRepository.snapshotSettings(),
                        diagnosticsStore = runtime.voiceDiagnosticsStore
                    )
                }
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
            runCatching {
                repository.recoverInterruptedAgentCheckpointsAfterRestart(
                    reason = "Interrupted by device restart or update at ${IstTime.formatShort(nowMs)}",
                    nowMs = nowMs
                )
            }
            return summary
        }

        internal fun handleVoiceRecoveryAfterBoot(
            context: Context,
            settings: VoiceSettingsUi,
            diagnosticsStore: VoiceRuntimeDiagnosticsStore,
            startServiceAttempt: (String) -> Result<Unit> = { label -> JarvisVoiceService.start(context, label) },
            notifyUser: (String) -> Unit = { msg ->
                ReminderNotificationHelper.showVoiceRebootRecoveryNotification(context, msg)
            }
        ) {
            diagnosticsStore.refreshEnvironment()
            val persistentWanted = settings.backgroundAssistantEnabled || settings.handsFreeEnabled
            if (!persistentWanted) {
                diagnosticsStore.updateServiceState(
                    BackgroundVoiceServiceState.STOPPED,
                    pausedByUser = false,
                    diagnosticEvent = "Reboot recovery complete (background voice disabled)."
                )
                return
            }

            val micGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!micGranted) {
                val msg = "Device restarted — Microphone permission is required before background voice can resume."
                diagnosticsStore.updateServiceState(
                    BackgroundVoiceServiceState.BLOCKED,
                    pausedByUser = false,
                    diagnosticEvent = msg
                )
                diagnosticsStore.setRebootRecoveryNotice(msg)
                notifyUser(msg)
                return
            }

            val label = if (settings.wakeWordEnabled || settings.handsFreeEnabled) {
                "Listening for \"${settings.wakePhrase}\""
            } else {
                "Standby — tap Talk Now to speak"
            }

            // Android 14/15/16 strictly restricts starting `microphone` foreground services directly from
            // BOOT_COMPLETED without system/exempt state. Try cleanly and fail gracefully with explicit notice.
            val startResult = startServiceAttempt(label)
            if (startResult.isSuccess) {
                diagnosticsStore.updateServiceState(
                    BackgroundVoiceServiceState.RUNNING,
                    pausedByUser = false,
                    diagnosticEvent = "Background voice service restored after restart."
                )
                diagnosticsStore.setRebootRecoveryNotice(null)
            } else {
                val reason = "Device restarted — Android 16 blocks automatic microphone FGS from boot. Tap notification or open J.A.R.V.I.S. to resume voice."
                diagnosticsStore.updateServiceState(
                    BackgroundVoiceServiceState.BLOCKED,
                    pausedByUser = false,
                    diagnosticEvent = reason
                )
                diagnosticsStore.setRebootRecoveryNotice(reason)
                notifyUser(reason)
            }
        }
    }
}
