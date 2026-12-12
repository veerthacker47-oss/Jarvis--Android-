package com.jarvis.assistant.automation

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.jarvis.assistant.agents.DeviceAutomationBridge
import com.jarvis.assistant.agents.ToolSandboxResult
import com.jarvis.assistant.domain.model.ToolId
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.URLEncoder

data class ResolvedAppInfo(
    val packageName: String,
    val label: String
)

interface PlatformAutomationOps {
    fun isDeviceLocked(): Boolean
    fun isAccessibilityConnected(): Boolean
    fun resolveInstalledApp(query: String): ResolvedAppInfo?
    fun isPackageInstalled(packageName: String): Boolean
    fun launchAppPackage(packageName: String): Result<String>
    fun launchDeepLink(url: String, targetPackage: String? = null): Result<String>
    fun sendTextShareIntent(text: String, targetPackage: String?): Result<String>
    fun inspectScreen(): AccessibilityActionOutcome
    suspend fun tapElement(query: String): AccessibilityActionOutcome
    suspend fun tapTarget(
        query: String?,
        elementId: String? = null,
        nodeIndex: Int? = null
    ): AccessibilityActionOutcome = tapElement(query ?: elementId ?: "#${nodeIndex ?: 0}")
    suspend fun tapCoordinates(x: Float, y: Float): AccessibilityActionOutcome
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): AccessibilityActionOutcome =
        scroll(if (y2 < y1) "down" else "up")
    suspend fun typeText(targetQuery: String?, text: String): AccessibilityActionOutcome
    suspend fun scroll(direction: String): AccessibilityActionOutcome
    suspend fun expandContent(targetQuery: String? = null): AccessibilityActionOutcome =
        AccessibilityActionOutcome(false, "Content expansion not implemented in this platform bridge.")
    suspend fun readAndScroll(
        maxScrolls: Int = 3,
        expandFirst: Boolean = true,
        direction: String = "down"
    ): AccessibilityActionOutcome = scroll(direction)
    suspend fun globalNavigation(action: String): AccessibilityActionOutcome
    suspend fun understandScreen(includeOcr: Boolean, imageUri: String?, explainPrompt: String?): ScreenUnderstandingResult
    fun screenDimensions(): Pair<Int, Int> {
        val snap = inspectScreen().verifiedSnapshot
        return (snap?.screenWidthPx ?: 0) to (snap?.screenHeightPx ?: 0)
    }
    fun isNotificationAccessGranted(): Boolean
    fun isNotificationPolicyEnabled(): Boolean
    fun recentNotifications(): List<CapturedNotificationItem>
}

