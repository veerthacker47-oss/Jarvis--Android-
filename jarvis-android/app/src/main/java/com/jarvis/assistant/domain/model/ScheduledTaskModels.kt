package com.jarvis.assistant.domain.model

import com.jarvis.assistant.time.IstTime
import kotlinx.serialization.Serializable
import java.util.UUID

enum class AutonomousTaskStatus(val label: String) {
    SCHEDULED("Scheduled"),
    PENDING("Pending"),
    RUNNING("Running"),
    WAITING_NETWORK("Waiting Network"),
    WAITING_RESOURCE("Waiting Resource"),
    WAITING_DEPENDENCY("Waiting Dependency"),
    PAUSED("Paused"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    INTERRUPTED("Interrupted"),
    CANCELLED("Cancelled");

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED

    val isActiveExecution: Boolean
        get() = this == RUNNING

    val isRecoverable: Boolean
        get() = this == SCHEDULED ||
            this == PENDING ||
            this == INTERRUPTED ||
            this == WAITING_NETWORK ||
            this == WAITING_RESOURCE ||
            this == WAITING_DEPENDENCY ||
            this == PAUSED
}

enum class TaskSubtaskStatus(val label: String) {
    PENDING("Pending"),
    RUNNING("Running"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    INTERRUPTED("Interrupted")
}

enum class TaskCategory(val label: String) {
    MARKET_RESEARCH("Market Research"),
    CHART_OBSERVATION("Chart Observation"),
    AI_NEWS("AI News Research"),
    WEB_RESEARCH("Web Research"),
    DATA_COLLECTION("Data Collection"),
    REPORT_GENERATION("Report Generation"),
    INSTAGRAM_REELS_RESEARCH("Instagram Reels Research"),
    CROSS_APP_RESEARCH("Cross-App Research"),
    WHATSAPP_WATCH("WhatsApp Awareness"),
    REMINDER("Reminder"),
    GENERAL("Autonomous Task")
}

enum class TaskResourceLockGroup {
    NONE,
    SCREEN_BROWSER
}

@Serializable
data class TaskSourceReference(
    val title: String,
    val url: String
)

data class TaskSubtask(
    val id: String = UUID.randomUUID().toString(),
    val taskId: String,
    val orderIndex: Int,
    val title: String,
    val status: TaskSubtaskStatus = TaskSubtaskStatus.PENDING,
    val outputNote: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class ScheduledTask(
    val id: String = UUID.randomUUID().toString(),
    val planId: String = UUID.randomUUID().toString(),
    val title: String,
    val description: String,
    val goalPrompt: String,
    val assignedAgentId: String,
    val assignedAgentName: String,
    val category: TaskCategory = TaskCategory.GENERAL,
    val resourceLockGroup: TaskResourceLockGroup = TaskResourceLockGroup.NONE,
    val scheduledStartMs: Long,
    val expectedDurationMinutes: Int = 15,
    val actualStartMs: Long? = null,
    val actualEndMs: Long? = null,
    val status: AutonomousTaskStatus = AutonomousTaskStatus.SCHEDULED,
    val continueBeyondExpectedWindow: Boolean = true,
    val dependsOnTaskIds: List<String> = emptyList(),
    val targetUrls: List<String> = emptyList(),
    val resultSummary: String = "",
    val resultDetails: String = "",
    val sourceReferences: List<TaskSourceReference> = emptyList(),
    val interruptionReason: String? = null,
    val errorMessage: String? = null,
    val retryCount: Int = 0,
    val reportedToUser: Boolean = false,
    val timezoneId: String = IstTime.ZONE_ID_STRING,
    val subtasks: List<TaskSubtask> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val expectedEndMs: Long
        get() = scheduledStartMs + (expectedDurationMinutes.coerceAtLeast(1) * 60_000L)

    val ranPastExpectedWindow: Boolean
        get() {
            val end = actualEndMs ?: System.currentTimeMillis()
            return (status == AutonomousTaskStatus.RUNNING || status == AutonomousTaskStatus.COMPLETED) &&
                actualStartMs != null &&
                end > expectedEndMs
        }
}

data class BrowserResearchHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val taskId: String? = null,
    val agentName: String,
    val url: String,
    val pageTitle: String,
    val extractedFacts: String,
    val observedAtMs: Long = System.currentTimeMillis()
)

data class ExecutionReturnReport(
    val generatedAtMs: Long = System.currentTimeMillis(),
    val timezoneLabel: String = IstTime.DISPLAY_LABEL,
    val completedTasks: List<ScheduledTask>,
    val inProgressTasks: List<ScheduledTask>,
    val pendingTasks: List<ScheduledTask>,
    val interruptedOrFailedTasks: List<ScheduledTask>,
    val unreadCompletionCount: Int
)
