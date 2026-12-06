package com.jarvis.assistant.automation

import java.util.UUID

data class UiNodeBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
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
    val nodeRole: String = ""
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
}

data class ScreenTreeSnapshot(
    val packageName: String,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val nodes: List<UiNodeSnapshot>,
    val truncatedCount: Int = 0,
    val containsSensitiveFields: Boolean = false
) {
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
        // Also inspect browser address bar patterns like domain.com/path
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
        appendLine("Foreground app package: $packageName")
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
                if (node.isHeading) add("heading")
                if (node.isExpandable || looksLikeExpandControl(node.displayLabel())) add("expandable")
                if (node.clickable) add("clickable")
                if (node.editable) add("editable")
                if (node.scrollable) add("scrollable")
                if (node.focused) add("focused")
                if (node.isCheckedOrSelected) add("selected")
            }.joinToString(",")
            val tagPart = if (tags.isNotEmpty()) " [$tags]" else ""
            appendLine("- #${node.index}: ${node.displayLabel()}$tagPart")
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
    val actionableLabels: List<String> = emptyList()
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

data class OverlayHudState(
    val featureEnabled: Boolean = false,
    val permissionGranted: Boolean = false,
    val activeRunId: String? = null,
    val activeAgentName: String? = null,
    val statusText: String = "Standby",
    val isPaused: Boolean = false
)
