package com.jarvis.assistant.domain.model

import java.util.UUID

enum class AssistantPhase(val label: String) {
    IDLE("Standby"),
    LISTENING("Listening"),
    THINKING("Thinking"),
    SPEAKING("Speaking")
}

enum class ProviderKind(
    val displayTitle: String,
    val defaultEndpoint: String,
    val defaultModel: String,
    val supportsCustomEndpoint: Boolean
) {
    OPENAI("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini", false),
    GROQ("Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile", false),
    GEMINI("Google Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", false),
    ANTHROPIC("Anthropic", "https://api.anthropic.com/v1", "claude-3-7-sonnet-latest", false),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini", false),
    XAI_GROK("xAI / Grok", "https://api.x.ai/v1", "grok-3-mini", false),
    OMNIROUTE("OmniRoute Gateway", "http://127.0.0.1:20128/v1", "auto", true),
    CUSTOM_OPENAI("Custom OpenAI-Compatible", "", "", true)
}

enum class ModelCapability(val label: String) {
    CHAT("Chat"),
    STREAMING("Streaming"),
    TOOL_CALLING("Tools"),
    VISION("Vision"),
    REASONING("Reasoning"),
    FAST_VOICE("Low-Latency Voice"),
    IMAGE_GENERATION("Image Generation")
}

enum class ProviderHealthStatus(val label: String) {
    UNCONFIGURED("Not Configured"),
    READY("Configured"),
    HEALTHY("Connected"),
    RATE_LIMITED("Rate Limited"),
    QUOTA_EXHAUSTED("Quota Exhausted"),
    ERROR("Error")
}

data class ApiKeyEntry(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val maskedPreview: String,
    val enabled: Boolean = true,
    val usageCount: Int = 0,
    val failureCount: Int = 0,
    val lastError: String? = null
)

data class ProviderConfig(
    val id: String = UUID.randomUUID().toString(),
    val kind: ProviderKind,
    val displayName: String,
    val endpointUrl: String,
    val defaultModel: String,
    val voiceModel: String = defaultModel,
    val visionModel: String = defaultModel,
    val reasoningModel: String = defaultModel,
    val imageGenerationModel: String = "",
    val capabilities: Set<ModelCapability> = setOf(
        ModelCapability.CHAT,
        ModelCapability.STREAMING,
        ModelCapability.TOOL_CALLING
    ),
    val priority: Int = 1,
    val enabled: Boolean = true,
    val keys: List<ApiKeyEntry> = emptyList(),
    val healthStatus: ProviderHealthStatus = if (keys.isEmpty()) ProviderHealthStatus.UNCONFIGURED else ProviderHealthStatus.READY,
    val lastLatencyMs: Long? = null,
    val lastStatusMessage: String? = null,
    val omniRouteFallbackEnabled: Boolean = true
)

enum class MessageSender {
    USER,
    ASSISTANT,
    SYSTEM
}

enum class AttachmentKind(val label: String) {
    IMAGE("Image"),
    VIDEO("Video")
}

@kotlinx.serialization.Serializable
data class ChatAttachment(
    val id: String = UUID.randomUUID().toString(),
    val kind: String = AttachmentKind.IMAGE.name,
    val uriString: String,
    val displayName: String,
    val mimeType: String = "",
    val sizeBytes: Long = 0L,
    val durationMs: Long? = null,
    val sampledFrameCount: Int = 0,
    val localCachePaths: List<String> = emptyList()
)

