package com.jarvis.assistant.agents

import com.jarvis.assistant.ai.ImageGenerationClient
import com.jarvis.assistant.ai.model.AiToolSpec
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.GeneratedImageArtifact
import com.jarvis.assistant.domain.model.ResearchActivitySummary
import com.jarvis.assistant.domain.model.SensitiveActionRequest
import com.jarvis.assistant.domain.model.SensitiveCategory
import com.jarvis.assistant.domain.model.SourceCitation
import com.jarvis.assistant.domain.model.ToolId
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class ChatToolSideEffects(
    val citations: List<SourceCitation> = emptyList(),
    val researchActivity: ResearchActivitySummary? = null,
    val generatedImages: List<GeneratedImageArtifact> = emptyList()
)

data class ChatToolOutcome(
    val success: Boolean,
    val output: String,
    val sideEffects: ChatToolSideEffects = ChatToolSideEffects()
)

/**
 * Unified tool execution suite exposed directly inside J.A.R.V.I.S. chat and voice conversations.
 * Routes web/deep research, screen OCR, UI automation (approval-gated), app launching, reminders,
 * timers, persistent memory, image generation, and specialist agent delegation cleanly.
 */
class ChatToolExecutor(
    private val deepResearchEngine: DeepResearchEngine,
    private val webResearch: WebResearchEngine,
    private val workspaceBridge: AgentWorkspaceBridge,
    private val deviceBridge: DeviceAutomationBridge,
    private val approvalGate: ApprovalGate,
    private val agentRegistry: AgentRegistry,
    private val agentOrchestrator: AgentOrchestrator,
    private val imageGenClient: ImageGenerationClient,
    private val jarvisAgentEngine: JarvisAgentEngine? = null,
    private val onApprovalStateChanged: (SensitiveActionRequest?) -> Unit = {}
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun chatToolSpecs(): List<AiToolSpec> = listOf(
        AiToolSpec(
            name = "WEB_RESEARCH",
            description = "Search public online sources (Tavily, Brave, or DuckDuckGo/Jsoup) and return cited retrieved facts. Set deep='true' for multi-angle Deep Research.",
            parametersSchema = schemaObject(
                "query" to "Search query or topic",
                "deep" to "Optional 'true' for multi-pass Deep Research"
            )
        ),
        AiToolSpec(
            name = "BROWSER_NAV",
            description = "Read and extract verified text from a specific http or https URL.",
            parametersSchema = schemaObject("url" to "Exact http or https URL to fetch")
        ),
        AiToolSpec(
            name = "SCREEN_OCR",
            description = "Inspect what is currently visible on the user's phone screen using Accessibility UI tree, OCR, and Vision AI (when ready). Use this for any question about the current screen.",
            parametersSchema = schemaObject(
                "question" to "What the user wants to know or summarize from the current screen",
                "include_ocr" to "Optional 'true' or 'false'"
            )
        ),
        AiToolSpec(
            name = "ACCESSIBILITY_UI",
            description = "Perform user-approved Android UI actions (inspect_screen, tap, type, scroll, back, home, recents).",
            parametersSchema = schemaObject(
                "action" to "inspect_screen | tap | type | scroll | back | home | recents",
                "target" to "Target UI label, button text, or scroll direction",
                "text" to "Optional text to type",
                "summary" to "Clear human-readable description shown to user for approval"
            )
        ),
        AiToolSpec(
            name = "INTENT_LAUNCHER",
            description = "Launch an installed app or open a permitted link ONLY when the user explicitly requests opening/launching an app or link.",
            parametersSchema = schemaObject(
                "target" to "Installed app name or package name",
                "url" to "Optional https/mailto/tel/geo URL",
                "summary" to "Summary of launch target"
            )
        ),
        AiToolSpec(
            name = "NOTES_MEMORY",
            description = "Save or search notes, or save a durable persistent memory across System Knowledge, User Memory, Project Memory, Task Memory, or Conversation Memory.",
            parametersSchema = schemaObject(
                "action" to "save_memory | save_note | search_notes",
                "title" to "Memory category (e.g. 'User Memory', 'Project Memory') or Note title",
                "content" to "Memory or note content, or search query"
            )
        ),
        AiToolSpec(
            name = "REMINDER_SCHEDULER",
            description = "Schedule an Android reminder alarm (with IST time parsing, e.g. 'tomorrow at 8 AM', 'every day at 9 PM', 'in 20 minutes').",
            parametersSchema = schemaObject(
                "title" to "Reminder title",
                "schedule_text" to "Natural language date/time schedule in IST",
                "description" to "Optional details",
                "delay_minutes" to "Optional fallback integer minutes"
            )
        ),
        AiToolSpec(
            name = "TIMER_ALARM",
            description = "Start a countdown timer (AlarmManager-backed) or list currently active timers.",
            parametersSchema = schemaObject(
                "action" to "start | list",
                "label" to "Timer label",
                "duration_seconds" to "Duration in seconds (integer string)",
                "minutes" to "Alternative duration in minutes (integer string)"
            )
        ),
        AiToolSpec(
            name = "IMAGE_GENERATE",
            description = "Generate an image when the user asks to create, draw, render, or generate an image/picture/artwork.",
            parametersSchema = schemaObject(
                "prompt" to "Detailed visual description of the image to generate",
                "aspect_ratio" to "Optional aspect ratio: 1:1 | 16:9 | 9:16"
            )
        ),
        AiToolSpec(
            name = "DELEGATE_AGENT",
            description = "Delegate a multi-step specialist task to a registered JARVIS agent (e.g. 'Research Agent', 'AI News & Updates Agent', 'Coding & Debugging Agent', 'Knowledge Curator Agent', 'System Diagnostics Agent') and return its real result.",
            parametersSchema = schemaObject(
                "agent" to "Agent name or ID (e.g. 'Research Agent')",
                "goal" to "Clear task description for the specialist agent"
            )
        ),
        AiToolSpec(
            name = "NOTIFICATIONS",
            description = "Read recent permitted, redacted phone notifications.",
            parametersSchema = schemaObject(
                "target" to "Optional app package or keyword filter",
                "summary" to "Reason for inspecting notifications"
            )
        ),
        AiToolSpec(
            name = "BACKGROUND_TASK",
            description = "Queue a persistent background task (WorkManager + Room checkpointing) that continues running after the app UI closes or the user switches apps, and delivers results back into chat.",
            parametersSchema = schemaObject(
                "title" to "Short clear title for the background task",
                "goal" to "Detailed research, Deep Research, or specialist agent objective",
                "agent" to "Optional specialist agent name or ID (e.g. 'Research Agent', 'AI News Research Agent')",
                "delay_minutes" to "Optional delay in minutes ('0' for immediate background start)"
            )
        ),
        AiToolSpec(
            name = "AUTONOMOUS_DEVICE_AGENT",
            description = "Execute a closed-loop multi-step Android UI automation task across apps (observe screen -> plan next action -> validate safety -> visual Panda overlay & user approval -> execute & checkpoint).",
            parametersSchema = schemaObject(
                "goal" to "Clear multi-step phone/app objective to accomplish",
                "summary" to "Short description for user confirmation & status display"
            )
        )
    )

    suspend fun invokeTool(
        toolName: String,
        rawArgumentsJson: String,
        onResearchProgress: (ResearchActivitySummary) -> Unit = {},
        onImageGenStatus: (String?) -> Unit = {}
    ): ChatToolOutcome {
        val cleanName = toolName.trim().uppercase()
        val sanitizedJson = SecretRedactor.redact(rawArgumentsJson)
        val args = runCatching {
            if (sanitizedJson.isBlank()) buildJsonObject {} else json.parseToJsonElement(sanitizedJson).jsonObject
        }.getOrElse {
            return ChatToolOutcome(false, "Malformed JSON tool arguments for $cleanName.")
        }

        val combinedText = listOfNotNull(
            args.stringField("summary"),
            args.stringField("target"),
            args.stringField("text"),
            args.stringField("goal")
        ).joinToString(" ")
        FinancialSafetyGuard.detectProhibitedTradingAction(combinedText)?.let { violation ->
            return ChatToolOutcome(false, violation)
        }

        return when (cleanName) {
            "WEB_RESEARCH" -> {
                val query = args.stringField("query") ?: args.stringField("topic")
                    ?: return ChatToolOutcome(false, "Missing 'query' parameter for WEB_RESEARCH.")
                val deep = args.stringField("deep")?.lowercase() == "true" ||
                    DeepResearchEngine.shouldUseDeepMode(query)
                val res = deepResearchEngine.executeResearch(
                    topic = query,
                    deepMode = deep,
                    onLiveActivityUpdate = onResearchProgress
                )
                ChatToolOutcome(
                    success = res.citations.isNotEmpty(),
                    output = res.structuredContextBlock,
                    sideEffects = ChatToolSideEffects(
                        citations = res.citations,
                        researchActivity = res.activitySummary
                    )
                )
            }

            "BROWSER_NAV" -> {
                val url = args.stringField("url")
                    ?: return ChatToolOutcome(false, "Missing 'url' parameter for BROWSER_NAV.")
                when (val outcome = webResearch.readUrl(url)) {
                    is WebResearchEngine.FetchOutcome.Success -> {
                        val citation = SourceCitation(
                            title = outcome.doc.title,
                            url = outcome.doc.url,
                            publishedDate = outcome.doc.publishedDate,
                            snippet = outcome.doc.snippet
                        )
                        val facts = outcome.doc.retrievedFacts.joinToString("\n• ")
                        ChatToolOutcome(
                            success = true,
                            output = "Source: ${outcome.doc.title} (${outcome.doc.url})\n• $facts",
                            sideEffects = ChatToolSideEffects(citations = listOf(citation))
                        )
                    }
                    is WebResearchEngine.FetchOutcome.Skipped -> {
                        ChatToolOutcome(false, "Unable to read ${outcome.url}: ${outcome.reason}")
                    }
                }
            }

            "SCREEN_OCR" -> {
                val res = deviceBridge.executeAction(ToolId.SCREEN_OCR, args)
                ChatToolOutcome(res.success, SecretRedactor.redact(res.output))
            }

            "ACCESSIBILITY_UI" -> {
                val action = args.stringField("action")?.lowercase().orEmpty()
                val needsApproval = action !in setOf("inspect", "inspect_screen", "read", "read_screen")
                if (needsApproval) {
                    val approved = requestUserApproval(
                        category = SensitiveCategory.EXTERNAL_ACTION,
                        summary = args.stringField("summary") ?: "Perform UI action ($action) on ${args.stringField("target") ?: "screen"}",
                        target = args.stringField("target") ?: "Active screen UI",
                        toolLabel = ToolId.ACCESSIBILITY_UI.label
                    )
                    if (!approved) {
                        return ChatToolOutcome(false, "User declined Accessibility UI action. Action was not executed.")
                    }
                }
                val res = deviceBridge.executeAction(ToolId.ACCESSIBILITY_UI, args)
                ChatToolOutcome(res.success, SecretRedactor.redact(res.output))
            }

            "INTENT_LAUNCHER" -> {
                val target = args.stringField("target") ?: args.stringField("url") ?: "Target app"
                val approved = requestUserApproval(
                    category = SensitiveCategory.EXTERNAL_ACTION,
                    summary = args.stringField("summary") ?: "Open $target",
                    target = target,
                    toolLabel = ToolId.INTENT_LAUNCHER.label
                )
                if (!approved) {
                    return ChatToolOutcome(false, "User declined launching $target.")
                }
                val res = deviceBridge.executeAction(ToolId.INTENT_LAUNCHER, args)
                ChatToolOutcome(res.success, SecretRedactor.redact(res.output))
            }

            "NOTES_MEMORY" -> {
                val action = args.stringField("action")?.lowercase().orEmpty()
                val title = args.stringField("title").orEmpty()
                val content = args.stringField("content").orEmpty()
                when (action) {
                    "search_notes" -> {
                        val matches = workspaceBridge.searchNotes(content.ifBlank { title })
                        ChatToolOutcome(true, if (matches.isEmpty()) "No matching notes found." else matches.joinToString("\n"))
                    }
                    "save_memory" -> {
                        if (content.isBlank()) ChatToolOutcome(false, "Memory content cannot be blank.")
                        else ChatToolOutcome(true, workspaceBridge.saveMemory(title.ifBlank { "User Memory" }, content))
                    }
                    else -> {
                        if (title.isBlank() && content.isBlank()) ChatToolOutcome(false, "Note title and content cannot both be blank.")
                        else ChatToolOutcome(true, workspaceBridge.saveNote(title.ifBlank { "JARVIS Note" }, content))
                    }
                }
            }

            "REMINDER_SCHEDULER" -> {
                val scheduleText = args.stringField("schedule_text")
                val title = args.stringField("title")
                if (scheduleText != null) {
                    ChatToolOutcome(true, workspaceBridge.createNaturalReminder(scheduleText, title))
                } else {
                    val reqTitle = title ?: return ChatToolOutcome(false, "Missing 'title' or 'schedule_text' for reminder.")
                    val desc = args.stringField("description").orEmpty()
                    val delay = args.stringField("delay_minutes")?.toLongOrNull()?.coerceAtLeast(1L) ?: 30L
                    ChatToolOutcome(true, workspaceBridge.createReminder(reqTitle, desc, delay))
                }
            }

            "TIMER_ALARM" -> {
                val action = args.stringField("action")?.lowercase().orEmpty()
                if (action == "list") {
                    ChatToolOutcome(true, workspaceBridge.listActiveTimers())
                } else {
                    val sec = args.stringField("duration_seconds")?.toLongOrNull()
                        ?: args.stringField("minutes")?.toLongOrNull()?.times(60L)
                        ?: 300L
                    val label = args.stringField("label") ?: "JARVIS Timer"
                    ChatToolOutcome(true, workspaceBridge.createTimer(label, sec.coerceAtLeast(1L)))
                }
            }

            "IMAGE_GENERATE" -> {
                val prompt = args.stringField("prompt")
                    ?: return ChatToolOutcome(false, "Missing 'prompt' for image generation.")
                val ratio = args.stringField("aspect_ratio") ?: "1:1"
                onImageGenStatus(prompt)
                try {
                    when (val outcome = imageGenClient.generateImage(prompt, ratio)) {
                        is ImageGenerationClient.GenerationOutcome.Success -> {
                            val art = outcome.artifact
                            ChatToolOutcome(
                                success = true,
                                output = "Generated image via ${art.providerName} (${art.modelId}). Saved locally at ${art.localFilePath}.",
                                sideEffects = ChatToolSideEffects(generatedImages = listOf(art))
                            )
                        }
                        is ImageGenerationClient.GenerationOutcome.Failure -> {
                            ChatToolOutcome(false, outcome.userMessage)
                        }
                    }
                } finally {
                    onImageGenStatus(null)
                }
            }

            "DELEGATE_AGENT" -> {
                val query = args.stringField("agent") ?: args.stringField("target") ?: "research"
                val goal = args.stringField("goal") ?: args.stringField("task")
                    ?: return ChatToolOutcome(false, "Missing 'goal' for specialist agent delegation.")
                delegateAndWaitForResult(query, goal)
            }

            "NOTIFICATIONS" -> {
                val approved = requestUserApproval(
                    category = SensitiveCategory.EXTERNAL_ACTION,
                    summary = args.stringField("summary") ?: "Read recent permitted phone notifications",
                    target = args.stringField("target") ?: "Notifications",
                    toolLabel = ToolId.NOTIFICATIONS.label
                )
                if (!approved) {
                    ChatToolOutcome(false, "User declined reading phone notifications.")
                } else {
                    val res = deviceBridge.executeAction(ToolId.NOTIFICATIONS, args)
                    ChatToolOutcome(res.success, SecretRedactor.redact(res.output))
                }
            }

            "BACKGROUND_TASK" -> {
                val goal = args.stringField("goal") ?: args.stringField("task") ?: args.stringField("title")
                    ?: return ChatToolOutcome(false, "Missing 'goal' for persistent background task.")
                val title = args.stringField("title") ?: goal.take(64)
                val agent = args.stringField("agent")
                val delayMinutes = args.stringField("delay_minutes")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val result = workspaceBridge.scheduleBackgroundTask(
                    title = title,
                    goal = goal,
                    agentNameOrId = agent,
                    delayMinutes = delayMinutes
                )
                ChatToolOutcome(true, result)
            }

            "AUTONOMOUS_DEVICE_AGENT" -> {
                val engine = jarvisAgentEngine
                    ?: return ChatToolOutcome(false, "Autonomous device agent engine is not initialized.")
                val goal = args.stringField("goal") ?: args.stringField("summary")
                    ?: return ChatToolOutcome(false, "Missing 'goal' parameter for AUTONOMOUS_DEVICE_AGENT.")
                val approved = requestUserApproval(
                    category = SensitiveCategory.EXTERNAL_ACTION,
                    summary = args.stringField("summary") ?: "Run closed-loop UI automation: $goal",
                    target = "Active Device UI",
                    toolLabel = ToolId.ACCESSIBILITY_UI.label
                )
                if (!approved) {
                    return ChatToolOutcome(false, "User declined starting autonomous device agent.")
                }
                val result = engine.executeGoal(goal = goal)
                ChatToolOutcome(
                    success = result.status == AgentRunStatus.COMPLETED,
                    output = "[${result.status.label}] (${result.stepsExecuted} step(s), ${result.lastProviderName}/${result.lastModelId}): ${SecretRedactor.redact(result.summary)}"
                )
            }

            else -> ChatToolOutcome(false, "Unsupported chat tool '$cleanName'.")
        }
    }

    private suspend fun delegateAndWaitForResult(agentQuery: String, goal: String): ChatToolOutcome {
        val agents = agentRegistry.snapshot()
        val matched = agents.firstOrNull {
            it.id.equals(agentQuery, ignoreCase = true) ||
                it.name.equals(agentQuery, ignoreCase = true) ||
                it.name.contains(agentQuery, ignoreCase = true)
        } ?: agentRegistry.findById(AgentRegistry.ID_RESEARCH)
            ?: return ChatToolOutcome(false, "Could not find an enabled agent matching '$agentQuery'.")

        val dispatchRes = agentOrchestrator.dispatchTask(matched.id, goal)
        if (dispatchRes.isFailure) {
            return ChatToolOutcome(false, dispatchRes.exceptionOrNull()?.message ?: "Failed to dispatch agent.")
        }
        val initialRun = dispatchRes.getOrThrow()

        val started = System.currentTimeMillis()
        while (System.currentTimeMillis() - started < 25_000L) {
            val current = agentOrchestrator.runs.value.firstOrNull { it.id == initialRun.id }
            if (current != null && current.status.isTerminal) {
                return when (current.status) {
                    AgentRunStatus.COMPLETED -> ChatToolOutcome(
                        success = true,
                        output = "Agent '${matched.name}' completed:\n${current.outputSummary ?: "Completed without text summary."}"
                    )
                    AgentRunStatus.FAILED -> ChatToolOutcome(
                        success = false,
                        output = "Agent '${matched.name}' failed: ${current.errorMessage ?: "Unknown error"}"
                    )
                    AgentRunStatus.CANCELLED -> ChatToolOutcome(false, "Agent '${matched.name}' was cancelled.")
                    else -> ChatToolOutcome(false, "Agent finished with status ${current.status.label}.")
                }
            }
            delay(450L)
        }

        return ChatToolOutcome(
            success = true,
            output = "Delegated task to '${matched.name}' (Run ID: ${initialRun.id.take(8)}). It is still running in the Agents panel and will report completion in Activity & History."
        )
    }

    private suspend fun requestUserApproval(
        category: SensitiveCategory,
        summary: String,
        target: String,
        toolLabel: String
    ): Boolean {
        val request = SensitiveActionRequest(
            runId = null,
            agentName = "J.A.R.V.I.S. Assistant",
            category = category,
            summary = SecretRedactor.redact(summary),
            targetAppOrResource = SecretRedactor.redact(target),
            requiredPermissions = listOf(toolLabel)
        )
        onApprovalStateChanged(request)
        return try {
            approvalGate.requestApproval(request) == ApprovalDecision.APPROVED
        } finally {
            onApprovalStateChanged(null)
        }
    }

    private fun JsonObject.stringField(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun schemaObject(vararg fields: Pair<String, String>): JsonObject = buildJsonObject {
        put("type", "object")
        put(
            "properties",
            buildJsonObject {
                fields.forEach { (name, desc) ->
                    put(
                        name,
                        buildJsonObject {
                            put("type", "string")
                            put("description", desc)
                        }
                    )
                }
            }
        )
        put(
            "required",
            buildJsonArray {
                fields.firstOrNull()?.let { add(JsonPrimitive(it.first)) }
            }
        )
    }
}
