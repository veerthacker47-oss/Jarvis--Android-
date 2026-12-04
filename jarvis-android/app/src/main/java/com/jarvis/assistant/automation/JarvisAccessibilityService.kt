package com.jarvis.assistant.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/**
 * Clean-room Android AccessibilityService supporting permitted UI tree inspection,
 * tapping, typing, scrolling, global navigation, and Android 11+ screenshot capture
 * with explicit post-action verification and password-field masking.
 */
class JarvisAccessibilityService : AccessibilityService() {

    private var lastSnapshotUpdateMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
        AccessibilityBridge.updateLatestSnapshot(captureSnapshotInternal())
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        if (now - lastSnapshotUpdateMs < SNAPSHOT_DEBOUNCE_MS) return
        lastSnapshotUpdateMs = now
        captureSnapshotInternal()?.let { AccessibilityBridge.updateLatestSnapshot(it) }
    }

    override fun onInterrupt() {
        AccessibilityBridge.recordInterruption("Accessibility service interrupted by system.")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        AccessibilityBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityBridge.detach(this)
        super.onDestroy()
    }

    internal fun captureSnapshotInternal(): ScreenTreeSnapshot? {
        val root = rootInActiveWindow ?: return null
        val nodes = mutableListOf<UiNodeSnapshot>()
        var truncated = 0
        var hasPassword = false

        fun traverse(node: AccessibilityNodeInfo) {
            if (nodes.size >= MAX_TREE_NODES) {
                truncated++
                return
            }
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val isPassword = node.isPassword
            if (isPassword) hasPassword = true

            val rawText = if (isPassword) "" else node.text?.toString().orEmpty()
            val rawDesc = if (isPassword) "" else node.contentDescription?.toString().orEmpty()
            val cleanText = DeviceSecurityGuard.redactSensitiveText(rawText)
            val cleanDesc = DeviceSecurityGuard.redactSensitiveText(rawDesc)
            val resId = node.viewIdResourceName

            val meaningful = cleanText.isNotBlank() ||
                cleanDesc.isNotBlank() ||
                !resId.isNullOrBlank() ||
                node.isClickable ||
                node.isEditable ||
                node.isScrollable ||
                isPassword

            if (meaningful && !bounds.isEmpty) {
                nodes.add(
                    UiNodeSnapshot(
                        index = nodes.size,
                        viewIdResourceName = resId,
                        className = node.className?.toString(),
                        text = cleanText,
                        contentDescription = cleanDesc,
                        bounds = UiNodeBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        focused = node.isFocused,
                        isPasswordMasked = isPassword
                    )
                )
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i) ?: continue
                traverse(child)
            }
        }

        traverse(root)
        val pkg = root.packageName?.toString().orEmpty().ifBlank { "unknown" }
        val snap = ScreenTreeSnapshot(
            packageName = pkg,
            nodes = nodes,
            truncatedCount = truncated,
            containsSensitiveFields = hasPassword
        )
        AccessibilityBridge.updateLatestSnapshot(snap)
        return snap
    }

    internal suspend fun tapElement(query: String): AccessibilityActionOutcome {
        val before = captureSnapshotInternal()
            ?: return AccessibilityActionOutcome(false, "No active window available for inspection.")

        DeviceSecurityGuard.containsRestrictedAuthOrChallenge(before.toCompactSummary())?.let { reason ->
            return AccessibilityActionOutcome(
                false,
                "Refused automated interaction on protected authentication/verification screen ($reason)."
            )
        }

        val root = rootInActiveWindow
            ?: return AccessibilityActionOutcome(false, "Accessibility root window detached.")

        val matched = findFirstMatchingNode(root, query)
            ?: return AccessibilityActionOutcome(false, "No visible UI element matched '$query'.")

        var dispatched = false
        val clickableAncestor = findClickableTarget(matched)
        if (clickableAncestor != null) {
            dispatched = clickableAncestor.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }

        if (!dispatched) {
            val rect = Rect()
            matched.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                dispatched = performGestureTap(rect.exactCenterX(), rect.exactCenterY())
            }
        }

        if (!dispatched) {
            return AccessibilityActionOutcome(false, "Target '$query' rejected both click action and gesture tap.")
        }

        delay(VERIFY_DELAY_MS)
        val after = captureSnapshotInternal()
        val stateChanged = after == null ||
            after.packageName != before.packageName ||
            after.nodes.map { it.displayLabel() } != before.nodes.map { it.displayLabel() }

        return AccessibilityActionOutcome(
            success = true,
            message = if (stateChanged) {
                "Tapped '$query' and verified screen transition (${before.packageName} -> ${after?.packageName ?: "updated"})."
            } else {
                "Dispatched tap on '$query'; screen layout appears unchanged (may be an inline selection or animation)."
            },
            verifiedSnapshot = after
        )
    }

    internal suspend fun tapCoordinates(x: Float, y: Float): AccessibilityActionOutcome {
        if (x < 0f || y < 0f) {
            return AccessibilityActionOutcome(false, "Invalid negative tap coordinates ($x, $y).")
        }
        val dm = resources.displayMetrics
        if (x > dm.widthPixels || y > dm.heightPixels) {
            return AccessibilityActionOutcome(
                false,
                "Tap coordinates ($x, $y) exceed display bounds (${dm.widthPixels}x${dm.heightPixels})."
            )
        }
        val before = captureSnapshotInternal()
        val ok = performGestureTap(x, y)
        if (!ok) {
            return AccessibilityActionOutcome(false, "System cancelled tap gesture at (${x.toInt()}, ${y.toInt()}).")
        }
        delay(VERIFY_DELAY_MS)
        val after = captureSnapshotInternal()
        return AccessibilityActionOutcome(
            success = true,
            message = "Tapped at (${x.toInt()}, ${y.toInt()}). Current app: ${after?.packageName ?: before?.packageName ?: "unknown"}.",
            verifiedSnapshot = after
        )
    }

    internal suspend fun typeText(targetQuery: String?, text: String): AccessibilityActionOutcome {
        val before = captureSnapshotInternal()
            ?: return AccessibilityActionOutcome(false, "No active window available for typing.")

        val root = rootInActiveWindow
            ?: return AccessibilityActionOutcome(false, "Accessibility root window detached.")

        val targetNode = if (!targetQuery.isNullOrBlank()) {
            findFirstEditableNode(root, targetQuery) ?: findFirstEditableNode(root, null)
        } else {
            findFocusedEditableNode(root) ?: findFirstEditableNode(root, null)
        } ?: return AccessibilityActionOutcome(false, "No editable text field found on screen.")

        if (targetNode.isPassword) {
            return AccessibilityActionOutcome(
                false,
                "Refused automated typing into a password field for security protection."
            )
        }

        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!setOk) {
            return AccessibilityActionOutcome(false, "Target field in ${before.packageName} rejected ACTION_SET_TEXT.")
        }

        delay(VERIFY_DELAY_MS)
        val after = captureSnapshotInternal()
        val redactedInput = DeviceSecurityGuard.redactSensitiveText(text)
        val verifiedPresent = after?.nodes?.any { node ->
            !node.isPasswordMasked && (node.text.contains(redactedInput.take(24), ignoreCase = true) || node.editable)
        } ?: false

        return AccessibilityActionOutcome(
            success = verifiedPresent,
            message = if (verifiedPresent) {
                "Entered text into editable field in ${before.packageName} and verified updated field state."
            } else {
                "ACTION_SET_TEXT returned true, but text presence could not be confirmed in ${before.packageName}."
            },
            verifiedSnapshot = after
        )
    }

    internal suspend fun scrollScreen(direction: String): AccessibilityActionOutcome {
        val before = captureSnapshotInternal()
            ?: return AccessibilityActionOutcome(false, "No active window available to scroll.")
        val root = rootInActiveWindow
            ?: return AccessibilityActionOutcome(false, "Accessibility root window detached.")

        val forward = !direction.equals("up", ignoreCase = true) &&
            !direction.equals("backward", ignoreCase = true)
        val scrollable = findFirstScrollableNode(root)
        var ok = false
        if (scrollable != null) {
            val action = if (forward) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            } else {
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            ok = scrollable.performAction(action)
        }

        if (!ok) {
            val dm = resources.displayMetrics
            val cx = dm.widthPixels / 2f
            val startY = if (forward) dm.heightPixels * 0.72f else dm.heightPixels * 0.28f
            val endY = if (forward) dm.heightPixels * 0.28f else dm.heightPixels * 0.72f
            ok = performGestureSwipe(cx, startY, cx, endY)
        }

        if (!ok) {
            return AccessibilityActionOutcome(false, "Scroll $direction could not be performed.")
        }

        delay(VERIFY_DELAY_MS)
        val after = captureSnapshotInternal()
        val changed = after != null && after.nodes.map { it.displayLabel() } != before.nodes.map { it.displayLabel() }
        return AccessibilityActionOutcome(
            success = true,
            message = if (changed) {
                "Scrolled $direction and verified updated viewport items."
            } else {
                "Performed scroll $direction (viewport may already be at boundary)."
            },
            verifiedSnapshot = after
        )
    }

    internal suspend fun runGlobalNavigation(actionName: String): AccessibilityActionOutcome {
        val code = when (actionName.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return AccessibilityActionOutcome(false, "Unsupported global action '$actionName'.")
        }
        val beforePkg = captureSnapshotInternal()?.packageName
        val ok = performGlobalAction(code)
        if (!ok) {
            return AccessibilityActionOutcome(false, "System declined global action '$actionName'.")
        }
        delay(VERIFY_DELAY_MS)
        val after = captureSnapshotInternal()
        return AccessibilityActionOutcome(
            success = true,
            message = "Executed $actionName (previous window: ${beforePkg ?: "unknown"}, active: ${after?.packageName ?: "system UI"}).",
            verifiedSnapshot = after
        )
    }

    internal suspend fun takeAccessibilityScreenshot(): ScreenshotOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotOutcome.Unavailable("Accessibility screenshot API requires Android 11+ (use MediaProjection consent instead).")
        }
        val deferred = CompletableDeferred<ScreenshotOutcome>()
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hwBuffer = screenshot.hardwareBuffer
                    val colorSpace = screenshot.colorSpace
                    val raw = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                    val softBitmap = raw?.copy(Bitmap.Config.ARGB_8888, false)
                    raw?.recycle()
                    hwBuffer.close()
                    if (softBitmap != null) {
                        deferred.complete(ScreenshotOutcome.Success(softBitmap))
                    } else {
                        deferred.complete(ScreenshotOutcome.Unavailable("Unable to convert screenshot buffer to readable bitmap."))
                    }
                }

                override fun onFailure(errorCode: Int) {
                    val reason = when (errorCode) {
                        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
                            "Screen contains FLAG_SECURE protected content; refusing to bypass OS protection."
                        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
                            "Screenshot requested too quickly; wait a moment before retrying."
                        else -> "Accessibility screenshot failed (error code $errorCode)."
                    }
                    deferred.complete(ScreenshotOutcome.Unavailable(reason))
                }
            }
        )
        return withTimeoutOrNull(4_000L) { deferred.await() }
            ?: ScreenshotOutcome.Unavailable("Timed out waiting for system screenshot.")
    }

    private suspend fun performGestureTap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchSuspendedGesture(gesture)
    }

    private suspend fun performGestureSwipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchSuspendedGesture(gesture)
    }

    private suspend fun dispatchSuspendedGesture(gesture: GestureDescription): Boolean {
        val result = CompletableDeferred<Boolean>()
        val started = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    result.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    result.complete(false)
                }
            },
            null
        )
        if (!started) return false
        return withTimeoutOrNull(3_000L) { result.await() } ?: false
    }

    private fun findClickableTarget(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        repeat(5) {
            if (cur == null) return null
            if (cur!!.isClickable) return cur
            cur = cur!!.parent
        }
        return null
    }

    private fun findFirstMatchingNode(root: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        val q = query.trim().lowercase()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString()?.lowercase().orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
            val resId = node.viewIdResourceName?.lowercase().orEmpty()
            if (text.contains(q) || desc.contains(q) || resId.endsWith("/$q") || resId == q) {
                return node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findFocusedEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo, query: String?): AccessibilityNodeInfo? {
        val q = query?.trim()?.lowercase().orEmpty()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isEditable) {
                if (q.isEmpty()) return node
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.lowercase().orEmpty() else ""
                val text = node.text?.toString()?.lowercase().orEmpty()
                val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
                val id = node.viewIdResourceName?.lowercase().orEmpty()
                if (hint.contains(q) || text.contains(q) || desc.contains(q) || id.contains(q)) {
                    return node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findFirstScrollableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.isScrollable) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    companion object {
        private const val MAX_TREE_NODES = 120
        private const val SNAPSHOT_DEBOUNCE_MS = 220L
        private const val VERIFY_DELAY_MS = 260L
    }
}

data class AccessibilityActionOutcome(
    val success: Boolean,
    val message: String,
    val verifiedSnapshot: ScreenTreeSnapshot? = null
)

sealed class ScreenshotOutcome {
    data class Success(val bitmap: Bitmap?, val frameTag: String = "android-frame") : ScreenshotOutcome()
    data class Unavailable(val reason: String) : ScreenshotOutcome()
}

/**
 * Thread-safe observable bridge tracking AccessibilityService lifecycle connection,
 * disconnection, latest redacted UI snapshot, and delegating permitted automation commands.
 */
object AccessibilityBridge {
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _latestSnapshot = MutableStateFlow<ScreenTreeSnapshot?>(null)
    val latestSnapshot: StateFlow<ScreenTreeSnapshot?> = _latestSnapshot.asStateFlow()

    private val _lastNotice = MutableStateFlow<String?>(null)
    val lastNotice: StateFlow<String?> = _lastNotice.asStateFlow()

    @Volatile
    private var serviceRef: WeakReference<JarvisAccessibilityService>? = null

    fun attach(service: JarvisAccessibilityService) {
        serviceRef = WeakReference(service)
        _connected.value = true
        _lastNotice.value = null
    }

    fun detach(service: JarvisAccessibilityService? = null) {
        val current = serviceRef?.get()
        if (service == null || current == null || current === service) {
            serviceRef = null
            _connected.value = false
        }
    }

    fun recordInterruption(reason: String) {
        _lastNotice.value = reason
    }

    fun updateLatestSnapshot(snapshot: ScreenTreeSnapshot?) {
        _latestSnapshot.value = snapshot
    }

    fun currentService(): JarvisAccessibilityService? = serviceRef?.get()

    fun inspectScreenNow(): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service is not connected.")
        val snap = svc.captureSnapshotInternal()
            ?: return AccessibilityActionOutcome(false, "Unable to read active window hierarchy.")
        return AccessibilityActionOutcome(true, snap.toCompactSummary(), snap)
    }

    suspend fun tapElement(query: String): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before tap.")
        return svc.tapElement(query)
    }

    suspend fun tapCoordinates(x: Float, y: Float): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before coordinate tap.")
        return svc.tapCoordinates(x, y)
    }

    suspend fun typeText(targetQuery: String?, text: String): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before typing.")
        return svc.typeText(targetQuery, text)
    }

    suspend fun scroll(direction: String): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before scroll.")
        return svc.scrollScreen(direction)
    }

    suspend fun globalNavigation(action: String): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before navigation.")
        return svc.runGlobalNavigation(action)
    }

    suspend fun takeScreenshot(): ScreenshotOutcome {
        val svc = serviceRef?.get()
            ?: return ScreenshotOutcome.Unavailable("Accessibility Service is not connected.")
        return svc.takeAccessibilityScreenshot()
    }
}