@kotlinx.serialization.Serializable
data class GeneratedImageArtifact(
    val id: String = UUID.randomUUID().toString(),
    val prompt: String,
    val localFilePath: String,
    val providerName: String,
    val modelId: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

@kotlinx.serialization.Serializable
data class SourceCitation(
    val title: String,
    val url: String,
    val publisher: String = "",
    val publishedDate: String = "",
    val snippet: String = ""
)

@kotlinx.serialization.Serializable
data class ResearchActivitySummary(
    val mode: String,
    val steps: List<String> = emptyList(),
    val sourcesCount: Int = 0,
    val finished: Boolean = true
)

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val sender: MessageSender,
    val content: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val viaVoice: Boolean = false,
    val providerUsed: String? = null,
    val modelUsed: String? = null,
    val attachments: List<ChatAttachment> = emptyList(),
    val generatedImages: List<GeneratedImageArtifact> = emptyList(),
    val researchActivity: ResearchActivitySummary? = null,
    val citations: List<SourceCitation> = emptyList()
)

data class ChatConversation(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val messages: List<ChatMessage> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

enum class ToolId(val label: String, val sensitive: Boolean) {
    ACCESSIBILITY_UI("Accessibility UI Control", true),
    SCREEN_OCR("Screen Capture & OCR", true),
    INTENT_LAUNCHER("App & Deep-Link Intents", false),
    WHATSAPP_FLOW("WhatsApp Messaging Workflow", true),
    INSTAGRAM_FLOW("Instagram Workflow", true),
    WEB_RESEARCH("Web Search & Comparison", false),
    BROWSER_NAV("Browser Navigation", false),
    REMINDER_SCHEDULER("Reminders & Task Scheduler", false),
    TIMER_ALARM("Timers & Countdown Alarms", false),
    NOTES_MEMORY("Notes & Memory", false),
    FILE_MANAGER("Permitted File Operations", true),
    NOTIFICATIONS("Notification Reader", true),
    KNOWLEDGE_CAPTURE("Knowledge Capture & Synthesis", false),
    IMAGE_GENERATE("Image Generation", false)
}

data class AgentDefinition(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val description: String,
    val systemInstructions: String,
    val allowedTools: Set<ToolId>,
    val requiredCapabilities: Set<ModelCapability> = setOf(ModelCapability.CHAT),
    val requireSensitiveApproval: Boolean = true,
    val isBuiltIn: Boolean = false,
    val enabled: Boolean = true
)

enum class AgentRunStatus(val label: String, val isTerminal: Boolean) {
    QUEUED("Queued", false),
    PLANNING("Planning", false),
    RUNNING("Working", false),
    PAUSED("Paused", false),
    WAITING_APPROVAL("Awaiting Approval", false),
    COMPLETED("Completed", true),
    FAILED("Failed", true),
    CANCELLED("Cancelled", true)
}

enum class SensitiveCategory(val label: String) {
    SEND_MESSAGE("Send Message"),
    PURCHASE("Purchase / Payment"),
    SETTINGS_CHANGE("Settings Change"),
    DELETE_DATA("Delete Data"),
    EXTERNAL_ACTION("External App Action")
}

data class SensitiveActionRequest(
    val id: String = UUID.randomUUID().toString(),
    val runId: String?,
    val agentName: String,
    val category: SensitiveCategory,
    val summary: String,
    val targetAppOrResource: String,
    val requiredPermissions: List<String>
)

data class AgentRun(
    val id: String = UUID.randomUUID().toString(),
    val agentId: String,
    val agentName: String,
    val taskTitle: String,
    val taskDescription: String,
    val status: AgentRunStatus,
    val currentStep: Int = 0,
    val totalSteps: Int = 1,
    val toolsUsed: List<ToolId> = emptyList(),
    val stepLog: List<String> = emptyList(),
    val outputSummary: String? = null,
    val errorMessage: String? = null,
    val pendingApproval: SensitiveActionRequest? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val progress: Float
        get() = if (totalSteps <= 0) 0f else (currentStep.toFloat() / totalSteps.toFloat()).coerceIn(0f, 1f)
}

enum class MemoryCategory(val label: String, val priorityWeight: Int) {
    SYSTEM_KNOWLEDGE("System Knowledge", 5),
    USER_MEMORY("User Memory", 4),
    PROJECT_MEMORY("Project Memory", 3),
    TASK_MEMORY("Task Memory", 2),
    CONVERSATION_MEMORY("Conversation Memory", 1);

    companion object {
        fun fromLabel(raw: String): MemoryCategory {
            val clean = raw.trim().lowercase()
            return when {
                clean.contains("system") || clean.contains("capabilit") || clean.contains("architecture") ->
                    SYSTEM_KNOWLEDGE
                clean.contains("project") || clean.contains("workspace") || clean.contains("repo") || clean.contains("code") ->
                    PROJECT_MEMORY
                clean.contains("task") || clean.contains("schedule") || clean.contains("workflow") || clean.contains("reminder") ->
                    TASK_MEMORY
                clean.contains("conversation") || clean.contains("session") || clean.contains("summary") || clean.contains("chat") ->
                    CONVERSATION_MEMORY
                else -> USER_MEMORY
            }
        }
    }
}

data class MemoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val category: String,
    val content: String,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val canonicalCategory: MemoryCategory = MemoryCategory.fromLabel(category),
    val source: String = "manual",
    val pinned: Boolean = false
)

