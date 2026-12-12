package com.jarvis.assistant.ui.state

import com.jarvis.assistant.ai.model.RoutingDiagnostics
import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.AgentRun
import com.jarvis.assistant.domain.model.AgentTaskCheckpoint
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.BrowserResearchHistoryEntry
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.ChatAttachment
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.CrossAppResearchGroup
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.ExecutionReturnReport
import com.jarvis.assistant.domain.model.MemoryCategory
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ModelCostPolicy
import com.jarvis.assistant.domain.model.NoteEntry
import com.jarvis.assistant.domain.model.PermissionSnapshot
import com.jarvis.assistant.domain.model.PrivacyLevel
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.domain.model.ResearchActivitySummary
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.SelectionMode
import com.jarvis.assistant.domain.model.SensitiveActionRequest
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.domain.model.VoiceCapability
import com.jarvis.assistant.domain.model.VoiceDiagnosticsSnapshot
import com.jarvis.assistant.domain.model.VoiceProviderConfig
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
    PERMISSION_WIZARD,
    LIVE_VISION_VOICE
}

data class JarvisUiState(
    val showOnboarding: Boolean = true,
    val phase: AssistantPhase = AssistantPhase.IDLE,
    val audioLevel: Float = 0f,
    val conversations: List<ChatConversation> = emptyList(),
    val activeConversationId: String = "",
    val composerText: String = "",
    val pendingAttachments: List<ChatAttachment> = emptyList(),
    val providers: List<ProviderConfig> = emptyList(),
    val agents: List<AgentDefinition> = emptyList(),
    val agentRuns: List<AgentRun> = emptyList(),
    val agentDashboardExpanded: Boolean = false,
    val expandedRunId: String? = null,
    val memories: List<MemoryEntry> = emptyList(),
    val memoryCategoryFilter: MemoryCategory? = null,
    val notes: List<NoteEntry> = emptyList(),
    val reminders: List<ReminderEntry> = emptyList(),
    val timers: List<TimerEntry> = emptyList(),
    val timerTickerEpochMs: Long = System.currentTimeMillis(),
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
    val voiceProviders: List<VoiceProviderConfig> = emptyList(),
    val voiceDiagnostics: VoiceDiagnosticsSnapshot = VoiceDiagnosticsSnapshot(),
    val testingVoiceProviderId: String? = null,
    val realtimeVoiceActive: Boolean = false,
    val realtimeVoiceSupportsVision: Boolean = false,
    val permissions: PermissionSnapshot = PermissionSnapshot(),
    val pendingApproval: SensitiveActionRequest? = null,
    val pendingReminderConfirmation: ParsedReminderSchedule? = null,
    val activeModal: ActiveModal = ActiveModal.NONE,
    val navigationStack: List<ActiveModal> = emptyList(),
    val isOnline: Boolean = true,
    val activeTimeZoneLabel: String = IstTime.DISPLAY_LABEL,
    val statusNotice: String? = null,
    val liveVoicePartial: String = "",
    val activeResearchSummary: ResearchActivitySummary? = null,
    val activeImageGenPrompt: String? = null,
    val testingProviderId: String? = null,
    val tavilyConfigured: Boolean = false,
    val braveConfigured: Boolean = false,
    val searchModeSummary: String = "DuckDuckGo HTML / Jsoup fallback",
    val selectionMode: SelectionMode = SelectionMode.AUTO_ADAPTIVE,
    val modelCostPolicy: ModelCostPolicy = ModelCostPolicy.BALANCED,
    val privacyLevel: PrivacyLevel = PrivacyLevel.STANDARD,
    val preferredProviderId: String? = null,
    val recentRoutingDiagnostics: List<RoutingDiagnostics> = emptyList(),
    val overlayReducedMotion: Boolean = false,
    val resumableAgentCheckpoints: List<AgentTaskCheckpoint> = emptyList()
) {
    val activeConversation: ChatConversation?
        get() = conversations.firstOrNull { it.id == activeConversationId } ?: conversations.firstOrNull()

    val workingRunsCount: Int
        get() = agentRuns.count { !it.status.isTerminal }

    val activeScheduledTasksCount: Int
        get() = scheduledTasks.count { !it.status.isTerminal }

    val runningScheduledTasksCount: Int
        get() = scheduledTasks.count { it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.RUNNING }

    val waitingNetworkTasksCount: Int
        get() = scheduledTasks.count { it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.WAITING_NETWORK }

    val interruptedOrPausedTasksCount: Int
        get() = scheduledTasks.count {
            it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.INTERRUPTED ||
                it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.PAUSED
        }

    val queuedOrScheduledTasksCount: Int
        get() = scheduledTasks.count {
            it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.PENDING ||
                it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.SCHEDULED ||
                it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.WAITING_RESOURCE ||
                it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.WAITING_DEPENDENCY
        }

    val failedScheduledTasksCount: Int
        get() = scheduledTasks.count { it.status == com.jarvis.assistant.domain.model.AutonomousTaskStatus.FAILED }

    val unreadTaskCompletionsCount: Int
        get() = returnReport?.unreadCompletionCount ?: 0

    val canNavigateBackInApp: Boolean
        get() = activeModal != ActiveModal.NONE

    val hasConfiguredProvider: Boolean
        get() = providers.any { it.enabled && it.keys.any { key -> key.enabled } }

    val hasVisionCapability: Boolean
        get() = providers.any { it.enabled && it.keys.any { k -> k.enabled } && ModelCapability.VISION in it.capabilities }

    val hasImageGenCapability: Boolean
        get() = providers.any {
            it.enabled && it.keys.any { k -> k.enabled } &&
                (ModelCapability.IMAGE_GENERATION in it.capabilities || it.imageGenerationModel.isNotBlank())
        }

    val activeTimersCount: Int
        get() = timers.count { !it.completed && !it.cancelled }

    val missedRemindersCount: Int
        get() = reminders.count { it.missed && !it.completed && !it.cancelled }

    val selectedSttProvider: VoiceProviderConfig?
        get() = voiceProviders.firstOrNull { it.id == voiceSettings.selectedSttProviderId }

    val selectedTtsProvider: VoiceProviderConfig?
        get() = voiceProviders.firstOrNull { it.id == voiceSettings.selectedTtsProviderId }

    val selectedRealtimeProvider: VoiceProviderConfig?
        get() = voiceSettings.selectedRealtimeProviderId.takeIf { it.isNotBlank() }?.let { id ->
            voiceProviders.firstOrNull {
                it.id == id && it.enabled && it.supports(VoiceCapability.REALTIME_VOICE) && it.hasUsableCredentials
            }
        }

    val hasRealtimeVoiceConfigured: Boolean
        get() = selectedRealtimeProvider != null

    val voicePipelineLabel: String
        get() {
            val stt = selectedSttProvider?.displayName ?: "Unconfigured"
            val tts = selectedTtsProvider?.displayName ?: "Unconfigured"
            val rt = selectedRealtimeProvider?.displayName ?: "Turn-Based"
            return "STT: $stt | TTS: $tts | Live: $rt"
        }
}
