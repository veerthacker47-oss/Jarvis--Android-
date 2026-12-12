package com.jarvis.assistant.voice

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.data.local.JarvisDatabase
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.AgentTaskCheckpoint
import com.jarvis.assistant.domain.model.BackgroundVoiceServiceState
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.scheduling.BootReceiver
import com.jarvis.assistant.scheduling.ReminderScheduler
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.security.VaultCipher
import com.jarvis.assistant.voice.provider.VoiceProviderRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackgroundVoiceAndUnlockGreetingTest {

    private class TestVaultCipher : VaultCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.reversedArray()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
    }

    private lateinit var app: Application
    private lateinit var tempDir: File
    private lateinit var db: JarvisDatabase
    private lateinit var persistenceRepo: AssistantPersistenceRepository
    private lateinit var diagStore: VoiceRuntimeDiagnosticsStore
    private lateinit var keyVault: EncryptedKeyVault
    private lateinit var voiceRepo: VoiceProviderRepository

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        tempDir = Files.createTempDirectory("jarvis_bg_voice_test").toFile()
        db = Room.inMemoryDatabaseBuilder(app, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        persistenceRepo = AssistantPersistenceRepository(db)
        diagStore = VoiceRuntimeDiagnosticsStore(app)
        keyVault = EncryptedKeyVault(File(tempDir, "keys.enc"), TestVaultCipher())
        voiceRepo = VoiceProviderRepository(
            providersFile = File(tempDir, "voice_providers.json"),
            settingsFile = File(tempDir, "voice_settings.json"),
            keyVault = keyVault
        )
        JarvisVoiceServiceBus.setRunning(false)
    }

    @After
    fun tearDown() {
        JarvisVoiceServiceBus.setRunning(false)
        SecretRedactor.clearRegistered()
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun localPcmRingBufferWrapsCircularlyAndWakeContentionEvaluatorRespectsCallsAndMic() {
        val ring = LocalPcmRingBuffer(capacitySamples = 5)
        ring.write(shortArrayOf(1, 2, 3), 3)
        ring.write(shortArrayOf(4, 5, 6, 7), 4)
        assertEquals(5, ring.size())
        assertArrayEquals(shortArrayOf(3, 4, 5, 6, 7), ring.snapshotRecentSamples())

        ring.clear()
        assertEquals(0, ring.size())
        assertArrayEquals(ShortArray(0), ring.snapshotRecentSamples())

        assertNotNull(
            WakeContentionEvaluator.evaluateContentionReason(
                WakeContentionSnapshot(
                    micPermissionGranted = false,
                    audioMode = AudioManager.MODE_NORMAL,
                    externalRecordingCount = 0,
                    isInteractive = true
                )
            )
        )
        assertTrue(
            WakeContentionEvaluator.evaluateContentionReason(
                WakeContentionSnapshot(
                    micPermissionGranted = true,
                    audioMode = AudioManager.MODE_IN_CALL,
                    externalRecordingCount = 0,
                    isInteractive = true
                )
            )?.contains("call", ignoreCase = true) == true
        )
        assertTrue(
            WakeContentionEvaluator.evaluateContentionReason(
                WakeContentionSnapshot(
                    micPermissionGranted = true,
                    audioMode = AudioManager.MODE_RINGTONE,
                    externalRecordingCount = 0,
                    isInteractive = true
                )
            )?.contains("ringtone", ignoreCase = true) == true
        )
        assertTrue(
            WakeContentionEvaluator.evaluateContentionReason(
                WakeContentionSnapshot(
                    micPermissionGranted = true,
                    audioMode = AudioManager.MODE_NORMAL,
                    externalRecordingCount = 1,
                    isInteractive = true
                )
            )?.contains("microphone", ignoreCase = true) == true
        )
        assertNull(
            WakeContentionEvaluator.evaluateContentionReason(
                WakeContentionSnapshot(
                    micPermissionGranted = true,
                    audioMode = AudioManager.MODE_NORMAL,
                    externalRecordingCount = 0,
                    isInteractive = true
                )
            )
        )
    }

    @Test
    fun jarvisVoiceServiceHandlesStartPauseResumeStopAndPermissionDenial() {
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)

        val startIntent = Intent(app, JarvisVoiceService::class.java).apply {
            action = JarvisVoiceService.ACTION_START_SERVICE
            putExtra(JarvisVoiceService.EXTRA_PHASE_LABEL, "Listening for \"Hey JARVIS\"")
        }
        val controller = Robolectric.buildService(JarvisVoiceService::class.java, startIntent).create()
        controller.startCommand(0, 1)

        assertTrue(JarvisVoiceServiceBus.isRunning.value)
        assertEquals(BackgroundVoiceServiceState.RUNNING, diagStore.current().serviceState)
        assertFalse(diagStore.isPausedByUser())

        val pauseIntent = Intent(app, JarvisVoiceService::class.java).apply {
            action = JarvisVoiceService.ACTION_PAUSE_LISTENING
        }
        controller.withIntent(pauseIntent).startCommand(0, 2)
        assertEquals(BackgroundVoiceServiceState.PAUSED, diagStore.current().serviceState)
        assertTrue(diagStore.isPausedByUser())

        val resumeIntent = Intent(app, JarvisVoiceService::class.java).apply {
            action = JarvisVoiceService.ACTION_RESUME_LISTENING
        }
        controller.withIntent(resumeIntent).startCommand(0, 3)
        assertEquals(BackgroundVoiceServiceState.RUNNING, diagStore.current().serviceState)
        assertFalse(diagStore.isPausedByUser())

        val stopIntent = Intent(app, JarvisVoiceService::class.java).apply {
            action = JarvisVoiceService.ACTION_STOP_SERVICE
        }
        controller.withIntent(stopIntent).startCommand(0, 4)
        assertFalse(JarvisVoiceServiceBus.isRunning.value)
        assertEquals(BackgroundVoiceServiceState.STOPPED, diagStore.current().serviceState)

        // Revoked RECORD_AUDIO permission must fail honestly as BLOCKED
        shadowApp.denyPermissions(Manifest.permission.RECORD_AUDIO)
        val blockedController = Robolectric.buildService(JarvisVoiceService::class.java, startIntent).create()
        blockedController.startCommand(0, 5)
        assertFalse(JarvisVoiceServiceBus.isRunning.value)
        assertEquals(BackgroundVoiceServiceState.BLOCKED, diagStore.current().serviceState)
    }

    @Test
    fun unlockGreetingEnforcesDedupCooldownSuppressionAndPrivacyRedaction() = runBlocking {
        var nowElapsed = 10_000L
        var nowWall = 1_750_000_000_000L
        var settings = VoiceSettingsUi(
            unlockGreetingEnabled = false,
            unlockGreetingText = "Welcome back, Veer.",
            unlockGreetingCooldownMinutes = 15
        )
        var env = UnlockEnvironmentSnapshot(
            deviceLocked = false,
            ringerMode = AudioManager.RINGER_MODE_NORMAL,
            interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
            audioMode = AudioManager.MODE_NORMAL,
            musicActive = false,
            otherAudioPlaybackActive = false
        )
        val spokenLog = mutableListOf<String>()
        val manager = UnlockGreetingManager(
            context = app,
            diagnosticsStore = diagStore,
            settingsProvider = { settings },
            environmentInspector = { env },
            speakerOverride = UnlockGreetingSpeaker { text, _ ->
                spokenLog += text
                true
            },
            elapsedClockMs = { nowElapsed },
            wallClockMs = { nowWall }
        )

        // 1. Disabled -> skipped
        assertTrue(manager.handleUnlockEvent() is UnlockGreetingOutcome.Skipped)
        assertEquals(0, spokenLog.size)

        // 2. Enabled + clean unlock -> speaks once
        settings = settings.copy(unlockGreetingEnabled = true)
        val first = manager.handleUnlockEvent()
        assertTrue(first is UnlockGreetingOutcome.Spoken)
        assertEquals(listOf("Welcome back, Veer."), spokenLog)

        // 3. Duplicate broadcast within 5s -> suppressed
        nowElapsed += 2_000L
        nowWall += 2_000L
        val dup = manager.handleUnlockEvent()
        assertTrue(dup is UnlockGreetingOutcome.Skipped)
        assertTrue((dup as UnlockGreetingOutcome.Skipped).reason.contains("Duplicate", ignoreCase = true))

        // 4. Past duplicate window, within 15m cooldown -> skipped
        nowElapsed += 20_000L
        nowWall += 120_000L
        val cooling = manager.handleUnlockEvent()
        assertTrue(cooling is UnlockGreetingOutcome.Skipped)
        assertTrue((cooling as UnlockGreetingOutcome.Skipped).reason.contains("Cooldown", ignoreCase = true))

        // 5. Past cooldown, suppressed cleanly in Silent / Vibrate / DND / Call / Music / Locked
        nowWall += 20 * 60_000L
        nowElapsed += 20 * 60_000L

        env = env.copy(deviceLocked = true)
        assertTrue(manager.handleUnlockEvent() is UnlockGreetingOutcome.Skipped)

        env = env.copy(deviceLocked = false, ringerMode = AudioManager.RINGER_MODE_SILENT)
        assertTrue(manager.handleUnlockEvent() is UnlockGreetingOutcome.Skipped)

        env = env.copy(ringerMode = AudioManager.RINGER_MODE_VIBRATE)
        assertTrue(manager.handleUnlockEvent() is UnlockGreetingOutcome.Skipped)

        env = env.copy(ringerMode = AudioManager.RINGER_MODE_NORMAL, interruptionFilter = NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        assertTrue(manager.handleUnlockEvent() is UnlockGreetingOutcome.Skipped)

        env = env.copy(interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL, audioMode = AudioManager.MODE_IN_CALL)
        assertTrue(manager.handleUnlockEvent() is UnlockGreetingOutcome.Skipped)

        env = env.copy(audioMode = AudioManager.MODE_NORMAL, musicActive = true)
        assertTrue(manager.handleUnlockEvent() is UnlockGreetingOutcome.Skipped)

        // 6. Unsafe / notification token greeting sanitizes safely to default neutral string
        env = env.copy(musicActive = false)
        settings = settings.copy(unlockGreetingText = "Unread messages: {notification} OTP sk-1234567890abcdef1234")
        val safeOutcome = manager.handleUnlockEvent()
        assertTrue(safeOutcome is UnlockGreetingOutcome.Spoken)
        assertEquals(VoiceSettingsUi.DEFAULT_UNLOCK_GREETING, (safeOutcome as UnlockGreetingOutcome.Spoken).spokenText)
        assertEquals(2, spokenLog.size)
    }

    @Test
    fun bootReceiverRecoversRoomV6CheckpointsWithApprovalsIntactAndReportsBlockedBootFgs() = runBlocking {
        val now = 1_750_000_000_000L
        val runningWithApproval = AgentTaskCheckpoint(
            taskId = "cp-approval",
            goal = "Send status update to Vivek",
            currentStepIndex = 2,
            pendingApprovalJson = """{"id":"req-1","category":"SEND_MESSAGE","summary":"Confirm WhatsApp message"}""",
            status = AgentRunStatus.RUNNING,
            sequenceCounter = 3,
            updatedAtMs = now - 60_000L
        )
        val runningPlain = AgentTaskCheckpoint(
            taskId = "cp-plain",
            goal = "Research latest Kotlin release notes",
            currentStepIndex = 1,
            pendingApprovalJson = null,
            status = AgentRunStatus.RUNNING,
            sequenceCounter = 2,
            updatedAtMs = now - 30_000L
        )
        persistenceRepo.saveAgentCheckpoint(runningWithApproval)
        persistenceRepo.saveAgentCheckpoint(runningPlain)

        BootReceiver.handleSystemEvent(
            action = Intent.ACTION_BOOT_COMPLETED,
            repository = persistenceRepo,
            scheduler = ReminderScheduler(app),
            nowMs = now
        )

        val recoveredApproval = persistenceRepo.loadAgentCheckpoint("cp-approval")!!
        assertEquals(AgentRunStatus.INTERRUPTED, recoveredApproval.status)
        assertFalse("INTERRUPTED checkpoint must remain non-terminal so it can resume", recoveredApproval.status.isTerminal)
        assertNotNull("Pending approval JSON must remain intact across reboot!", recoveredApproval.pendingApprovalJson)
        assertTrue(recoveredApproval.pendingApprovalJson!!.contains("SEND_MESSAGE"))
        assertEquals(3, recoveredApproval.sequenceCounter)

        val recoveredPlain = persistenceRepo.loadAgentCheckpoint("cp-plain")!!
        assertEquals(AgentRunStatus.INTERRUPTED, recoveredPlain.status)
        assertFalse(recoveredPlain.status.isTerminal)

        val resumableIds = persistenceRepo.loadResumableAgentCheckpoints().map { it.taskId }.toSet()
        assertTrue(resumableIds.contains("cp-approval"))
        assertTrue(resumableIds.contains("cp-plain"))

        // Verify Android 16 boot FGS block handling posts actionable recovery notice
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO)
        val notificationsPosted = mutableListOf<String>()
        BootReceiver.handleVoiceRecoveryAfterBoot(
            context = app,
            settings = VoiceSettingsUi(backgroundAssistantEnabled = true, wakeWordEnabled = true),
            diagnosticsStore = diagStore,
            startServiceAttempt = { Result.failure(IllegalStateException("FGS start not allowed from BOOT_COMPLETED")) },
            notifyUser = { msg -> notificationsPosted += msg }
        )

        assertEquals(BackgroundVoiceServiceState.BLOCKED, diagStore.current().serviceState)
        assertNotNull(diagStore.current().rebootRecoveryNotice)
        assertEquals(1, notificationsPosted.size)
        assertTrue(notificationsPosted.single().contains("Android 16", ignoreCase = true))
    }

    @Test
    fun voiceProviderRepositoryPersistsBackgroundAndUnlockSettingsWithSecretRedaction() {
        val rawSecret = "sk-live-secret-should-be-redacted-123456"
        val updated = voiceRepo.updateVoiceSettings {
            it.copy(
                backgroundAssistantEnabled = true,
                wakeWordEnabled = true,
                wakePhrase = "Hey JARVIS",
                unlockGreetingEnabled = true,
                unlockGreetingText = "Ready sir ($rawSecret)",
                unlockGreetingCooldownMinutes = 30
            )
        }
        assertFalse(updated.unlockGreetingText.contains(rawSecret))

        val reloadedRepo = VoiceProviderRepository(
            providersFile = File(tempDir, "voice_providers.json"),
            settingsFile = File(tempDir, "voice_settings.json"),
            keyVault = keyVault
        )
        val reloaded = reloadedRepo.snapshotSettings()
        assertTrue(reloaded.backgroundAssistantEnabled)
        assertTrue(reloaded.wakeWordEnabled)
        assertTrue(reloaded.unlockGreetingEnabled)
        assertEquals(30, reloaded.unlockGreetingCooldownMinutes)
        assertFalse(reloaded.unlockGreetingText.contains(rawSecret))
    }
}
