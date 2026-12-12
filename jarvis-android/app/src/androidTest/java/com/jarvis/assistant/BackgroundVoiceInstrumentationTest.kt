package com.jarvis.assistant

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.data.local.JarvisDatabase
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.AgentTaskCheckpoint
import com.jarvis.assistant.domain.model.BackgroundVoiceServiceState
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.voice.LocalPcmRingBuffer
import com.jarvis.assistant.voice.UnlockEnvironmentSnapshot
import com.jarvis.assistant.voice.UnlockGreetingManager
import com.jarvis.assistant.voice.UnlockGreetingOutcome
import com.jarvis.assistant.voice.UnlockGreetingSpeaker
import com.jarvis.assistant.voice.VoiceRuntimeDiagnosticsStore
import com.jarvis.assistant.voice.WakeContentionEvaluator
import com.jarvis.assistant.voice.WakeContentionSnapshot
import com.jarvis.assistant.voice.WakePhraseMatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackgroundVoiceInstrumentationTest {

    private lateinit var context: Context
    private lateinit var db: JarvisDatabase
    private lateinit var repository: AssistantPersistenceRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = AssistantPersistenceRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun roomV6CheckpointRecoveryPreservesPendingApprovalOnRestart() = runBlocking {
        val cp = AgentTaskCheckpoint(
            taskId = "inst-cp-1",
            goal = "Draft WhatsApp message with approval gate",
            currentStepIndex = 1,
            pendingApprovalJson = """{"id":"app-1","category":"SEND_MESSAGE"}""",
            status = AgentRunStatus.RUNNING,
            sequenceCounter = 2,
            updatedAtMs = System.currentTimeMillis()
        )
        repository.saveAgentCheckpoint(cp)

        val transitioned = repository.recoverInterruptedAgentCheckpointsAfterRestart("App process restart")
        assertEquals(1, transitioned)

        val loaded = repository.loadAgentCheckpoint("inst-cp-1")!!
        assertEquals(AgentRunStatus.INTERRUPTED, loaded.status)
        assertNotNull(loaded.pendingApprovalJson)
        assertTrue(loaded.pendingApprovalJson!!.contains("SEND_MESSAGE"))
    }

    @Test
    fun diagnosticsStoreAndUnlockGreetingEnforceDndAndCooldownOnDevice() = runBlocking {
        val diag = VoiceRuntimeDiagnosticsStore(context)
        diag.updateServiceState(BackgroundVoiceServiceState.RUNNING, pausedByUser = false, diagnosticEvent = "Instrumentation test")
        assertEquals(BackgroundVoiceServiceState.RUNNING, diag.current().serviceState)

        var elapsed = 50_000L
        var wall = 1_760_000_000_000L
        val settings = VoiceSettingsUi(
            unlockGreetingEnabled = true,
            unlockGreetingText = "Welcome back.",
            unlockGreetingCooldownMinutes = 10
        )
        var env = UnlockEnvironmentSnapshot(
            deviceLocked = false,
            ringerMode = AudioManager.RINGER_MODE_NORMAL,
            interruptionFilter = NotificationManager.INTERRUPTION_FILTER_ALL,
            audioMode = AudioManager.MODE_NORMAL,
            musicActive = false,
            otherAudioPlaybackActive = false
        )
        val manager = UnlockGreetingManager(
            context = context,
            diagnosticsStore = diag,
            settingsProvider = { settings },
            environmentInspector = { env },
            speakerOverride = UnlockGreetingSpeaker { _, _ -> true },
            elapsedClockMs = { elapsed },
            wallClockMs = { wall }
        )

        assertTrue(manager.handleUnlockEvent("INST_TEST") is UnlockGreetingOutcome.Spoken)
        elapsed += 10_000L
        wall += 20 * 60_000L
        env = env.copy(interruptionFilter = NotificationManager.INTERRUPTION_FILTER_NONE)
        assertTrue(manager.handleUnlockEvent("INST_TEST") is UnlockGreetingOutcome.Skipped)
    }

    @Test
    fun wakeMatcherAndLocalRingBufferOperateCleanly() {
        val match = WakePhraseMatcher.match("Hey J.A.R.V.I.S. open calendar", "Hey JARVIS")
        assertTrue(match.matched)
        assertEquals("open calendar", match.extractedCommand)

        val ring = LocalPcmRingBuffer(capacitySamples = 4)
        ring.write(shortArrayOf(10, 20, 30, 40, 50), 5)
        assertEquals(4, ring.size())

        val contention = WakeContentionEvaluator.evaluateContentionReason(
            WakeContentionSnapshot(
                micPermissionGranted = true,
                audioMode = AudioManager.MODE_IN_COMMUNICATION,
                externalRecordingCount = 0,
                isInteractive = true
            )
        )
        assertNotNull(contention)
    }
}
