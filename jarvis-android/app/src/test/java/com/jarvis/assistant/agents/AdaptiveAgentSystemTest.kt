package com.jarvis.assistant.agents

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.model.ModelSelectionPolicy
import com.jarvis.assistant.ai.routing.ProviderRepository
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.automation.AccessibilityActionOutcome
import com.jarvis.assistant.automation.CaptureSource
import com.jarvis.assistant.automation.CapturedNotificationItem
import com.jarvis.assistant.automation.JarvisOverlayController
import com.jarvis.assistant.automation.OverlayAutomationPhase
import com.jarvis.assistant.automation.PlatformAutomationOps
import com.jarvis.assistant.automation.ResolvedAppInfo
import com.jarvis.assistant.automation.ScreenTreeSnapshot
import com.jarvis.assistant.automation.ScreenUnderstandingResult
import com.jarvis.assistant.automation.UiNodeBounds
import com.jarvis.assistant.automation.UiNodeSnapshot
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.data.local.JarvisDatabase
import com.jarvis.assistant.data.local.JarvisDatabaseMigrations
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.AgentTaskCheckpoint
import com.jarvis.assistant.domain.model.AgentTaskClass
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ModelCostPolicy
import com.jarvis.assistant.domain.model.ModelCostTier
import com.jarvis.assistant.domain.model.PrivacyLevel
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.domain.model.SelectionMode
import com.jarvis.assistant.domain.model.SensitiveCategory
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.security.VaultCipher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdaptiveAgentSystemTest {

    private class TestVaultCipher : VaultCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray = plaintext.reversedArray()
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
    }

    private lateinit var context: Context
    private lateinit var db: JarvisDatabase
    private lateinit var persistenceRepo: AssistantPersistenceRepository
    private lateinit var tempDir: File
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        persistenceRepo = AssistantPersistenceRepository(db)
        tempDir = Files.createTempDirectory("adaptive_agent_test").toFile()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        SecretRedactor.clearRegistered()
        runCatching { server.shutdown() }
        runCatching { db.close() }
        tempDir.deleteRecursively()
    }

    private fun openAiReply(text: String): String =
        """{"id":"chatcmpl-1","choices":[{"index":0,"message":{"role":"assistant","content":${
            kotlinx.serialization.json.JsonPrimitive(text).toString()
        }}}],"usage":{"prompt_tokens":15,"completion_tokens":20,"total_tokens":35}}"""

    private fun newRepo(): ProviderRepository {
        val vault = EncryptedKeyVault(File(tempDir, "keys_${System.nanoTime()}.enc"), TestVaultCipher())
        return ProviderRepository(File(tempDir, "providers_${System.nanoTime()}.json"), vault)
    }

    private class FakePlatformAutomationOps : PlatformAutomationOps {
        var locked = false
        var currentPackage = "com.example.home"
        var version = 10L
        var tapCalls = mutableListOf<String>()
        var typeCalls = mutableListOf<Pair<String?, String>>()
        var launchedApps = mutableListOf<String>()
        var sendButtonEnabled = true
        var includeRestrictedChallenge = false

        private fun buildTree(): ScreenTreeSnapshot {
            val nodes = mutableListOf(
                UiNodeSnapshot(
                    index = 1,
                    viewIdResourceName = "$currentPackage:id/search_box",
                    className = "android.widget.EditText",
                    text = "",
                    contentDescription = "Message input",
                    bounds = UiNodeBounds(40, 1200, 900, 1320),
                    clickable = true,
                    editable = true,
                    scrollable = false,
                    focused = true,
                    isPasswordMasked = false,
                    enabled = true
                ),
                UiNodeSnapshot(
                    index = 2,
                    viewIdResourceName = "$currentPackage:id/send_btn",
                    className = "android.widget.Button",
                    text = "Send",
                    contentDescription = "Send message",
                    bounds = UiNodeBounds(910, 1200, 1040, 1320),
                    clickable = true,
                    editable = false,
                    scrollable = false,
                    focused = false,
                    isPasswordMasked = false,
                    enabled = sendButtonEnabled
                ),
                UiNodeSnapshot(
                    index = 3,
                    viewIdResourceName = "$currentPackage:id/password_input",
                    className = "android.widget.EditText",
                    text = "••••••••",
                    contentDescription = "Password",
                    bounds = UiNodeBounds(40, 800, 900, 920),
                    clickable = true,
                    editable = true,
                    scrollable = false,
                    focused = false,
                    isPasswordMasked = true,
                    enabled = true
                )
            )
            return ScreenTreeSnapshot(
                packageName = currentPackage,
                nodes = nodes,
                screenStateVersion = version,
                screenWidthPx = 1080,
                screenHeightPx = 2340
            )
        }

        override fun isDeviceLocked(): Boolean = locked
        override fun isAccessibilityConnected(): Boolean = true
        override fun resolveInstalledApp(query: String): ResolvedAppInfo? =
            ResolvedAppInfo(packageName = "com.whatsapp", label = "WhatsApp")
        override fun isPackageInstalled(packageName: String): Boolean = true
        override fun launchAppPackage(packageName: String): Result<String> {
            launchedApps.add(packageName)
            currentPackage = packageName
            version++
            return Result.success("Launched $packageName")
        }
        override fun launchDeepLink(url: String, targetPackage: String?): Result<String> = Result.success("Opened")
        override fun sendTextShareIntent(text: String, targetPackage: String?): Result<String> = Result.success("Shared")
        override fun inspectScreen(): AccessibilityActionOutcome {
            val tree = buildTree()
            return AccessibilityActionOutcome(true, tree.toCompactSummary(), tree)
        }
        override suspend fun tapElement(query: String): AccessibilityActionOutcome = tapTarget(query, null, null)
        override suspend fun tapTarget(query: String?, elementId: String?, nodeIndex: Int?): AccessibilityActionOutcome {
            val tree = buildTree()
            val node = tree.findNodeByTarget(elementId, query, nodeIndex)
                ?: return AccessibilityActionOutcome(false, "Target not found", tree)
            tapCalls.add(node.displayLabel())
            version++
            return AccessibilityActionOutcome(
                success = true,
                message = "Tapped ${node.displayLabel()}",
                verifiedSnapshot = buildTree(),
                executedX = node.bounds.centerX,
                executedY = node.bounds.centerY
            )
        }
        override suspend fun tapCoordinates(x: Float, y: Float): AccessibilityActionOutcome {
            tapCalls.add("($x,$y)")
            version++
            return AccessibilityActionOutcome(true, "Tapped ($x,$y)", buildTree(), x, y)
        }
        override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): AccessibilityActionOutcome {
            version++
            return AccessibilityActionOutcome(true, "Swiped", buildTree(), x2, y2)
        }
        override suspend fun typeText(targetQuery: String?, text: String): AccessibilityActionOutcome {
            typeCalls.add(targetQuery to text)
            version++
            return AccessibilityActionOutcome(true, "Typed into ${targetQuery ?: "input"}", buildTree(), 470f, 1260f)
        }
        override suspend fun scroll(direction: String): AccessibilityActionOutcome {
            version++
            return AccessibilityActionOutcome(true, "Scrolled $direction", buildTree(), 540f, 1170f)
        }
        override suspend fun globalNavigation(action: String): AccessibilityActionOutcome =
            AccessibilityActionOutcome(true, "Navigated $action", buildTree())
        override suspend fun understandScreen(includeOcr: Boolean, imageUri: String?, explainPrompt: String?): ScreenUnderstandingResult {
            val tree = buildTree()
            val ocrText = if (includeRestrictedChallenge) "Please complete the captcha and enter OTP 482910" else "Chat composer visible"
            return ScreenUnderstandingResult(
                success = true,
                sourcesUsed = setOf(CaptureSource.ACCESSIBILITY_TREE),
                foregroundPackage = currentPackage,
                extractedText = ocrText,
                uiSummary = tree.toCompactSummary(),
                explanation = null,
                limitations = emptyList(),
                screenshotBase64 = if (includeRestrictedChallenge) null else "ZmFrZWpwZWc=",
                screenWidthPx = 1080,
                screenHeightPx = 2340,
                screenStateVersion = version,
                structuralDigest = tree.digestHash,
                treeSnapshot = tree
            )
        }
        override fun screenDimensions(): Pair<Int, Int> = 1080 to 2340
        override fun isNotificationAccessGranted(): Boolean = false
        override fun isNotificationPolicyEnabled(): Boolean = false
        override fun recentNotifications(): List<CapturedNotificationItem> = emptyList()
    }

    @Test
    fun adaptiveRoutingRespectsTaskClassPrivacyAndCostPolicies() {
        val repo = newRepo()
        val fastProvider = repo.saveProvider(
            existingId = null,
            kind = ProviderKind.GROQ,
            displayName = "Fast Cheap Cloud",
            endpointUrl = server.url("/fast/v1").toString(),
            defaultModel = "llama-3.3-70b",
            voiceModel = "llama-fast-voice",
            capabilities = setOf(ModelCapability.CHAT, ModelCapability.FAST_VOICE, ModelCapability.STRUCTURED_OUTPUT),
            priority = 1,
            apiKeyInput = "gsk-fast-111111111",
            privacyLevel = PrivacyLevel.STANDARD,
            costTier = ModelCostTier.LOW
        )
        val deepReasoningPremium = repo.saveProvider(
            existingId = null,
            kind = ProviderKind.DEEPSEEK,
            displayName = "DeepSeek Reasoning",
            endpointUrl = server.url("/ds/v1").toString(),
            defaultModel = "deepseek-chat",
            reasoningModel = "deepseek-reasoner",
            capabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING, ModelCapability.STRUCTURED_OUTPUT),
            priority = 2,
            apiKeyInput = "sk-ds-222222222",
            privacyLevel = PrivacyLevel.STANDARD,
            costTier = ModelCostTier.PREMIUM
        )
        val trustedLocal = repo.saveProvider(
            existingId = null,
            kind = ProviderKind.OMNIROUTE,
            displayName = "Trusted Local Gateway",
            endpointUrl = server.url("/local/v1").toString(),
            defaultModel = "local-reasoning",
            reasoningModel = "local-reasoning",
            capabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING, ModelCapability.STRUCTURED_OUTPUT),
            priority = 3,
            apiKeyInput = "sk-local-33333333",
            privacyLevel = PrivacyLevel.LOCAL_OR_TRUSTED,
            costTier = ModelCostTier.LOW,
            isTrustedPrivate = true
        )

        val router = ProviderRouter(repo, OkHttpClient(), backoffBaseDelayMs = 1L)

        // 1. COMPLEX_REASONING under BALANCED cost selects DeepSeek Reasoning over Fast Cheap Cloud
        val reasoningPreview = router.selectBestRoutePreview(
            AiChatRequest(
                systemPrompt = "",
                messages = listOf(AiChatMessage(AiRole.USER, "Reason")),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING),
                taskClass = AgentTaskClass.COMPLEX_REASONING,
                selectionPolicy = ModelSelectionPolicy(costPolicy = ModelCostPolicy.BALANCED)
            )
        )
        assertNotNull(reasoningPreview)
        assertEquals(deepReasoningPremium.id, reasoningPreview!!.provider.id)
        assertEquals("deepseek-reasoner", reasoningPreview.modelId)

        // 2. LOW_COST_ONLY excludes PREMIUM provider and selects Trusted Local Gateway
        val budgetPreview = router.selectBestRoutePreview(
            AiChatRequest(
                systemPrompt = "",
                messages = listOf(AiChatMessage(AiRole.USER, "Reason cheaply")),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING),
                taskClass = AgentTaskClass.COMPLEX_REASONING,
                selectionPolicy = ModelSelectionPolicy(costPolicy = ModelCostPolicy.LOW_COST_ONLY)
            )
        )
        assertEquals(trustedLocal.id, budgetPreview?.provider?.id)

        // 3. LOCAL_OR_TRUSTED privacy policy blocks STANDARD cloud providers completely
        val privatePreview = router.selectBestRoutePreview(
            AiChatRequest(
                systemPrompt = "",
                messages = listOf(AiChatMessage(AiRole.USER, "Private chat")),
                requiredCapabilities = setOf(ModelCapability.CHAT),
                selectionPolicy = ModelSelectionPolicy(privacyPolicy = PrivacyLevel.LOCAL_OR_TRUSTED)
            )
        )
        assertEquals(trustedLocal.id, privatePreview?.provider?.id)

        // 4. PREFERRED_PROVIDER honors explicit user choice
        val preferredPreview = router.selectBestRoutePreview(
            AiChatRequest(
                systemPrompt = "",
                messages = listOf(AiChatMessage(AiRole.USER, "Prefer fast")),
                requiredCapabilities = setOf(ModelCapability.CHAT),
                selectionPolicy = ModelSelectionPolicy(
                    mode = SelectionMode.PREFERRED_PROVIDER,
                    preferredProviderId = fastProvider.id
                )
            )
        )
        assertEquals(fastProvider.id, preferredPreview?.provider?.id)
    }

    @Test
    fun permanentAuthFailureDoesNotRetryWhileVisionRelayBridgesNonVisionReasoning() = runBlocking {
        val repo = newRepo()
        // Only one provider configured -> 401 should fail immediately with 1 HTTP hit (no useless retries)
        val p1 = repo.saveProvider(
            existingId = null,
            kind = ProviderKind.OPENAI,
            displayName = "Single OpenAI",
            endpointUrl = server.url("/auth/v1").toString(),
            defaultModel = "gpt-4o-mini",
            capabilities = setOf(ModelCapability.CHAT),
            priority = 1,
            apiKeyInput = "sk-bad-111111111"
        )
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"Invalid API key"}}"""))
        val router = ProviderRouter(repo, OkHttpClient(), backoffBaseDelayMs = 1L)

        val authFail = router.routeAndComplete(
            AiChatRequest("", listOf(AiChatMessage(AiRole.USER, "Hi")))
        ) {}
        assertTrue(authFail is ProviderRouter.RoutingOutcome.Failure)
        assertEquals(1, server.requestCount)

        // Now disable p1, add Reasoning-only DeepSeek + Vision Gemini -> test Vision-to-Reasoning Relay
        repo.setProviderEnabled(p1.id, false)
        repo.saveProvider(
            existingId = null,
            kind = ProviderKind.DEEPSEEK,
            displayName = "DeepSeek Text Reasoner",
            endpointUrl = server.url("/dsrelay/v1").toString(),
            defaultModel = "deepseek-reasoner",
            reasoningModel = "deepseek-reasoner",
            capabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING, ModelCapability.STRUCTURED_OUTPUT),
            priority = 1,
            apiKeyInput = "sk-ds-relay-11111"
        )
        repo.saveProvider(
            existingId = null,
            kind = ProviderKind.OPENAI,
            displayName = "Vision Observer",
            endpointUrl = server.url("/vis/v1").toString(),
            defaultModel = "gpt-4o-mini",
            visionModel = "gpt-4o-mini",
            capabilities = setOf(ModelCapability.CHAT, ModelCapability.VISION),
            priority = 2,
            apiKeyInput = "sk-vis-relay-22222"
        )

        // Request 1: Vision Observer gets screenshot -> returns grounded description
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
            openAiReply("Visible green Send button at #2 (910,1200,1040,1320) and focused input at #1.")
        ))
        // Request 2: DeepSeek Reasoner gets relayed observation (no image) -> returns structured action
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
            openAiReply("""{"screenStateVersion":10,"action":"DONE","reasoningSummary":"Observed Send button via relay."}""")
        ))

        val relayOutcome = router.routeWithVisionRelayIfNeeded(
            request = AiChatRequest(
                systemPrompt = "Plan action",
                messages = listOf(AiChatMessage(AiRole.USER, "Inspect screen")),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING),
                taskClass = AgentTaskClass.STRUCTURED_ACTION,
                requireStructuredJsonOutput = true
            ),
            screenImageBase64 = "ZmFrZXNjcmVlbnNob3Q=",
            screenContextNote = "Screen summary"
        ) {}

        assertTrue(relayOutcome is ProviderRouter.RoutingOutcome.Success)
        val success = relayOutcome as ProviderRouter.RoutingOutcome.Success
        assertEquals("DeepSeek Text Reasoner", success.response.providerName)
        assertTrue(success.response.routingDiagnostics?.usedVisionRelay == true)
        assertEquals("Vision Observer", success.response.routingDiagnostics?.visionObserverProvider)

        val visionReq = server.takeRequest()
        assertEquals("/vis/v1/chat/completions", visionReq.path)
        val reasoningReq = server.takeRequest()
        assertEquals("/dsrelay/v1/chat/completions", reasoningReq.path)
        assertTrue(reasoningReq.body.readUtf8().contains("Grounded Visual Observation from Vision Observer"))
        assertTrue(router.recentDiagnostics.value.isNotEmpty())
    }

    @Test
    fun actionParserAndValidatorEnforceStrictSafetyBoundsAndConfirmation() {
        // Parser handles fenced JSON & rejects invalid payloads
        val fenced = ActionParser.parse("```json\n{\"action\":\"CLICK_ELEMENT\",\"targetNodeIndex\":2}\n```")
        assertTrue(fenced is ActionParseResult.Success)
        val bad = ActionParser.parse("not json at all")
        assertTrue(bad is ActionParseResult.Failure)

        val fakeOps = FakePlatformAutomationOps()
        val screen = runBlocking { fakeOps.understandScreen(includeOcr = false, null, null) }

        // 1. Rejects fabricated node ID/index not in tree
        val fabricatedRes = ActionValidator.validate(
            action = UnifiedAgentAction(action = AgentActionType.CLICK_ELEMENT, screenStateVersion = 10L, targetNodeIndex = 999, targetElementId = "fake_id"),
            screen = screen
        )
        assertFalse(fabricatedRes.allowed)
        assertTrue(fabricatedRes.hardBlockReason!!.contains("not found", ignoreCase = true))

        // 2. Rejects disabled target element
        fakeOps.sendButtonEnabled = false
        val disabledScreen = runBlocking { fakeOps.understandScreen(includeOcr = false, null, null) }
        val disabledRes = ActionValidator.validate(
            action = UnifiedAgentAction(action = AgentActionType.CLICK_ELEMENT, screenStateVersion = disabledScreen.screenStateVersion, targetNodeIndex = 2),
            screen = disabledScreen
        )
        assertFalse(disabledRes.allowed)
        assertTrue(disabledRes.hardBlockReason!!.contains("disabled", ignoreCase = true))
        fakeOps.sendButtonEnabled = true

        // 3. Rejects stale screenStateVersion
        val staleRes = ActionValidator.validate(
            action = UnifiedAgentAction(action = AgentActionType.CLICK_ELEMENT, screenStateVersion = 1L, targetNodeIndex = 2),
            screen = screen
        )
        assertFalse(staleRes.allowed)
        assertTrue(staleRes.hardBlockReason!!.contains("Stale screenStateVersion"))

        // 4. Rejects out-of-bounds tap coordinates
        val oobTap = ActionValidator.validate(
            action = UnifiedAgentAction(action = AgentActionType.TAP_COORDINATES, screenStateVersion = 10L, x = 5000f, y = 100f),
            screen = screen
        )
        assertFalse(oobTap.allowed)

        // 5. Refuses typing into password field & refuses secret/OTP payloads
        val pwType = ActionValidator.validate(
            action = UnifiedAgentAction(action = AgentActionType.TYPE_TEXT, screenStateVersion = 10L, targetNodeIndex = 3, textPayload = "hello"),
            screen = screen
        )
        assertFalse(pwType.allowed)
        val secretType = ActionValidator.validate(
            action = UnifiedAgentAction(action = AgentActionType.TYPE_TEXT, screenStateVersion = 10L, targetNodeIndex = 1, textPayload = "My OTP is 482910"),
            screen = screen
        )
        assertFalse(secretType.allowed)

        // 6. Enforces confirmation even when model sets requiresConfirmation = false on Send button
        val sendRes = ActionValidator.validate(
            action = UnifiedAgentAction(
                action = AgentActionType.CLICK_ELEMENT,
                screenStateVersion = 10L,
                targetNodeIndex = 2,
                targetLabel = "Send",
                requiresConfirmation = false
            ),
            screen = screen
        )
        assertTrue(sendRes.allowed)
        assertTrue(sendRes.requiresConfirmation)
        assertEquals(SensitiveCategory.SEND_MESSAGE, sendRes.targetSensitiveCategory)

        // 7. Loop prevention blocks > 2 repeated identical action signatures
        val clickAction = UnifiedAgentAction(action = AgentActionType.CLICK_ELEMENT, screenStateVersion = 10L, targetNodeIndex = 1)
        val sig = clickAction.actionSignature(screen.structuralDigest)
        val loopBlocked = ActionValidator.validate(
            action = clickAction,
            screen = screen,
            recentStepSignatures = listOf(sig, sig)
        )
        assertFalse(loopBlocked.allowed)
        assertTrue(loopBlocked.hardBlockReason!!.contains("Loop guard"))
    }

    @Test
    fun closedLoopAgentExecutesWithPandaOverlayConfirmationAndDenialSafety() = runBlocking {
        val repo = newRepo()
        repo.saveProvider(
            existingId = null,
            kind = ProviderKind.OPENAI,
            displayName = "Agent Brain",
            endpointUrl = server.url("/agent/v1").toString(),
            defaultModel = "gpt-4o",
            reasoningModel = "gpt-4o",
            capabilities = setOf(ModelCapability.CHAT, ModelCapability.VISION, ModelCapability.REASONING, ModelCapability.STRUCTURED_OUTPUT),
            priority = 1,
            apiKeyInput = "sk-agent-11111111"
        )
        val router = ProviderRouter(repo, OkHttpClient(), backoffBaseDelayMs = 1L)
        val fakeOps = FakePlatformAutomationOps()
        val gate = ApprovalGate()
        val overlay = JarvisOverlayController(context = null, canDrawOverlayCheck = { true })
        overlay.setOverlayEnabled(true)
        overlay.setReducedMotion(true)
        assertTrue(overlay.state.value.reducedMotionEnabled)

        // Step 1: OPEN_APP WhatsApp (version starts at 10 -> 11)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
            openAiReply("""{"screenStateVersion":10,"action":"OPEN_APP","packageNameOrApp":"WhatsApp","reasoningSummary":"Open WhatsApp"}""")
        ))
        // Step 2: TYPE_TEXT into #1 (version 11 -> 12)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
            openAiReply("""{"screenStateVersion":11,"action":"TYPE_TEXT","targetNodeIndex":1,"textPayload":"Running 5 mins late","reasoningSummary":"Type reply"}""")
        ))
        // Step 3: CLICK_ELEMENT #2 "Send" (model omits confirmation -> validator forces confirmation! version 12 -> 13)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
            openAiReply("""{"screenStateVersion":12,"action":"CLICK_ELEMENT","targetNodeIndex":2,"targetLabel":"Send","requiresConfirmation":false,"reasoningSummary":"Tap Send"}""")
        ))
        // Step 4: DONE
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
            openAiReply("""{"screenStateVersion":13,"action":"DONE","reasoningSummary":"Message sent cleanly."}""")
        ))

        val engine = JarvisAgentEngine(
            providerRouter = router,
            platformOps = fakeOps,
            approvalGate = gate,
            persistenceRepo = persistenceRepo,
            overlayController = overlay
        )

        val runJob = async { engine.executeGoal("Open WhatsApp and send Running 5 mins late") }

        // Wait until ApprovalGate receives the non-bypassable Send confirmation
        val pendingReq = gate.currentPending.first { it != null }!!
        assertEquals(SensitiveCategory.SEND_MESSAGE, pendingReq.category)
        assertEquals(OverlayAutomationPhase.WAITING_APPROVAL, overlay.state.value.phase)
        // Before approval, Send was NOT tapped
        assertTrue(fakeOps.tapCalls.isEmpty())

        gate.resolve(pendingReq.id, ApprovalDecision.APPROVED)
        val result = runJob.await()

        assertEquals(AgentRunStatus.COMPLETED, result.status)
        assertEquals(listOf("com.whatsapp"), fakeOps.launchedApps)
        assertEquals(1, fakeOps.typeCalls.size)
        assertEquals("Running 5 mins late", fakeOps.typeCalls.single().second)
        assertEquals(listOf("Send"), fakeOps.tapCalls)
        assertTrue(overlay.state.value.rippleNonce > 1L)

        // Verify denial halts cleanly without tapping
        val fakeOpsDeny = FakePlatformAutomationOps()
        val gateDeny = ApprovalGate()
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
            openAiReply("""{"screenStateVersion":10,"action":"CLICK_ELEMENT","targetNodeIndex":2,"targetLabel":"Send","requiresConfirmation":false}""")
        ))
        val engineDeny = JarvisAgentEngine(router, fakeOpsDeny, gateDeny, persistenceRepo, overlay)
        val denyJob = async { engineDeny.executeGoal("Tap Send directly") }
        val denyReq = gateDeny.currentPending.first { it != null }!!
        gateDeny.resolve(denyReq.id, ApprovalDecision.REJECTED)
        val deniedResult = denyJob.await()

        assertEquals(AgentRunStatus.CANCELLED, deniedResult.status)
        assertTrue(fakeOpsDeny.tapCalls.isEmpty())
    }

    @Test
    fun roomV5ToV6MigrationAndResumingPendingApprovalCheckpointCannotBypassGate() = runBlocking {
        // 1. Test authentic v5 -> v6 SQLite migration
        val dbName = "jarvis_v5_to_v6_test.db"
        context.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(sqldb: SupportSQLiteDatabase) {
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS conversations (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS chat_messages (id TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, sender TEXT NOT NULL, content TEXT NOT NULL, timestampMs INTEGER NOT NULL, viaVoice INTEGER NOT NULL, providerUsed TEXT, modelUsed TEXT, attachmentsJson TEXT NOT NULL DEFAULT '[]', generatedImagesJson TEXT NOT NULL DEFAULT '[]', researchMetaJson TEXT, citationsJson TEXT NOT NULL DEFAULT '[]', FOREIGN KEY(conversationId) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_chat_messages_conversationId_timestampMs ON chat_messages (conversationId, timestampMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS memories (id TEXT NOT NULL PRIMARY KEY, category TEXT NOT NULL, content TEXT NOT NULL, updatedAtMs INTEGER NOT NULL, canonicalCategory TEXT NOT NULL DEFAULT 'USER_MEMORY', source TEXT NOT NULL DEFAULT 'manual', pinned INTEGER NOT NULL DEFAULT 0)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_memories_updatedAtMs ON memories (updatedAtMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS notes (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, body TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_notes_updatedAtMs ON notes (updatedAtMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS reminders (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, description TEXT NOT NULL, scheduledEpochMs INTEGER NOT NULL, timezoneId TEXT NOT NULL, recurrenceRule TEXT NOT NULL DEFAULT 'NONE', recurrenceDayOfWeek INTEGER, completed INTEGER NOT NULL DEFAULT 0, cancelled INTEGER NOT NULL DEFAULT 0, missed INTEGER NOT NULL DEFAULT 0, lastTriggeredMs INTEGER, createdAtMs INTEGER NOT NULL DEFAULT 0, statusNote TEXT NOT NULL DEFAULT 'Scheduled')")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_reminders_scheduledEpochMs ON reminders (scheduledEpochMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS execution_history (id TEXT NOT NULL PRIMARY KEY, agentName TEXT NOT NULL, summary TEXT NOT NULL, status TEXT NOT NULL, resultDetails TEXT NOT NULL DEFAULT '', timestampMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_execution_history_timestampMs ON execution_history (timestampMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS scheduled_tasks (id TEXT NOT NULL PRIMARY KEY, planId TEXT NOT NULL, title TEXT NOT NULL, description TEXT NOT NULL, goalPrompt TEXT NOT NULL, assignedAgentId TEXT NOT NULL, assignedAgentName TEXT NOT NULL, category TEXT NOT NULL DEFAULT 'GENERAL', resourceLockGroup TEXT NOT NULL DEFAULT 'NONE', scheduledStartMs INTEGER NOT NULL, expectedDurationMinutes INTEGER NOT NULL DEFAULT 15, actualStartMs INTEGER, actualEndMs INTEGER, status TEXT NOT NULL DEFAULT 'SCHEDULED', continueBeyondExpectedWindow INTEGER NOT NULL DEFAULT 1, dependsOnTaskIdsJson TEXT NOT NULL DEFAULT '[]', targetUrlsJson TEXT NOT NULL DEFAULT '[]', resultSummary TEXT NOT NULL DEFAULT '', resultDetails TEXT NOT NULL DEFAULT '', sourceReferencesJson TEXT NOT NULL DEFAULT '[]', interruptionReason TEXT, errorMessage TEXT, retryCount INTEGER NOT NULL DEFAULT 0, reportedToUser INTEGER NOT NULL DEFAULT 0, timezoneId TEXT NOT NULL DEFAULT 'Asia/Kolkata', createdAtMs INTEGER NOT NULL DEFAULT 0, updatedAtMs INTEGER NOT NULL DEFAULT 0)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_scheduled_tasks_scheduledStartMs ON scheduled_tasks (scheduledStartMs)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_scheduled_tasks_planId ON scheduled_tasks (planId)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_scheduled_tasks_status ON scheduled_tasks (status)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS task_subtasks (id TEXT NOT NULL PRIMARY KEY, taskId TEXT NOT NULL, orderIndex INTEGER NOT NULL, title TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDING', outputNote TEXT NOT NULL DEFAULT '', updatedAtMs INTEGER NOT NULL DEFAULT 0, FOREIGN KEY(taskId) REFERENCES scheduled_tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_task_subtasks_taskId_orderIndex ON task_subtasks (taskId, orderIndex)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS browser_research_history (id TEXT NOT NULL PRIMARY KEY, taskId TEXT, agentName TEXT NOT NULL, url TEXT NOT NULL, pageTitle TEXT NOT NULL, extractedFacts TEXT NOT NULL, observedAtMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_browser_research_history_observedAtMs ON browser_research_history (observedAtMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS captured_knowledge (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, summary TEXT NOT NULL, topic TEXT NOT NULL, sourceType TEXT NOT NULL, sourceApp TEXT NOT NULL, sourceUrl TEXT NOT NULL DEFAULT '', observedAtMs INTEGER NOT NULL, linkedTaskId TEXT, linkedTaskTitle TEXT, verificationStatus TEXT NOT NULL, confidenceScore REAL NOT NULL, contentHash TEXT NOT NULL, crossAppGroupId TEXT, evidenceClassification TEXT NOT NULL DEFAULT '', updatedAtMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_captured_knowledge_observedAtMs ON captured_knowledge (observedAtMs)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_captured_knowledge_topic ON captured_knowledge (topic)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_captured_knowledge_contentHash ON captured_knowledge (contentHash)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_captured_knowledge_crossAppGroupId ON captured_knowledge (crossAppGroupId)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS whatsapp_watch_rules (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, contactOrGroupFilter TEXT NOT NULL DEFAULT '', topicKeywordsJson TEXT NOT NULL DEFAULT '[]', replyTemplate TEXT NOT NULL, autoSendApproved INTEGER NOT NULL DEFAULT 0, captureNotesAutomatically INTEGER NOT NULL DEFAULT 1, enabled INTEGER NOT NULL DEFAULT 1, updatedAtMs INTEGER NOT NULL DEFAULT 0)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_whatsapp_watch_rules_updatedAtMs ON whatsapp_watch_rules (updatedAtMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS whatsapp_action_logs (id TEXT NOT NULL PRIMARY KEY, senderOrGroup TEXT NOT NULL, messagePreview TEXT NOT NULL, matchedRuleId TEXT, matchedRuleName TEXT, draftedReply TEXT NOT NULL DEFAULT '', outcomeStatus TEXT NOT NULL, outcomeNote TEXT NOT NULL, observedAtMs INTEGER NOT NULL)")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_whatsapp_action_logs_observedAtMs ON whatsapp_action_logs (observedAtMs)")
                        sqldb.execSQL("CREATE TABLE IF NOT EXISTS timers (id TEXT NOT NULL PRIMARY KEY, label TEXT NOT NULL, durationMs INTEGER NOT NULL, targetEpochMs INTEGER NOT NULL, completed INTEGER NOT NULL DEFAULT 0, cancelled INTEGER NOT NULL DEFAULT 0, createdAtMs INTEGER NOT NULL DEFAULT 0, statusNote TEXT NOT NULL DEFAULT 'Running')")
                        sqldb.execSQL("CREATE INDEX IF NOT EXISTS index_timers_targetEpochMs ON timers (targetEpochMs)")

                        sqldb.execSQL("INSERT INTO notes VALUES ('v5-note', 'Preserved v5 Note', 'Still intact', 1700000000000)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

        val migratedDb = Room.databaseBuilder(context, JarvisDatabase::class.java, dbName)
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
            assertEquals("Preserved v5 Note", migratedRepo.loadNotes().single().title)

            // 2. Persist a paused/waiting-approval checkpoint (with different original provider) and resume under a different provider
            val pendingEnvelopeJson = """{"action":{"action":"CLICK_ELEMENT","screenStateVersion":10,"targetNodeIndex":2,"targetLabel":"Send","requiresConfirmation":false},"reason":"Confirm Send before execution","categoryName":"SEND_MESSAGE","targetLabel":"Send"}"""
            val cp = AgentTaskCheckpoint(
                taskId = "cp-resume-1",
                goal = "Send status update sk-secret1234567890",
                currentStepIndex = 2,
                activeProviderName = "Old Provider",
                pendingApprovalJson = pendingEnvelopeJson,
                status = AgentRunStatus.WAITING_APPROVAL
            )
            val savedCp = migratedRepo.saveAgentCheckpoint(cp)
            assertFalse(savedCp.goal.contains("sk-secret1234567890"))

            val repo = newRepo()
            repo.saveProvider(
                existingId = null,
                kind = ProviderKind.DEEPSEEK,
                displayName = "Switched Provider",
                endpointUrl = server.url("/switched/v1").toString(),
                defaultModel = "deepseek-chat",
                reasoningModel = "deepseek-chat",
                capabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING, ModelCapability.STRUCTURED_OUTPUT),
                priority = 1,
                apiKeyInput = "sk-sw-111111111"
            )
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                openAiReply("""{"screenStateVersion":11,"action":"DONE","reasoningSummary":"Resumed send completed."}""")
            ))

            val router = ProviderRouter(repo, OkHttpClient(), backoffBaseDelayMs = 1L)
            val ops = FakePlatformAutomationOps()
            val gate = ApprovalGate()
            val engine = JarvisAgentEngine(router, ops, gate, migratedRepo)

            val resumeJob = async { engine.resumeCheckpoint("cp-resume-1") }
            val resumedApproval = gate.currentPending.first { it != null }!!
            assertEquals(SensitiveCategory.SEND_MESSAGE, resumedApproval.category)
            assertTrue(ops.tapCalls.isEmpty())

            gate.resolve(resumedApproval.id, ApprovalDecision.APPROVED)
            val finalRes = resumeJob.await()
            assertEquals(AgentRunStatus.COMPLETED, finalRes.status)
            assertEquals(listOf("Send"), ops.tapCalls)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