class AndroidPlatformAutomationOps(
    private val context: Context,
    private val screenEngine: ScreenUnderstandingEngine,
    private val notificationPolicy: NotificationAccessPolicy
) : PlatformAutomationOps {

    override fun isDeviceLocked(): Boolean = DeviceSecurityGuard.isDeviceLocked(context)

    override fun isAccessibilityConnected(): Boolean = AccessibilityBridge.connected.value

    override fun isPackageInstalled(packageName: String): Boolean =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)

    override fun resolveInstalledApp(query: String): ResolvedAppInfo? {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return null

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.queryIntentActivities(launcherIntent, 0)
        }

        val exactPkg = matches.firstOrNull {
            it.activityInfo.packageName.equals(clean, ignoreCase = true)
        }
        if (exactPkg != null) {
            return ResolvedAppInfo(
                packageName = exactPkg.activityInfo.packageName,
                label = exactPkg.loadLabel(context.packageManager).toString()
            )
        }

        val byLabel = matches.firstOrNull {
            it.loadLabel(context.packageManager).toString().lowercase().contains(clean) ||
                it.activityInfo.packageName.lowercase().contains(clean)
        } ?: return null

        return ResolvedAppInfo(
            packageName = byLabel.activityInfo.packageName,
            label = byLabel.loadLabel(context.packageManager).toString()
        )
    }

    override fun launchAppPackage(packageName: String): Result<String> {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: return Result.failure(IllegalStateException("Package '$packageName' has no launchable activity."))
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(launchIntent)
            "Launched app $packageName."
        }
    }

    override fun launchDeepLink(url: String, targetPackage: String?): Result<String> {
        val uri = runCatching { Uri.parse(url.trim()) }.getOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid URI."))
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme !in PERMITTED_LINK_SCHEMES) {
            return Result.failure(SecurityException("Disallowed URI scheme '$scheme'. Only https/http/mailto/tel/geo permitted."))
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
        return runCatching {
            context.startActivity(intent)
            "Opened permitted link ($scheme)."
        }
    }

    override fun sendTextShareIntent(text: String, targetPackage: String?): Result<String> {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!targetPackage.isNullOrBlank()) {
                setPackage(targetPackage)
            }
        }
        return runCatching {
            context.startActivity(intent)
            "Dispatched share draft to ${targetPackage ?: "chooser"}."
        }
    }

    override fun inspectScreen(): AccessibilityActionOutcome = AccessibilityBridge.inspectScreenNow()

    override suspend fun tapElement(query: String): AccessibilityActionOutcome = AccessibilityBridge.tapElement(query)

    override suspend fun tapTarget(
        query: String?,
        elementId: String?,
        nodeIndex: Int?
    ): AccessibilityActionOutcome = AccessibilityBridge.tapElement(
        query = query ?: elementId ?: "",
        elementId = elementId,
        nodeIndex = nodeIndex
    )

    override suspend fun tapCoordinates(x: Float, y: Float): AccessibilityActionOutcome =
        AccessibilityBridge.tapCoordinates(x, y)

    override suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): AccessibilityActionOutcome =
        AccessibilityBridge.swipe(x1, y1, x2, y2)

    override suspend fun typeText(targetQuery: String?, text: String): AccessibilityActionOutcome =
        AccessibilityBridge.typeText(targetQuery, text)

    override suspend fun scroll(direction: String): AccessibilityActionOutcome = AccessibilityBridge.scroll(direction)

    override fun screenDimensions(): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    override suspend fun expandContent(targetQuery: String?): AccessibilityActionOutcome =
        AccessibilityBridge.expandContent(targetQuery)

    override suspend fun readAndScroll(
        maxScrolls: Int,
        expandFirst: Boolean,
        direction: String
    ): AccessibilityActionOutcome = AccessibilityBridge.readAndScrollSequence(
        maxScrolls = maxScrolls,
        expandFirst = expandFirst,
        direction = direction
    )

    override suspend fun globalNavigation(action: String): AccessibilityActionOutcome =
        AccessibilityBridge.globalNavigation(action)

    override suspend fun understandScreen(
        includeOcr: Boolean,
        imageUri: String?,
        explainPrompt: String?
    ): ScreenUnderstandingResult {
        return if (!imageUri.isNullOrBlank()) {
            screenEngine.recognizeImageUri(imageUri, explainPrompt)
        } else {
            screenEngine.understandCurrentScreen(includeOcrScreenshot = includeOcr, explainPrompt = explainPrompt)
        }
    }

    override fun isNotificationAccessGranted(): Boolean {
        val enabled = android.provider.Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        return enabled.split(':').any { flat ->
            android.content.ComponentName.unflattenFromString(flat)?.packageName == context.packageName
        }
    }

    override fun isNotificationPolicyEnabled(): Boolean = notificationPolicy.isReaderEnabled()

    override fun recentNotifications(): List<CapturedNotificationItem> = NotificationBridge.recentItems.value

    companion object {
        private val PERMITTED_LINK_SCHEMES = setOf("https", "http", "mailto", "tel", "geo")
    }
}

/**
 * Clean-room Phase 6 DeviceAutomationBridge connected to ToolSandbox & ApprovalGate.
 * Enforces device lock-state checks, permission checks, auth/OTP refusal, verified outcomes,
 * and honest incomplete reporting.
 */
