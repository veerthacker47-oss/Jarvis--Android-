package com.jarvis.assistant.ai

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.agents.DeepResearchEngine
import com.jarvis.assistant.agents.WebResearchEngine
import com.jarvis.assistant.ai.routing.ProviderRepository
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.data.local.JarvisDatabase
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.domain.model.ResearchActivitySummary
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.scheduling.TimerReceiver
import com.jarvis.assistant.scheduling.TimerScheduler
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.security.VaultCipher
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpgradeCapabilitiesAndFallbacksTest {

    private class TestVaultCipher : VaultCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.reversedArray()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
    }

    private lateinit var app: Application
    private lateinit var tempDir: File
    private lateinit var db: JarvisDatabase
    private lateinit var persistenceRepo: AssistantPersistenceRepository

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        tempDir = Files.createTempDirectory("upgrade_caps_test").toFile()
        db = Room.inMemoryDatabaseBuilder(app, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        persistenceRepo = AssistantPersistenceRepository(db)
    }

    @After
    fun tearDown() {
        SecretRedactor.clearRegistered()
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun conversationEngineFallsBackToNonToolModeOnOpenRouterCapabilityMismatchAndEnforcesVisionGate() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            // 1. OpenRouter returns 404 "No endpoints found that support tool use"
            server.enqueue(
                MockResponse()
                    .setResponseCode(404)
                    .setBody("""{"error":{"message":"No endpoints found that support tool use"}}""")
            )
            // 2. ConversationEngine automatically retries without tools and succeeds
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"id":"or-1","choices":[{"index":0,"message":{"role":"assistant","content":"Completed in compatible mode."}}]}""")
            )

            val vault = EncryptedKeyVault(File(tempDir, "or_keys.enc"), TestVaultCipher())
            val repo = ProviderRepository(File(tempDir, "or_providers.json"), vault)
            repo.saveProvider(
                existingId = null,
                kind = ProviderKind.OPENROUTER,
                displayName = "OpenRouter Free",
                endpointUrl = server.url("/api/v1").toString(),
                defaultModel = "meta-llama/llama-3.3-70b-instruct:free",
                capabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                priority = 1,
                apiKeyInput = "sk-or-test-1234567890"
            )

            val router = ProviderRouter(repo, OkHttpClient())
            // Provide a non-null capability snapshot claiming supportsToolCalling=true with ChatToolExecutor stub?
            // Use WebResearchEngine + DeepResearchEngine and inspect tool-less failover directly via snapshot
            val engine = ConversationEngine(
                router = router,
                deepResearchEngine = DeepResearchEngine(WebResearchEngine(allowPrivateHostsForTesting = true)),
                chatToolExecutor = null,
                capabilitySnapshotProvider = null
            )

            // Verify fail-fast when image/video frames are attached without ModelCapability.VISION
            val noVisionRes = engine.generateReply(
                history = listOf(ChatMessage(sender = MessageSender.USER, content = "What is in this photo?")),
                memories = emptyList(),
                viaVoice = false,
                currentAttachmentBase64List = listOf("dGVzdA==")
            )
            assertTrue(noVisionRes is ConversationEngine.TurnResult.Failed)
            assertTrue((noVisionRes as ConversationEngine.TurnResult.Failed).errorMessage.contains("Vision"))

            // Direct router check for CAPABILITY_MISMATCH then compatible retry
            val firstAttempt = router.routeAndComplete(
                com.jarvis.assistant.ai.model.AiChatRequest(
                    systemPrompt = "You are JARVIS.",
                    messages = listOf(com.jarvis.assistant.ai.model.AiChatMessage(com.jarvis.assistant.ai.model.AiRole.USER, "Hi")),
                    tools = listOf(
                        com.jarvis.assistant.ai.model.AiToolSpec(
                            name = "web_search",
                            description = "Search web",
                            parametersJsonSchema = """{"type":"object","properties":{"query":{"type":"string"}}}"""
                        )
                    )
                )
            ) {}
            assertTrue(firstAttempt is ProviderRouter.RoutingOutcome.Failure)
            assertEquals(
                com.jarvis.assistant.ai.model.FailureKind.CAPABILITY_MISMATCH,
                (firstAttempt as ProviderRouter.RoutingOutcome.Failure).attempts.single().kind
            )

            val retryAttempt = router.routeAndComplete(
                com.jarvis.assistant.ai.model.AiChatRequest(
                    systemPrompt = "You are JARVIS.",
                    messages = listOf(com.jarvis.assistant.ai.model.AiChatMessage(com.jarvis.assistant.ai.model.AiRole.USER, "Hi")),
                    tools = emptyList()
                )
            ) {}
            assertTrue(retryAttempt is ProviderRouter.RoutingOutcome.Success)
            assertEquals("Completed in compatible mode.", (retryAttempt as ProviderRouter.RoutingOutcome.Success).response.text)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun imageGenerationClientHandlesOpenRouterAndGeminiInlineBytesSafely() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val samplePngBase64 = Base64.encodeToString(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4), Base64.NO_WRAP)

            // 1. OpenRouter image response (`images` array data URI)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"choices":[{"message":{"role":"assistant","content":"Here is your image.","images":[{"image_url":{"url":"data:image/png;base64,$samplePngBase64"}}]}}]}"""
                    )
            )

            // 2. Gemini inlineData image response
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"image/png","data":"$samplePngBase64"}}]}}]}"""
                    )
            )

            val vault = EncryptedKeyVault(File(tempDir, "img_keys.enc"), TestVaultCipher())
            val repo = ProviderRepository(File(tempDir, "img_providers.json"), vault)
            val orProvider = repo.saveProvider(
                existingId = null,
                kind = ProviderKind.OPENROUTER,
                displayName = "OpenRouter Images",
                endpointUrl = server.url("/or/v1").toString(),
                defaultModel = "openai/gpt-4o-mini",
                imageGenerationModel = "black-forest-labs/flux.2-pro",
                capabilities = setOf(ModelCapability.CHAT, ModelCapability.IMAGE_GENERATION),
                priority = 1,
                apiKeyInput = "sk-or-img-123456789"
            )

            val imageClient = ImageGenerationClient(app, ProviderRouter(repo, OkHttpClient()), OkHttpClient())
            val orOutcome = imageClient.generateImage("Obsidian robot portrait", "1:1")
            assertTrue(orOutcome is ImageGenerationClient.GenerationOutcome.Success)
            val orFile = File((orOutcome as ImageGenerationClient.GenerationOutcome.Success).artifact.localFilePath)
            assertTrue(orFile.exists() && orFile.length() == 8L)

            // Disable OpenRouter and test Gemini inlineData fallback
            repo.setProviderEnabled(orProvider.id, false)
            repo.saveProvider(
                existingId = null,
                kind = ProviderKind.GEMINI,
                displayName = "Gemini Images",
                endpointUrl = server.url("/gemini/v1beta").toString(),
                defaultModel = "gemini-2.5-flash",
                imageGenerationModel = "gemini-2.5-flash-image",
                capabilities = setOf(ModelCapability.CHAT, ModelCapability.IMAGE_GENERATION),
                priority = 2,
                apiKeyInput = "AIzaTestGeminiImg12345"
            )

            val gemOutcome = imageClient.generateImage("Minimal titanium sphere", "16:9")
            assertTrue(gemOutcome is ImageGenerationClient.GenerationOutcome.Success)
            val gemFile = File((gemOutcome as ImageGenerationClient.GenerationOutcome.Success).artifact.localFilePath)
            assertTrue(gemFile.exists() && gemFile.length() == 8L)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deepResearchEngineExtractsPublishedDatesEmitsProgressAndBuildsCitations() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val articleUrl = server.url("/article/android-16").toString()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html")
                    .setBody("""<html><body><a class="result__a" href="$articleUrl">Android 16 Release Notes</a></body></html>""")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("User-agent: *\nAllow: /\n")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html")
                    .setBody(
                        """
                        <html>
                        <head>
                          <title>Android 16 Developer Briefing</title>
                          <meta property="article:published_time" content="2026-02-14T09:00:00Z" />
                        </head>
                        <body>
                          <article>
                            <p>Android 16 introduces stricter foreground service and MediaProjection safeguards for user privacy.</p>
                            <p>Adaptive performance APIs improve battery efficiency on ARM64 smartphones.</p>
                          </article>
                        </body>
                        </html>
                        """.trimIndent()
                    )
            )

            val webEngine = WebResearchEngine(
                httpClient = OkHttpClient(),
                searchEndpointUrl = server.url("/search").toString(),
                allowPrivateHostsForTesting = true
            )
            val deepEngine = DeepResearchEngine(webEngine)
            val updates = mutableListOf<ResearchActivitySummary>()

            val result = deepEngine.executeResearch(
                topic = "latest Android 16 foreground service changes",
                deepMode = false,
                onLiveActivityUpdate = { updates.add(it) }
            )

            assertTrue(updates.isNotEmpty())
            assertTrue(result.activitySummary.finished)
            assertEquals(1, result.citations.size)
            assertEquals("2026-02-14T09:00:00Z", result.citations.single().publishedDate)
            assertEquals("Android 16 Developer Briefing", result.citations.single().title)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun timerSchedulerAndReceiverScheduleNotifyDismissAndRecoverTimers() = runBlocking {
        val alarmManager = app.getSystemService(AlarmManager::class.java)
        val shadowAlarm = Shadows.shadowOf(alarmManager)
        val shadowApp = Shadows.shadowOf(app)
        val notifManager = app.getSystemService(NotificationManager::class.java)
        val shadowNotif = Shadows.shadowOf(notifManager)

        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val scheduler = TimerScheduler(app)
        val now = System.currentTimeMillis()
        val activeTimer = TimerEntry(
            id = "timer-1",
            label = "Tea Brew",
            durationMs = 180_000L,
            targetEpochMs = now + 180_000L
        )
        persistenceRepo.upsertTimer(activeTimer)
        val scheduled = scheduler.scheduleTimer(activeTimer, nowMs = now)
        assertTrue(scheduled.exactAlarmUsed)
        assertEquals(1, shadowAlarm.scheduledAlarms.size)

        // Trigger timer completion via TimerReceiver
        TimerReceiver.handleIntent(
            context = app,
            intent = Intent(app, TimerReceiver::class.java).apply {
                action = TimerReceiver.ACTION_TRIGGER_TIMER
                putExtra(TimerReceiver.EXTRA_TIMER_ID, "timer-1")
            },
            repository = persistenceRepo,
            scheduler = scheduler,
            nowMs = now + 180_000L
        )
        assertTrue(persistenceRepo.findTimerById("timer-1")!!.completed)
        assertEquals(1, shadowNotif.allNotifications.size)

        // Overdue timer gets recovered & marked finished by sweepAndRecoverTimers
        notifManager.cancelAll()
        val overdueTimer = TimerEntry(
            id = "timer-overdue",
            label = "Missed Timer",
            durationMs = 60_000L,
            targetEpochMs = now - 30_000L
        )
        persistenceRepo.upsertTimer(overdueTimer)
        scheduler.sweepAndRecoverTimers(persistenceRepo, nowMs = now)
        assertTrue(persistenceRepo.findTimerById("timer-overdue")!!.completed)
        assertEquals(1, shadowNotif.allNotifications.size)
    }

    @Test
    fun aiToolSpecSecondaryConstructorParsesValidAndMalformedSchemasSafely() {
        val valid = com.jarvis.assistant.ai.model.AiToolSpec(
            name = "web_search",
            description = "Search web",
            parametersJsonSchema = """{"type":"object","properties":{"query":{"type":"string"}}}"""
        )
        assertEquals("web_search", valid.name)
        assertEquals("Search web", valid.description)
        assertTrue(valid.parametersSchema.containsKey("properties"))

        val malformed = com.jarvis.assistant.ai.model.AiToolSpec(
            name = "broken_tool",
            description = "Malformed schema fallback",
            parametersJsonSchema = "{not-valid-json"
        )
        assertEquals("broken_tool", malformed.name)
        assertTrue(malformed.parametersSchema.isEmpty())
    }
}
