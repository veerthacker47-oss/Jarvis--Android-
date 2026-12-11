package com.jarvis.assistant.agents

import com.jarvis.assistant.ai.ImageGenerationClient
import com.jarvis.assistant.ai.model.AiToolSpec
import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.SensitiveActionRequest
import com.jarvis.assistant.domain.model.SensitiveCategory
import com.jarvis.assistant.domain.model.ToolId
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class ToolExecutionContext(
    val runId: String,
    val agent: AgentDefinition,
    val pauseCheckpoint: suspend () -> Unit,
    val onApprovalStateChanged: (SensitiveActionRequest?) -> Unit
)

data class ToolSandboxResult(
    val toolId: ToolId,
    val success: Boolean,
    val output: String,
    val blockedReason: String? = null
)

/**
 * Bridge into app workspace state (notes, memories, reminders, timers, research, images, agents)
 * without coupling ToolSandbox to Compose or AndroidViewModel.
 */
interface AgentWorkspaceBridge {
    fun saveNote(title: String, body: String): String
    fun searchNotes(query: String): List<String>
    fun saveMemory(category: String, content: String): String
    fun createReminder(title: String, description: String, delayMinutes: Long): String
    fun createNaturalReminder(command: String, titleOverride: String? = null): String =
        createReminder(titleOverride ?: command, "", 30L)
    fun saveKnowledgeFinding(
        title: String,
        summary: String,
        topic: String = "General",
        sourceApp: String = "Agent Research",
        sourceUrl: String = ""
    ): String = saveNote(
        title = "[$topic] $title",
        body = "$summary\nSource: $sourceApp ${if (sourceUrl.isNotBlank()) "($sourceUrl)" else ""}".trim()
    )
    fun findCrossAppKnowledge(query: String): List<String> = searchNotes(query)
    fun createTimer(label: String, durationSeconds: Long): String =
        "Timer '$label' (${durationSeconds}s) requested, but timer scheduler bridge is unavailable."
    fun listActiveTimers(): String = "No active timers tracked."
    suspend fun runDeepResearch(query: String, deep: Boolean): DeepResearchResult? = null
    suspend fun generateImageArtifact(prompt: String, aspectRatio: String = "1:1"): ImageGenerationClient.GenerationOutcome? = null
    suspend fun delegateToSpecialistAgent(agentNameOrId: String, goal: String): String =
        "Agent delegation is unavailable in this workspace bridge."
    suspend fun scheduleBackgroundTask(
        title: String,
        goal: String,
        agentNameOrId: String? = null,
        delayMinutes: Long = 0L
    ): String = "Persistent background scheduling is unavailable in this workspace bridge."
}

/**
 * Optional device automation bridge; null during headless unit tests means honest reporting
 * that phone UI automation is not attached, rather than faking execution.
 */
interface DeviceAutomationBridge {
    suspend fun executeAction(toolId: ToolId, params: JsonObject): ToolSandboxResult
}

/**
 * Enforces per-agent tool permissions, input validation, execution timeouts,
 * user approval gates for sensitive actions, and secret redaction.
 */