class AndroidDeviceAutomationBridge(
    private val ops: PlatformAutomationOps,
    private val workspaceFilesDir: File
) : DeviceAutomationBridge {

    val platformOps: PlatformAutomationOps get() = ops

    constructor(
        context: Context,
        screenEngine: ScreenUnderstandingEngine,
        notificationPolicy: NotificationAccessPolicy
    ) : this(
        ops = AndroidPlatformAutomationOps(context.applicationContext, screenEngine, notificationPolicy),
        workspaceFilesDir = File(context.applicationContext.filesDir, "workspace").apply { mkdirs() }
    )

    override suspend fun executeAction(toolId: ToolId, params: JsonObject): ToolSandboxResult {
        if (toolId != ToolId.FILE_MANAGER && toolId != ToolId.NOTIFICATIONS && ops.isDeviceLocked()) {
            return ToolSandboxResult(
                toolId = toolId,
                success = false,
                output = "Device is currently locked. Please unlock your Samsung Galaxy A17 before running ${toolId.label}.",
                blockedReason = "Device locked"
            )
        }

        return when (toolId) {
            ToolId.INTENT_LAUNCHER -> handleIntentLauncher(params)
            ToolId.ACCESSIBILITY_UI -> handleAccessibilityUi(params)
            ToolId.SCREEN_OCR -> handleScreenOcr(params)
            ToolId.WHATSAPP_FLOW -> handleWhatsAppFlow(params)
            ToolId.INSTAGRAM_FLOW -> handleInstagramFlow(params)
            ToolId.NOTIFICATIONS -> handleNotifications(params)
            ToolId.FILE_MANAGER -> handleWorkspaceFileManager(params)
            else -> ToolSandboxResult(
                toolId = toolId,
                success = false,
                output = "${toolId.label} is not handled by AndroidDeviceAutomationBridge.",
                blockedReason = "Unsupported device tool"
            )
        }
    }

    private suspend fun handleIntentLauncher(params: JsonObject): ToolSandboxResult {
        val url = params.stringField("url")
        val target = params.stringField("target") ?: params.stringField("app") ?: params.stringField("details")

        if (!url.isNullOrBlank() && (url.contains("://") || url.startsWith("mailto:") || url.startsWith("tel:") || url.startsWith("geo:"))) {
            val res = ops.launchDeepLink(url)
            return res.fold(
                onSuccess = { msg ->
                    val verifiedNote = verifyForegroundTransition(expectedPackage = null)
                    ToolSandboxResult(ToolId.INTENT_LAUNCHER, true, "$msg $verifiedNote".trim())
                },
                onFailure = { err ->
                    ToolSandboxResult(
                        ToolId.INTENT_LAUNCHER,
                        false,
                        "Failed to open link: ${err.message ?: "no handler"}",
                        blockedReason = "Intent launch failed"
                    )
                }
            )
        }

        if (target.isNullOrBlank()) {
            return ToolSandboxResult(
                ToolId.INTENT_LAUNCHER,
                false,
                "Provide an app name, package name, or deep-link 'url' to launch.",
                blockedReason = "Missing launch target"
            )
        }

        val resolved = ops.resolveInstalledApp(target)
            ?: return ToolSandboxResult(
                ToolId.INTENT_LAUNCHER,
                false,
                "Could not find an installed launchable app matching '$target'.",
                blockedReason = "App not installed"
            )

        val launched = ops.launchAppPackage(resolved.packageName)
        return launched.fold(
            onSuccess = {
                val verification = verifyForegroundTransition(expectedPackage = resolved.packageName)
                ToolSandboxResult(
                    ToolId.INTENT_LAUNCHER,
                    true,
                    "Launched ${resolved.label} (${resolved.packageName}). $verification".trim()
                )
            },
            onFailure = { err ->
                ToolSandboxResult(
                    ToolId.INTENT_LAUNCHER,
                    false,
                    "Unable to launch ${resolved.label}: ${err.message}",
                    blockedReason = "Launch failed"
                )
            }
        )
    }

    private suspend fun handleAccessibilityUi(params: JsonObject): ToolSandboxResult {
        if (!ops.isAccessibilityConnected()) {
            return ToolSandboxResult(
                toolId = ToolId.ACCESSIBILITY_UI,
                success = false,
                output = "Accessibility Service is disabled or disconnected. Enable J.A.R.V.I.S. in Settings -> Permissions -> Accessibility Service first.",
                blockedReason = "Accessibility service disabled"
            )
        }

        // Check for multi-step JSON array workflow if supplied
        val stepsArray: JsonArray? = runCatching { params["steps"]?.jsonArray }.getOrNull()
        if (stepsArray != null && stepsArray.isNotEmpty()) {
            return executeAccessibilityWorkflow(stepsArray)
        }

        val action = (params.stringField("action") ?: "inspect_screen").lowercase()
        val target = params.stringField("target") ?: params.stringField("query")
        val text = params.stringField("text") ?: params.stringField("details")

        val outcome = when (action) {
            "inspect", "inspect_screen", "read", "read_screen" -> ops.inspectScreen()
            "tap", "click" -> {
                if (target.isNullOrBlank()) {
                    return ToolSandboxResult(ToolId.ACCESSIBILITY_UI, false, "Missing 'target' label or view ID to tap.", "Invalid input")
                }
                ops.tapElement(target)
            }
            "tap_xy" -> {
                val x = params.stringField("x")?.toFloatOrNull()
                val y = params.stringField("y")?.toFloatOrNull()
                if (x == null || y == null) {
                    return ToolSandboxResult(ToolId.ACCESSIBILITY_UI, false, "Provide numeric 'x' and 'y' coordinates for tap_xy.", "Invalid input")
                }
                ops.tapCoordinates(x, y)
            }
            "type", "input", "set_text" -> {
                if (text.isNullOrBlank()) {
                    return ToolSandboxResult(ToolId.ACCESSIBILITY_UI, false, "Missing 'text' payload to type.", "Invalid input")
                }
                ops.typeText(target, text)
            }
            "scroll" -> ops.scroll(params.stringField("direction") ?: target ?: "down")
            "expand", "show_more", "see_more", "read_more" -> ops.expandContent(target)
            "read_and_scroll", "inspect_deep", "scroll_read" -> {
                val maxScrolls = params.stringField("max_scrolls")?.toIntOrNull() ?: 3
                val direction = params.stringField("direction") ?: "down"
                ops.readAndScroll(maxScrolls = maxScrolls, expandFirst = true, direction = direction)
            }
            "back", "home", "recents", "notifications", "quick_settings", "global_action" -> {
                val nav = if (action == "global_action") (target ?: "back") else action
                ops.globalNavigation(nav)
            }
            else -> AccessibilityActionOutcome(false, "Unknown Accessibility action '$action'.")
        }

        return ToolSandboxResult(
            toolId = ToolId.ACCESSIBILITY_UI,
            success = outcome.success,
            output = outcome.message,
            blockedReason = if (outcome.success) null else "Accessibility action failed"
        )
    }

    private suspend fun executeAccessibilityWorkflow(steps: JsonArray): ToolSandboxResult {
        val log = mutableListOf<String>()
        for ((idx, el) in steps.take(MAX_WORKFLOW_STEPS).withIndex()) {
            val stepObj = runCatching { el.jsonObject }.getOrNull()
                ?: return ToolSandboxResult(ToolId.ACCESSIBILITY_UI, false, "Workflow step ${idx + 1} is not a valid JSON object.", "Malformed workflow")
            val stepRes = handleAccessibilityUi(stepObj)
            log.add("Step ${idx + 1}: ${stepRes.output}")
            if (!stepRes.success) {
                return ToolSandboxResult(
                    toolId = ToolId.ACCESSIBILITY_UI,
                    success = false,
                    output = "Workflow stopped at step ${idx + 1}.\n" + log.joinToString("\n"),
                    blockedReason = stepRes.blockedReason ?: "Workflow step failed"
                )
            }
        }
        return ToolSandboxResult(
            toolId = ToolId.ACCESSIBILITY_UI,
            success = true,
            output = "Completed ${steps.take(MAX_WORKFLOW_STEPS).size} verified step(s):\n" + log.joinToString("\n")
        )
    }

    private suspend fun handleScreenOcr(params: JsonObject): ToolSandboxResult {
        val imageUri = params.stringField("image_uri") ?: params.stringField("uri")
        val explainPrompt = params.stringField("question") ?: params.stringField("summary")
        val includeOcr = params.stringField("include_ocr")?.lowercase() != "false"

        val report = ops.understandScreen(
            includeOcr = includeOcr,
            imageUri = imageUri,
            explainPrompt = explainPrompt
        )

        val formatted = buildString {
            report.foregroundPackage?.let { appendLine("Foreground app: $it") }
            appendLine("Sources used: ${report.sourcesUsed.joinToString { it.name }.ifEmpty { "NONE" }}")
            if (report.uiSummary.isNotBlank()) {
                appendLine()
                appendLine(report.uiSummary)
            }
            if (report.extractedText.isNotBlank()) {
                appendLine()
                appendLine("Extracted OCR text:")
                appendLine(report.extractedText)
            }
            if (report.headings.isNotEmpty()) {
                appendLine("Headings: ${report.headings.take(5).joinToString(" | ")}")
            }
            if (report.detectedUrls.isNotEmpty()) {
                appendLine("Detected URLs: ${report.detectedUrls.take(5).joinToString(", ")}")
            }
            if (report.expandableLabels.isNotEmpty()) {
                appendLine("Expandable controls: ${report.expandableLabels.take(4).joinToString(", ")}")
            }
            if (!report.explanation.isNullOrBlank()) {
                appendLine()
                appendLine("Screen explanation:")
                appendLine(report.explanation)
            }
            if (report.limitations.isNotEmpty()) {
                appendLine()
                appendLine("Limitations / capture notes:")
                report.limitations.forEach { appendLine("- $it") }
            }
        }.trim()

        return ToolSandboxResult(
            toolId = ToolId.SCREEN_OCR,
            success = report.success,
            output = formatted.ifBlank { "Unable to extract visible screen content." },
            blockedReason = if (report.success) null else report.limitations.firstOrNull() ?: "Screen understanding unavailable"
        )
    }

    private suspend fun handleWhatsAppFlow(params: JsonObject): ToolSandboxResult {
        val installedPkg = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { ops.isPackageInstalled(it) }
            ?: return ToolSandboxResult(
                ToolId.WHATSAPP_FLOW,
                false,
                "WhatsApp (standard or Business) is not installed on this device.",
                blockedReason = "WhatsApp not installed"
            )

        val phoneRaw = params.stringField("phone") ?: params.stringField("target")
        val phoneDigits = phoneRaw?.filter { it.isDigit() }.orEmpty()
        val message = params.stringField("text") ?: params.stringField("message") ?: params.stringField("details").orEmpty()

        if (message.isBlank() && phoneDigits.isBlank()) {
            val launched = ops.launchAppPackage(installedPkg)
            return launched.fold(
                onSuccess = { msg ->
                    val stateCheck = verifySocialAppOutcome(installedPkg, "WhatsApp opened without message draft.")
                    ToolSandboxResult(ToolId.WHATSAPP_FLOW, stateCheck.first, "$msg ${stateCheck.second}")
                },
                onFailure = { err ->
                    ToolSandboxResult(ToolId.WHATSAPP_FLOW, false, "Failed to open WhatsApp: ${err.message}", "Launch failed")
                }
            )
        }

        val launchOutcome = if (phoneDigits.length >= 7) {
            val encoded = URLEncoder.encode(message, Charsets.UTF_8.name())
            ops.launchDeepLink("https://wa.me/$phoneDigits?text=$encoded", targetPackage = installedPkg)
        } else {
            ops.sendTextShareIntent(message, targetPackage = installedPkg)
        }

        return launchOutcome.fold(
            onSuccess = {
                val (ok, verificationMsg, blocked) = verifySocialAppOutcome(
                    expectedPkg = installedPkg,
                    fallbackNote = "Opened WhatsApp pre-filled message draft. Verify recipient and tap Send inside WhatsApp (J.A.R.V.I.S. does not assume delivery without confirmation)."
                )
                ToolSandboxResult(
                    toolId = ToolId.WHATSAPP_FLOW,
                    success = ok,
                    output = verificationMsg,
                    blockedReason = blocked
                )
            },
            onFailure = { err ->
                ToolSandboxResult(
                    ToolId.WHATSAPP_FLOW,
                    false,
                    "WhatsApp handoff failed: ${err.message}",
                    blockedReason = "WhatsApp handoff failed"
                )
            }
        )
    }

    private suspend fun handleInstagramFlow(params: JsonObject): ToolSandboxResult {
        val pkg = "com.instagram.android"
        if (!ops.isPackageInstalled(pkg)) {
            return ToolSandboxResult(
                ToolId.INSTAGRAM_FLOW,
                false,
                "Instagram is not installed on this device.",
                blockedReason = "Instagram not installed"
            )
        }

        val url = params.stringField("url")
        val text = params.stringField("text") ?: params.stringField("details")

        val launchResult = when {
            !url.isNullOrBlank() && url.startsWith("https://instagram.com", ignoreCase = true) ||
                !url.isNullOrBlank() && url.startsWith("https://www.instagram.com", ignoreCase = true) ->
                ops.launchDeepLink(url, targetPackage = pkg)
            !text.isNullOrBlank() ->
                ops.sendTextShareIntent(text, targetPackage = pkg)
            else ->
                ops.launchAppPackage(pkg)
        }

        return launchResult.fold(
            onSuccess = {
                val (ok, msg, blocked) = verifySocialAppOutcome(
                    expectedPkg = pkg,
                    fallbackNote = "Opened Instagram workflow screen. Final post/DM action must be confirmed directly inside Instagram; J.A.R.V.I.S. will not bypass platform checks."
                )
                ToolSandboxResult(ToolId.INSTAGRAM_FLOW, ok, msg, blockedReason = blocked)
            },
            onFailure = { err ->
                ToolSandboxResult(ToolId.INSTAGRAM_FLOW, false, "Instagram handoff failed: ${err.message}", "Instagram handoff failed")
            }
        )
    }

    private suspend fun verifySocialAppOutcome(expectedPkg: String, fallbackNote: String): Triple<Boolean, String, String?> {
        if (!ops.isAccessibilityConnected()) {
            return Triple(true, "$fallbackNote (Accessibility Service disabled — cannot inspect post-launch UI).", null)
        }
        delay(450L)
        val snap = ops.inspectScreen()
        val tree = snap.verifiedSnapshot
            ?: return Triple(true, fallbackNote, null)

        val summaryText = tree.toCompactSummary()
        DeviceSecurityGuard.containsRestrictedAuthOrChallenge(summaryText)?.let { restriction ->
            return Triple(
                false,
                "Stopped inside ${tree.packageName}: detected security/login/OTP challenge ($restriction). Refusing to bypass verification.",
                "Platform auth/OTP screen"
            )
        }

        return if (tree.packageName == expectedPkg) {
            Triple(true, "$fallbackNote Active window confirmed: ${tree.packageName}.", null)
        } else {
            Triple(true, "$fallbackNote Active window: ${tree.packageName}.", null)
        }
    }

    private suspend fun verifyForegroundTransition(expectedPackage: String?): String {
        if (!ops.isAccessibilityConnected()) return ""
        delay(350L)
        val snap = ops.inspectScreen().verifiedSnapshot ?: return ""
        return if (expectedPackage != null && snap.packageName != expectedPackage) {
            "Foreground currently shows ${snap.packageName} (transition may still be settling)."
        } else {
            "Verified active window: ${snap.packageName}."
        }
    }

    private fun handleNotifications(params: JsonObject): ToolSandboxResult {
        if (!ops.isNotificationAccessGranted()) {
            return ToolSandboxResult(
                toolId = ToolId.NOTIFICATIONS,
                success = false,
                output = "Android Notification Access permission is not granted. Enable it in Settings -> Permissions -> Notification Access.",
                blockedReason = "Notification access not granted"
            )
        }
        if (!ops.isNotificationPolicyEnabled()) {
            return ToolSandboxResult(
                toolId = ToolId.NOTIFICATIONS,
                success = false,
                output = "Notification reading is turned off by user policy. Enable Notification Reader in the Permissions screen first.",
                blockedReason = "Notification reader disabled by user"
            )
        }

        val filterQuery = (params.stringField("target") ?: params.stringField("package") ?: "").lowercase()
        val items = ops.recentNotifications().filter { item ->
            filterQuery.isEmpty() ||
                item.packageName.lowercase().contains(filterQuery) ||
                item.title.lowercase().contains(filterQuery)
        }

        if (items.isEmpty()) {
            return ToolSandboxResult(
                toolId = ToolId.NOTIFICATIONS,
                success = true,
                output = "No matching permitted notifications have been recorded in this session."
            )
        }

        val out = buildString {
            appendLine("Recent permitted notifications (${items.size}, sensitive codes redacted):")
            items.take(10).forEach { n ->
                appendLine("- [${n.packageName}] ${n.title}: ${n.text}")
            }
        }.trim()

        return ToolSandboxResult(ToolId.NOTIFICATIONS, true, out)
    }

    private fun handleWorkspaceFileManager(params: JsonObject): ToolSandboxResult {
        val action = (params.stringField("action") ?: "list").lowercase()
        val rawName = params.stringField("filename") ?: params.stringField("target")
        val content = params.stringField("text") ?: params.stringField("content") ?: params.stringField("details")

        return when (action) {
            "list" -> {
                val files = workspaceFilesDir.listFiles()?.sortedBy { it.name }.orEmpty()
                val summary = if (files.isEmpty()) {
                    "App workspace directory is empty."
                } else {
                    files.joinToString("\n") { "- ${it.name} (${it.length()} bytes)" }
                }
                ToolSandboxResult(ToolId.FILE_MANAGER, true, summary)
            }
            "read" -> {
                val safeName = DeviceSecurityGuard.validateSafeRelativeFileName(rawName.orEmpty())
                    ?: return ToolSandboxResult(ToolId.FILE_MANAGER, false, "Invalid filename.", "Invalid filename")
                val target = resolveContainedWorkspaceFile(safeName)
                    ?: return ToolSandboxResult(ToolId.FILE_MANAGER, false, "Path boundary check rejected '$safeName'.", "Invalid filename")
                if (!target.exists() || !target.isFile) {
                    ToolSandboxResult(ToolId.FILE_MANAGER, false, "File '$safeName' does not exist in workspace.", "File not found")
                } else {
                    val body = DeviceSecurityGuard.redactSensitiveText(target.readText(Charsets.UTF_8).take(8_000))
                    ToolSandboxResult(ToolId.FILE_MANAGER, true, body)
                }
            }
            "write", "create" -> {
                val safeName = DeviceSecurityGuard.validateSafeRelativeFileName(rawName.orEmpty())
                    ?: return ToolSandboxResult(ToolId.FILE_MANAGER, false, "Invalid or unsafe filename (path traversal rejected).", "Invalid filename")
                val target = resolveContainedWorkspaceFile(safeName)
                    ?: return ToolSandboxResult(ToolId.FILE_MANAGER, false, "Path boundary check rejected '$safeName'.", "Invalid filename")
                val cleanBody = DeviceSecurityGuard.redactSensitiveText(content.orEmpty())
                target.writeText(cleanBody, Charsets.UTF_8)
                ToolSandboxResult(ToolId.FILE_MANAGER, true, "Wrote ${cleanBody.length} chars to workspace file '$safeName'.")
            }
            "delete" -> {
                val safeName = DeviceSecurityGuard.validateSafeRelativeFileName(rawName.orEmpty())
                    ?: return ToolSandboxResult(ToolId.FILE_MANAGER, false, "Invalid filename.", "Invalid filename")
                val target = resolveContainedWorkspaceFile(safeName)
                    ?: return ToolSandboxResult(ToolId.FILE_MANAGER, false, "Path boundary check rejected '$safeName'.", "Invalid filename")
                if (!target.exists()) {
                    ToolSandboxResult(ToolId.FILE_MANAGER, false, "File '$safeName' not found.", "File not found")
                } else if (target.delete()) {
                    ToolSandboxResult(ToolId.FILE_MANAGER, true, "Deleted workspace file '$safeName'.")
                } else {
                    ToolSandboxResult(ToolId.FILE_MANAGER, false, "Failed to delete '$safeName'.", "Delete failed")
                }
            }
            else -> ToolSandboxResult(ToolId.FILE_MANAGER, false, "Unsupported file action '$action'. Use list, read, write, or delete.", "Invalid action")
        }
    }

    private fun resolveContainedWorkspaceFile(safeName: String): File? {
        val baseCanonical = runCatching { workspaceFilesDir.canonicalFile }.getOrNull() ?: return null
        val targetCanonical = runCatching { File(baseCanonical, safeName).canonicalFile }.getOrNull() ?: return null
        return if (targetCanonical.parentFile == baseCanonical) targetCanonical else null
    }

    private fun JsonObject.stringField(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        private const val MAX_WORKFLOW_STEPS = 8
    }
}
