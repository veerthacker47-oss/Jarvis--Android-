package com.jarvis.assistant.automation

import java.security.MessageDigest
import java.util.UUID

data class UiNodeBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

data class UiNodeSnapshot(
    val index: Int,
    val viewIdResourceName: String?,
    val className: String?,
    val text: String,
    val contentDescription: String,
    val bounds: UiNodeBounds,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
    val isPasswordMasked: Boolean,
    val isHeading: Boolean = false,
    val isExpandable: Boolean = false,
    val isCheckedOrSelected: Boolean = false,
    val hintText: String = "",
    val nodeRole: String = "",
    val enabled: Boolean = true
) {
    fun displayLabel(): String {
        val label = when {
            isPasswordMasked -> "[PASSWORD_FIELD]"
            text.isNotBlank() -> text
            contentDescription.isNotBlank() -> contentDescription
            hintText.isNotBlank() -> hintText
            !viewIdResourceName.isNullOrBlank() -> viewIdResourceName.substringAfterLast("/")
            else -> className?.substringAfterLast(".").orEmpty()
        }
        return label.take(160)
    }

    fun shortResourceId(): String? = viewIdResourceName?.substringAfterLast("/")?.takeIf { it.isNotBlank() }
}

data class ScreenTreeSnapshot(
    val packageName: String,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val nodes: List<UiNodeSnapshot>,
    val truncatedCount: Int = 0,
    val containsSensitiveFields: Boolean = false,
    val screenStateVersion: Long = 0L,
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0,
    val digestHash: String = computeDigestFor(packageName, nodes)
) {
    fun findNodeByTarget(
        elementId: String? = null,
        label: String? = null,
        nodeIndex: Int? = null
    ): UiNodeSnapshot? {
        if (nodeIndex != null) {
            val byIndex = nodes.firstOrNull { it.index == nodeIndex }
            if (byIndex != null) {
                val idOk = elementId.isNullOrBlank() ||
                    byIndex.viewIdResourceName.equals(elementId, ignoreCase = true) ||
                    byIndex.shortResourceId().equals(elementId, ignoreCase = true)
                if (idOk) return byIndex
            }
        }
        if (!elementId.isNullOrBlank()) {
            val cleanId = elementId.trim().lowercase()
            val byExactId = nodes.firstOrNull { node ->
                val full = node.viewIdResourceName?.lowercase().orEmpty()
                val short = node.shortResourceId()?.lowercase().orEmpty()
                full == cleanId || short == cleanId || full.endsWith("/$cleanId")
            }
            if (byExactId != null) return byExactId
        }
        if (!label.isNullOrBlank()) {
            val cleanLabel = label.trim().lowercase()
            nodes.firstOrNull { node ->
                !node.isPasswordMasked && (
                    node.text.equals(cleanLabel, ignoreCase = true) ||
                        node.contentDescription.equals(cleanLabel, ignoreCase = true) ||
                        node.hintText.equals(cleanLabel, ignoreCase = true)
                    )
            }?.let { return it }

            return nodes.firstOrNull { node ->
                !node.isPasswordMasked && (
                    node.displayLabel().lowercase().contains(cleanLabel) ||
                        node.text.lowercase().contains(cleanLabel) ||
                        node.contentDescription.lowercase().contains(cleanLabel)
                    )
            }
        }
        return null
    }

    fun extractHeadings(): List<String> = nodes
        .filter { !it.isPasswordMasked && (it.isHeading || it.nodeRole.equals("heading", ignoreCase = true)) }
        .map { it.displayLabel() }
        .filter { it.isNotBlank() }
        .distinct()

    fun extractExpandableControls(): List<String> = nodes
        .filter { !it.isPasswordMasked && (it.isExpandable || looksLikeExpandControl(it.displayLabel())) }
        .map { it.displayLabel() }
        .filter { it.isNotBlank() }
        .distinct()

    fun extractDetectedUrls(): List<String> {
        val allText = nodes.filterNot { it.isPasswordMasked }.joinToString(" ") {
            "${it.text} ${it.contentDescription} ${it.hintText}"
        }
        val explicit = URL_REGEX.findAll(allText).map { it.value.trimEnd('.', ',', ';', ')') }.toMutableSet()
        nodes.filter {
            val id = it.viewIdResourceName.orEmpty().lowercase()
            id.contains("url") || id.contains("address") || id.contains("omnibox")
        }.forEach { urlNode ->
            val candidate = urlNode.text.trim()
            if (candidate.contains(".") && !candidate.contains(" ")) {
                val normalized = if (candidate.startsWith("http://") || candidate.startsWith("https://")) {
                    candidate
                } else {
                    "https://$candidate"
                }
                explicit.add(normalized)
            }
        }
        return explicit.toList()
    }

    fun extractReadableBodyText(): String = nodes
        .asSequence()
        .filterNot { it.isPasswordMasked }
        .map { it.text.ifBlank { it.contentDescription }.trim() }
        .filter { it.length >= 4 }
        .distinct()
        .joinToString("\n")

    fun toCompactSummary(maxNodes: Int = 35): String = buildString {
        appendLine("Foreground app package: $packageName (screenStateVersion=$screenStateVersion, viewport=${screenWidthPx}x${screenHeightPx})")
        if (containsSensitiveFields) {
            appendLine("Note: Password/sensitive input values were masked.")
        }
        val headings = extractHeadings()
        if (headings.isNotEmpty()) {
            appendLine("Headings: ${headings.take(5).joinToString(" | ")}")
        }
        val expandables = extractExpandableControls()
        if (expandables.isNotEmpty()) {
            appendLine("Expandable controls: ${expandables.take(5).joinToString(", ")}")
        }
        val urls = extractDetectedUrls()
        if (urls.isNotEmpty()) {
            appendLine("Detected URLs: ${urls.take(4).joinToString(", ")}")
        }
        nodes.take(maxNodes).forEach { node ->
            val tags = buildList {
                if (!node.enabled) add("disabled")
                if (node.isHeading) add("heading")
                if (node.isExpandable || looksLikeExpandControl(node.displayLabel())) add("expandable")
                if (node.clickable) add("clickable")
                if (node.editable) add("editable")
                if (node.scrollable) add("scrollable")
                if (node.focused) add("focused")
                if (node.isCheckedOrSelected) add("selected")
            }.joinToString(",")
            val tagPart = if (tags.isNotEmpty()) " [$tags]" else ""
            val idPart = node.shortResourceId()?.let { " id=$it" }.orEmpty()
            val boxPart = " bounds=(${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom})"
            appendLine("- #${node.index}: ${node.displayLabel()}$tagPart$idPart$boxPart")
        }
        if (truncatedCount > 0 || nodes.size > maxNodes) {
            appendLine("... (${nodes.size - nodes.take(maxNodes).size + truncatedCount} additional nodes omitted)")
        }
    }.trim()

    companion object {
        private val URL_REGEX = Regex("""https?://[^\s<>"'\)]+""")
        private val EXPAND_REGEX = Regex("""(?i)\b(show more|see more|read more|view more|expand|more details|load more|view all)\b""")

        fun looksLikeExpandControl(label: String): Boolean {
            val clean = label.trim()
            return clean.equals("more", ignoreCase = true) ||
                clean.equals("...more", ignoreCase = true) ||
                EXPAND_REGEX.containsMatchIn(clean)
        }

        fun computeDigestFor(packageName: String, nodes: List<UiNodeSnapshot>): String {
            val raw = buildString {
                append(packageName)
                nodes.take(45).forEach { n ->
                    append('|')
                    append(n.index)
                    append(':')
                    append(n.shortResourceId().orEmpty())
                    append(':')
                    append(if (n.isPasswordMasked) "PW" else n.displayLabel().take(40))
                    append(':')
                    append(n.enabled)
                    append(':')
                    append(n.bounds.centerX.toInt())
                    append(',')
                    append(n.bounds.centerY.toInt())
                }
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(24)
        }
    }
}

enum class CaptureSource {
    ACCESSIBILITY_TREE,
    ACCESSIBILITY_SCREENSHOT_OCR,
    MEDIA_PROJECTION_OCR,
    IMAGE_URI_OCR,
    NONE
}

data class ScreenUnderstandingResult(
    val success: Boolean,
    val sourcesUsed: Set<CaptureSource>,
    val foregroundPackage: String?,
    val extractedText: String,
    val uiSummary: String,
    val explanation: String?,
    val limitations: List<String>,
    val headings: List<String> = emptyList(),
    val expandableLabels: List<String> = emptyList(),
    val detectedUrls: List<String> = emptyList(),
    val actionableLabels: List<String> = emptyList(),
    val screenshotBase64: String? = null,
    val screenWidthPx: Int = 0,
    val screenHeightPx: Int = 0,
    val screenStateVersion: Long = 0L,
    val structuralDigest: String = "",
    val treeSnapshot: ScreenTreeSnapshot? = null
)

data class ScreenObservationEvent(
    val packageName: String,
    val headings: List<String>,
    val readableText: String,
    val detectedUrls: List<String>,
    val expandableLabels: List<String>,
    val observedAtMs: Long = System.currentTimeMillis()
)

data class CapturedNotificationItem(
    val id: String = UUID.randomUUID().toString(),
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
    val sensitiveRedacted: Boolean = false,
    val conversationTitle: String = "",
    val senderName: String = "",
    val hasDirectReplyAction: Boolean = false,
    val isGroupConversation: Boolean = false
)

enum class NotificationFilterMode {
    ALLOWLIST_ONLY,
    ALL_EXCEPT_BLOCKED
}

enum class OverlayAutomationPhase(val label: String) {
    IDLE("Standby"),
    SCANNING("Scanning screen"),
    PLANNING("Reasoning next step"),
    TARGETING("Targeting control"),
    EXECUTING("Executing gesture"),
    WAITING_APPROVAL("Awaiting user approval"),
    COMPLETED("Step complete"),
    FAILED("Action blocked")
}

data class OverlayHudState(
    val featureEnabled: Boolean = false,
    val permissionGranted: Boolean = false,
    val activeRunId: String? = null,
    val activeAgentName: String? = null,
    val statusText: String = "Standby",
    val isPaused: Boolean = false,
    val phase: OverlayAutomationPhase = OverlayAutomationPhase.IDLE,
    val targetBounds: UiNodeBounds? = null,
    val pointerX: Float? = null,
    val pointerY: Float? = null,
    val rippleX: Float? = null,
    val rippleY: Float? = null,
    val rippleSuccess: Boolean = true,
    val rippleNonce: Long = 0L,
    val typingActive: Boolean = false,
    val typingLabel: String? = null,
    val reducedMotionEnabled: Boolean = false,
    val statusBadgeText: String = "Standby",
    val stepCounterText: String = ""
)
