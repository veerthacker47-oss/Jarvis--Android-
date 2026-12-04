package com.jarvis.assistant.automation

import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.agents.ApprovalDecision
import com.jarvis.assistant.agents.ApprovalGate
import com.jarvis.assistant.agents.ToolExecutionContext
import com.jarvis.assistant.agents.ToolSandbox
import com.jarvis.assistant.agents.WebResearchEngine
import com.jarvis.assistant.domain.model.ToolId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DeviceAutomationBridgeTest {

    private class FakePlatformOps : PlatformAutomationOps {
        var locked = false
        var axConnected = true
        var notifAccessGranted = true
        var notifPolicyEnabled = true
        val installedApps = mutableMapOf(
            "com.whatsapp" to "WhatsApp",
            "com.instagram.android" to "Instagram",
            "com.android.settings" to "Settings"
        )
        val launchedPackages = mutableListOf<String>()
        val launchedLinks = mutableListOf<String>()
        val notifications = mutableListOf<CapturedNotificationItem>()
        var activePackage = "com.jarvis.assistant"
        var screenNodes = emptyList<UiNodeSnapshot>()
        var failNextTap = false
        var ocrReport = ScreenUnderstandingResult(
            success = true,
            sourcesUsed = setOf(CaptureSource.ACCESSIBILITY_TREE, CaptureSource.ACCESSIBILITY_SCREENSHOT_OCR),
            foregroundPackage = "com.android.settings",
            extractedText = "Wi-Fi Connected",
            uiSummary = "Network & internet [clickable]",
            explanation = "Device settings network page.",
            limitations = emptyList()
        )

        override fun isDeviceLocked(): Boolean = locked
        override fun isAccessibilityConnected(): Boolean = axConnected
        override fun isPackageInstalled(packageName: String): Boolean = packageName in installedApps
        override fun resolveInstalledApp(query: String): ResolvedAppInfo? {
            val q = query.lowercase()
            val entry = installedApps.entries.firstOrNull {
                it.key.lowercase() == q || it.value.lowercase().contains(q)
            } ?: return null
            return ResolvedAppInfo(entry.key, entry.value)
        }

        override fun launchAppPackage(packageName: String): Result<String> {
            launchedPackages.add(packageName)
            activePackage = packageName
            return Result.success("Launched $packageName")
        }

        override fun launchDeepLink(url: String, targetPackage: String?): Result<String> {
            if (!url.startsWith("https://") && !url.startsWith("http://") && !url.startsWith("mailto:") && !url.startsWith("tel:")) {
                return Result.failure(SecurityException("Disallowed URI scheme"))
            }
            launchedLinks.add(url)
            if (targetPackage != null) activePackage = targetPackage
            return Result.success("Opened link")
        }

        override fun sendTextShareIntent(text: String, targetPackage: String?): Result<String> {
            if (targetPackage != null) activePackage = targetPackage
            return Result.success("Shared text draft")
        }

        override fun inspectScreen(): AccessibilityActionOutcome {
            if (!axConnected) return AccessibilityActionOutcome(false, "Accessibility disconnected")
            return AccessibilityActionOutcome(
                success = true,
                message = "Active: $activePackage",
                verifiedSnapshot = ScreenTreeSnapshot(packageName = activePackage, nodes = screenNodes)
            )
        }

        override suspend fun tapElement(query: String): AccessibilityActionOutcome {
            if (failNextTap) {
                return AccessibilityActionOutcome(false, "Target '$query' not found on screen.")
            }
            return AccessibilityActionOutcome(
                success = true,
                message = "Tapped '$query' cleanly.",
                verifiedSnapshot = ScreenTreeSnapshot(packageName = activePackage, nodes = screenNodes)
            )
        }

        override suspend fun tapCoordinates(x: Float, y: Float): AccessibilityActionOutcome =
            AccessibilityActionOutcome(true, "Tapped ($x, $y)")

        override suspend fun typeText(targetQuery: String?, text: String): AccessibilityActionOutcome =
            AccessibilityActionOutcome(true, "Typed into ${targetQuery ?: "focused field"}")

        override suspend fun scroll(direction: String): AccessibilityActionOutcome =
            AccessibilityActionOutcome(true, "Scrolled $direction")

        override suspend fun globalNavigation(action: String): AccessibilityActionOutcome =
            AccessibilityActionOutcome(true, "Executed global $action")

        override suspend fun understandScreen(includeOcr: Boolean, imageUri: String?, explainPrompt: String?): ScreenUnderstandingResult =
            ocrReport

        override fun isNotificationAccessGranted(): Boolean = notifAccessGranted
        override fun isNotificationPolicyEnabled(): Boolean = notifPolicyEnabled
        override fun recentNotifications(): List<CapturedNotificationItem> = notifications
    }

    @Test
    fun enforcesLockScreenIntentDispatchApprovalAndVerifiedWorkflows() = runBlocking {
        val tempDir = Files.createTempDirectory("device_bridge_test").toFile()
        try {
            val registry = AgentRegistry(File(tempDir, "registry.json"))
            val workspaceDir = File(tempDir, "workspace").apply { mkdirs() }
            val fakeOps = FakePlatformOps()
            val gate = ApprovalGate()
            val bridge = AndroidDeviceAutomationBridge(fakeOps, workspaceDir)
            val sandbox = ToolSandbox(
                webResearch = WebResearchEngine(),
                approvalGate = gate,
                deviceBridge = bridge
            )

            val phoneAgent = registry.findById(AgentRegistry.ID_PHONE_OPERATOR)!!
            val ctx = ToolExecutionContext(
                runId = "run-dev-1",
                agent = phoneAgent,
                pauseCheckpoint = {},
                onApprovalStateChanged = {}
            )

            // 1. Intent launching resolves installed app & verifies foreground transition
            val launchOk = sandbox.invokeTool(
                ctx,
                ToolId.INTENT_LAUNCHER.name,
                """{"target":"Settings","summary":"Open Android Settings"}"""
            )
            assertTrue(launchOk.success)
            assertTrue(launchOk.output.contains("Verified active window: com.android.settings"))

            // Missing app & unsafe URI scheme fail honestly
            val missingApp = sandbox.invokeTool(
                ctx,
                ToolId.INTENT_LAUNCHER.name,
                """{"target":"NonExistentBankApp"}"""
            )
            assertFalse(missingApp.success)
            assertEquals("App not installed", missingApp.blockedReason)

            val badScheme = sandbox.invokeTool(
                ctx,
                ToolId.INTENT_LAUNCHER.name,
                """{"url":"file:///etc/passwd"}"""
            )
            assertFalse(badScheme.success)
            assertEquals("Intent launch failed", badScheme.blockedReason)

            // 2. Locked device blocks sensitive accessibility automation & explains unlock needed
            fakeOps.locked = true
            val approveLocked = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val lockedRes = sandbox.invokeTool(
                ctx,
                ToolId.ACCESSIBILITY_UI.name,
                """{"action":"tap","target":"Wi-Fi","summary":"Tap Wi-Fi setting"}"""
            )
            approveLocked.await()
            assertFalse(lockedRes.success)
            assertEquals("Device locked", lockedRes.blockedReason)
            assertTrue(lockedRes.output.contains("unlock"))

            // 3. Unlocked + Approved multi-step workflow halts cleanly on failed step without faking success
            fakeOps.locked = false
            fakeOps.failNextTap = true
            val approveWorkflow = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val workflowFail = sandbox.invokeTool(
                ctx,
                ToolId.ACCESSIBILITY_UI.name,
                """{"summary":"Navigate and tap missing button","steps":[{"action":"scroll","direction":"down"},{"action":"tap","target":"Missing"}]}"""
            )
            approveWorkflow.await()
            assertFalse(workflowFail.success)
            assertTrue(workflowFail.output.contains("Workflow stopped at step 2"))

            // 4. Disconnected Accessibility service reports failure cleanly
            fakeOps.failNextTap = false
            fakeOps.axConnected = false
            val approveDisconnected = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val axOff = sandbox.invokeTool(
                ctx,
                ToolId.ACCESSIBILITY_UI.name,
                """{"action":"inspect_screen","summary":"Read UI"}"""
            )
            approveDisconnected.await()
            assertFalse(axOff.success)
            assertEquals("Accessibility service disabled", axOff.blockedReason)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun enforcesWhatsAppInstagramOtpGuardrailsNotificationFiltersAndWorkspaceFiles() = runBlocking {
        val tempDir = Files.createTempDirectory("social_notif_file_test").toFile()
        try {
            val registry = AgentRegistry(File(tempDir, "registry.json"))
            val workspaceDir = File(tempDir, "workspace").apply { mkdirs() }
            val fakeOps = FakePlatformOps()
            val gate = ApprovalGate()
            val bridge = AndroidDeviceAutomationBridge(fakeOps, workspaceDir)
            val sandbox = ToolSandbox(
                webResearch = WebResearchEngine(),
                approvalGate = gate,
                deviceBridge = bridge
            )

            // A. WhatsApp message requires approval -> builds wa.me draft -> detects login/OTP screen if shown
            val waAgent = registry.findById(AgentRegistry.ID_WHATSAPP)!!
            val waCtx = ToolExecutionContext("run-wa", waAgent, {}, {})
            fakeOps.screenNodes = listOf(
                UiNodeSnapshot(0, null, "TextView", "Enter your 6-digit OTP verification code", "", UiNodeBounds(0, 0, 200, 80), false, false, false, false, false)
            )
            val approveWaOtp = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val waOtpRes = sandbox.invokeTool(
                waCtx,
                ToolId.WHATSAPP_FLOW.name,
                """{"phone":"+15551234567","text":"On my way","summary":"Send WhatsApp to +15551234567"}"""
            )
            approveWaOtp.await()
            assertFalse(waOtpRes.success)
            assertEquals("Platform auth/OTP screen", waOtpRes.blockedReason)

            // Normal WhatsApp screen verifies package without pretending silent background send
            fakeOps.screenNodes = listOf(
                UiNodeSnapshot(0, "send", "Button", "Send", "", UiNodeBounds(0, 0, 100, 80), true, false, false, false, false)
            )
            val approveWaOk = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val waOk = sandbox.invokeTool(
                waCtx,
                ToolId.WHATSAPP_FLOW.name,
                """{"phone":"+15551234567","text":"Running 5 minutes late","summary":"Prepare WhatsApp message"}"""
            )
            approveWaOk.await()
            assertTrue(waOk.success)
            assertTrue(fakeOps.launchedLinks.any { it.startsWith("https://wa.me/15551234567") })
            assertTrue(waOk.output.contains("com.whatsapp"))

            // B. Notification access denies when user toggle or OS permission is off, succeeds cleanly when both active
            val phoneAgent = registry.findById(AgentRegistry.ID_PHONE_OPERATOR)!!
            val phoneCtx = ToolExecutionContext("run-notif", phoneAgent, {}, {})
            fakeOps.notifPolicyEnabled = false
            val approveNotifDenied = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val notifBlocked = sandbox.invokeTool(
                phoneCtx,
                ToolId.NOTIFICATIONS.name,
                """{"target":"whatsapp","summary":"Check WhatsApp notifications"}"""
            )
            approveNotifDenied.await()
            assertFalse(notifBlocked.success)
            assertEquals("Notification reader disabled by user", notifBlocked.blockedReason)

            fakeOps.notifPolicyEnabled = true
            fakeOps.notifications.add(
                CapturedNotificationItem(
                    key = "k1",
                    packageName = "com.whatsapp",
                    title = "Sam",
                    text = "Dinner at 8?",
                    postedAtMs = 1_000L
                )
            )
            val approveNotifOk = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val notifOk = sandbox.invokeTool(
                phoneCtx,
                ToolId.NOTIFICATIONS.name,
                """{"target":"whatsapp","summary":"Check WhatsApp notifications"}"""
            )
            approveNotifOk.await()
            assertTrue(notifOk.success)
            assertTrue(notifOk.output.contains("Sam: Dinner at 8?"))

            // C. Workspace file manager blocks traversal (..) and supports approved CRUD
            val fileAgent = registry.findById(AgentRegistry.ID_FILES)!!
            val fileCtx = ToolExecutionContext("run-file", fileAgent, {}, {})
            val approveTraversal = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val traversalRes = sandbox.invokeTool(
                fileCtx,
                ToolId.FILE_MANAGER.name,
                """{"action":"read","filename":"../secret.txt","summary":"Read parent file"}"""
            )
            approveTraversal.await()
            assertFalse(traversalRes.success)
            assertEquals("Invalid filename", traversalRes.blockedReason)

            val approveWrite = async(Dispatchers.Default) {
                val req = withTimeout(2_000L) { gate.currentPending.first { it != null }!! }
                gate.resolve(req.id, ApprovalDecision.APPROVED)
            }
            val writeOk = sandbox.invokeTool(
                fileCtx,
                ToolId.FILE_MANAGER.name,
                """{"action":"write","filename":"plan.txt","content":"Step 1 complete","summary":"Save plan.txt"}"""
            )
            approveWrite.await()
            assertTrue(writeOk.success)
            assertTrue(File(workspaceDir, "plan.txt").exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
