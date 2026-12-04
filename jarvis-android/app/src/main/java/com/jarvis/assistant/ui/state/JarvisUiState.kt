package com.jarvis.assistant.ui.state

import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.AgentRun
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.NoteEntry
import com.jarvis.assistant.domain.model.PermissionSnapshot
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.domain.model.SensitiveActionRequest
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.scheduling.ParsedReminderSchedule

enum class ActiveModal {
    NONE,
    HISTORY,
    AGENTS_MANAGER,
    MEMORY_NOTES_REMINDERS,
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
    val executionHistory: List<ExecutionHistoryEntry> = emptyList(),
    val voiceSettings: VoiceSettingsUi = VoiceSettingsUi(),
    val permissions: PermissionSnapshot = PermissionSnapshot(),
    val pendingApproval: SensitiveActionRequest? = null,
    val pendingReminderConfirmation: ParsedReminderSchedule? = null,
    val activeModal: ActiveModal = ActiveModal.NONE,
    val statusNotice: String? = null,
    val liveVoicePartial: String = "",
    val testingProviderId: String? = null
) {
    val activeConversation: ChatConversation?
        get() = conversations.firstOrNull { it.id == activeConversationId } ?: conversations.firstOrNull()

    val workingRunsCount: Int
        get() = agentRuns.count { !it.status.isTerminal }

    val hasConfiguredProvider: Boolean
        get() = providers.any { it.enabled && it.keys.any { key -> key.enabled } }

    val missedRemindersCount: Int
        get() = reminders.count { it.missed && !it.completed && !it.cancelled }
}
