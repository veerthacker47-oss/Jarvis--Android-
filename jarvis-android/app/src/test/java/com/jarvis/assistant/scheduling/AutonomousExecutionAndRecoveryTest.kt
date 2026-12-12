package com.jarvis.assistant.scheduling

import android.app.Application
import android.content.Intent
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.agents.WebResearchEngine
import com.jarvis.assistant.ai.routing.ProviderRepository
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.data.local.JarvisDatabase
import com.jarvis.assistant.data.local.JarvisDatabaseMigrations
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.TaskCategory
import com.jarvis.assistant.domain.model.TaskResourceLockGroup
import com.jarvis.assistant.domain.model.TaskSourceReference
import com.jarvis.assistant.domain.model.TaskSubtask
import com.jarvis.assistant.domain.model.TaskSubtaskStatus
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.security.VaultCipher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutonomousExecutionAndRecoveryTest {

    private class TestVaultCipher : VaultCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.reversedArray()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
    }

    private class FakeNetworkChecker(@Volatile var online: Boolean) : NetworkConnectivityChecker {
        override fun isOnline(): Boolean = online
    }

    private lateinit var app: Application
    private lateinit var db: JarvisDatabase
    private lateinit var repository: AssistantPersistenceRepository
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        tempDir = Files.createTempDirectory("jarvis_auto_exec_test").toFile()
        db = Room.inMemoryDatabaseBuilder(app, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = AssistantPersistenceRepository(db)
    }

    @After
    fun tearDown() {
        SecretRedactor.clearRegistered()
        db.close()
        tempDir.deleteRecursively()
    }

    private fun buildTestRouter(serverUrl: String): ProviderRouter {
        val vault = EncryptedKeyVault(File(tempDir, "keys_${System.nanoTime()}.enc"), TestVaultCipher())
        val repo = ProviderRepository(File(tempDir, "providers_${System.nanoTime()}.json"), vault)
        repo.saveProvider(
            existingId = null,
            kind = ProviderKind.OPENAI,
            displayName = "Mock AI",
            endpointUrl = serverUrl,
            defaultModel = "gpt-4o-mini",
            voiceModel = "gpt-4o-mini",
            visionModel = "gpt-4o-mini",
            reasoningModel = "gpt-4o-mini",
            capabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
            priority = 1,
            apiKeyInput = "sk-test-autonomous-key-1234"
        )
        return ProviderRouter(repo, OkHttpClient())
    }

    @Test
    fun roomMigrationV2ToV3PreservesExistingDataAndEnablesScheduledTasks() = runBlocking {
        val dbName = "jarvis_v2_to_v3_test.db"
        app.deleteDatabase(dbName)

        // Authentic v2 database setup with existing rows
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(app)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                    override fun onCreate(sqldb: SupportSQLiteDatabase) {
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS conversations (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS chat_messages (id TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, sender TEXT NOT NULL, content TEXT NOT NULL, timestampMs INTEGER NOT NULL, viaVoice INTEGER NOT NULL, providerUsed TEXT, modelUsed TEXT, FOREIGN KEY(conversationId) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_chat_messages_conversationId_timestampMs ON chat_messages (conversationId, timestampMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS memories (id TEXT NOT NULL PRIMARY KEY, category TEXT NOT NULL, content TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_memories_updatedAtMs ON memories (updatedAtMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS notes (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, body TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_notes_updatedAtMs ON notes (updatedAtMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS reminders (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, description TEXT NOT NULL, scheduledEpochMs INTEGER NOT NULL, timezoneId TEXT NOT NULL, recurrenceRule TEXT NOT NULL DEFAULT 'NONE', recurrenceDayOfWeek INTEGER, completed INTEGER NOT NULL DEFAULT 0, cancelled INTEGER NOT NULL DEFAULT 0, missed INTEGER NOT NULL DEFAULT 0, lastTriggeredMs INTEGER, createdAtMs INTEGER NOT NULL DEFAULT 0, statusNote TEXT NOT NULL DEFAULT 'Scheduled')")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_reminders_scheduledEpochMs ON reminders (scheduledEpochMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS execution_history (id TEXT NOT NULL PRIMARY KEY, agentName TEXT NOT NULL, summary TEXT NOT NULL, status TEXT NOT NULL, resultDetails TEXT NOT NULL DEFAULT '', timestampMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_execution_history_timestampMs ON execution_history (timestampMs)")

                        sqldb.execSQL("INSERT INTO notes VALUES ('v2-note', 'Important Strategy', 'Keep stops strict', 1700000000000)")
                        sqldb.execSQL("INSERT INTO reminders VALUES ('v2-rem', 'Standup', 'Daily', 1790000000000, 'Asia/Kolkata', 'NONE', NULL, 0, 0, 0, NULL, 1700000000000, 'Scheduled')")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

        val migratedDb = Room.databaseBuilder(app, JarvisDatabase::class.java, dbName)
            .addMigrations(
                JarvisDatabaseMigrations.MIGRATION_1_2,
                JarvisDatabaseMigrations.MIGRATION_2_3,
                JarvisDatabaseMigrations.MIGRATION_3_4,
                JarvisDatabaseMigrations.MIGRATION_4_5,
                JarvisDatabaseMigrations.MIGRATION_5_6
            )
            .allowMainThreadQueries()
            .build()

        try {
            val migratedRepo = AssistantPersistenceRepository(migratedDb)
            assertEquals(1, migratedRepo.loadNotes().size)
            assertEquals("Important Strategy", migratedRepo.loadNotes().single().title)
            assertNotNull(migratedRepo.findReminderById("v2-rem"))

            val task = ScheduledTask(
                id = "t-v3-1",
                title = "Morning AI News",
                description = "Read verified AI links",
                goalPrompt = "Summarize AI updates",
                assignedAgentId = AgentRegistry.ID_AI_NEWS,
                assignedAgentName = "AI News Research Agent",
                category = TaskCategory.AI_NEWS,
                scheduledStartMs = 1_800_000_000_000L,
                subtasks = listOf(TaskSubtask(taskId = "t-v3-1", orderIndex = 0, title = "Fetch sources"))
            )
            migratedRepo.upsertScheduledTask(task)
            val loaded = migratedRepo.findScheduledTaskById("t-v3-1")
            assertNotNull(loaded)
            assertEquals(1, loaded!!.subtasks.size)
        } finally {
            migratedDb.close()
            app.deleteDatabase(dbName)
        }
    }

    @Test
    fun executesOverrunTasksPastExpectedWindowPreventsDuplicatesAndPausesOfflineThenResumes() = runBlocking {
        val server = MockWebServer()
        val llmHits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("robots.txt") -> MockResponse().setResponseCode(200).setBody("User-agent: *\nAllow: /\n")
                    path.contains("article") -> MockResponse().setResponseCode(200)
                        .setHeader("Content-Type", "text/html")
                        .setBody(
                            "<html><head><title>Verified AI Briefing</title></head>" +
                                "<body><main><p>Major foundation model latency dropped by 40 percent.</p></main></body></html>"
                        )
                    path.contains("chat/completions") -> {
                        val hit = llmHits.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"id":"cmp-$hit","choices":[{"index":0,"message":{"role":"assistant","content":"Educational summary ($hit): verified sources gathered cleanly."}}]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            val router = buildTestRouter(server.url("/v1").toString())
            val network = FakeNetworkChecker(online = false)
            val coordinator = AutonomousTaskCoordinator(
                appContext = null,
                repository = repository,
                providerRouter = router,
                webResearchEngine = WebResearchEngine(
                    httpClient = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build(),
                    allowPrivateHostsForTesting = true
                ),
                networkChecker = network
            )

            val now = System.currentTimeMillis()
            val articleUrl = server.url("/article").toString()

            // Task already past its expected 10-minute window -> must STILL run cleanly to completion (overrun continuation)
            val overrunTask = ScheduledTask(
                id = "task-overrun",
                title = "Research AI Latency Report",
                description = "Verify article & summarize",
                goalPrompt = "Summarize Verified AI Briefing.",
                assignedAgentId = AgentRegistry.ID_AI_NEWS,
                assignedAgentName = "AI News Research Agent",
                category = TaskCategory.AI_NEWS,
                resourceLockGroup = TaskResourceLockGroup.NONE,
                scheduledStartMs = now - 25 * 60_000L,
                expectedDurationMinutes = 10,
                continueBeyondExpectedWindow = true,
                targetUrls = listOf(articleUrl)
            )
            repository.upsertScheduledTask(overrunTask)

            // 1. Offline run transitions cleanly into WAITING_NETWORK without falsely completing
            coordinator.processDueAndRecoverableTasks(nowMs = now)
            val pausedOffline = repository.findScheduledTaskById("task-overrun")!!
            assertEquals(AutonomousTaskStatus.WAITING_NETWORK, pausedOffline.status)
            assertEquals(0, llmHits.get())

            // 2. Network comes back online -> concurrent sweeps still execute task ONCE and complete cleanly
            network.online = true
            listOf(
                async { coordinator.processDueAndRecoverableTasks(nowMs = now + 1000L) },
                async { coordinator.processDueAndRecoverableTasks(nowMs = now + 1000L) }
            ).awaitAll()

            val finished = repository.findScheduledTaskById("task-overrun")!!
            assertEquals(AutonomousTaskStatus.COMPLETED, finished.status)
            assertEquals(1, llmHits.get())
            assertTrue(finished.ranPastExpectedWindow)
            assertTrue(finished.interruptionReason.orEmpty().contains("beyond expected", ignoreCase = true))
            assertTrue(finished.sourceReferences.any { it.url == articleUrl })

            val report = repository.buildExecutionReturnReport()
            assertEquals(1, report.completedTasks.size)
            assertEquals(1, report.unreadCompletionCount)
            assertTrue(repository.loadBrowserResearchHistory().any { it.url == articleUrl })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun doesNotFalselyCompleteOnApiErrorAndRecoversInterruptedRunningTaskAfterBoot() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(500).setBody("""{"error":{"message":"Provider down"}}""")
        }
        server.start()

        try {
            val router = buildTestRouter(server.url("/v1").toString())
            val network = FakeNetworkChecker(online = true)
            val coordinator = AutonomousTaskCoordinator(
                appContext = null,
                repository = repository,
                providerRouter = router,
                webResearchEngine = WebResearchEngine(allowPrivateHostsForTesting = true),
                networkChecker = network
            )

            val now = System.currentTimeMillis()
            val failingChartTask = ScheduledTask(
                id = "task-fail-chart",
                title = "Observe TradingView Chart",
                description = "Inspect chart structure",
                goalPrompt = "Summarize observed chart levels",
                assignedAgentId = AgentRegistry.ID_CHART_OBSERVER,
                assignedAgentName = "Chart Observation Agent",
                category = TaskCategory.CHART_OBSERVATION,
                resourceLockGroup = TaskResourceLockGroup.SCREEN_BROWSER,
                scheduledStartMs = now - 60_000L
            )
            val runningCrashTask = ScheduledTask(
                id = "task-crashed-running",
                title = "Interrupted Research",
                description = "Interrupted mid-flight",
                goalPrompt = "Continue research",
                assignedAgentId = AgentRegistry.ID_RESEARCH,
                assignedAgentName = "Research Agent",
                category = TaskCategory.WEB_RESEARCH,
                status = AutonomousTaskStatus.RUNNING,
                scheduledStartMs = now - 120_000L,
                actualStartMs = now - 90_000L
            )
            repository.upsertScheduledTask(failingChartTask)
            repository.upsertScheduledTask(runningCrashTask)

            // Failing API call marks FAILED cleanly (never COMPLETED)
            coordinator.processDueAndRecoverableTasks(specificTaskId = "task-fail-chart", nowMs = now)
            val failed = repository.findScheduledTaskById("task-fail-chart")!!
            assertEquals(AutonomousTaskStatus.FAILED, failed.status)
            assertFalse(failed.errorMessage.isNullOrBlank())

            // Boot / restart recovery resets RUNNING task to INTERRUPTED and enqueues WorkManager sweep
            val taskScheduler = AutonomousTaskScheduler(app)
            val reminderScheduler = ReminderScheduler(app)
            BootReceiver.handleSystemEvent(
                action = Intent.ACTION_BOOT_COMPLETED,
                repository = repository,
                scheduler = reminderScheduler,
                nowMs = now + 5_000L,
                taskScheduler = taskScheduler
            )

            val recovered = repository.findScheduledTaskById("task-crashed-running")!!
            assertEquals(AutonomousTaskStatus.INTERRUPTED, recovered.status)
            assertTrue(recovered.interruptionReason.orEmpty().contains("restart", ignoreCase = true))

            val workInfos = WorkManager.getInstance(app)
                .getWorkInfosForUniqueWork(AutonomousTaskScheduler.SWEEP_WORK_NAME)
                .get()
            assertEquals(1, workInfos.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun resumesFromSavedCheckpointWithoutRepeatingSubtaskAndDeliversChatResultIdempotently() = runBlocking {
        val server = MockWebServer()
        val webArticleHits = AtomicInteger(0)
        val llmHits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("article") -> {
                        webArticleHits.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody("<html><body><p>Should not be refetched</p></body></html>")
                    }
                    path.contains("chat/completions") -> {
                        val hit = llmHits.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"id":"resume-$hit","choices":[{"index":0,"message":{"role":"assistant","content":"Resumed synthesis from checkpoint (#$hit)."}}]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        try {
            repository.createConversation(
                ChatConversation(
                    id = "conv-main",
                    title = "Primary Session",
                    messages = listOf(
                        ChatMessage(sender = MessageSender.USER, content = "Run research in background")
                    )
                )
            )

            val now = System.currentTimeMillis()
            val taskId = "task-checkpoint-resume"
            val sourceUrl = server.url("/article").toString()
            val midFlightTask = ScheduledTask(
                id = taskId,
                title = "Deep AI Checkpoint Research",
                description = "Resume synthesis after process kill",
                goalPrompt = "Synthesize verified findings",
                assignedAgentId = AgentRegistry.ID_RESEARCH,
                assignedAgentName = "Research Agent",
                category = TaskCategory.WEB_RESEARCH,
                status = AutonomousTaskStatus.RUNNING,
                scheduledStartMs = now - 60_000L,
                actualStartMs = now - 45_000L,
                targetUrls = listOf(sourceUrl),
                sourceReferences = listOf(TaskSourceReference("Verified Article", sourceUrl)),
                subtasks = listOf(
                    TaskSubtask(
                        taskId = taskId,
                        orderIndex = 0,
                        title = "Gather source context",
                        status = TaskSubtaskStatus.COMPLETED,
                        outputNote = "Cached verified facts from prior background pass."
                    ),
                    TaskSubtask(
                        taskId = taskId,
                        orderIndex = 1,
                        title = "Synthesize briefing",
                        status = TaskSubtaskStatus.PENDING
                    )
                )
            )
            repository.upsertScheduledTask(midFlightTask)

            // 1. Simulate process termination recovery before coordinator resumes
            val recoveredCount = repository.recoverInterruptedRunningTasks("Process restarted")
            assertEquals(1, recoveredCount)
            assertEquals(AutonomousTaskStatus.INTERRUPTED, repository.findScheduledTaskById(taskId)!!.status)

            // 2. Resume via coordinator -> skips already-completed subtask 0 and completes cleanly
            val coordinator = AutonomousTaskCoordinator(
                appContext = null,
                repository = repository,
                providerRouter = buildTestRouter(server.url("/v1").toString()),
                webResearchEngine = WebResearchEngine(allowPrivateHostsForTesting = true),
                networkChecker = FakeNetworkChecker(online = true)
            )
            coordinator.processDueAndRecoverableTasks(nowMs = now)

            val doneTask = repository.findScheduledTaskById(taskId)!!
            assertEquals(AutonomousTaskStatus.COMPLETED, doneTask.status)
            assertEquals(0, webArticleHits.get())
            assertEquals(1, llmHits.get())

            // 3. Concurrent conversation result delivery remains strictly idempotent (zero duplicate chat messages)
            val deliveries = listOf(
                async { repository.deliverCompletedBackgroundTaskResultsToConversations("conv-main") },
                async { repository.deliverCompletedBackgroundTaskResultsToConversations("conv-main") },
                async { repository.deliverCompletedBackgroundTaskResultsToConversations("conv-main") }
            ).awaitAll()
            assertTrue(deliveries.sum() <= 1)

            val msgs = repository.loadConversations().first { it.id == "conv-main" }.messages
            val matchingResultMsgs = msgs.filter { it.id == "bg-task-result-$taskId" }
            assertEquals(1, matchingResultMsgs.size)
            assertTrue(matchingResultMsgs.single().content.contains("Resumed synthesis from checkpoint"))
            assertEquals(1, matchingResultMsgs.single().citations.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun workManagerSchedulesOnlineRetryPeriodicRecoveryAndEnforcesDisabledAgentBoundary() = runBlocking {
        val scheduler = AutonomousTaskScheduler(app)
        scheduler.enqueueOnlineRetryWorker()
        scheduler.enqueueOnlineRetryWorker()
        scheduler.enqueuePeriodicRecoveryWorker()
        scheduler.enqueuePeriodicRecoveryWorker()

        val wm = WorkManager.getInstance(app)
        val onlineInfos = wm.getWorkInfosForUniqueWork(AutonomousTaskScheduler.SWEEP_ONLINE_WORK_NAME).get()
        assertEquals(1, onlineInfos.size)
        assertEquals(NetworkType.CONNECTED, onlineInfos.single().constraints.requiredNetworkType)

        val periodicInfos = wm.getWorkInfosForUniqueWork(AutonomousTaskScheduler.PERIODIC_RECOVERY_WORK_NAME).get()
        assertEquals(1, periodicInfos.size)

        // Duplicate prevention check in persistence layer
        val now = System.currentTimeMillis()
        val activeTask = ScheduledTask(
            id = "dup-check-1",
            title = "AI Benchmark Digest",
            description = "Research benchmarks",
            goalPrompt = "Compare 2026 inference latency benchmarks",
            assignedAgentId = AgentRegistry.ID_RESEARCH,
            assignedAgentName = "Research Agent",
            status = AutonomousTaskStatus.PENDING,
            scheduledStartMs = now
        )
        repository.upsertScheduledTask(activeTask)
        val dupFound = repository.findActiveDuplicateScheduledTask("  compare 2026 inference latency benchmarks ")
        assertNotNull(dupFound)
        assertEquals("dup-check-1", dupFound!!.id)

        // Security / agent enablement enforcement: disabled agent must NEVER silently execute
        val registry = AgentRegistry(File(tempDir, "agents_${System.nanoTime()}.json"))
        registry.toggleEnabled(AgentRegistry.ID_DATA_COLLECTOR)
        val disabledTask = ScheduledTask(
            id = "disabled-agent-task",
            title = "Blocked Collector Run",
            description = "Should fail cleanly when agent disabled",
            goalPrompt = "Collect metrics",
            assignedAgentId = AgentRegistry.ID_DATA_COLLECTOR,
            assignedAgentName = "Data Collection Agent",
            status = AutonomousTaskStatus.PENDING,
            scheduledStartMs = now - 5_000L
        )
        repository.upsertScheduledTask(disabledTask)

        val coordinator = AutonomousTaskCoordinator(
            appContext = null,
            repository = repository,
            providerRouter = buildTestRouter("http://127.0.0.1:9/v1"),
            webResearchEngine = WebResearchEngine(allowPrivateHostsForTesting = true),
            networkChecker = FakeNetworkChecker(online = true),
            agentRegistry = registry
        )
        coordinator.processDueAndRecoverableTasks(specificTaskId = "disabled-agent-task", nowMs = now)
        val afterBlocked = repository.findScheduledTaskById("disabled-agent-task")!!
        assertEquals(AutonomousTaskStatus.FAILED, afterBlocked.status)
        assertTrue(afterBlocked.errorMessage.orEmpty().contains("disabled", ignoreCase = true))

        // WorkManager ListenableWorker direct execution sanity test
        val worker = TestListenableWorkerBuilder<AutonomousTaskWorker>(app).build()
        val workerResult = worker.doWork()
        assertTrue(workerResult is ListenableWorker.Result.Success)
    }
}
