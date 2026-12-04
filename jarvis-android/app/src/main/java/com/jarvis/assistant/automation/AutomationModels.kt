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
    val isPasswordMasked: Boolean
) {
    fun displayLabel(): String {
        val label = when {
            isPasswordMasked -> "[PASSWORD_FIELD]"
            text.isNotBlank() -> text
            contentDescription.isNotBlank() -> contentDescription
            !viewIdResourceName.isNullOrBlank() -> viewIdResourceName.substringAfterLast("/")
            else -> className?.substringAfterLast(".").orEmpty()
        }
        return label.take(120)
    }
}

data class ScreenTreeSnapshot(
    val packageName: String,
    val capturedAtMs: Long = System.currentTimeMillis(),
    val nodes: List<UiNodeSnapshot>,
    val truncatedCount: Int = 0,
    val containsSensitiveFields: Boolean = false
) {
    fun toCompactSummary(maxNodes: Int = 35): String = buildString {
        appendLine("Foreground app package: $packageName")
        if (containsSensitiveFields) {
            appendLine("Note: Password/sensitive input values were masked.")
        }
        nodes.take(maxNodes).forEach { node ->
            val tags = buildList {
                if (node.clickable) add("clickable")
                if (node.editable) add("editable")
                if (node.scrollable) add("scrollable")
                if (node.focused) add("focused")
            }.joinToString(",")
            val tagPart = if (tags.isNotEmpty()) " [$tags]" else ""
            appendLine("- #${node.index}: ${node.displayLabel()}$tagPart")
        }
        if (truncatedCount > 0 || nodes.size > maxNodes) {
            appendLine("... (${nodes.size - nodes.take(maxNodes).size + truncatedCount} additional nodes omitted)")
        }
    }.trim()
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
    val limitations: List<String>
)

data class CapturedNotificationItem(
    val id: String = UUID.randomUUID().toString(),
    val key: String,
    val packageName: String,
    val title: String,
    val text: String,
    val postedAtMs: Long,
    val sensitiveRedacted: Boolean = false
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
