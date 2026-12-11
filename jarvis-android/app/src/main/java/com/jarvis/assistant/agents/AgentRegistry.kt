package com.jarvis.assistant.agents

import android.content.Context
import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ToolId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Manages built-in and user-created independent AI agents, persisting edits, tool permissions,
 * capabilities, and enable/disable state locally.
 */
class AgentRegistry(
    private val storageFile: File,
    private val includeAutonomousSpecialists: Boolean = false
) {
    constructor(context: Context) : this(
        storageFile = File(File(context.applicationContext.filesDir, "agents").apply { mkdirs() }, "registry.json"),
        includeAutonomousSpecialists = true
    )

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    private val _agents = MutableStateFlow(loadOrSeed())
    val agents: StateFlow<List<AgentDefinition>> = _agents.asStateFlow()

    fun snapshot(): List<AgentDefinition> = _agents.value

    fun findById(agentId: String): AgentDefinition? =
        _agents.value.firstOrNull { it.id == agentId }

    fun saveAgent(
        existingId: String?,
        name: String,
        description: String,
        instructions: String,
        allowedTools: Set<ToolId>,
        requiredCapabilities: Set<ModelCapability> = setOf(ModelCapability.CHAT),
        requireSensitiveApproval: Boolean
    ): AgentDefinition {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "Agent name cannot be blank." }
        val cleanCapabilities = if (requiredCapabilities.isEmpty()) setOf(ModelCapability.CHAT) else requiredCapabilities

        lateinit var saved: AgentDefinition
        mutateLocked { current ->
            val existing = existingId?.let { id -> current.firstOrNull { it.id == id } }
            if (existing != null) {
                current.map { agent ->
                    if (agent.id == existing.id) {
                        agent.copy(
                            name = cleanName,
                            description = description.trim().ifEmpty { agent.description },
                            systemInstructions = instructions.trim(),
                            allowedTools = allowedTools,
                            requiredCapabilities = cleanCapabilities,
                            requireSensitiveApproval = requireSensitiveApproval
                        ).also { saved = it }
                    } else {
                        agent
                    }
                }
            } else {
                val created = AgentDefinition(
                    id = "agent-custom-${UUID.randomUUID().toString().take(8)}",
                    name = cleanName,
                    description = description.trim().ifEmpty { "Custom independent agent" },
                    systemInstructions = instructions.trim(),
                    allowedTools = allowedTools,
                    requiredCapabilities = cleanCapabilities,
                    requireSensitiveApproval = requireSensitiveApproval,
                    isBuiltIn = false,
                    enabled = true
                )
                saved = created
                current + created
            }
        }
        return saved
    }

    fun toggleEnabled(agentId: String) {
        mutateLocked { current ->
            current.map { agent ->
                if (agent.id == agentId) agent.copy(enabled = !agent.enabled) else agent
            }
        }
    }

    fun deleteAgent(agentId: String): Boolean {
        var deleted = false
        mutateLocked { current ->
            val target = current.firstOrNull { it.id == agentId }
            if (target != null && !target.isBuiltIn) {
                deleted = true
                current.filterNot { it.id == agentId }
            } else {
                current
            }
        }
        return deleted
    }

    /**
     * Selects an enabled agent matching an explicit mention or clear task intent.
     * Returns null when the prompt is a regular conversational turn rather than an agent task.
     */
    fun matchAgentForUserCommand(prompt: String): AgentDefinition? {
        val lower = prompt.trim().lowercase()
        if (lower.isEmpty()) return null
        val enabledAgents = _agents.value.filter { it.enabled }
        if (enabledAgents.isEmpty()) return null

        // 1. Explicit agent callout (e.g., "use Research Agent to ...", "ask My Custom Agent ...")
        for (agent in enabledAgents) {
            val agentLower = agent.name.lowercase()
            if (lower.contains(agentLower)) {
                return agent
            }
        }

        // Never treat screen-inspection or on-screen action requests as an app launch command,
        // even if the prompt names the app currently open (e.g. "what's on my WhatsApp screen?").
        if (isCurrentScreenInspectionOrAction(lower)) {
            return null
        }

        val hasExplicitWhatsAppWorkflow = (lower.contains("whatsapp") && (
            lower.contains("send") ||
                lower.contains("message") ||
                lower.contains("reply") ||
                lower.contains("draft") ||
                lower.contains("open whatsapp") ||
                lower.contains("launch whatsapp") ||
                lower.contains("chat with")
            ))

        val hasExplicitInstagramWorkflow = (lower.contains("instagram") && (
            lower.contains("open instagram") ||
                lower.contains("launch instagram") ||
                lower.contains("post ") ||
                lower.contains("share ") ||
                lower.contains("send ") ||
                lower.contains("dm ") ||
                lower.contains("message ")
            ))

        // 2. Explicit command intent routing to built-in specialists
        return when {
            lower.contains("tradingview") ||
                lower.contains("observe chart") ||
                lower.contains("chart structure") ->
                enabledAgents.firstOrNull { it.id == ID_CHART_OBSERVER }
                    ?: enabledAgents.firstOrNull { it.id == ID_BROWSER }

            lower.contains("ai news") ||
                (lower.contains("latest") && lower.contains("ai") && lower.startsWith("research")) ->
                enabledAgents.firstOrNull { it.id == ID_AI_NEWS }
                    ?: enabledAgents.firstOrNull { it.id == ID_RESEARCH }

            lower.contains("market movement") ||
                lower.contains("market trend") ||
                lower.contains("market research") ->
                enabledAgents.firstOrNull { it.id == ID_MARKET_RESEARCH }
                    ?: enabledAgents.firstOrNull { it.id == ID_RESEARCH }

            lower.contains("generate report") ||
                lower.contains("completion report") ->
                enabledAgents.firstOrNull { it.id == ID_REPORT_GENERATOR }

            lower.startsWith("research ") ||
                lower.contains("research online") ||
                lower.contains("research the ") ||
                lower.contains("compare sources") ->
                enabledAgents.firstOrNull { it.id == ID_RESEARCH }

            lower.startsWith("open website ") ||
                lower.startsWith("browse ") ||
                lower.contains("summarize https://") ||
                lower.contains("summarize http://") ||
                lower.contains("read webpage ") ->
                enabledAgents.firstOrNull { it.id == ID_BROWSER }

            lower.contains("whatsapp watch") ||
                lower.contains("watch whatsapp") ||
                lower.contains("tuition message") ->
                enabledAgents.firstOrNull { it.id == ID_WHATSAPP_AWARENESS }
                    ?: enabledAgents.firstOrNull { it.id == ID_WHATSAPP }

            hasExplicitWhatsAppWorkflow ->
                enabledAgents.firstOrNull { it.id == ID_WHATSAPP }

            lower.contains("instagram reel") ||
                lower.contains("research reels") ||
                lower.contains("watch reels") ->
                enabledAgents.firstOrNull { it.id == ID_INSTAGRAM_RESEARCH }
                    ?: enabledAgents.firstOrNull { it.id == ID_INSTAGRAM }

            hasExplicitInstagramWorkflow ->
                enabledAgents.firstOrNull { it.id == ID_INSTAGRAM }

            lower.contains("cross-app") ||
                lower.contains("captured knowledge") ||
                lower.contains("corroborate") ->
                enabledAgents.firstOrNull { it.id == ID_KNOWLEDGE_CURATOR }
                    ?: enabledAgents.firstOrNull { it.id == ID_RESEARCH }

            lower.startsWith("remind me") ||
                lower.contains("set a reminder") ||
                lower.contains("create a reminder") ||
                lower.contains("schedule a task") ->
                enabledAgents.firstOrNull { it.id == ID_REMINDER }

            lower.startsWith("save a note") ||
                lower.startsWith("take a note") ||
                lower.startsWith("remember that") ->
                enabledAgents.firstOrNull { it.id == ID_FILES }
                    ?: enabledAgents.firstOrNull { ToolId.NOTES_MEMORY in it.allowedTools }

            lower.startsWith("open app ") ||
                lower.startsWith("launch app ") ->
                enabledAgents.firstOrNull { it.id == ID_PHONE_OPERATOR }

            else -> null
        }
    }

    private fun isCurrentScreenInspectionOrAction(lower: String): Boolean {
        val screenMarkers = listOf(
            "on screen",
            "on my screen",
            "this screen",
            "current screen",
            "my screen",
            "read screen",
            "describe screen",
            "explain screen",
            "check screen",
            "inspect screen",
            "summarize screen",
            "see screen",
            "look at screen",
            "what's on screen",
            "what is on screen",
            "what's open",
            "currently open",
            "in front of me"
        )
        if (screenMarkers.any { lower.contains(it) }) return true
        return lower.contains("screen") && (
            lower.contains("what") ||
                lower.contains("read") ||
                lower.contains("explain") ||
                lower.contains("describe") ||
                lower.contains("summarize") ||
                lower.contains("check") ||
                lower.contains("see") ||
                lower.contains("tap") ||
                lower.contains("click") ||
                lower.contains("scroll")
            )
    }

    private inline fun mutateLocked(transform: (List<AgentDefinition>) -> List<AgentDefinition>) {
        synchronized(lock) {
            val next = transform(_agents.value)
            persistLocked(next)
            _agents.value = next
        }
    }

    private fun loadOrSeed(): List<AgentDefinition> {
        val defaults = if (includeAutonomousSpecialists) {
            defaultBuiltInAgents() + autonomousSpecialistAgents()
        } else {
            defaultBuiltInAgents()
        }
        if (!storageFile.exists()) {
            persistLocked(defaults)
            return defaults
        }
        val loaded = runCatching {
            val raw = storageFile.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) emptyList()
            else json.decodeFromString<List<AgentDefinitionDto>>(raw).map { it.toDomain() }
        }.getOrElse { emptyList() }

        if (loaded.isEmpty()) {
            persistLocked(defaults)
            return defaults
        }

        // Ensure any newly introduced built-in agents are present without overwriting user edits
        val existingIds = loaded.map { it.id }.toSet()
        val missingBuiltIns = defaults.filter { it.id !in existingIds }
        return if (missingBuiltIns.isEmpty()) loaded else (loaded + missingBuiltIns).also { persistLocked(it) }
    }

    private fun persistLocked(list: List<AgentDefinition>) {
        storageFile.parentFile?.mkdirs()
        val raw = json.encodeToString(list.map { AgentDefinitionDto.fromDomain(it) })
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        tmp.writeText(raw, Charsets.UTF_8)
        if (!tmp.renameTo(storageFile)) {
            tmp.copyTo(storageFile, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val ID_WHATSAPP = "agent-whatsapp"
        const val ID_INSTAGRAM = "agent-instagram"
        const val ID_RESEARCH = "agent-research"
        const val ID_REMINDER = "agent-reminder"
        const val ID_PHONE_OPERATOR = "agent-phone-operator"
        const val ID_BROWSER = "agent-browser"
        const val ID_FILES = "agent-files"
        const val ID_MARKET_RESEARCH = "agent-market-research"
        const val ID_CHART_OBSERVER = "agent-chart-observer"
        const val ID_AI_NEWS = "agent-ai-news"
        const val ID_DATA_COLLECTOR = "agent-data-collector"
        const val ID_REPORT_GENERATOR = "agent-report-generator"
        const val ID_TASK_MONITOR = "agent-task-monitor"
        const val ID_INSTAGRAM_RESEARCH = "agent-instagram-research"
        const val ID_WHATSAPP_AWARENESS = "agent-whatsapp-awareness"
        const val ID_KNOWLEDGE_CURATOR = "agent-knowledge-curator"

        fun autonomousSpecialistAgents(): List<AgentDefinition> = listOf(
            AgentDefinition(
                id = ID_MARKET_RESEARCH,
                name = "Market Research Agent",
                description = "Performs educational global and Indian market movement & macroeconomic research with verified public sources.",
                systemInstructions = "Collect factual public market updates, sector drivers, and index context with exact URLs. Educational analysis only: NEVER issue buy/sell recommendations or execute trades.",
                allowedTools = setOf(ToolId.WEB_RESEARCH, ToolId.BROWSER_NAV, ToolId.NOTES_MEMORY, ToolId.KNOWLEDGE_CAPTURE),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_CHART_OBSERVER,
                name = "Chart Observation Agent",
                description = "Observes user-selected TradingView charts & documents educational concepts (support/resistance, trendlines, volume, liquidity).",
                systemInstructions = "Observe user-selected TradingView chart pages or active screen OCR/UI content to explain technical concepts strictly for education. NEVER tap brokerage buy/sell/order buttons or give financial entry/exit instructions.",
                allowedTools = setOf(ToolId.BROWSER_NAV, ToolId.WEB_RESEARCH, ToolId.ACCESSIBILITY_UI, ToolId.SCREEN_OCR, ToolId.INTENT_LAUNCHER, ToolId.NOTES_MEMORY, ToolId.KNOWLEDGE_CAPTURE),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = true,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_AI_NEWS,
                name = "AI News Research Agent",
                description = "Tracks breaking AI announcements, models, research papers, and developer updates with cited URLs.",
                systemInstructions = "Search public sources for verified AI news, separate facts with URLs from synthesis, and avoid unverified hype.",
                allowedTools = setOf(ToolId.WEB_RESEARCH, ToolId.BROWSER_NAV, ToolId.NOTES_MEMORY, ToolId.KNOWLEDGE_CAPTURE),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_DATA_COLLECTOR,
                name = "Data Collection Agent",
                description = "Gathers and structures multi-source facts into persistent notes and workspace summaries.",
                systemInstructions = "Collect structured facts from verified sources, organize cleanly with timestamps, and save notes cleanly.",
                allowedTools = setOf(ToolId.WEB_RESEARCH, ToolId.BROWSER_NAV, ToolId.NOTES_MEMORY, ToolId.FILE_MANAGER, ToolId.KNOWLEDGE_CAPTURE),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_INSTAGRAM_RESEARCH,
                name = "Instagram Reels Research Agent",
                description = "Inspects educational Instagram Reels on assigned topics within strict user-authorized bounds, expanding captions and filtering promo fluff.",
                systemInstructions = "Operate strictly within user-authorized Instagram limits, expand captions, evaluate educational substance honestly, separate facts vs opinion, and report platform restrictions accurately.",
                allowedTools = setOf(ToolId.INSTAGRAM_FLOW, ToolId.ACCESSIBILITY_UI, ToolId.SCREEN_OCR, ToolId.KNOWLEDGE_CAPTURE, ToolId.NOTES_MEMORY),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = true,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_WHATSAPP_AWARENESS,
                name = "WhatsApp Awareness Agent",
                description = "Monitors permitted WhatsApp notifications for study/follow-up messages, captures notes, prepares drafts, and honors explicit auto-reply rules.",
                systemInstructions = "Watch only permitted notifications, capture structured study/homework follow-ups, prepare drafts, and never auto-send unless the user explicitly enabled an approved auto-reply rule.",
                allowedTools = setOf(ToolId.NOTIFICATIONS, ToolId.WHATSAPP_FLOW, ToolId.KNOWLEDGE_CAPTURE, ToolId.NOTES_MEMORY),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = true,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_KNOWLEDGE_CURATOR,
                name = "Cross-App Knowledge Curator",
                description = "Links and synthesizes verified findings across Chrome, Instagram Reels, WhatsApp, and public research sources.",
                systemInstructions = "Compare multi-app findings on matching topics, link verified URLs/timestamps cleanly, and highlight conflicting or unverified claims.",
                allowedTools = setOf(ToolId.KNOWLEDGE_CAPTURE, ToolId.NOTES_MEMORY, ToolId.WEB_RESEARCH, ToolId.BROWSER_NAV),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_REPORT_GENERATOR,
                name = "Report Generation Agent",
                description = "Compiles completed, active, pending, and interrupted autonomous task outcomes into structured IST briefings.",
                systemInstructions = "Synthesize verified task results, clickable source references, IST timestamps, and honest incomplete/failure details.",
                allowedTools = setOf(ToolId.NOTES_MEMORY, ToolId.FILE_MANAGER, ToolId.KNOWLEDGE_CAPTURE),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_TASK_MONITOR,
                name = "Task Monitoring Agent",
                description = "Monitors autonomous task schedules, dependency readiness, overrun continuation, and recovery health.",
                systemInstructions = "Verify task checkpoints, report interruptions/network waits honestly, and create reminder follow-ups if requested.",
                allowedTools = setOf(ToolId.NOTES_MEMORY, ToolId.REMINDER_SCHEDULER),
                requiredCapabilities = setOf(ModelCapability.CHAT),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            )
        )

        fun defaultBuiltInAgents(): List<AgentDefinition> = listOf(
            AgentDefinition(
                id = ID_RESEARCH,
                name = "Research Agent",
                description = "Searches reliable online sources via Jsoup, compares findings, and returns summaries with verifiable source URLs.",
                systemInstructions = "Gather multiple reliable online sources, distinguish retrieved source facts from your synthesis, and always cite exact URLs.",
                allowedTools = setOf(ToolId.WEB_RESEARCH, ToolId.BROWSER_NAV, ToolId.NOTES_MEMORY),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_BROWSER,
                name = "Browser Agent",
                description = "Fetches permitted URLs cleanly with Jsoup and extracts structured webpage facts while respecting robots.txt.",
                systemInstructions = "Inspect requested URLs cleanly, obey robots.txt and site restrictions, and report exact URLs read.",
                allowedTools = setOf(ToolId.BROWSER_NAV, ToolId.WEB_RESEARCH, ToolId.INTENT_LAUNCHER),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_WHATSAPP,
                name = "WhatsApp Agent",
                description = "Prepares and schedules WhatsApp workflows with mandatory user send approval.",
                systemInstructions = "Extract recipient, message body, and scheduled time cleanly. Always request user approval before sending any message.",
                allowedTools = setOf(ToolId.WHATSAPP_FLOW, ToolId.ACCESSIBILITY_UI, ToolId.INTENT_LAUNCHER, ToolId.REMINDER_SCHEDULER),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = true,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_INSTAGRAM,
                name = "Instagram Agent",
                description = "Assists with permitted Instagram workflows and requires explicit approval for outbound messages or posts.",
                systemInstructions = "Request explicit user approval before outbound messaging or posting. Never fabricate action completion.",
                allowedTools = setOf(ToolId.INSTAGRAM_FLOW, ToolId.ACCESSIBILITY_UI, ToolId.SCREEN_OCR, ToolId.INTENT_LAUNCHER),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = true,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_REMINDER,
                name = "Reminder Agent",
                description = "Creates, updates, and schedules timezone-aware reminders and deferred tasks.",
                systemInstructions = "Extract exact title, description, time offset or timestamp, and timezone.",
                allowedTools = setOf(ToolId.REMINDER_SCHEDULER, ToolId.NOTES_MEMORY),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = false,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_PHONE_OPERATOR,
                name = "Phone Operator Agent",
                description = "Inspects visible UI, OCR content, and launches permitted Android actions with confirmation.",
                systemInstructions = "Always explain which app/action is requested, obtain approval for sensitive actions, and report exact execution status honestly.",
                allowedTools = setOf(ToolId.ACCESSIBILITY_UI, ToolId.SCREEN_OCR, ToolId.INTENT_LAUNCHER, ToolId.NOTIFICATIONS),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = true,
                isBuiltIn = true,
                enabled = true
            ),
            AgentDefinition(
                id = ID_FILES,
                name = "File Management Agent",
                description = "Organizes notes and permitted app workspace files with mandatory approval before destructive changes.",
                systemInstructions = "Manage permitted notes and app documents cleanly. Always require approval before modifying or deleting files.",
                allowedTools = setOf(ToolId.FILE_MANAGER, ToolId.NOTES_MEMORY),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING),
                requireSensitiveApproval = true,
                isBuiltIn = true,
                enabled = true
            )
        )
    }
}

