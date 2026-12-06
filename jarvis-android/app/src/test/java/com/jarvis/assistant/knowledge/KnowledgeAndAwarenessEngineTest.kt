package com.jarvis.assistant.knowledge

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.agents.WebResearchEngine
import com.jarvis.assistant.agents.WebResearchReport
import com.jarvis.assistant.agents.WebSourceDocument
import com.jarvis.assistant.automation.AccessibilityActionOutcome
import com.jarvis.assistant.automation.CaptureSource
import com.jarvis.assistant.automation.CapturedNotificationItem
import com.jarvis.assistant.automation.ContinuousAwarenessPolicy
import com.jarvis.assistant.automation.PlatformAutomationOps
import com.jarvis.assistant.automation.ResolvedAppInfo
import com.jarvis.assistant.automation.ScreenObservationEvent
import com.jarvis.assistant.automation.ScreenTreeSnapshot
import com.jarvis.assistant.automation.ScreenUnderstandingResult
import com.jarvis.assistant.automation.UiNodeBounds
import com.jarvis.assistant.automation.UiNodeSnapshot
import com.jarvis.assistant.automation.WhatsAppAwarenessEngine
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.data.local.JarvisDatabase
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.MarketEvidenceClassification
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.domain.model.WhatsAppActionOutcomeStatus
import com.jarvis.assistant.domain.model.WhatsAppWatchRule
import com.jarvis.assistant.research.FinancialMarketResearchEngine
import com.jarvis.assistant.research.InstagramReelsResearchEngine
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KnowledgeAndAwarenessEngineTest {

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
    fun continuousAwarenessPolicyDefaultsOffAndEnforcesAuthorizedAppsAndReelBounds() {
        val prefs = context.getSharedPreferences("test_awareness_policy", Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        val policy = ContinuousAwarenessPolicy(prefs)

        assertFalse(policy.isAwarenessEnabled())
        assertFalse(policy.isPackageAuthorized("com.android.chrome", "com.jarvis.assistant"))

        policy.setAwarenessEnabled(true)
        assertTrue(policy.isPackageAuthorized("com.android.chrome", "com.jarvis.assistant"))
        assertFalse(policy.isPackageAuthorized("com.jarvis.assistant", "com.jarvis.assistant"))
        assertFalse(policy.isPackageAuthorized("com.bank.secure", "com.jarvis.assistant"))

        policy.setPackageAuthorized("com.instagram.android", false)
        assertFalse(policy.isPackageAuthorized("com.instagram.android", "com.jarvis.assistant"))

        policy.setReelLimits(maxReels = 99, maxMinutes = 0)
        assertEquals(20, policy.maxReelsPerSession())
        assertEquals(1, policy.maxReelDurationMinutes())
    }

    @Test
    fun screenTreeSnapshotExtractsHeadingsExpandablesUrlsAndMasksPasswords() {
        val tree = ScreenTreeSnapshot(
            packageName = "com.android.chrome",
            nodes = listOf(
                UiNodeSnapshot(
                    index = 0,
                    viewIdResourceName = "com.android.chrome:id/url_bar",
                    className = "android.widget.EditText",
                    text = "developer.android.com/training/compose",
                    contentDescription = "",
                    bounds = UiNodeBounds(0, 0, 1000, 100),
                    clickable = true,
                    editable = true,
                    scrollable = false,
                    focused = false,
                    isPasswordMasked = false
                ),
                UiNodeSnapshot(
                    index = 1,
                    viewIdResourceName = "heading_1",
                    className = "android.widget.TextView",
                    text = "Jetpack Compose State Hoisting Guide",
                    contentDescription = "",
                    bounds = UiNodeBounds(0, 120, 1000, 200),
                    clickable = false,
                    editable = false,
                    scrollable = false,
                    focused = false,
                    isPasswordMasked = false,
                    isHeading = true
                ),
                UiNodeSnapshot(
                    index = 2,
                    viewIdResourceName = "expand_btn",
                    className = "android.widget.TextView",
                    text = "Show more",
                    contentDescription = "Show more details",
                    bounds = UiNodeBounds(0, 210, 400, 270),
                    clickable = true,
                    editable = false,
                    scrollable = false,
                    focused = false,
                    isPasswordMasked = false,
                    isExpandable = true
                ),
                UiNodeSnapshot(
                    index = 3,
                    viewIdResourceName = "secret_input",
                    className = "android.widget.EditText",
                    text = "super-secret-pin",
                    contentDescription = "",
                    bounds = UiNodeBounds(0, 300, 400, 360),
                    clickable = true,
                    editable = true,
                    scrollable = false,
                    focused = false,
                    isPasswordMasked = true
                )
            ),
            containsSensitiveFields = true
        )

        assertEquals(listOf("Jetpack Compose State Hoisting Guide"), tree.extractHeadings())
        assertEquals(listOf("Show more"), tree.extractExpandableControls())
        assertTrue(tree.extractDetectedUrls().contains("https://developer.android.com/training/compose"))
        assertFalse(tree.extractReadableBodyText().contains("super-secret-pin"))
    }

    @Test
    fun automaticKnowledgeEngineRejectsOtpAndNoiseSavesSubstanceAndLinksCrossApp() = runBlocking {
        val engine = AutomaticKnowledgeCaptureEngine(repository)

        val blockedOtp = engine.captureFromScreenObservation(
            ScreenObservationEvent(
                packageName = "com.whatsapp",
                headings = listOf("Bank Verification"),
                readableText = "Enter your 6-digit OTP verification code 482910 to continue login.",
                detectedUrls = emptyList(),
                expandableLabels = emptyList()
            )
        )
        assertNull(blockedOtp)

        val chromeItem = engine.captureFromScreenObservation(
            event = ScreenObservationEvent(
                packageName = "com.android.chrome",
                headings = listOf("Kotlin Coroutines Structured Concurrency"),
                readableText = "Kotlin coroutines structured concurrency ensures child jobs cancel cleanly inside coroutineScope when errors occur in Android background workers.",
                detectedUrls = listOf("https://kotlinlang.org/docs/coroutines-basics.html"),
                expandableLabels = emptyList()
            ),
            alsoSyncToNotes = true
        )
        assertNotNull(chromeItem)

        val reelItem = engine.captureStructuredFinding(
            title = "Structured Concurrency with Coroutines",
            summary = "Using coroutineScope and viewModelScope avoids leaked background workers across Android lifecycle changes.",
            topic = "Tech & AI",
            sourceType = KnowledgeSourceType.INSTAGRAM_REEL,
            sourceApp = "Instagram",
            sourceUrl = "instagram://reel/42",
            alsoSyncToNotes = true
        )
        assertNotNull(reelItem)
        assertEquals(VerificationStatus.MIXED_SOURCES, reelItem!!.verificationStatus)
        assertNotNull(reelItem.crossAppGroupId)

        val groups = engine.buildCrossAppGroups(repository.loadCapturedKnowledge())
        assertEquals(1, groups.size)
        assertTrue(groups.single().distinctApps.containsAll(setOf("Google Chrome", "Instagram")))
        assertTrue(repository.loadNotes().any { it.title.startsWith("Cross-App Synthesis:") })
    }

    @Test
    fun whatsAppAwarenessCapturesNotesRespectsAutoSendSafetyGateAndBlocksOtp() = runBlocking {
        val sentReplies = mutableListOf<Pair<String, String>>()
        val engine = WhatsAppAwarenessEngine(
            repository = repository,
            directReplySender = { key, text ->
                sentReplies.add(key to text)
                Result.success("Direct reply sent via Android RemoteInput.")
            }
        )

        // 1. Academic / tuition notification without autoSend rule -> captures note & draft, never auto-sends
        val studyOutcome = engine.processNotification(
            CapturedNotificationItem(
                key = "wa-key-1",
                packageName = "com.whatsapp",
                title = "Physics Tuition Group",
                text = "Tomorrow's tuition class will focus on electromagnetism homework chapter 4.",
                postedAtMs = 1_790_000_000_000L,
                conversationTitle = "Physics Tuition Group",
                senderName = "Prof. Rao",
                hasDirectReplyAction = true,
                isGroupConversation = true
            )
        )
        assertNotNull(studyOutcome)
        assertEquals(WhatsAppActionOutcomeStatus.DRAFT_PREPARED, studyOutcome!!.outcomeStatus)
        assertTrue(sentReplies.isEmpty())
        assertTrue(repository.loadNotes().isNotEmpty())

        // 2. OTP message -> blocked cleanly
        val otpOutcome = engine.processNotification(
            CapturedNotificationItem(
                key = "wa-key-2",
                packageName = "com.whatsapp",
                title = "Alerts",
                text = "Your OTP code is 991244 for login.",
                postedAtMs = 1_790_000_010_000L,
                sensitiveRedacted = true,
                hasDirectReplyAction = true
            )
        )
        assertNotNull(otpOutcome)
        assertEquals(WhatsAppActionOutcomeStatus.BLOCKED_POLICY, otpOutcome!!.outcomeStatus)
        assertTrue(sentReplies.isEmpty())

        // 3. Enabled & pre-approved rule with direct-reply capability -> sends reply & logs AUTO_SENT
        repository.upsertWhatsAppWatchRule(
            WhatsAppWatchRule(
                id = "rule-parent",
                name = "Parent Check-in",
                contactOrGroupFilter = "Mom",
                topicKeywords = listOf("reached", "safe"),
                replyTemplate = "Reached safely, will call shortly.",
                autoSendApproved = true,
                enabled = true
            )
        )
        val autoReplyOutcome = engine.processNotification(
            CapturedNotificationItem(
                key = "wa-key-3",
                packageName = "com.whatsapp",
                title = "Mom",
                text = "Did you reach home safe?",
                postedAtMs = 1_790_000_020_000L,
                conversationTitle = "Mom",
                senderName = "Mom",
                hasDirectReplyAction = true
            )
        )
        assertNotNull(autoReplyOutcome)
        assertEquals(WhatsAppActionOutcomeStatus.AUTO_SENT, autoReplyOutcome!!.outcomeStatus)
        assertEquals(1, sentReplies.size)
        assertEquals("Reached safely, will call shortly.", sentReplies.single().second)
    }

    @Test
    fun financialMarketEngineClassifiesEvidenceDetectsConflictsAndEnforcesSafetyGuard() = runBlocking {
        val engine = FinancialMarketResearchEngine(
            webResearch = WebResearchEngine(allowPrivateHostsForTesting = true),
            knowledgeEngine = AutomaticKnowledgeCaptureEngine(repository)
        )

        val blocked = engine.conductMarketResearch("Buy 50 shares of NIFTY ETF right now at market price")
        assertTrue(blocked.blockedBySafety)

        val mixedReport = WebResearchReport(
            query = "NIFTY RBI outlook",
            sources = listOf(
                WebSourceDocument(
                    url = "https://source-a.example/report",
                    title = "Q2 Macro Bulletin",
                    retrievedFacts = listOf(
                        "Strong earnings growth and cooling inflation supported index expansion.",
                        "GDP growth is expected to remain resilient next quarter."
                    ),
                    snippet = ""
                ),
                WebSourceDocument(
                    url = "https://source-b.example/risk",
                    title = "Global Liquidity Note",
                    retrievedFacts = listOf(
                        "Foreign fund outflow and global volatility triggered sector decline.",
                        "Oil inflation spike may pressure margins."
                    ),
                    snippet = ""
                )
            ),
            skippedSources = emptyList()
        )
        val analyzedMixed = engine.analyzeReport("NIFTY macro", mixedReport, watchlist = listOf("NIFTY"))
        assertEquals(MarketEvidenceClassification.MIXED_OR_UNCERTAIN, analyzedMixed.classification)
        assertTrue(analyzedMixed.sourceConflicts.isNotEmpty())
        assertTrue(analyzedMixed.speculationOrForwardClaims.any { it.contains("expected to") || it.contains("may") })

        val insufficient = engine.analyzeReport(
            "Smallcap note",
            WebResearchReport(query = "Smallcap", sources = emptyList(), skippedSources = emptyList())
        )
        assertEquals(MarketEvidenceClassification.INSUFFICIENT_EVIDENCE, insufficient.classification)

        val favourable = engine.analyzeReport(
            "Tech earnings",
            WebResearchReport(
                query = "Tech earnings",
                sources = listOf(
                    WebSourceDocument(
                        url = "https://source-c.example/earnings",
                        title = "Earnings Release",
                        retrievedFacts = listOf(
                            "Cloud division reported record revenue growth.",
                            "Operating surplus and strong earnings beat estimates cleanly."
                        ),
                        snippet = ""
                    )
                ),
                skippedSources = emptyList()
            )
        )
        assertEquals(MarketEvidenceClassification.FAVOURABLE_FACTORS, favourable.classification)
    }

    @Test
    fun instagramReelsEngineFiltersFluffExpandsCaptionsAndRespectsSessionCaps() = runBlocking {
        val fluff = InstagramReelsResearchEngine.evaluateReelContent(
            reelIndex = 1,
            titleOrHook = "100x secret",
            captionText = "Link in bio! Comment WIN and DM me for guaranteed profit! Follow me for part 2!",
            subtitleOrOcrText = "",
            sourceUrl = "instagram://reel/1",
            topic = "Investing"
        )
        assertTrue(fluff.isPromotionalOrFluff)

        val educational = InstagramReelsResearchEngine.evaluateReelContent(
            reelIndex = 2,
            titleOrHook = "How Index Expense Ratios Compound Over Time",
            captionText = "The difference between a 0.1% index fund ratio and a 1.5% active fee works by compounding annually. Example: on 20-year horizons the cost gap illustrates why expense ratio matters.",
            subtitleOrOcrText = "Step 1: check expense ratio formula before comparing returns.",
            sourceUrl = "https://www.instagram.com/reel/edu2",
            topic = "Index Funds Expense Ratio"
        )
        assertFalse(educational.isPromotionalOrFluff)
        assertTrue(educational.educationalSubstanceScore >= InstagramReelsResearchEngine.MIN_EDUCATIONAL_SCORE)

        val prefs = context.getSharedPreferences("test_reels_policy", Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        val policy = ContinuousAwarenessPolicy(prefs).apply {
            setAwarenessEnabled(true)
            setPackageAuthorized("com.instagram.android", true)
            setReelLimits(maxReels = 2, maxMinutes = 3)
        }

        val expandCalls = mutableListOf<String>()
        var scrollIndex = 0
        val fakeOps = object : PlatformAutomationOps {
            override fun isDeviceLocked(): Boolean = false
            override fun isAccessibilityConnected(): Boolean = true
            override fun isPackageInstalled(packageName: String): Boolean = packageName == "com.instagram.android"
            override fun resolveInstalledApp(query: String): ResolvedAppInfo? = ResolvedAppInfo("com.instagram.android", "Instagram")
            override fun launchAppPackage(packageName: String): Result<String> = Result.success("Opened")
            override fun launchDeepLink(url: String, targetPackage: String?): Result<String> = Result.success("Opened")
            override fun sendTextShareIntent(text: String, targetPackage: String?): Result<String> = Result.success("Shared")
            override fun inspectScreen(): AccessibilityActionOutcome = AccessibilityActionOutcome(
                success = true,
                message = "Instagram",
                verifiedSnapshot = ScreenTreeSnapshot(
                    packageName = "com.instagram.android",
                    nodes = listOf(
                        UiNodeSnapshot(
                            index = 0,
                            viewIdResourceName = "caption",
                            className = "android.widget.TextView",
                            text = if (scrollIndex == 0) {
                                "Compound interest formula works by reinvesting returns step by step over multi-year index investing horizons."
                            } else {
                                "Link in bio DM me for guaranteed profit follow for part 2"
                            },
                            contentDescription = "",
                            bounds = UiNodeBounds(0, 0, 100, 100),
                            clickable = false,
                            editable = false,
                            scrollable = false,
                            focused = false,
                            isPasswordMasked = false,
                            isHeading = true
                        ),
                        UiNodeSnapshot(
                            index = 1,
                            viewIdResourceName = "more_btn",
                            className = "android.widget.TextView",
                            text = "more",
                            contentDescription = "",
                            bounds = UiNodeBounds(0, 110, 80, 140),
                            clickable = true,
                            editable = false,
                            scrollable = false,
                            focused = false,
                            isPasswordMasked = false,
                            isExpandable = true
                        )
                    )
                )
            )
            override suspend fun tapElement(query: String): AccessibilityActionOutcome = AccessibilityActionOutcome(true, "Tapped")
            override suspend fun tapCoordinates(x: Float, y: Float): AccessibilityActionOutcome = AccessibilityActionOutcome(true, "Tapped")
            override suspend fun typeText(targetQuery: String?, text: String): AccessibilityActionOutcome = AccessibilityActionOutcome(true, "Typed")
            override suspend fun expandContent(query: String): AccessibilityActionOutcome {
                expandCalls.add(query)
                return AccessibilityActionOutcome(true, "Expanded")
            }
            override suspend fun scroll(direction: String): AccessibilityActionOutcome {
                scrollIndex++
                return AccessibilityActionOutcome(true, "Scrolled")
            }
            override suspend fun globalNavigation(action: String): AccessibilityActionOutcome = AccessibilityActionOutcome(true, "Back")
            override suspend fun understandScreen(includeOcr: Boolean, imageUri: String?, explainPrompt: String?): ScreenUnderstandingResult =
                ScreenUnderstandingResult(
                    success = true,
                    sourcesUsed = setOf(CaptureSource.ACCESSIBILITY_TREE),
                    foregroundPackage = "com.instagram.android",
                    extractedText = if (scrollIndex == 0) "Because compounding accelerates over 15 years." else "DM me promo",
                    uiSummary = "Instagram Reel",
                    explanation = null,
                    limitations = emptyList(),
                    headings = listOf(if (scrollIndex == 0) "Index Compounding Lesson #$scrollIndex" else "100x Fluff #$scrollIndex"),
                    detectedUrls = listOf("https://www.instagram.com/reel/$scrollIndex")
                )
            override fun isNotificationAccessGranted(): Boolean = false
            override fun isNotificationPolicyEnabled(): Boolean = false
            override fun recentNotifications(): List<CapturedNotificationItem> = emptyList()
        }

        val reelsEngine = InstagramReelsResearchEngine(
            automationOps = fakeOps,
            awarenessPolicy = policy,
            knowledgeEngine = AutomaticKnowledgeCaptureEngine(repository)
        )
        val result = reelsEngine.inspectAssignedReelsTopic(
            topic = "Compound Interest Investing",
            stepDelayMs = 0L
        )
        assertTrue(result.completedCleanly)
        assertEquals(2, result.reelsInspected)
        assertEquals(1, result.educationalSavedCount)
        assertEquals(1, result.skippedFluffCount)
        assertTrue(expandCalls.isNotEmpty())
        assertEquals(1, repository.loadCapturedKnowledge().size)
    }
}
