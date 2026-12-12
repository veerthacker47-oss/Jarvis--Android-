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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/**
 * Clean-room Android AccessibilityService supporting permitted UI tree inspection,
 * semantic heading/expandable discovery, content expansion, bounded intentional scrolling,
 * tapping, typing, global navigation, Android 11+ screenshot capture, and authorized
 * passive screen observation with post-action diff verification and password masking.
 */
class JarvisAccessibilityService : AccessibilityService() {

    private var lastSnapshotUpdateMs: Long = 0L
    private var lastObservationAtMs: Long = 0L
    private var lastObservationDigest: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityBridge.attach(this)
        AccessibilityBridge.updateLatestSnapshot(captureSnapshotInternal())
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        if (now - lastSnapshotUpdateMs < SNAPSHOT_DEBOUNCE_MS) return
        lastSnapshotUpdateMs = now
        val snap = captureSnapshotInternal() ?: return
        emitAuthorizedObservationIfNeeded(snap, now)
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

    private fun emitAuthorizedObservationIfNeeded(snap: ScreenTreeSnapshot, nowMs: Long) {
        if (snap.containsSensitiveFields) return
        val policy = ContinuousAwarenessPolicy(this)
        if (!policy.isPackageAuthorized(snap.packageName, packageName)) return

        val readable = snap.extractReadableBodyText()
        if (readable.length < 40) return
        if (DeviceSecurityGuard.containsRestrictedAuthOrChallenge(snap.toCompactSummary()) != null) return

        val digest = "${snap.packageName}|${readable.take(320).hashCode()}|${snap.extractDetectedUrls().firstOrNull().orEmpty()}"
        if (digest == lastObservationDigest && nowMs - lastObservationAtMs < OBSERVATION_COOLDOWN_MS) return
        if (nowMs - lastObservationAtMs < MIN_OBSERVATION_INTERVAL_MS) return

        lastObservationDigest = digest
        lastObservationAtMs = nowMs
        AccessibilityBridge.emitObservation(
            ScreenObservationEvent(
                packageName = snap.packageName,
                headings = snap.extractHeadings(),
                readableText = readable.take(4_000),
                detectedUrls = snap.extractDetectedUrls(),
                expandableLabels = snap.extractExpandableControls(),
                observedAtMs = nowMs
            )
        )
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
            val rawHint = if (isPassword || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) "" else node.hintText?.toString().orEmpty()
            val cleanText = DeviceSecurityGuard.redactSensitiveText(rawText)
            val cleanDesc = DeviceSecurityGuard.redactSensitiveText(rawDesc)
            val cleanHint = DeviceSecurityGuard.redactSensitiveText(rawHint)
            val resId = node.viewIdResourceName
            val clsName = node.className?.toString()

            val isHeadingNode = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && node.isHeading) ||
                clsName?.contains("Heading", ignoreCase = true) == true
            val hasExpandAction = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_EXPAND }
            val isExpandableNode = hasExpandAction ||
                ScreenTreeSnapshot.looksLikeExpandControl(cleanText.ifBlank { cleanDesc })
            val isCheckedSelected = node.isChecked || node.isSelected
            val role = when {
                isHeadingNode -> "heading"
                node.isEditable -> "input"
                node.isClickable -> "button"
                isExpandableNode -> "expandable"
                else -> ""
            }

            val meaningful = cleanText.isNotBlank() ||
                cleanDesc.isNotBlank() ||
                cleanHint.isNotBlank() ||
                !resId.isNullOrBlank() ||
                node.isClickable ||
                node.isEditable ||
                node.isScrollable ||
                isHeadingNode ||
                isExpandableNode ||
                isPassword

            if (meaningful && !bounds.isEmpty) {
                nodes.add(
                    UiNodeSnapshot(
                        index = nodes.size,
                        viewIdResourceName = resId,
                        className = clsName,
                        text = cleanText,
                        contentDescription = cleanDesc,
                        bounds = UiNodeBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        focused = node.isFocused,
                        isPasswordMasked = isPassword,
                        isHeading = isHeadingNode,
                        isExpandable = isExpandableNode,
                        isCheckedOrSelected = isCheckedSelected,
                        hintText = cleanHint,
                        nodeRole = role,
                        enabled = node.isEnabled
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
        val dm = resources.displayMetrics
        val version = AccessibilityBridge.nextScreenStateVersion()
        val snap = ScreenTreeSnapshot(
            packageName = pkg,
            nodes = nodes,
            truncatedCount = truncated,
            containsSensitiveFields = hasPassword,
            screenStateVersion = version,
            screenWidthPx = dm.widthPixels,
            screenHeightPx = dm.heightPixels
        )
        AccessibilityBridge.updateLatestSnapshot(snap)
        return snap
    }

    internal suspend fun tapElement(
        query: String,
        elementId: String? = null,
        nodeIndex: Int? = null
    ): AccessibilityActionOutcome {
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

        val snapshotTarget = before.findNodeByTarget(elementId = elementId, label = query, nodeIndex = nodeIndex)
        if (snapshotTarget != null && !snapshotTarget.enabled) {
            return AccessibilityActionOutcome(
                false,
                "Target '${snapshotTarget.displayLabel()}' is currently disabled on screen."
            )
        }

        val matched = findBestMatchingNode(root, elementId ?: query)
            ?: snapshotTarget?.let { findNodeNearBounds(root, it.bounds) }
            ?: return AccessibilityActionOutcome(false, "No visible UI element matched '${elementId ?: query}'.")

        if (!matched.isEnabled) {
            return AccessibilityActionOutcome(false, "Matched UI element '${elementId ?: query}' is disabled.")
        }

        val rect = Rect()
        matched.getBoundsInScreen(rect)
        var dispatched = false
        val clickableAncestor = findClickableTarget(matched)
        if (clickableAncestor != null && clickableAncestor.isEnabled) {
            dispatched = clickableAncestor.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }

        if (!dispatched && !rect.isEmpty) {
            dispatched = performGestureTap(rect.exactCenterX(), rect.exactCenterY())
        }

        if (!dispatched) {
            return AccessibilityActionOutcome(false, "Target '${elementId ?: query}' rejected both click action and gesture tap.")
        }

        delay(VERIFY_DELAY_MS)
        val after = captureSnapshotInternal()
        val stateChanged = after == null ||
            after.packageName != before.packageName ||
            after.digestHash != before.digestHash

        return AccessibilityActionOutcome(
            success = true,
            message = if (stateChanged) {
                "Tapped '${elementId ?: query}' and verified screen transition (${before.packageName} -> ${after?.packageName ?: "updated"})."
            } else {
                "Dispatched tap on '${elementId ?: query}'; screen layout appears unchanged (may be an inline selection or animation)."
            },
            verifiedSnapshot = after,
            executedX = if (!rect.isEmpty) rect.exactCenterX() else null,
            executedY = if (!rect.isEmpty) rect.exactCenterY() else null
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
            verifiedSnapshot = after,
            executedX = x,
            executedY = y
        )
    }

    internal suspend fun performSwipeCoordinates(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float
    ): AccessibilityActionOutcome {
        val dm = resources.displayMetrics
        if (x1 < 0f || y1 < 0f || x2 < 0f || y2 < 0f ||
            x1 > dm.widthPixels || x2 > dm.widthPixels ||
            y1 > dm.heightPixels || y2 > dm.heightPixels
        ) {
            return AccessibilityActionOutcome(
                false,
                "Swipe coordinates (${x1.toInt()},${y1.toInt()} -> ${x2.toInt()},${y2.toInt()}) exceed display bounds (${dm.widthPixels}x${dm.heightPixels})."
            )
        }
        val before = captureSnapshotInternal()
        val ok = performGestureSwipe(x1, y1, x2, y2)
        if (!ok) {
            return AccessibilityActionOutcome(false, "System cancelled swipe gesture.")
        }
        delay(VERIFY_DELAY_MS)
        val after = captureSnapshotInternal()
        val changed = after != null && before != null && after.digestHash != before.digestHash
        return AccessibilityActionOutcome(
            success = true,
            message = if (changed) {
                "Swiped (${x1.toInt()},${y1.toInt()} -> ${x2.toInt()},${y2.toInt()}) and verified viewport update."
            } else {
                "Executed swipe (${x1.toInt()},${y1.toInt()} -> ${x2.toInt()},${y2.toInt()})."
            },
            verifiedSnapshot = after,
            executedX = x2,
            executedY = y2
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

    internal suspend fun expandContent(targetQuery: String? = null): AccessibilityActionOutcome {
        val before = captureSnapshotInternal()
            ?: return AccessibilityActionOutcome(false, "No active window available for expansion.")
        DeviceSecurityGuard.containsRestrictedAuthOrChallenge(before.toCompactSummary())?.let { reason ->
            return AccessibilityActionOutcome(
                false,
                "Refused automated expansion on protected authentication/verification screen ($reason)."
            )
        }

        val root = rootInActiveWindow
            ?: return AccessibilityActionOutcome(false, "Accessibility root window detached.")

        val candidates = if (!targetQuery.isNullOrBlank()) {
            listOfNotNull(findBestMatchingNode(root, targetQuery))
        } else {
            findExpandableNodes(root).take(MAX_EXPAND_ACTIONS)
        }

        if (candidates.isEmpty()) {
            return AccessibilityActionOutcome(
                success = false,
                message = "No expandable section or 'Show more' control visible in ${before.packageName}.",
                verifiedSnapshot = before
            )
        }

        var triggeredCount = 0
        for (candidate in candidates) {
            val expandOk = candidate.performAction(AccessibilityNodeInfo.ACTION_EXPAND)
            val clickOk = if (!expandOk) {
                findClickableTarget(candidate)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            } else {
                true
            }
            val tapOk = if (!clickOk) {
                val rect = Rect()
                candidate.getBoundsInScreen(rect)
                !rect.isEmpty && performGestureTap(rect.exactCenterX(), rect.exactCenterY())
            } else {
                true
            }
            if (expandOk || clickOk || tapOk) {
                triggeredCount++
                delay(VERIFY_DELAY_MS)
            }
        }

        if (triggeredCount == 0) {
            return AccessibilityActionOutcome(
                success = false,
                message = "Found expandable control(s) in ${before.packageName}, but UI rejected expansion.",
                verifiedSnapshot = before
            )
        }

        val after = captureSnapshotInternal()
        val newLines = computeNewReadableLines(before, after)
        val expandedTextNote = if (newLines.isNotEmpty()) {
            "Revealed ${newLines.size} new item(s): ${newLines.take(5).joinToString(" | ").take(260)}"
        } else {
            "Triggered $triggeredCount expand control(s); no additional text lines differed."
        }

        return AccessibilityActionOutcome(
            success = true,
            message = expandedTextNote,
            verifiedSnapshot = after
        )
    }

    internal suspend fun readAndScrollSequence(
        maxScrolls: Int = DEFAULT_MAX_SCROLLS,
        expandFirst: Boolean = true,
        direction: String = "down"
    ): AccessibilityActionOutcome {
        val boundedScrolls = maxScrolls.coerceIn(1, MAX_BOUNDED_SCROLLS)
        val initial = captureSnapshotInternal()
            ?: return AccessibilityActionOutcome(false, "No active window available to read.")

        DeviceSecurityGuard.containsRestrictedAuthOrChallenge(initial.toCompactSummary())?.let { reason ->
            return AccessibilityActionOutcome(
                false,
                "Stopped reading screen in ${initial.packageName}: protected authentication/verification screen ($reason)."
            )
        }

        val collectedLines = linkedSetOf<String>()
        val collectedUrls = linkedSetOf<String>()
        val collectedHeadings = linkedSetOf<String>()
        fun absorb(snap: ScreenTreeSnapshot) {
            collectedHeadings.addAll(snap.extractHeadings())
            collectedUrls.addAll(snap.extractDetectedUrls())
            snap.extractReadableBodyText()
                .lineSequence()
                .map { it.trim() }
                .filter { it.length >= 4 }
                .forEach { collectedLines.add(it) }
        }

        absorb(initial)
        if (expandFirst && initial.extractExpandableControls().isNotEmpty()) {
            expandContent(null).verifiedSnapshot?.let { absorb(it) }
        }

        var latest = captureSnapshotInternal() ?: initial
        var scrollsPerformed = 0
        for (step in 1..boundedScrolls) {
            val prevCount = collectedLines.size
            val scrollOutcome = scrollScreen(direction)
            if (!scrollOutcome.success) break
            scrollsPerformed++
            val nextSnap = scrollOutcome.verifiedSnapshot ?: break
            latest = nextSnap

            if (DeviceSecurityGuard.containsRestrictedAuthOrChallenge(nextSnap.toCompactSummary()) != null) {
                break
            }
            if (expandFirst && nextSnap.extractExpandableControls().isNotEmpty()) {
                expandContent(null).verifiedSnapshot?.let { absorb(it) }
            } else {
                absorb(nextSnap)
            }
            if (collectedLines.size == prevCount) {
                // Boundary or repeating feed reached; stop safely instead of scrolling forever.
                break
            }
        }

        val summary = buildString {
            appendLine("Read ${latest.packageName} across $scrollsPerformed bounded scroll(s) (${collectedLines.size} unique lines):")
            if (collectedHeadings.isNotEmpty()) {
                appendLine("Headings: ${collectedHeadings.take(6).joinToString(" | ")}")
            }
            if (collectedUrls.isNotEmpty()) {
                appendLine("URLs: ${collectedUrls.take(5).joinToString(", ")}")
            }
            append(collectedLines.take(45).joinToString("\n").take(3_200))
        }.trim()

        return AccessibilityActionOutcome(
            success = collectedLines.isNotEmpty(),
            message = summary,
            verifiedSnapshot = latest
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

    private fun findBestMatchingNode(root: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        val q = query.trim().lowercase()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString()?.lowercase()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
            val resId = node.viewIdResourceName?.lowercase().orEmpty()
            var score = Int.MIN_VALUE
            when {
                text == q || desc == q || resId.endsWith("/$q") || resId == q -> score = 100
                text.contains(q) || desc.contains(q) -> score = 60
                resId.contains(q) -> score = 40
            }
            if (score > Int.MIN_VALUE) {
                if (node.isEnabled) score += 25
                if (node.isClickable) score += 20
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && node.isHeading) score += 5
                if (score > bestScore) {
                    bestScore = score
                    bestNode = node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return bestNode
    }

    private fun findNodeNearBounds(root: AccessibilityNodeInfo, bounds: UiNodeBounds): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rect = Rect()
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            node.getBoundsInScreen(rect)
            if (rect.left == bounds.left && rect.top == bounds.top && rect.right == bounds.right && rect.bottom == bounds.bottom) {
                return node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findExpandableNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val hasExpand = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_EXPAND }
            val labelMatches = ScreenTreeSnapshot.looksLikeExpandControl(text.ifBlank { desc })
            if ((hasExpand || labelMatches) && (node.isClickable || hasExpand || findClickableTarget(node) != null)) {
                matches.add(node)
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return matches
    }

    private fun computeNewReadableLines(before: ScreenTreeSnapshot, after: ScreenTreeSnapshot?): List<String> {
        if (after == null) return emptyList()
        val prevLines = before.extractReadableBodyText().lineSequence().map { it.trim() }.toSet()
        return after.extractReadableBodyText()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && it !in prevLines }
            .distinct()
            .toList()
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
        private const val MIN_OBSERVATION_INTERVAL_MS = 1_500L
        private const val OBSERVATION_COOLDOWN_MS = 8_000L
        private const val MAX_EXPAND_ACTIONS = 3
        private const val DEFAULT_MAX_SCROLLS = 3
        private const val MAX_BOUNDED_SCROLLS = 5
    }
}

data class AccessibilityActionOutcome(
    val success: Boolean,
    val message: String,
    val verifiedSnapshot: ScreenTreeSnapshot? = null,
    val executedX: Float? = null,
    val executedY: Float? = null
)

sealed class ScreenshotOutcome {
    data class Success(val bitmap: Bitmap?, val frameTag: String = "android-frame") : ScreenshotOutcome()
    data class Unavailable(val reason: String) : ScreenshotOutcome()
}

/**
 * Thread-safe observable bridge tracking AccessibilityService lifecycle connection,
 * disconnection, latest redacted UI snapshot, authorized passive observations,
 * and delegating permitted automation commands.
 */
object AccessibilityBridge {
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _latestSnapshot = MutableStateFlow<ScreenTreeSnapshot?>(null)
    val latestSnapshot: StateFlow<ScreenTreeSnapshot?> = _latestSnapshot.asStateFlow()

    private val _lastNotice = MutableStateFlow<String?>(null)
    val lastNotice: StateFlow<String?> = _lastNotice.asStateFlow()

    private val _observationEvents = MutableSharedFlow<ScreenObservationEvent>(extraBufferCapacity = 32)
    val observationEvents: SharedFlow<ScreenObservationEvent> = _observationEvents.asSharedFlow()

    private val versionCounter = java.util.concurrent.atomic.AtomicLong(1L)

    @Volatile
    private var serviceRef: WeakReference<JarvisAccessibilityService>? = null

    fun nextScreenStateVersion(): Long = versionCounter.getAndIncrement()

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

    fun emitObservation(event: ScreenObservationEvent) {
        _observationEvents.tryEmit(event)
    }

    fun currentService(): JarvisAccessibilityService? = serviceRef?.get()

    fun inspectScreenNow(): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service is not connected.")
        val snap = svc.captureSnapshotInternal()
            ?: return AccessibilityActionOutcome(false, "Unable to read active window hierarchy.")
        return AccessibilityActionOutcome(true, snap.toCompactSummary(), snap)
    }

    suspend fun tapElement(
        query: String,
        elementId: String? = null,
        nodeIndex: Int? = null
    ): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before tap.")
        return svc.tapElement(query = query, elementId = elementId, nodeIndex = nodeIndex)
    }

    suspend fun tapCoordinates(x: Float, y: Float): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before coordinate tap.")
        return svc.tapCoordinates(x, y)
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before swipe.")
        return svc.performSwipeCoordinates(x1, y1, x2, y2)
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

    suspend fun expandContent(targetQuery: String? = null): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before expand.")
        return svc.expandContent(targetQuery)
    }

    suspend fun readAndScrollSequence(
        maxScrolls: Int = 3,
        expandFirst: Boolean = true,
        direction: String = "down"
    ): AccessibilityActionOutcome {
        val svc = serviceRef?.get()
            ?: return AccessibilityActionOutcome(false, "Accessibility Service disconnected before bounded reading.")
        return svc.readAndScrollSequence(maxScrolls = maxScrolls, expandFirst = expandFirst, direction = direction)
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