@Serializable
private data class AgentDefinitionDto(
    val id: String,
    val name: String,
    val description: String,
    val systemInstructions: String,
    val allowedTools: List<String>,
    val requiredCapabilities: List<String> = listOf(ModelCapability.CHAT.name),
    val requireSensitiveApproval: Boolean = true,
    val isBuiltIn: Boolean = false,
    val enabled: Boolean = true
) {
    fun toDomain(): AgentDefinition {
        val tools = allowedTools.mapNotNull { runCatching { ToolId.valueOf(it) }.getOrNull() }.toSet()
        val caps = requiredCapabilities.mapNotNull { runCatching { ModelCapability.valueOf(it) }.getOrNull() }.toSet()
        return AgentDefinition(
            id = id,
            name = name,
            description = description,
            systemInstructions = systemInstructions,
            allowedTools = tools,
            requiredCapabilities = if (caps.isEmpty()) setOf(ModelCapability.CHAT) else caps,
            requireSensitiveApproval = requireSensitiveApproval,
            isBuiltIn = isBuiltIn,
            enabled = enabled
        )
    }

    companion object {
        fun fromDomain(def: AgentDefinition) = AgentDefinitionDto(
            id = def.id,
            name = def.name,
            description = def.description,
            systemInstructions = def.systemInstructions,
            allowedTools = def.allowedTools.map { it.name },
            requiredCapabilities = def.requiredCapabilities.map { it.name },
            requireSensitiveApproval = def.requireSensitiveApproval,
            isBuiltIn = def.isBuiltIn,
            enabled = def.enabled
        )
    }
}