class ToolSandbox(
    private val webResearch: WebResearchEngine,
    private val approvalGate: ApprovalGate,
    private val workspaceBridge: AgentWorkspaceBridge? = null,
    private val deviceBridge: DeviceAutomationBridge? = null,
    private val defaultTimeoutMs: Long = 20_000L
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun toolSpecsFor(agent: AgentDefinition): List<AiToolSpec> {
        return agent.allowedTools.sortedBy { it.ordinal }.map { tool ->
            when (tool) {
                ToolId.WEB_RESEARCH -> AiToolSpec(
                    name = tool.name,
                    description = "Search multiple public online sources and return retrieved source facts and URLs.",
                    parametersSchema = schemaObject(
                        "query" to "Search query or topic",
                        "deep" to "Optional 'true' for multi-step deep research"
                    )
                )
                ToolId.BROWSER_NAV -> AiToolSpec(
                    name = tool.name,
                    description = "Fetch and read a specific public http/https URL while respecting robots.txt.",
                    parametersSchema = schemaObject("url" to "Full http or https URL to inspect")
                )
                ToolId.NOTES_MEMORY -> AiToolSpec(
                    name = tool.name,
                    description = "Save or search notes, or save an assistant memory entry across System Knowledge, User Memory, Project Memory, Task Memory, or Conversation Memory.",
                    parametersSchema = schemaObject(
                        "action" to "save_note | search_notes | save_memory",
                        "title" to "Note title or memory category",
                        "content" to "Note body, memory content, or search query"
                    )
                )
                ToolId.REMINDER_SCHEDULER -> AiToolSpec(
                    name = tool.name,
                    description = "Create a reminder using either natural-language schedule_text (e.g. 'tomorrow at 7 AM', 'every Monday at 6 PM', 'in 30 minutes') or delay_minutes.",
                    parametersSchema = schemaObject(
                        "title" to "Reminder title",
                        "description" to "Reminder details",
                        "schedule_text" to "Optional natural-language date/time command",
                        "delay_minutes" to "Fallback minutes from now as integer string (e.g. '30')"
                    )
                )
                ToolId.TIMER_ALARM -> AiToolSpec(
                    name = tool.name,
                    description = "Start a countdown timer (e.g. duration_seconds='600' or minutes='10') or list active timers.",
                    parametersSchema = schemaObject(
                        "action" to "start | list",
                        "label" to "Timer label (e.g. Tea, Workout, Focus)",
                        "duration_seconds" to "Duration in seconds as integer string",
                        "minutes" to "Optional duration in minutes as integer string"
                    )
                )
                ToolId.ACCESSIBILITY_UI -> AiToolSpec(
                    name = tool.name,
                    description = "Inspect active UI tree or perform user-approved tap, type, scroll, or navigation actions.",
                    parametersSchema = schemaObject(
                        "action" to "inspect_screen | tap | tap_xy | type | scroll | back | home | recents",
                        "target" to "Target UI label/view ID, field hint, or scroll direction",
                        "text" to "Text to type into editable non-password field",
                        "summary" to "Exact summary of intended action shown to user"
                    )
                )
                ToolId.SCREEN_OCR -> AiToolSpec(
                    name = tool.name,
                    description = "Read visible screen content or an image URI via ML Kit OCR, Vision AI, and Accessibility UI tree.",
                    parametersSchema = schemaObject(
                        "question" to "Question about visible screen or image content",
                        "image_uri" to "Optional image URI to run OCR on",
                        "include_ocr" to "true or false",
                        "summary" to "Exact summary of screen understanding request"
                    )
                )
                ToolId.INTENT_LAUNCHER -> AiToolSpec(
                    name = tool.name,
                    description = "Launch an installed app by name/package or open a permitted https/mailto/tel/geo URL.",
                    parametersSchema = schemaObject(
                        "target" to "App name or Android package name",
                        "url" to "Optional permitted deep-link URL",
                        "summary" to "Exact launch summary shown to user"
                    )
                )
                ToolId.WHATSAPP_FLOW -> AiToolSpec(
                    name = tool.name,
                    description = "Open WhatsApp or prepare a message draft with mandatory user approval before sending.",
                    parametersSchema = schemaObject(
                        "target" to "Recipient phone number or name",
                        "phone" to "Optional international digits for wa.me link",
                        "text" to "Message draft body",
                        "summary" to "Exact recipient and message shown to user before approval"
                    )
                )
                ToolId.INSTAGRAM_FLOW -> AiToolSpec(
                    name = tool.name,
                    description = "Open Instagram or share draft text/URL with mandatory user approval.",
                    parametersSchema = schemaObject(
                        "target" to "Instagram screen, handle, or action",
                        "url" to "Optional https://instagram.com URL",
                        "text" to "Draft text or caption",
                        "summary" to "Exact Instagram action shown to user before approval"
                    )
                )
                ToolId.NOTIFICATIONS -> AiToolSpec(
                    name = tool.name,
                    description = "Read recent user-permitted redacted notifications recorded by NotificationListenerService.",
                    parametersSchema = schemaObject(
                        "target" to "Optional package or keyword filter",
                        "summary" to "Reason for reading recent notifications"
                    )
                )
                ToolId.FILE_MANAGER -> AiToolSpec(
                    name = tool.name,
                    description = "List, read, write, or delete files inside J.A.R.V.I.S. permitted app workspace directory.",
                    parametersSchema = schemaObject(
                        "action" to "list | read | write | delete",
                        "filename" to "Safe workspace filename without slashes",
                        "content" to "Text content when writing a file",
                        "summary" to "Exact file operation shown to user"
                    )
                )
                ToolId.KNOWLEDGE_CAPTURE -> AiToolSpec(
                    name = tool.name,
                    description = "Save structured knowledge findings with topic, source app, URL, and cross-app links, or search captured knowledge.",
                    parametersSchema = schemaObject(
                        "action" to "save_finding | search_knowledge | cross_app_summary",
                        "title" to "Concise finding title",
                        "topic" to "Subject/topic category",
                        "summary" to "Verified takeaway summary",
                        "source_app" to "Originating app or website name",
                        "source_url" to "Optional verified source URL"
                    )
                )
                ToolId.IMAGE_GENERATE -> AiToolSpec(
                    name = tool.name,
                    description = "Generate an original image using the configured Image Generation provider.",
                    parametersSchema = schemaObject(
                        "prompt" to "Detailed visual prompt describing the image to generate",
                        "aspect_ratio" to "Optional aspect ratio: 1:1 | 16:9 | 9:16"
                    )
                )
            }
        }
    }

    suspend fun invokeTool(
        context: ToolExecutionContext,
        toolName: String,
        rawArgumentsJson: String,
        timeoutMs: Long = defaultTimeoutMs
    ): ToolSandboxResult {
        context.pauseCheckpoint()

        val toolId = runCatching { ToolId.valueOf(toolName.trim().uppercase()) }.getOrNull()
            ?: return ToolSandboxResult(
                toolId = ToolId.WEB_RESEARCH,
                success = false,
                output = "Rejected unknown tool '$toolName'.",
                blockedReason = "Unknown tool"
            )

        // 1. Strict permission check
        if (toolId !in context.agent.allowedTools) {
            return ToolSandboxResult(
                toolId = toolId,
                success = false,
                output = "Permission denied: '${context.agent.name}' is not permitted to use ${toolId.label}.",
                blockedReason = "Tool not in agent.allowedTools"
            )
        }

        // 2. Scrub any secrets from arguments before validation/use
        val sanitizedJson = SecretRedactor.redact(rawArgumentsJson)
        if (sanitizedJson.length > MAX_INPUT_CHARS) {
            return ToolSandboxResult(
                toolId = toolId,
                success = false,
                output = "Tool input rejected: payload exceeds ${MAX_INPUT_CHARS} characters.",
                blockedReason = "Input size limit exceeded"
            )
        }

        val args = runCatching {
            if (sanitizedJson.isBlank()) buildJsonObject {} else json.parseToJsonElement(sanitizedJson).jsonObject
        }.getOrElse {
            return ToolSandboxResult(
                toolId = toolId,
                success = false,
                output = "Malformed JSON arguments provided to ${toolId.label}.",
                blockedReason = "Malformed JSON"
            )
        }

        // 2b. Enforce strict educational-only financial safety guardrails
        val targetLabel = args.stringField("target").orEmpty()
        val combinedText = listOfNotNull(
            args.stringField("summary"),
            args.stringField("details"),
            args.stringField("text"),
            targetLabel
        ).joinToString(" ")
        FinancialSafetyGuard.detectProhibitedTradingAction(combinedText)?.let { violation ->
            return ToolSandboxResult(
                toolId = toolId,
                success = false,
                output = violation,
                blockedReason = "Financial execution prohibited"
            )
        }
        if (toolId == ToolId.ACCESSIBILITY_UI && FinancialSafetyGuard.isProhibitedUiTargetLabel(targetLabel)) {
            return ToolSandboxResult(
                toolId = toolId,
                success = false,
                output = "Blocked tapping '$targetLabel': real-money trading or payment UI automation is prohibited.",
                blockedReason = "Financial UI interaction prohibited"
            )
        }

        // 3. Enforce ApprovalGate for sensitive tools or agents configured with requireSensitiveApproval
        val needsApproval = toolId.sensitive ||
            (context.agent.requireSensitiveApproval &&
                toolId != ToolId.WEB_RESEARCH &&
                toolId != ToolId.BROWSER_NAV &&
                toolId != ToolId.NOTES_MEMORY &&
                toolId != ToolId.REMINDER_SCHEDULER &&
                toolId != ToolId.TIMER_ALARM &&
                toolId != ToolId.IMAGE_GENERATE &&
                toolId != ToolId.KNOWLEDGE_CAPTURE)

        if (needsApproval) {
            val summary = args.stringField("summary")
                ?: args.stringField("details")
                ?: "Execute ${toolId.label}"
            val target = args.stringField("target") ?: toolId.label
            val request = SensitiveActionRequest(
                runId = context.runId,
                agentName = context.agent.name,
                category = mapSensitiveCategory(toolId, summary),
                summary = SecretRedactor.redact(summary),
                targetAppOrResource = SecretRedactor.redact(target),
                requiredPermissions = listOf(toolId.label)
            )

            context.onApprovalStateChanged(request)
            val decision = try {
                approvalGate.requestApproval(request)
            } finally {
                context.onApprovalStateChanged(null)
            }

            when (decision) {
                ApprovalDecision.APPROVED -> Unit
                ApprovalDecision.REJECTED -> return ToolSandboxResult(
                    toolId = toolId,
                    success = false,
                    output = "User rejected sensitive action: ${request.summary}. Action was not executed.",
                    blockedReason = "User rejected approval"
                )
                ApprovalDecision.CANCELLED -> throw CancellationException("Task cancelled during approval wait")
            }
        }

        context.pauseCheckpoint()

        // 4. Bounded execution with timeout
        return try {
            val result = withTimeout(timeoutMs) {
                executePermittedTool(toolId, args)
            }
            result.copy(
                output = SecretRedactor.redact(result.output),
                blockedReason = result.blockedReason?.let { SecretRedactor.redact(it) }
            )
        } catch (cancel: CancellationException) {
            if (cancel is TimeoutCancellationException) {
                ToolSandboxResult(
                    toolId = toolId,
                    success = false,
                    output = "${toolId.label} timed out after ${timeoutMs}ms.",
                    blockedReason = "Execution timeout"
                )
            } else {
                throw cancel
            }
        } catch (e: Exception) {
            ToolSandboxResult(
                toolId = toolId,
                success = false,
                output = "${toolId.label} failed: ${SecretRedactor.redact(e.message ?: "unexpected error")}",
                blockedReason = "Execution error"
            )
        }
    }

    private suspend fun executePermittedTool(
        toolId: ToolId,
        args: JsonObject
    ): ToolSandboxResult {
        return when (toolId) {
            ToolId.WEB_RESEARCH -> {
                val query = args.stringField("query")
                    ?: return ToolSandboxResult(toolId, false, "Missing 'query' parameter for web research.", "Invalid input")
                val deep = args.stringField("deep")?.lowercase() == "true"
                val deepRes = if (deep) workspaceBridge?.runDeepResearch(query, true) else null
                if (deepRes != null) {
                    ToolSandboxResult(
                        toolId = toolId,
                        success = deepRes.citations.isNotEmpty(),
                        output = deepRes.structuredContextBlock,
                        blockedReason = if (deepRes.citations.isEmpty()) "No accessible sources" else null
                    )
                } else {
                    val report = webResearch.researchTopic(query, maxSources = 3)
                    ToolSandboxResult(
                        toolId = toolId,
                        success = report.sources.isNotEmpty(),
                        output = report.toStructuredFactsBlock(),
                        blockedReason = if (report.sources.isEmpty()) "No accessible sources" else null
                    )
                }
            }

            ToolId.BROWSER_NAV -> {
                val url = args.stringField("url")
                    ?: return ToolSandboxResult(toolId, false, "Missing 'url' parameter for Browser Navigation.", "Invalid input")
                when (val outcome = webResearch.readUrl(url)) {
                    is WebResearchEngine.FetchOutcome.Success -> {
                        val facts = outcome.doc.retrievedFacts.joinToString("\n• ")
                        ToolSandboxResult(
                            toolId = toolId,
                            success = true,
                            output = "Source: ${outcome.doc.title} (${outcome.doc.url})\nRetrieved facts:\n• $facts"
                        )
                    }
                    is WebResearchEngine.FetchOutcome.Skipped -> {
                        ToolSandboxResult(
                            toolId = toolId,
                            success = false,
                            output = "Unable to read ${outcome.url}: ${outcome.reason}",
                            blockedReason = outcome.reason
                        )
                    }
                }
            }

            ToolId.NOTES_MEMORY -> {
                val bridge = workspaceBridge
                    ?: return ToolSandboxResult(toolId, false, "Workspace notes/memory bridge is unavailable.", "No bridge")
                val action = args.stringField("action")?.lowercase().orEmpty()
                val title = args.stringField("title").orEmpty()
                val content = args.stringField("content").orEmpty()
                when (action) {
                    "search_notes" -> {
                        val matches = bridge.searchNotes(content.ifBlank { title })
                        val text = if (matches.isEmpty()) "No matching notes found." else matches.joinToString("\n")
                        ToolSandboxResult(toolId, true, text)
                    }
                    "save_memory" -> {
                        if (content.isBlank()) {
                            ToolSandboxResult(toolId, false, "Memory content cannot be blank.", "Invalid input")
                        } else {
                            ToolSandboxResult(toolId, true, bridge.saveMemory(title.ifBlank { "Agent Memory" }, content))
                        }
                    }
                    else -> {
                        if (title.isBlank() && content.isBlank()) {
                            ToolSandboxResult(toolId, false, "Note title and content cannot both be blank.", "Invalid input")
                        } else {
                            ToolSandboxResult(toolId, true, bridge.saveNote(title.ifBlank { "Agent Note" }, content))
                        }
                    }
                }
            }

            ToolId.REMINDER_SCHEDULER -> {
                val bridge = workspaceBridge
                    ?: return ToolSandboxResult(toolId, false, "Reminder workspace bridge is unavailable.", "No bridge")
                val scheduleText = args.stringField("schedule_text")
                val title = args.stringField("title")
                if (scheduleText != null) {
                    ToolSandboxResult(toolId, true, bridge.createNaturalReminder(scheduleText, title))
                } else {
                    val reqTitle = title
                        ?: return ToolSandboxResult(toolId, false, "Missing 'title' for reminder.", "Invalid input")
                    val desc = args.stringField("description").orEmpty()
                    val delayMin = args.stringField("delay_minutes")?.toLongOrNull()?.coerceAtLeast(1L) ?: 30L
                    ToolSandboxResult(toolId, true, bridge.createReminder(reqTitle, desc, delayMin))
                }
            }

            ToolId.TIMER_ALARM -> {
                val bridge = workspaceBridge
                    ?: return ToolSandboxResult(toolId, false, "Timer workspace bridge is unavailable.", "No bridge")
                val action = args.stringField("action")?.lowercase().orEmpty()
                if (action == "list") {
                    ToolSandboxResult(toolId, true, bridge.listActiveTimers())
                } else {
                    val sec = args.stringField("duration_seconds")?.toLongOrNull()
                        ?: args.stringField("minutes")?.toLongOrNull()?.times(60L)
                        ?: 300L
                    val label = args.stringField("label") ?: "Agent Timer"
                    ToolSandboxResult(toolId, true, bridge.createTimer(label, sec.coerceAtLeast(1L)))
                }
            }

            ToolId.IMAGE_GENERATE -> {
                val bridge = workspaceBridge
                    ?: return ToolSandboxResult(toolId, false, "Image generation bridge is unavailable.", "No bridge")
                val prompt = args.stringField("prompt")
                    ?: return ToolSandboxResult(toolId, false, "Missing 'prompt' parameter for image generation.", "Invalid input")
                val ratio = args.stringField("aspect_ratio") ?: "1:1"
                when (val outcome = bridge.generateImageArtifact(prompt, ratio)) {
                    is ImageGenerationClient.GenerationOutcome.Success -> {
                        val art = outcome.artifact
                        ToolSandboxResult(
                            toolId = toolId,
                            success = true,
                            output = "Generated image via ${art.providerName} (${art.modelId}). Saved at ${art.localFilePath}."
                        )
                    }
                    is ImageGenerationClient.GenerationOutcome.Failure -> {
                        ToolSandboxResult(toolId, false, outcome.userMessage, "Image generation failed")
                    }
                    null -> {
                        ToolSandboxResult(toolId, false, "Image generation service is not attached.", "No image generator")
                    }
                }
            }

            ToolId.KNOWLEDGE_CAPTURE -> {
                val bridge = workspaceBridge
                    ?: return ToolSandboxResult(toolId, false, "Knowledge capture bridge is unavailable.", "No bridge")
                val action = args.stringField("action")?.lowercase().orEmpty()
                val title = args.stringField("title").orEmpty()
                val topic = args.stringField("topic").orEmpty().ifBlank { "General" }
                val summary = args.stringField("summary") ?: args.stringField("content").orEmpty()
                val sourceApp = args.stringField("source_app").orEmpty().ifBlank { "Agent Research" }
                val sourceUrl = args.stringField("source_url").orEmpty()
                when (action) {
                    "search_knowledge", "cross_app_summary" -> {
                        val matches = bridge.findCrossAppKnowledge(summary.ifBlank { title.ifBlank { topic } })
                        val text = if (matches.isEmpty()) "No matching captured knowledge findings." else matches.joinToString("\n")
                        ToolSandboxResult(toolId, true, text)
                    }
                    else -> {
                        if (title.isBlank() && summary.isBlank()) {
                            ToolSandboxResult(toolId, false, "Finding title and summary cannot both be blank.", "Invalid input")
                        } else {
                            ToolSandboxResult(
                                toolId,
                                true,
                                bridge.saveKnowledgeFinding(
                                    title = title.ifBlank { topic },
                                    summary = summary,
                                    topic = topic,
                                    sourceApp = sourceApp,
                                    sourceUrl = sourceUrl
                                )
                            )
                        }
                    }
                }
            }

            ToolId.WHATSAPP_FLOW,
            ToolId.INSTAGRAM_FLOW,
            ToolId.ACCESSIBILITY_UI,
            ToolId.SCREEN_OCR,
            ToolId.INTENT_LAUNCHER,
            ToolId.FILE_MANAGER,
            ToolId.NOTIFICATIONS -> {
                val bridge = deviceBridge
                if (bridge != null) {
                    bridge.executeAction(toolId, args)
                } else {
                    ToolSandboxResult(
                        toolId = toolId,
                        success = false,
                        output = "${toolId.label} approval was recorded, but live Android phone automation is not connected. No external action was performed.",
                        blockedReason = "Android automation bridge unavailable"
                    )
                }
            }
        }
    }

    private fun mapSensitiveCategory(toolId: ToolId, summary: String): SensitiveCategory {
        val lower = summary.lowercase()
        return when {
            lower.contains("buy") || lower.contains("pay") || lower.contains("purchase") ->
                SensitiveCategory.PURCHASE
            lower.contains("delete") || lower.contains("remove") ->
                SensitiveCategory.DELETE_DATA
            lower.contains("setting") || lower.contains("toggle") ->
                SensitiveCategory.SETTINGS_CHANGE
            toolId == ToolId.WHATSAPP_FLOW || toolId == ToolId.INSTAGRAM_FLOW || lower.contains("send") ->
                SensitiveCategory.SEND_MESSAGE
            else -> SensitiveCategory.EXTERNAL_ACTION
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
                fields.firstOrNull()?.let { add(kotlinx.serialization.json.JsonPrimitive(it.first)) }
            }
        )
    }

    companion object {
        private const val MAX_INPUT_CHARS = 8_000
    }
}
