package com.jarvis.assistant.agents

import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.AgentRun
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ToolId
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.time.IstTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Executes independent AI agent runs concurrently in bounded coroutine slots,
 * supporting cooperative pause/resume, cancellation, duplicate-run prevention,
 * step caps, sandboxed tool calls, and live activity updates.
 */
class AgentOrchestrator(
    private val agentRegistry: AgentRegistry,
    private val providerRouter: ProviderRouter,
    private val toolSandbox: ToolSandbox,
    private val approvalGate: ApprovalGate,
    private val onHistoryRecorded: (ExecutionHistoryEntry) -> Unit = {},
    private val onRunFinishedNotice: (AgentRun) -> Unit = {},
    maxConcurrentRuns: Int = 3,
    private val maxStepsPerRun: Int = 5,
    private val onCaptureKnowledge: (suspend (AgentRun) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val concurrencyGate = Semaphore(maxConcurrentRuns.coerceIn(1, 6))

    private val _runs = MutableStateFlow<List<AgentRun>>(emptyList())
    val runs: StateFlow<List<AgentRun>> = _runs.asStateFlow()

    private class RunControl(
        val job: Job,
        val paused: MutableStateFlow<Boolean> = MutableStateFlow(false)
    )

    private val controls = ConcurrentHashMap<String, RunControl>()

    fun dispatchTask(
        agentId: String,
        taskGoal: String
    ): Result<AgentRun> {
        val cleanGoal = SecretRedactor.redact(taskGoal.trim())
        if (cleanGoal.isEmpty()) {
            return Result.failure(IllegalArgumentException("Task instruction cannot be empty."))
        }

        val agent = agentRegistry.findById(agentId)
            ?: return Result.failure(IllegalArgumentException("Selected agent no longer exists."))

        if (!agent.enabled) {
            return Result.failure(IllegalStateException("${agent.name} is disabled. Enable it in Agents -> Configure."))
        }

        // Duplicate active task guard
        val duplicate = _runs.value.firstOrNull { existing ->
            !existing.status.isTerminal &&
                existing.agentId == agent.id &&
                existing.taskDescription.equals(cleanGoal, ignoreCase = true)
        }
        if (duplicate != null) {
            return Result.success(duplicate)
        }

        val initialRun = AgentRun(
            agentId = agent.id,
            agentName = agent.name,
            taskTitle = cleanGoal.take(64),
            taskDescription = cleanGoal,
            status = AgentRunStatus.QUEUED,
            currentStep = 0,
            totalSteps = maxStepsPerRun,
            stepLog = listOf("Queued for ${agent.name}.")
        )

        _runs.update { listOf(initialRun) + it }

        val pausedFlag = MutableStateFlow(false)
        val job = scope.launch {
            executeRunLifecycle(initialRun.id, agent, cleanGoal, pausedFlag)
        }
        controls[initialRun.id] = RunControl(job = job, paused = pausedFlag)
        return Result.success(initialRun)
    }

    fun pauseOrResume(runId: String) {
        val ctrl = controls[runId] ?: return
        val nextPaused = !ctrl.paused.value
        ctrl.paused.value = nextPaused
        updateRun(runId) { run ->
            if (run.status.isTerminal) {
                run
            } else {
                val targetStatus = if (nextPaused) AgentRunStatus.PAUSED else AgentRunStatus.RUNNING
                run.copy(
                    status = targetStatus,
                    stepLog = run.stepLog + if (nextPaused) "Paused by user." else "Resumed by user.",
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }
    }

    fun cancel(runId: String) {
        val ctrl = controls.remove(runId)
        ctrl?.paused?.value = false
        approvalGate.cancelForRun(runId)
        ctrl?.job?.cancel()
        var cancelledSnapshot: AgentRun? = null
        updateRun(runId) { run ->
            if (run.status.isTerminal) {
                run
            } else {
                run.copy(
                    status = AgentRunStatus.CANCELLED,
                    pendingApproval = null,
                    stepLog = run.stepLog + "Task cancelled by user.",
                    updatedAtMs = System.currentTimeMillis()
                ).also { cancelledSnapshot = it }
            }
        }
        cancelledSnapshot?.let { snap ->
            onHistoryRecorded(
                ExecutionHistoryEntry(
                    agentName = snap.agentName,
                    summary = "Cancelled: ${snap.taskTitle}",
                    status = AgentRunStatus.CANCELLED.label
                )
            )
        }
    }

    fun release() {
        controls.keys.toList().forEach { runId -> cancel(runId) }
        scope.cancel()
    }

    private suspend fun executeRunLifecycle(
        runId: String,
        agent: AgentDefinition,
        goal: String,
        pausedFlag: MutableStateFlow<Boolean>
    ) {
        val suspendIfPaused: suspend () -> Unit = {
            if (pausedFlag.value) {
                updateRun(runId) { it.copy(status = AgentRunStatus.PAUSED, updatedAtMs = System.currentTimeMillis()) }
                pausedFlag.first { !it }
                updateRun(runId) {
                    if (!it.status.isTerminal) {
                        it.copy(status = AgentRunStatus.RUNNING, updatedAtMs = System.currentTimeMillis())
                    } else it
                }
            }
        }

        try {
            concurrencyGate.withPermit {
                suspendIfPaused()
                updateRun(runId) {
                    it.copy(
                        status = AgentRunStatus.PLANNING,
                        currentStep = 1,
                        stepLog = it.stepLog + "Planning execution steps..."
                    )
                }

                val messages = mutableListOf(
                    AiChatMessage(
                        role = AiRole.USER,
                        content = goal
                    )
                )
                val usedTools = linkedSetOf<ToolId>()
                val toolContext = ToolExecutionContext(
                    runId = runId,
                    agent = agent,
                    pauseCheckpoint = suspendIfPaused,
                    onApprovalStateChanged = { req ->
                        updateRun(runId) { cur ->
                            if (cur.status.isTerminal) cur
                            else cur.copy(
                                status = if (req != null) AgentRunStatus.WAITING_APPROVAL else AgentRunStatus.RUNNING,
                                pendingApproval = req,
                                stepLog = if (req != null) {
                                    cur.stepLog + "Awaiting user approval: ${req.summary}"
                                } else {
                                    cur.stepLog
                                },
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                    }
                )

                // Pre-ground Research / Browser tasks directly with Jsoup so verified source URLs
                // and raw extracted facts are always available even on models without native tool-calls.
                val preGroundedFacts = performInitialWebGroundingIfApplicable(
                    runId = runId,
                    agent = agent,
                    goal = goal,
                    context = toolContext,
                    usedTools = usedTools
                )
                if (preGroundedFacts != null) {
                    messages.add(
                        AiChatMessage(
                            role = AiRole.USER,
                            content = "Here are verified tool retrieval results you MUST cite accurately and separate from your own analysis:\n\n$preGroundedFacts"
                        )
                    )
                }

                val systemPrompt = buildAgentSystemPrompt(agent)
                val toolSpecs = toolSandbox.toolSpecsFor(agent)
                val seenCalls = mutableSetOf<String>()
                var finalAnswer: String? = null
                var stepCounter = if (preGroundedFacts != null) 2 else 1

                while (stepCounter <= maxStepsPerRun) {
                    suspendIfPaused()
                    val currentIteration = stepCounter
                    updateRun(runId) {
                        it.copy(
                            status = AgentRunStatus.RUNNING,
                            currentStep = currentIteration.coerceAtMost(maxStepsPerRun),
                            toolsUsed = usedTools.toList(),
                            stepLog = it.stepLog + "Step $currentIteration: Consulting online AI router...",
                            updatedAtMs = System.currentTimeMillis()
                        )
                    }

                    val request = AiChatRequest(
                        systemPrompt = systemPrompt,
                        messages = messages,
                        tools = if (agent.allowedTools.isNotEmpty() && ModelCapability.TOOL_CALLING in agent.requiredCapabilities) {
                            toolSpecs
                        } else {
                            emptyList()
                        },
                        requiredCapabilities = agent.requiredCapabilities.ifEmpty { setOf(ModelCapability.CHAT) },
                        temperature = 0.25,
                        maxTokens = 1600
                    )

                    val outcome = providerRouter.routeAndComplete(request) { }
                    suspendIfPaused()

                    when (outcome) {
                        is ProviderRouter.RoutingOutcome.Failure -> {
                            // Try fallback without TOOL_CALLING requirement if only CHAT is needed for synthesis
                            if (ModelCapability.TOOL_CALLING in agent.requiredCapabilities && preGroundedFacts != null) {
                                val fallbackReq = request.copy(
                                    tools = emptyList(),
                                    requiredCapabilities = setOf(ModelCapability.CHAT)
                                )
                                when (val retryOutcome = providerRouter.routeAndComplete(fallbackReq) { }) {
                                    is ProviderRouter.RoutingOutcome.Success -> {
                                        finalAnswer = retryOutcome.response.text
                                    }
                                    is ProviderRouter.RoutingOutcome.Failure -> {
                                        markFailed(runId, retryOutcome.userMessage)
                                        return@withPermit
                                    }
                                }
                                break
                            } else {
                                markFailed(runId, outcome.userMessage)
                                return@withPermit
                            }
                        }

                        is ProviderRouter.RoutingOutcome.Success -> {
                            val response = outcome.response
                            if (response.toolCalls.isEmpty()) {
                                finalAnswer = response.text.ifBlank { preGroundedFacts ?: "Task completed." }
                                break
                            }

                            messages.add(
                                AiChatMessage(
                                    role = AiRole.ASSISTANT,
                                    content = response.text,
                                    toolCalls = response.toolCalls
                                )
                            )

                            var loopDetected = false
                            for (tc in response.toolCalls) {
                                suspendIfPaused()
                                val signature = "${tc.name}:${tc.argumentsJson}"
                                if (!seenCalls.add(signature)) {
                                    loopDetected = true
                                    messages.add(
                                        AiChatMessage(
                                            role = AiRole.TOOL,
                                            toolCallId = tc.id,
                                            toolName = tc.name,
                                            content = "Stopped repeated identical tool call (${tc.name}). Summarize progress honestly and finish."
                                        )
                                    )
                                    continue
                                }

                                runCatching { ToolId.valueOf(tc.name.trim().uppercase()) }
                                    .getOrNull()
                                    ?.let { usedTools.add(it) }

                                updateRun(runId) {
                                    it.copy(
                                        toolsUsed = usedTools.toList(),
                                        stepLog = it.stepLog + "Invoking tool ${tc.name}...",
                                        updatedAtMs = System.currentTimeMillis()
                                    )
                                }

                                val toolResult = toolSandbox.invokeTool(
                                    context = toolContext,
                                    toolName = tc.name,
                                    rawArgumentsJson = tc.argumentsJson
                                )

                                updateRun(runId) {
                                    it.copy(
                                        stepLog = it.stepLog + "Tool ${tc.name}: ${if (toolResult.success) "OK" else toolResult.blockedReason ?: "Failed"}",
                                        updatedAtMs = System.currentTimeMillis()
                                    )
                                }

                                messages.add(
                                    AiChatMessage(
                                        role = AiRole.TOOL,
                                        toolCallId = tc.id,
                                        toolName = tc.name,
                                        content = toolResult.output
                                    )
                                )
                            }

                            if (loopDetected) {
                                stepCounter = maxStepsPerRun
                            } else {
                                stepCounter++
                            }
                        }
                    }
                }

                val isFinancialEducationAgent = agent.id == AgentRegistry.ID_MARKET_RESEARCH ||
                    agent.id == AgentRegistry.ID_CHART_OBSERVER ||
                    goal.contains("tradingview", ignoreCase = true) ||
                    goal.contains("market", ignoreCase = true)

                val safeOutput = FinancialSafetyGuard.enforceEducationalFraming(
                    SecretRedactor.redact(
                        finalAnswer ?: "Reached step limit ($maxStepsPerRun) without a final response."
                    ),
                    isMarketOrChartOutput = isFinancialEducationAgent
                )

                var completedRun: AgentRun? = null
                updateRun(runId) {
                    it.copy(
                        status = AgentRunStatus.COMPLETED,
                        currentStep = it.totalSteps,
                        toolsUsed = usedTools.toList(),
                        outputSummary = safeOutput,
                        pendingApproval = null,
                        stepLog = it.stepLog + "Completed successfully.",
                        updatedAtMs = System.currentTimeMillis()
                    ).also { completed -> completedRun = completed }
                }
                completedRun?.let { done ->
                    onHistoryRecorded(
                        ExecutionHistoryEntry(
                            agentName = done.agentName,
                            summary = done.taskTitle,
                            status = AgentRunStatus.COMPLETED.label
                        )
                    )
                    onRunFinishedNotice(done)
                    if (onCaptureKnowledge != null && !done.outputSummary.isNullOrBlank()) {
                        val researchRelated = done.toolsUsed.any {
                            it == ToolId.WEB_RESEARCH || it == ToolId.BROWSER_NAV || it == ToolId.SCREEN_OCR || it == ToolId.KNOWLEDGE_CAPTURE
                        }
                        if (researchRelated) {
                            scope.launch {
                                runCatching { onCaptureKnowledge.invoke(done) }
                            }
                        }
                    }
                }
            }
        } catch (_: CancellationException) {
            // Cancelled cleanly by user or shutdown; state already updated in cancel()
        } catch (e: Exception) {
            markFailed(runId, SecretRedactor.redact(e.message ?: "Unexpected agent failure."))
        } finally {
            controls.remove(runId)
        }
    }

    private suspend fun performInitialWebGroundingIfApplicable(
        runId: String,
        agent: AgentDefinition,
        goal: String,
        context: ToolExecutionContext,
        usedTools: MutableSet<ToolId>
    ): String? {
        val urlMatch = Regex("""https?://[^\s<>"'\)]+""").find(goal)?.value
        val supportsWebResearch = agent.id in setOf(
            AgentRegistry.ID_RESEARCH,
            AgentRegistry.ID_MARKET_RESEARCH,
            AgentRegistry.ID_AI_NEWS,
            AgentRegistry.ID_DATA_COLLECTOR
        )
        return if (urlMatch != null && ToolId.BROWSER_NAV in agent.allowedTools) {
            usedTools.add(ToolId.BROWSER_NAV)
            updateRun(runId) {
                it.copy(
                    status = AgentRunStatus.RUNNING,
                    toolsUsed = usedTools.toList(),
                    stepLog = it.stepLog + "Reading source URL via Browser Navigation...",
                    updatedAtMs = System.currentTimeMillis()
                )
            }
            val args = buildJsonObject { put("url", urlMatch) }.toString()
            toolSandbox.invokeTool(context, ToolId.BROWSER_NAV.name, args).output
        } else if (supportsWebResearch && ToolId.WEB_RESEARCH in agent.allowedTools) {
            usedTools.add(ToolId.WEB_RESEARCH)
            updateRun(runId) {
                it.copy(
                    status = AgentRunStatus.RUNNING,
                    toolsUsed = usedTools.toList(),
                    stepLog = it.stepLog + "Searching public web sources via Jsoup...",
                    updatedAtMs = System.currentTimeMillis()
                )
            }
            val args = buildJsonObject { put("query", goal) }.toString()
            toolSandbox.invokeTool(context, ToolId.WEB_RESEARCH.name, args).output
        } else {
            null
        }
    }

    private fun markFailed(runId: String, safeError: String) {
        var failedSnapshot: AgentRun? = null
        updateRun(runId) {
            if (it.status.isTerminal) it
            else it.copy(
                status = AgentRunStatus.FAILED,
                errorMessage = safeError,
                pendingApproval = null,
                stepLog = it.stepLog + "Failed: $safeError",
                updatedAtMs = System.currentTimeMillis()
            ).also { snap -> failedSnapshot = snap }
        }
        failedSnapshot?.let { fail ->
            onHistoryRecorded(
                ExecutionHistoryEntry(
                    agentName = fail.agentName,
                    summary = "${fail.taskTitle} — $safeError",
                    status = AgentRunStatus.FAILED.label
                )
            )
            onRunFinishedNotice(fail)
        }
    }

    private fun buildAgentSystemPrompt(agent: AgentDefinition): String = buildString {
        appendLine("You are independent agent '${agent.name}' operating inside J.A.R.V.I.S. for Android.")
        appendLine("Current reference time: ${IstTime.formatFull(System.currentTimeMillis())} (${IstTime.DISPLAY_LABEL}).")
        appendLine("Role description: ${agent.description}")
        if (agent.systemInstructions.isNotBlank()) {
            appendLine("Specific instructions: ${agent.systemInstructions}")
        }
        appendLine("Strict rules:")
        appendLine("1. Only invoke tools from your permitted list: ${agent.allowedTools.joinToString { it.name }}.")
        appendLine("2. Never claim an external phone action, WhatsApp message, purchase, or settings change succeeded unless a tool explicitly returned verified success.")
        appendLine("3. For web research, explicitly separate 'Retrieved Source Facts' (with exact URLs) from 'AI Analysis & Comparison'.")
        appendLine("4. Never execute real-money trades, place orders, handle brokerage logins, or issue personalized buy/sell instructions.")
        appendLine("5. Never expose or request API keys or internal secrets.")
    }

    private inline fun updateRun(runId: String, transform: (AgentRun) -> AgentRun) {
        _runs.update { list ->
            list.map { run -> if (run.id == runId) transform(run) else run }
        }
    }
}