data class TimerEntry(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val durationMs: Long,
    val targetEpochMs: Long,
    val completed: Boolean = false,
    val cancelled: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
    val statusNote: String = "Running"
)

data class NoteEntry(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val body: String,
    val updatedAtMs: Long = System.currentTimeMillis()
)

enum class RecurrenceRule(val label: String) {
    NONE("Once"),
    DAILY("Daily"),
    WEEKDAYS("Weekdays"),
    WEEKLY("Weekly")
}

data class ReminderEntry(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val description: String,
    val scheduledEpochMs: Long,
    val timezoneId: String,
    val recurrenceRule: RecurrenceRule = RecurrenceRule.NONE,
    val recurrenceDayOfWeek: Int? = null,
    val completed: Boolean = false,
    val cancelled: Boolean = false,
    val missed: Boolean = false,
    val lastTriggeredMs: Long? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val statusNote: String = "Scheduled"
)

data class ExecutionHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val agentName: String,
    val summary: String,
    val status: String,
    val resultDetails: String = "",
    val timestampMs: Long = System.currentTimeMillis()
)

data class VoiceSettingsUi(
    val handsFreeEnabled: Boolean = false,
    val wakePhrase: String = "Hey JARVIS",
    val bargeInEnabled: Boolean = true,
    val autoListenAfterReply: Boolean = true,
    val quietMode: Boolean = false,
    val speechRate: Float = 1.0f,
    val selectedSttProviderId: String = VOICE_PROVIDER_ANDROID_NATIVE_ID,
    val selectedTtsProviderId: String = VOICE_PROVIDER_ANDROID_NATIVE_ID,
    val selectedRealtimeProviderId: String = "",
    val selectedVoiceId: String = "",
    val languageTag: String = "en-US",
    val audioQuality: VoiceAudioQuality = VoiceAudioQuality.HIGH,
    val autoFallbackEnabled: Boolean = true,
    val androidNativeFallbackEnabled: Boolean = true
) {
    companion object {
        const val VOICE_PROVIDER_ANDROID_NATIVE_ID = "voice_android_native"
    }
}

data class PermissionSnapshot(
    val microphoneGranted: Boolean = false,
    val cameraGranted: Boolean = false,
    val notificationsGranted: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val overlayGranted: Boolean = false,
    val exactAlarmAllowed: Boolean = false,
    val notificationAccessEnabled: Boolean = false,
    val screenCaptureConsented: Boolean = false,
    val screenCaptureNeedsReauth: Boolean = false,
    val ignoringBatteryOptimizations: Boolean = false,
    val overlayFeatureEnabled: Boolean = false,
    val notificationPolicyEnabled: Boolean = false,
    val notificationAllowedPackages: Set<String> = emptySet(),
    val declinedOptionalIds: Set<String> = emptySet(),
    val continuousAwarenessEnabled: Boolean = false,
    val awarenessPausedUntilMs: Long = 0L,
    val authorizedAwarenessPackages: Set<String> = emptySet()
)
