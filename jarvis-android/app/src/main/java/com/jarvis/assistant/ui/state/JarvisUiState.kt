package com.jarvis.assistant.ui.state

import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.AgentRun
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.BrowserResearchHistoryEntry
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.CrossAppResearchGroup
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.ExecutionReturnReport
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.NoteEntry
import com.jarvis.assistant.domain.model.PermissionSnapshot
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.SensitiveActionRequest
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.domain.model.WhatsAppActionLogEntry
import com.jarvis.assistant.domain.model.WhatsAppWatchRule
import com.jarvis.assistant.scheduling.ParsedReminderSchedule
import com.jarvis.assistant.time.IstTime

enum class ActiveModal {
    NONE,
    HISTORY,
    AGENTS_MANAGER,
    MEMORY_NOTES_REMINDERS,
    TASK_PLANNER,
    TASK_REPORTS,
    SETTINGS_API,
    PERMISSION_WIZARD
}

data class JarvisUiState(
    val showOnboarding: Boolean = true,
    val phase: AssistantPhase = AssistantPhase.IDLE,
    val audioLevel: Float = 0f,
    val conversations: List<ChatConversation> = emptyList(),
    val activeConversationId: String = "",
    val composerText: String = "",
    val providers: List<ProviderConfig> = emptyList(),
    val agents: List<AgentDefinition> = emptyList(),
    val agentRuns: List<AgentRun> = emptyList(),
    val agentDashboardExpanded: Boolean = false,
    val expandedRunId: String? = null,
    val memories: List<MemoryEntry> = emptyList(),
    val notes: List<NoteEntry> = emptyList(),
    val reminders: List<ReminderEntry> = emptyList(),
    val scheduledTasks: List<ScheduledTask> = emptyList(),
    val browserResearchHistory: List<BrowserResearchHistoryEntry> = emptyList(),
    val capturedKnowledge: List<CapturedKnowledgeItem> = emptyList(),
    val crossAppGroups: List<CrossAppResearchGroup> = emptyList(),
    val whatsAppWatchRules: List<WhatsAppWatchRule> = emptyList(),
    val whatsAppActionLogs: List<WhatsAppActionLogEntry> = emptyList(),
    val maxReelsPerSession: Int = 5,
    val maxReelDurationMinutes: Int = 4,
    val returnReport: ExecutionReturnReport? = null,
    val executionHistory: List<ExecutionHistoryEntry> = emptyList(),
    val voiceSettings: VoiceSettingsUi = VoiceSettingsUi(),
    val permissions: PermissionSnapshot = PermissionSnapshot(),
    val pendingApproval: SensitiveActionRequest? = null,
    val pendingReminderConfirmation: ParsedReminderSchedule? = null,
    val activeModal: ActiveModal = ActiveModal.NONE,
    val navigationStack: List<ActiveModal> = emptyList(),
    val isOnline: Boolean = true,
    val activeTimeZoneLabel: String = IstTime.DISPLAY_LABEL,
    val statusNotice: String? = null,
    val liveVoicePartial: String = "",
    val testingProviderId: String? = null
) {
    val activeConversation: ChatConversation?
        get() = conversations.firstOrNull { it.id == activeConversationId } ?: conversations.firstOrNull()

    val workingRunsCount: Int
        get() = agentRuns.count { !it.status.isTerminal }

    val activeScheduledTasksCount: Int
        get() = scheduledTasks.count { !it.status.isTerminal }

    val unreadTaskCompletionsCount: Int
        get() = returnReport?.unreadCompletionCount ?: 0

    val canNavigateBackInApp: Boolean
        get() = activeModal != ActiveModal.NONE

    val hasConfiguredProvider: Boolean
        get() = providers.any { it.enabled && it.keys.any { key -> key.enabled } }

    val missedRemindersCount: Int
        get() = reminders.count { it.missed && !it.completed && !it.cancelled }
}
