package com.jarvis.assistant.scheduling

import android.content.Context
import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.agents.DeepResearchEngine
import com.jarvis.assistant.agents.DeviceAutomationBridge
import com.jarvis.assistant.agents.FinancialSafetyGuard
import com.jarvis.assistant.agents.WebResearchEngine
import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.routing.ProviderRepository
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.automation.AndroidDeviceAutomationBridge
import com.jarvis.assistant.automation.AndroidPlatformAutomationOps
import com.jarvis.assistant.automation.ContinuousAwarenessPolicy
import com.jarvis.assistant.automation.NotificationAccessPolicy
import com.jarvis.assistant.automation.NotificationBridge
import com.jarvis.assistant.automation.ScreenUnderstandingEngine
import com.jarvis.assistant.automation.WhatsAppAwarenessEngine
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.BrowserResearchHistoryEntry
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.TaskCategory
import com.jarvis.assistant.domain.model.TaskResourceLockGroup
import com.jarvis.assistant.domain.model.TaskSourceReference
import com.jarvis.assistant.domain.model.TaskSubtask
import com.jarvis.assistant.domain.model.TaskSubtaskStatus
import com.jarvis.assistant.domain.model.ToolId
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.knowledge.AutomaticKnowledgeCaptureEngine
import com.jarvis.assistant.research.FinancialMarketResearchEngine
import com.jarvis.assistant.research.InstagramReelsResearchEngine
import com.jarvis.assistant.research.SearchSettingsRepository
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.time.IstTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates persistent, continuous execution of autonomous scheduled tasks in Room,
 * guaranteeing:
 * - Zero duplicate task runs across WorkManager / AlarmManager / UI / Network triggers
 * - Continuous execution past expected duration windows without abandoning active tasks
 * - Safe parallel execution for non-conflicting web/AI tasks + mutual exclusion for SCREEN_BROWSER
 * - Offline pause -> automatic resumption upon validated connectivity recovery
 * - Checkpoint subtask persistence & process-death recovery
 * - Strict educational-only boundaries for TradingView / market research
 */
class AutonomousTaskCoordinator(
    private val appContext: Context?,
    private val repository: AssistantPersistenceRepository,
    private val providerRouter: ProviderRouter,
    private val webResearchEngine: WebResearchEngine,
    private val networkChecker: NetworkConnectivityChecker,
    private val agentRegistry: AgentRegistry? = null,
    private val deviceBridge: DeviceAutomationBridge? = null,
    private val maxConcurrentNonScreenTasks: Int = 2,
    private val onTaskEventNotice: (String) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sweepMutex = Mutex()
    private val screenBrowserMutex = Mutex()
    private val parallelGate = Semaphore(maxConcurrentNonScreenTasks.coerceIn(1, 4))
    private val activeTaskIds = ConcurrentHashMap.newKeySet<String>()
    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val knowledgeCaptureEngine = AutomaticKnowledgeCaptureEngine(repository)
    private val deepResearchEngine = DeepResearchEngine(webResearchEngine)
    private val marketResearchEngine = FinancialMarketResearchEngine(
        webResearch = webResearchEngine,
        providerRouter = providerRouter,
        knowledgeEngine = knowledgeCaptureEngine
    )

    fun triggerImmediateSweep(specificTaskId: String? = null) {
        scope.launch {
            processDueAndRecoverableTasks(specificTaskId = specificTaskId)
        }
    }

    fun pauseTask(taskId: String) {
        runningJobs.remove(taskId)?.cancel()
        activeTaskIds.remove(taskId)
        scope.launch {
            val current = repository.findScheduledTaskById(taskId) ?: return@launch
            if (!current.status.isTerminal) {
                repository.upsertScheduledTask(
                    current.copy(
                        status = AutonomousTaskStatus.PAUSED,
                        interruptionReason = "Paused by user at ${IstTime.formatShort(System.currentTimeMillis())}.",
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    fun resumeTask(taskId: String) {
        scope.launch {
            val current = repository.findScheduledTaskById(taskId) ?: return@launch
            if (!current.status.isTerminal) {
                repository.upsertScheduledTask(
                    current.copy(
                        status = AutonomousTaskStatus.PENDING,
                        interruptionReason = null,
                        errorMessage = null,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
                processDueAndRecoverableTasks(specificTaskId = taskId)
            }
        }
    }

    fun cancelTask(taskId: String) {
        runningJobs.remove(taskId)?.cancel()
        activeTaskIds.remove(taskId)
        appContext?.let { AutonomousTaskScheduler(it).cancelTaskSchedule(taskId) }
        scope.launch {
            val current = repository.findScheduledTaskById(taskId) ?: return@launch
            if (!current.status.isTerminal) {
                repository.upsertScheduledTask(
                    current.copy(
                        status = AutonomousTaskStatus.CANCELLED,
                        interruptionReason = "Cancelled by user.",
                        actualEndMs = System.currentTimeMillis(),
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    /**
     * Evaluates all persisted scheduled tasks against [nowMs], checks dependencies, connectivity,
     * and resource locks, and executes eligible tasks cleanly without duplicate execution or
     * false completion claims.
     */
    suspend fun processDueAndRecoverableTasks(
        specificTaskId: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val eligibleBatch = mutableListOf<ScheduledTask>()

        sweepMutex.withLock {
            val allTasks = repository.loadScheduledTasks()
            val byId = allTasks.associateBy { it.id }

            for (task in allTasks) {
                if (task.status.isTerminal || task.status == AutonomousTaskStatus.PAUSED) continue
                if (task.id in activeTaskIds) continue

                val isDue = task.scheduledStartMs <= nowMs ||
                    task.id == specificTaskId ||
                    task.status == AutonomousTaskStatus.PENDING ||
                    task.status == AutonomousTaskStatus.INTERRUPTED ||
                    task.status == AutonomousTaskStatus.WAITING_NETWORK ||
                    task.status == AutonomousTaskStatus.WAITING_RESOURCE ||
                    task.status == AutonomousTaskStatus.WAITING_DEPENDENCY

                if (!isDue) continue

                // 1. Dependency gate
                if (task.dependsOnTaskIds.isNotEmpty()) {
                    val prereqs = task.dependsOnTaskIds.mapNotNull { byId[it] }
                    val failedDep = prereqs.firstOrNull {
                        it.status == AutonomousTaskStatus.FAILED || it.status == AutonomousTaskStatus.CANCELLED
                    }
                    if (failedDep != null) {
                        repository.upsertScheduledTask(
                            task.copy(
                                status = AutonomousTaskStatus.INTERRUPTED,
                                interruptionReason = "Waiting prerequisite '${failedDep.title}' stopped (${failedDep.status.label}).",
                                updatedAtMs = nowMs
                            )
                        )
                        continue
                    }
                    val unfinishedDep = prereqs.firstOrNull { it.status != AutonomousTaskStatus.COMPLETED }
                    if (unfinishedDep != null) {
                        if (task.status != AutonomousTaskStatus.WAITING_DEPENDENCY) {
                            repository.upsertScheduledTask(
                                task.copy(
                                    status = AutonomousTaskStatus.WAITING_DEPENDENCY,
                                    interruptionReason = "Waiting for '${unfinishedDep.title}' to complete.",
                                    updatedAtMs = nowMs
                                )
                            )
                        }
                        continue
                    }
                }

                // 2. Connectivity gate for online tasks
                if (requiresOnlineNetwork(task) && !networkChecker.isOnline()) {
                    repository.upsertScheduledTask(
                        task.copy(
                            status = AutonomousTaskStatus.WAITING_NETWORK,
                            interruptionReason = "Offline at ${IstTime.formatShort(nowMs)} — waiting for internet connection.",
                            updatedAtMs = nowMs
                        )
                    )
                    continue
                }

                eligibleBatch += task
            }
        }

        if (eligibleBatch.isEmpty()) {
            stopServiceIfIdle()
            return
        }

        startForegroundRunnerNotice("Running ${eligibleBatch.size} autonomous task(s)...")

        // Execute eligible non-conflicting tasks concurrently; SCREEN_BROWSER tasks serialize on screenBrowserMutex
        coroutineScope {
            eligibleBatch.map { task ->
                async(Dispatchers.IO) {
                    if (activeTaskIds.add(task.id)) {
                        try {
                            executeSingleScheduledTask(task)
                        } finally {
                            activeTaskIds.remove(task.id)
                            runningJobs.remove(task.id)
                        }
                    }
                }
            }.awaitAll()
        }

        // Trigger a second pass in case completing a dependency or releasing a lock unblocked downstream tasks
        val nextWave = repository.loadScheduledTasks().any { candidate ->
            !candidate.status.isTerminal &&
                candidate.status != AutonomousTaskStatus.PAUSED &&
                candidate.id !in activeTaskIds &&
                (candidate.scheduledStartMs <= System.currentTimeMillis() ||
                    candidate.status == AutonomousTaskStatus.WAITING_DEPENDENCY ||
                    candidate.status == AutonomousTaskStatus.WAITING_RESOURCE)
        }
        if (nextWave && networkChecker.isOnline()) {
            processDueAndRecoverableTasks()
        } else {
            stopServiceIfIdle()
        }
    }

    private suspend fun executeSingleScheduledTask(initialTask: ScheduledTask) {
        val startedAt = initialTask.actualStartMs ?: System.currentTimeMillis()
        FinancialSafetyGuard.detectProhibitedTradingAction(initialTask.goalPrompt)?.let { blocked ->
            repository.upsertScheduledTask(
                initialTask.copy(
                    status = AutonomousTaskStatus.FAILED,
                    errorMessage = blocked,
                    actualEndMs = System.currentTimeMillis(),
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            return
        }

        val executeBody: suspend () -> Unit = {
            var currentTask = repository.findScheduledTaskById(initialTask.id) ?: initialTask
            if (!currentTask.status.isTerminal && currentTask.status != AutonomousTaskStatus.PAUSED) {
                currentTask = currentTask.copy(
                    status = AutonomousTaskStatus.RUNNING,
                    actualStartMs = startedAt,
                    interruptionReason = null,
                    errorMessage = null,
                    updatedAtMs = System.currentTimeMillis()
                )
                repository.upsertScheduledTask(currentTask)
                updateForegroundRunnerNotice("Running: ${currentTask.title}")

                try {
                    when (currentTask.category) {
                        TaskCategory.REPORT_GENERATION -> executeReportGenerationTask(currentTask)
                        TaskCategory.CHART_OBSERVATION -> executeChartObservationTask(currentTask)
                        TaskCategory.MARKET_RESEARCH -> executeComprehensiveMarketTask(currentTask)
                        TaskCategory.INSTAGRAM_REELS_RESEARCH -> executeInstagramReelsTask(currentTask)
                        TaskCategory.CROSS_APP_RESEARCH -> executeCrossAppSynthesisTask(currentTask)
                        TaskCategory.WHATSAPP_WATCH -> executeWhatsAppWatchTask(currentTask)
                        else -> executeResearchOrAnalysisTask(currentTask)
                    }
                } catch (c: CancellationException) {
                    val latest = repository.findScheduledTaskById(currentTask.id)
                    if (latest != null && !latest.status.isTerminal && latest.status != AutonomousTaskStatus.PAUSED) {
                        val interrupted = latest.copy(
                            status = AutonomousTaskStatus.INTERRUPTED,
                            interruptionReason = "Interrupted mid-execution — progress checkpoint saved.",
                            updatedAtMs = System.currentTimeMillis()
                        )
                        repository.upsertScheduledTask(interrupted)
                        appContext?.let { ctx ->
                            ReminderNotificationHelper.cancelTaskProgressNotification(ctx, interrupted.id)
                            ReminderNotificationHelper.showTaskInterruptedOrFailedNotification(
                                context = ctx,
                                task = interrupted,
                                statusLabel = "Paused",
                                reason = "Paused mid-execution; checkpoint saved to resume automatically."
                            )
                        }
                    }
                    throw c
                } catch (io: IOException) {
                    handleConnectivityInterruption(currentTask, io.message ?: "Network error")
                } catch (e: Exception) {
                    val latest = repository.findScheduledTaskById(currentTask.id) ?: currentTask
                    val msg = SecretRedactor.redact(e.message ?: "Unexpected execution error")
                    val isConnectivity = looksLikeNetworkFailure(msg)
                    if (isConnectivity) {
                        handleConnectivityInterruption(latest, msg)
                    } else {
                        val failedTask = latest.copy(
                            status = AutonomousTaskStatus.FAILED,
                            errorMessage = msg,
                            retryCount = latest.retryCount + 1,
                            actualEndMs = System.currentTimeMillis(),
                            updatedAtMs = System.currentTimeMillis()
                        )
                        repository.upsertScheduledTask(failedTask)
                        appContext?.let { ctx ->
                            ReminderNotificationHelper.cancelTaskProgressNotification(ctx, failedTask.id)
                            ReminderNotificationHelper.showTaskInterruptedOrFailedNotification(
                                context = ctx,
                                task = failedTask,
                                statusLabel = "Failed",
                                reason = msg
                            )
                        }
                    }
                }
            }
        }

        if (initialTask.resourceLockGroup == TaskResourceLockGroup.SCREEN_BROWSER) {
            if (screenBrowserMutex.isLocked) {
                repository.upsertScheduledTask(
                    initialTask.copy(
                        status = AutonomousTaskStatus.WAITING_RESOURCE,
                        interruptionReason = "Waiting for active screen/browser task to finish.",
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
            }
            screenBrowserMutex.withLock {
                executeBody()
            }
        } else {
            parallelGate.withPermit {
                executeBody()
            }
        }
    }

    private suspend fun executeResearchOrAnalysisTask(task: ScheduledTask) {
        val assignedAgent = agentRegistry?.findById(task.assignedAgentId)
        if (assignedAgent != null && !assignedAgent.enabled) {
            val disabledReason = "${assignedAgent.name} is disabled. Enable it in Agents -> Configure to run this task."
            val failedTask = task.copy(
                status = AutonomousTaskStatus.FAILED,
                errorMessage = disabledReason,
                actualEndMs = System.currentTimeMillis(),
                updatedAtMs = System.currentTimeMillis()
            )
            repository.upsertScheduledTask(failedTask)
            appContext?.let { ctx ->
                ReminderNotificationHelper.cancelTaskProgressNotification(ctx, task.id)
                ReminderNotificationHelper.showTaskInterruptedOrFailedNotification(ctx, failedTask, "Blocked", disabledReason)
            }
            return
        }

        val workingSubtasks = ensureSubtasks(task).toMutableList()
        val isDeepMode = task.goalPrompt.contains("deep research", ignoreCase = true) ||
            task.title.contains("deep research", ignoreCase = true) ||
            task.category == TaskCategory.AI_NEWS ||
            DeepResearchEngine.shouldUseDeepMode(task.goalPrompt)

        // Subtask 1: Deep Research / Web retrieval (skip cleanly if already completed in prior resumed run)
        var collectedRefs = task.sourceReferences.toMutableList()
        var factsBlock = ""
        if (workingSubtasks[0].status != TaskSubtaskStatus.COMPLETED) {
            if (!networkChecker.isOnline()) {
                handleConnectivityInterruption(task, "No validated internet connection before web research.")
                return
            }
            updateSubtaskCheckpoint(
                task,
                workingSubtasks,
                0,
                TaskSubtaskStatus.RUNNING,
                if (isDeepMode) "Running multi-angle Deep Research..." else "Fetching public sources..."
            )

            val report = if (task.targetUrls.isNotEmpty()) {
                val docs = mutableListOf<String>()
                for (url in task.targetUrls.take(4)) {
                    when (val res = webResearchEngine.readUrl(url)) {
                        is WebResearchEngine.FetchOutcome.Success -> {
                            collectedRefs.add(TaskSourceReference(res.doc.title, res.doc.url))
                            val facts = res.doc.retrievedFacts.joinToString("\n• ")
                            docs += "[${res.doc.title}] (${res.doc.url})\n• $facts"
                            repository.recordBrowserResearchHistory(
                                BrowserResearchHistoryEntry(
                                    taskId = task.id,
                                    agentName = task.assignedAgentName,
                                    url = res.doc.url,
                                    pageTitle = res.doc.title,
                                    extractedFacts = res.doc.retrievedFacts.take(4).joinToString(" | ")
                                )
                            )
                        }
                        is WebResearchEngine.FetchOutcome.Skipped -> {
                            docs += "Skipped ${res.url}: ${res.reason}"
                        }
                    }
                }
                docs.joinToString("\n\n")
            } else {
                val deepResult = deepResearchEngine.executeResearch(
                    topic = task.goalPrompt,
                    deepMode = isDeepMode
                ) { activity ->
                    val lastStep = activity.steps.lastOrNull() ?: "Researching public sources..."
                    appContext?.let { ctx ->
                        ReminderNotificationHelper.showTaskProgressNotification(
                            context = ctx,
                            task = task,
                            stepDescription = "$lastStep (${activity.sourcesCount} sources)",
                            progressPercent = if (activity.finished) 65 else 35
                        )
                    }
                }
                for (citation in deepResult.citations) {
                    collectedRefs.add(TaskSourceReference(citation.title, citation.url))
                    repository.recordBrowserResearchHistory(
                        BrowserResearchHistoryEntry(
                            taskId = task.id,
                            agentName = task.assignedAgentName,
                            url = citation.url,
                            pageTitle = citation.title,
                            extractedFacts = citation.snippet.ifBlank { citation.title }.take(280)
                        )
                    )
                }
                deepResult.structuredContextBlock
            }

            factsBlock = report
            updateSubtaskCheckpoint(
                task.copy(sourceReferences = collectedRefs.distinctBy { it.url }),
                workingSubtasks,
                0,
                TaskSubtaskStatus.COMPLETED,
                if (factsBlock.isNotBlank()) factsBlock else "Gathered ${collectedRefs.distinctBy { it.url }.size} source reference(s)."
            )
        } else {
            factsBlock = workingSubtasks[0].outputNote
        }

        // Subtask 2+: AI Synthesis using configured online provider router & delegated agent instructions
        val synthesisIdx = workingSubtasks.lastIndex
        if (!networkChecker.isOnline()) {
            handleConnectivityInterruption(
                task.copy(subtasks = workingSubtasks, sourceReferences = collectedRefs.distinctBy { it.url }),
                "Offline before AI synthesis — saved retrieved sources cleanly."
            )
            return
        }

        updateSubtaskCheckpoint(task, workingSubtasks, synthesisIdx, TaskSubtaskStatus.RUNNING, "Synthesizing findings (${task.assignedAgentName})...")
        val isMarket = task.category == TaskCategory.MARKET_RESEARCH ||
            task.goalPrompt.contains("market", ignoreCase = true)

        val prompt = buildString {
            appendLine("Autonomous Background Task: ${task.title}")
            appendLine("Schedule slot: ${IstTime.formatFull(task.scheduledStartMs)} (IST)")
            appendLine("Assigned Agent: ${task.assignedAgentName}")
            appendLine("User objective: ${task.goalPrompt}")
            if (factsBlock.isNotBlank()) {
                appendLine("\nRetrieved public facts:\n$factsBlock")
            }
            if (isMarket) {
                appendLine("\nRule: Provide strictly educational & analytical market context. Never issue buy/sell instructions or trade signals.")
            }
        }

        val agentSystemNotes = buildString {
            append("You are ${task.assignedAgentName} in J.A.R.V.I.S. (IST: ${IstTime.DISPLAY_LABEL}). ")
            if (assignedAgent != null && assignedAgent.systemInstructions.isNotBlank()) {
                append("Role instructions: ${assignedAgent.systemInstructions} ")
            }
            append("Summarize verified findings accurately with source citations and honest limitations. Never fabricate URLs or unperformed actions.")
        }

        val outcome = providerRouter.routeAndComplete(
            AiChatRequest(
                systemPrompt = agentSystemNotes,
                messages = listOf(AiChatMessage(role = AiRole.USER, content = prompt)),
                requiredCapabilities = assignedAgent?.requiredCapabilities
                    ?.filter { it == ModelCapability.CHAT || it == ModelCapability.REASONING }
                    ?.toSet()
                    ?.ifEmpty { setOf(ModelCapability.CHAT) }
                    ?: setOf(ModelCapability.CHAT),
                temperature = 0.25,
                maxTokens = 1600
            )
        ) { }

        when (outcome) {
            is ProviderRouter.RoutingOutcome.Failure -> {
                val errMsg = SecretRedactor.redact(outcome.userMessage)
                if (looksLikeNetworkFailure(errMsg) || !networkChecker.isOnline()) {
                    handleConnectivityInterruption(
                        task.copy(subtasks = workingSubtasks, sourceReferences = collectedRefs.distinctBy { it.url }),
                        errMsg
                    )
                } else {
                    updateSubtaskCheckpoint(task, workingSubtasks, synthesisIdx, TaskSubtaskStatus.FAILED, errMsg)
                    val completedPartialNote = if (collectedRefs.isNotEmpty()) {
                        "Collected ${collectedRefs.size} web source(s), but AI synthesis failed: $errMsg"
                    } else {
                        errMsg
                    }
                    val failedTask = task.copy(
                        status = AutonomousTaskStatus.FAILED,
                        sourceReferences = collectedRefs.distinctBy { it.url },
                        subtasks = workingSubtasks,
                        errorMessage = completedPartialNote,
                        retryCount = task.retryCount + 1,
                        actualEndMs = System.currentTimeMillis(),
                        updatedAtMs = System.currentTimeMillis()
                    )
                    repository.upsertScheduledTask(failedTask)
                    appContext?.let { ctx ->
                        ReminderNotificationHelper.cancelTaskProgressNotification(ctx, failedTask.id)
                        ReminderNotificationHelper.showTaskInterruptedOrFailedNotification(
                            context = ctx,
                            task = failedTask,
                            statusLabel = "Failed",
                            reason = completedPartialNote
                        )
                    }
                }
            }

            is ProviderRouter.RoutingOutcome.Success -> {
                val safeText = FinancialSafetyGuard.enforceEducationalFraming(
                    SecretRedactor.redact(outcome.response.text.trim()),
                    isMarketOrChartOutput = isMarket
                )
                for (i in workingSubtasks.indices) {
                    if (workingSubtasks[i].status != TaskSubtaskStatus.COMPLETED) {
                        workingSubtasks[i] = workingSubtasks[i].copy(
                            status = TaskSubtaskStatus.COMPLETED,
                            outputNote = if (i == synthesisIdx) safeText.take(240) else workingSubtasks[i].outputNote.ifBlank { "Completed" },
                            updatedAtMs = System.currentTimeMillis()
                        )
                    }
                }
                val finishedAt = System.currentTimeMillis()
                val overrunNote = computeOverrunNotice(task, finishedAt)
                val finalSummary = buildString {
                    append(safeText.lineSequence().firstOrNull().orEmpty().take(180))
                    if (overrunNote != null) append(" ($overrunNote)")
                }

                val uniqueRefs = collectedRefs.distinctBy { it.url }
                val completedTask = task.copy(
                    status = AutonomousTaskStatus.COMPLETED,
                    actualEndMs = finishedAt,
                    resultSummary = finalSummary,
                    resultDetails = safeText,
                    sourceReferences = uniqueRefs,
                    subtasks = workingSubtasks,
                    interruptionReason = overrunNote,
                    updatedAtMs = finishedAt
                )
                repository.upsertScheduledTask(completedTask)
                saveResultArtifacts(completedTask)
            }
        }
    }

    private suspend fun executeChartObservationTask(task: ScheduledTask) {
        val workingSubtasks = ensureSubtasks(task).toMutableList()
        val refs = task.sourceReferences.toMutableList()
        val observations = mutableListOf<String>()

        // Subtask 1: Inspect provided TradingView URLs or live screen via DeviceAutomationBridge if unlocked & permitted
        if (workingSubtasks[0].status != TaskSubtaskStatus.COMPLETED) {
            updateSubtaskCheckpoint(task, workingSubtasks, 0, TaskSubtaskStatus.RUNNING, "Inspecting TradingView context...")

            if (networkChecker.isOnline()) {
                val specificUrls = task.targetUrls.filter {
                    it.startsWith("http://") || it.startsWith("https://")
                }.ifEmpty { listOf("https://www.tradingview.com/markets/") }

                for (url in specificUrls.take(2)) {
                    when (val outcome = webResearchEngine.readUrl(url)) {
                        is WebResearchEngine.FetchOutcome.Success -> {
                            refs += TaskSourceReference(outcome.doc.title, outcome.doc.url)
                            val snippet = outcome.doc.retrievedFacts.take(5).joinToString("\n• ")
                            observations += "Public TradingView page (${outcome.doc.url}):\n• $snippet"
                            repository.recordBrowserResearchHistory(
                                BrowserResearchHistoryEntry(
                                    taskId = task.id,
                                    agentName = task.assignedAgentName,
                                    url = outcome.doc.url,
                                    pageTitle = outcome.doc.title,
                                    extractedFacts = outcome.doc.retrievedFacts.take(4).joinToString(" | ")
                                )
                            )
                        }
                        is WebResearchEngine.FetchOutcome.Skipped -> {
                            observations += "Page check (${outcome.url}): ${outcome.reason}"
                        }
                    }
                }
            }

            if (deviceBridge != null) {
                val ocrRes = deviceBridge.executeAction(
                    ToolId.SCREEN_OCR,
                    buildJsonObject {
                        put("include_ocr", "true")
                        put("question", "Identify visible TradingView chart ticker, timeframe, trend direction, support/resistance, and volume notes for educational observation only.")
                    }
                )
                if (ocrRes.success) {
                    observations += "Screen observation:\n${ocrRes.output}"
                } else {
                    observations += "Screen observation unavailable while backgrounded/locked: ${ocrRes.output}"
                }
            }

            updateSubtaskCheckpoint(
                task.copy(sourceReferences = refs.distinctBy { it.url }),
                workingSubtasks,
                0,
                TaskSubtaskStatus.COMPLETED,
                "Chart observation data gathered (${refs.distinctBy { it.url }.size} URLs)."
            )
        }

        // Subtask 2+: Educational synthesis (requires online AI)
        val synthesisIdx = workingSubtasks.lastIndex
        if (!networkChecker.isOnline()) {
            handleConnectivityInterruption(
                task.copy(subtasks = workingSubtasks, sourceReferences = refs.distinctBy { it.url }),
                "Offline before educational chart commentary — saved observations."
            )
            return
        }

        val outcome = providerRouter.routeAndComplete(
            AiChatRequest(
                systemPrompt = "You are Chart Observation Agent inside J.A.R.V.I.S. (IST: ${IstTime.DISPLAY_LABEL}). " +
                    "Document educational technical analysis concepts (support/resistance, trendlines, volume behavior, liquidity zones). " +
                    "STRICT RULE: NEVER recommend buying/selling, entry/exit prices, or placing orders.",
                messages = listOf(
                    AiChatMessage(
                        role = AiRole.USER,
                        content = "Task: ${task.goalPrompt}\n\nCollected observations:\n${observations.joinToString("\n\n")}"
                    )
                ),
                requiredCapabilities = setOf(ModelCapability.CHAT),
                temperature = 0.2,
                maxTokens = 1200
            )
        ) { }

        when (outcome) {
            is ProviderRouter.RoutingOutcome.Failure -> {
                val errMsg = SecretRedactor.redact(outcome.userMessage)
                if (looksLikeNetworkFailure(errMsg) || !networkChecker.isOnline()) {
                    handleConnectivityInterruption(
                        task.copy(subtasks = workingSubtasks, sourceReferences = refs.distinctBy { it.url }),
                        errMsg
                    )
                } else {
                    repository.upsertScheduledTask(
                        task.copy(
                            status = AutonomousTaskStatus.FAILED,
                            sourceReferences = refs.distinctBy { it.url },
                            subtasks = workingSubtasks,
                            errorMessage = errMsg,
                            retryCount = task.retryCount + 1,
                            actualEndMs = System.currentTimeMillis(),
                            updatedAtMs = System.currentTimeMillis()
                        )
                    )
                }
            }

            is ProviderRouter.RoutingOutcome.Success -> {
                val framed = FinancialSafetyGuard.enforceEducationalFraming(
                    SecretRedactor.redact(outcome.response.text.trim()),
                    isMarketOrChartOutput = true
                )
                for (i in workingSubtasks.indices) {
                    workingSubtasks[i] = workingSubtasks[i].copy(
                        status = TaskSubtaskStatus.COMPLETED,
                        outputNote = if (i == synthesisIdx) framed.take(240) else workingSubtasks[i].outputNote.ifBlank { "Completed" },
                        updatedAtMs = System.currentTimeMillis()
                    )
                }
                val finishedAt = System.currentTimeMillis()
                val overrunNote = computeOverrunNotice(task, finishedAt)
                val completedTask = task.copy(
                    status = AutonomousTaskStatus.COMPLETED,
                    actualEndMs = finishedAt,
                    resultSummary = framed.lineSequence().firstOrNull().orEmpty().take(180),
                    resultDetails = framed,
                    sourceReferences = refs.distinctBy { it.url },
                    subtasks = workingSubtasks,
                    interruptionReason = overrunNote,
                    updatedAtMs = finishedAt
                )
                repository.upsertScheduledTask(completedTask)
                saveResultArtifacts(completedTask)
            }
        }
    }

    private suspend fun executeComprehensiveMarketTask(task: ScheduledTask) {
        val workingSubtasks = ensureSubtasks(task).toMutableList()
        if (!networkChecker.isOnline()) {
            handleConnectivityInterruption(task, "No internet connection before market research.")
            return
        }
        updateSubtaskCheckpoint(task, workingSubtasks, 0, TaskSubtaskStatus.RUNNING, "Researching multiple public financial sources...")
        val outcome = marketResearchEngine.conductMarketResearch(
            query = task.goalPrompt,
            linkedTaskId = task.id,
            linkedTaskTitle = task.title
        )
        val finishedAt = System.currentTimeMillis()
        val refs = outcome.sourceUrls.map { url -> TaskSourceReference(title = url, url = url) }
        val doneSubs = workingSubtasks.map {
            it.copy(
                status = TaskSubtaskStatus.COMPLETED,
                outputNote = "Classification: ${outcome.classification.label}",
                updatedAtMs = finishedAt
            )
        }
        val completedTask = task.copy(
            status = if (outcome.blockedBySafety) AutonomousTaskStatus.FAILED else AutonomousTaskStatus.COMPLETED,
            actualEndMs = finishedAt,
            resultSummary = "${outcome.classification.label} — ${outcome.sourceUrls.size} source(s) reviewed.",
            resultDetails = outcome.formattedReport,
            sourceReferences = refs,
            subtasks = doneSubs,
            errorMessage = if (outcome.blockedBySafety) outcome.formattedReport else null,
            updatedAtMs = finishedAt
        )
        repository.upsertScheduledTask(completedTask)
        if (!outcome.blockedBySafety) {
            saveResultArtifacts(completedTask, alreadyCapturedKnowledge = true)
        }
    }

    private suspend fun executeInstagramReelsTask(task: ScheduledTask) {
        val workingSubtasks = ensureSubtasks(task).toMutableList()
        val ctx = appContext
        if (ctx == null) {
            repository.upsertScheduledTask(
                task.copy(
                    status = AutonomousTaskStatus.FAILED,
                    errorMessage = "Android context unavailable for Instagram Reels screen inspection.",
                    actualEndMs = System.currentTimeMillis(),
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            return
        }
        updateSubtaskCheckpoint(task, workingSubtasks, 0, TaskSubtaskStatus.RUNNING, "Checking Instagram authorization & captions...")
        val screenEngine = ScreenUnderstandingEngine(context = ctx, providerRouter = providerRouter)
        val notifPolicy = NotificationAccessPolicy(ctx)
        val ops = AndroidPlatformAutomationOps(ctx, screenEngine, notifPolicy)
        val awarenessPolicy = ContinuousAwarenessPolicy(ctx)
        val reelsEngine = InstagramReelsResearchEngine(
            automationOps = ops,
            awarenessPolicy = awarenessPolicy,
            knowledgeEngine = knowledgeCaptureEngine
        )
        val res = reelsEngine.inspectAssignedReelsTopic(
            topic = task.goalPrompt,
            ownPackageName = ctx.packageName,
            linkedTaskId = task.id,
            linkedTaskTitle = task.title
        )
        val finishedAt = System.currentTimeMillis()
        val details = buildString {
            appendLine("=== INSTAGRAM REELS EDUCATIONAL RESEARCH ===")
            appendLine("Topic: ${res.topic}")
            appendLine("Reels Inspected: ${res.reelsInspected}/${res.maxReelsLimit} (Cap: ${res.maxDurationMinutes}m)")
            appendLine("Saved Educational Items: ${res.educationalSavedCount} • Skipped Promo/Fluff: ${res.skippedFluffCount}")
            if (res.findings.isNotEmpty()) {
                appendLine()
                res.findings.forEach { f ->
                    val statusTag = if (f.isPromotionalOrFluff) "SKIPPED (Fluff)" else "SAVED (${(f.educationalSubstanceScore * 100).toInt()}%)"
                    appendLine("• Reel #${f.reelIndex} [$statusTag]: ${f.titleOrHook}")
                    appendLine("  ${f.factsVsOpinionNote}")
                    appendLine("  URL: ${f.sourceUrl}")
                }
            }
            if (res.limitations.isNotEmpty()) {
                appendLine()
                appendLine("Restrictions / Notes:")
                res.limitations.forEach { appendLine("- $it") }
            }
        }.trim()
        val doneSubs = workingSubtasks.map {
            it.copy(
                status = if (res.completedCleanly || res.educationalSavedCount > 0) TaskSubtaskStatus.COMPLETED else TaskSubtaskStatus.FAILED,
                outputNote = "${res.educationalSavedCount} saved, ${res.skippedFluffCount} skipped",
                updatedAtMs = finishedAt
            )
        }
        val refs = res.findings.filter { !it.isPromotionalOrFluff }.map { TaskSourceReference(it.titleOrHook, it.sourceUrl) }
        val completedTask = task.copy(
            status = if (res.completedCleanly || res.educationalSavedCount > 0) AutonomousTaskStatus.COMPLETED else AutonomousTaskStatus.FAILED,
            actualEndMs = finishedAt,
            resultSummary = "Reels: ${res.educationalSavedCount} educational saved, ${res.skippedFluffCount} fluff skipped.",
            resultDetails = details,
            sourceReferences = refs,
            subtasks = doneSubs,
            errorMessage = if (!res.completedCleanly && res.educationalSavedCount == 0) res.limitations.joinToString("; ") else null,
            updatedAtMs = finishedAt
        )
        repository.upsertScheduledTask(completedTask)
        if (completedTask.status == AutonomousTaskStatus.COMPLETED) {
            saveResultArtifacts(completedTask, alreadyCapturedKnowledge = true)
        }
    }

    private suspend fun executeCrossAppSynthesisTask(task: ScheduledTask) {
        val workingSubtasks = ensureSubtasks(task).toMutableList()
        updateSubtaskCheckpoint(task, workingSubtasks, 0, TaskSubtaskStatus.RUNNING, "Linking captured findings across apps...")
        val allKnowledge = repository.loadCapturedKnowledge(limit = 300)
        allKnowledge.take(15).forEach { item ->
            knowledgeCaptureEngine.linkRelatedCrossAppKnowledge(item)
        }
        val refreshed = repository.loadCapturedKnowledge(limit = 300)
        val groups = knowledgeCaptureEngine.buildCrossAppGroups(refreshed)
        val details = buildString {
            appendLine("=== CROSS-APP RESEARCH MEMORY SYNTHESIS ===")
            appendLine("Total captured items analyzed: ${refreshed.size}")
            appendLine("Cross-app linked topic groups: ${groups.size}")
            groups.take(6).forEachIndexed { idx, grp ->
                appendLine()
                appendLine("${idx + 1}. Topic: ${grp.topic} (Apps: ${grp.distinctApps.joinToString(", ")})")
                appendLine(grp.combinedSummary)
            }
        }.trim()
        val finishedAt = System.currentTimeMillis()
        val completedTask = task.copy(
            status = AutonomousTaskStatus.COMPLETED,
            actualEndMs = finishedAt,
            resultSummary = "Linked ${groups.size} cross-app research topic cluster(s) across ${refreshed.size} findings.",
            resultDetails = details,
            subtasks = workingSubtasks.map { it.copy(status = TaskSubtaskStatus.COMPLETED, outputNote = "Linked ${groups.size} groups", updatedAtMs = finishedAt) },
            updatedAtMs = finishedAt
        )
        repository.upsertScheduledTask(completedTask)
        saveResultArtifacts(completedTask)
    }

    private suspend fun executeWhatsAppWatchTask(task: ScheduledTask) {
        val workingSubtasks = ensureSubtasks(task).toMutableList()
        val recentNotifs = NotificationBridge.recentItems.value
        val waEngine = WhatsAppAwarenessEngine(context = appContext, repository = repository)
        val processed = recentNotifs.mapNotNull { waEngine.processNotification(it) }
        val logs = repository.loadWhatsAppActionLogs(limit = 20)
        val details = buildString {
            appendLine("=== WHATSAPP AWARENESS & FOLLOW-UP REPORT ===")
            appendLine("New notifications processed in sweep: ${processed.size}")
            appendLine("Recent action logs recorded: ${logs.size}")
            logs.take(8).forEach { log ->
                appendLine("• [${log.outcomeStatus.label}] ${log.senderOrGroup}: ${log.messagePreview.take(90)}")
                if (log.draftedReply.isNotBlank()) appendLine("  Draft/Sent: ${log.draftedReply}")
            }
        }.trim()
        val finishedAt = System.currentTimeMillis()
        val completedTask = task.copy(
            status = AutonomousTaskStatus.COMPLETED,
            actualEndMs = finishedAt,
            resultSummary = "WhatsApp check: ${processed.size} new notification(s) processed, ${logs.size} log(s) total.",
            resultDetails = details,
            subtasks = workingSubtasks.map { it.copy(status = TaskSubtaskStatus.COMPLETED, outputNote = "Checked notifications", updatedAtMs = finishedAt) },
            updatedAtMs = finishedAt
        )
        repository.upsertScheduledTask(completedTask)
        saveResultArtifacts(completedTask)
    }

    private suspend fun executeReportGenerationTask(task: ScheduledTask) {
        val workingSubtasks = ensureSubtasks(task).toMutableList()
        val all = repository.loadScheduledTasks().filter { it.id != task.id }
        val report = repository.buildExecutionReturnReport(all)

        val compiled = buildString {
            appendLine("J.A.R.V.I.S. Autonomous Execution Report (${report.timezoneLabel})")
            appendLine("Generated: ${IstTime.formatFull(report.generatedAtMs)}")
            appendLine()
            appendLine("1. COMPLETED (${report.completedTasks.size}):")
            if (report.completedTasks.isEmpty()) appendLine("   None yet.")
            report.completedTasks.forEach { done ->
                appendLine("   • ${done.title} (${done.assignedAgentName}) — finished ${done.actualEndMs?.let { IstTime.formatClock(it) } ?: "N/A"}")
                if (done.resultSummary.isNotBlank()) appendLine("     Summary: ${done.resultSummary}")
                done.sourceReferences.take(3).forEach { ref ->
                    appendLine("     Source: ${ref.title} -> ${ref.url}")
                }
            }
            appendLine()
            appendLine("2. IN PROGRESS (${report.inProgressTasks.size}):")
            report.inProgressTasks.forEach { active ->
                appendLine("   • ${active.title} (${active.assignedAgentName})")
            }
            appendLine()
            appendLine("3. PENDING / WAITING (${report.pendingTasks.size}):")
            report.pendingTasks.forEach { pend ->
                appendLine("   • ${pend.title} — ${pend.status.label} (${IstTime.formatShort(pend.scheduledStartMs)})")
            }
            appendLine()
            appendLine("4. INTERRUPTED / FAILED (${report.interruptedOrFailedTasks.size}):")
            report.interruptedOrFailedTasks.forEach { err ->
                appendLine("   • ${err.title} — ${err.errorMessage ?: err.interruptionReason ?: err.status.label}")
            }
        }.trim()

        val finishedAt = System.currentTimeMillis()
        val doneSubtasks = workingSubtasks.map {
            it.copy(status = TaskSubtaskStatus.COMPLETED, outputNote = "Compiled", updatedAtMs = finishedAt)
        }
        val completedTask = task.copy(
            status = AutonomousTaskStatus.COMPLETED,
            actualEndMs = finishedAt,
            resultSummary = "Compiled report: ${report.completedTasks.size} completed, ${report.pendingTasks.size} pending, ${report.interruptedOrFailedTasks.size} interrupted/failed.",
            resultDetails = compiled,
            subtasks = doneSubtasks,
            updatedAtMs = finishedAt
        )
        repository.upsertScheduledTask(completedTask)
        saveResultArtifacts(completedTask)
    }

    private suspend fun handleConnectivityInterruption(task: ScheduledTask, reason: String) {
        val now = System.currentTimeMillis()
        val waitingTask = task.copy(
            status = AutonomousTaskStatus.WAITING_NETWORK,
            interruptionReason = "Paused waiting for internet at ${IstTime.formatShort(now)}: $reason",
            updatedAtMs = now
        )
        repository.upsertScheduledTask(waitingTask)
        appContext?.let { ctx ->
            ReminderNotificationHelper.cancelTaskProgressNotification(ctx, task.id)
            ReminderNotificationHelper.showTaskInterruptedOrFailedNotification(
                context = ctx,
                task = waitingTask,
                statusLabel = "Waiting for Network",
                reason = "Paused until internet connection returns. Progress checkpoint saved."
            )
            AutonomousTaskScheduler(ctx).enqueueOnlineRetryWorker()
        }
    }

    private suspend fun saveResultArtifacts(
        task: ScheduledTask,
        alreadyCapturedKnowledge: Boolean = false
    ) {
        val citations = if (task.sourceReferences.isEmpty()) {
            ""
        } else {
            "\n\nVerified Sources:\n" + task.sourceReferences.joinToString("\n") { "- ${it.title}: ${it.url}" }
        }
        repository.saveNote(
            existingId = "task-note-${task.id}",
            title = "[${IstTime.formatClock(task.actualEndMs ?: task.updatedAtMs)}] ${task.title}",
            body = "${task.resultDetails}$citations"
        )
        if (!alreadyCapturedKnowledge && task.resultDetails.length >= 30 && task.category != TaskCategory.REPORT_GENERATION) {
            val sourceType = when (task.category) {
                TaskCategory.MARKET_RESEARCH -> KnowledgeSourceType.MARKET_REPORT
                TaskCategory.CHART_OBSERVATION -> KnowledgeSourceType.CHART_OBSERVATION
                TaskCategory.INSTAGRAM_REELS_RESEARCH -> KnowledgeSourceType.INSTAGRAM_REEL
                TaskCategory.CROSS_APP_RESEARCH -> KnowledgeSourceType.CROSS_APP_SYNTHESIS
                TaskCategory.WHATSAPP_WATCH -> KnowledgeSourceType.WHATSAPP_NOTIFICATION
                else -> KnowledgeSourceType.WEB_ARTICLE
            }
            knowledgeCaptureEngine.captureStructuredFinding(
                title = task.title,
                summary = task.resultDetails.take(1_200),
                topic = task.category.label,
                sourceType = sourceType,
                sourceApp = task.assignedAgentName,
                sourceUrl = task.sourceReferences.firstOrNull()?.url.orEmpty(),
                observedAtMs = task.actualEndMs ?: task.updatedAtMs,
                linkedTaskId = task.id,
                linkedTaskTitle = task.title,
                verificationStatus = if (task.sourceReferences.isNotEmpty()) {
                    VerificationStatus.VERIFIED_SOURCE
                } else {
                    VerificationStatus.SCREEN_OBSERVED
                },
                confidenceScore = 0.82f,
                alsoSyncToNotes = false
            )
        }
        repository.recordExecutionHistory(
            ExecutionHistoryEntry(
                agentName = task.assignedAgentName,
                summary = "${task.title} (${IstTime.formatShort(task.actualEndMs ?: task.updatedAtMs)})",
                status = task.status.label,
                resultDetails = task.resultSummary
            )
        )
        // Deliver idempotently into the JARVIS conversation in Room so reopening/active chat shows results once
        runCatching {
            repository.deliverCompletedBackgroundTaskResultsToConversations()
        }
        onTaskEventNotice("${task.title} completed (${IstTime.formatClock(task.actualEndMs ?: task.updatedAtMs)})")
        appContext?.let { ctx ->
            ReminderNotificationHelper.cancelTaskProgressNotification(ctx, task.id)
            ReminderNotificationHelper.showTaskCompletedNotification(ctx, task)
        }
    }

    private suspend fun updateSubtaskCheckpoint(
        task: ScheduledTask,
        subtasks: MutableList<TaskSubtask>,
        index: Int,
        status: TaskSubtaskStatus,
        note: String
    ) {
        if (index in subtasks.indices) {
            subtasks[index] = subtasks[index].copy(
                status = status,
                outputNote = note,
                updatedAtMs = System.currentTimeMillis()
            )
            repository.upsertScheduledTask(
                task.copy(
                    subtasks = subtasks.toList(),
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            appContext?.let { ctx ->
                val done = subtasks.count { it.status == TaskSubtaskStatus.COMPLETED }
                val pct = ((done * 100) / subtasks.size.coerceAtLeast(1)).coerceIn(5, 95)
                ReminderNotificationHelper.showTaskProgressNotification(
                    context = ctx,
                    task = task,
                    stepDescription = "${subtasks[index].title} (${status.label})",
                    progressPercent = pct
                )
            }
        }
    }

    private fun ensureSubtasks(task: ScheduledTask): List<TaskSubtask> {
        if (task.subtasks.isNotEmpty()) return task.subtasks
        return listOf(
            TaskSubtask(taskId = task.id, orderIndex = 0, title = "Gather source context"),
            TaskSubtask(taskId = task.id, orderIndex = 1, title = "Synthesize & persist findings")
        )
    }

    private fun computeOverrunNotice(task: ScheduledTask, finishedAt: Long): String? {
        if (!task.ranPastExpectedWindow && finishedAt <= task.expectedEndMs) return null
        val overrunMin = ((finishedAt - task.expectedEndMs) / 60_000L).coerceAtLeast(1L)
        return "Completed +${overrunMin}m beyond expected ${task.expectedDurationMinutes}m slot (continued cleanly)"
    }

    private fun requiresOnlineNetwork(task: ScheduledTask): Boolean =
        task.category != TaskCategory.REPORT_GENERATION &&
            task.category != TaskCategory.CROSS_APP_RESEARCH &&
            task.category != TaskCategory.WHATSAPP_WATCH

    private fun looksLikeNetworkFailure(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("network") ||
            lower.contains("timeout") ||
            lower.contains("unable to resolve host") ||
            lower.contains("failed to connect") ||
            lower.contains("internet") ||
            lower.contains("offline") ||
            lower.contains("socket")
    }

    private fun startForegroundRunnerNotice(statusText: String) {
        appContext?.let { JarvisTaskExecutionService.start(it, statusText) }
    }

    private fun updateForegroundRunnerNotice(statusText: String) {
        appContext?.let { JarvisTaskExecutionService.update(it, statusText) }
    }

    private fun stopServiceIfIdle() {
        if (activeTaskIds.isEmpty()) {
            appContext?.let { JarvisTaskExecutionService.stop(it) }
        }
    }

    companion object {
        @Volatile
        private var instance: AutonomousTaskCoordinator? = null

        fun shared(context: Context): AutonomousTaskCoordinator {
            return instance ?: synchronized(this) {
                instance ?: buildDefault(context.applicationContext).also { instance = it }
            }
        }

        private fun buildDefault(appContext: Context): AutonomousTaskCoordinator {
            val keyVault = EncryptedKeyVault(appContext)
            val providerRepo = ProviderRepository(appContext, keyVault)
            val router = ProviderRouter(providerRepo)
            val searchSettings = SearchSettingsRepository(appContext, keyVault)
            val repo = AssistantPersistenceRepository(appContext)
            val monitor = NetworkConnectivityMonitor(appContext)
            val screenEngine = ScreenUnderstandingEngine(context = appContext, providerRouter = router)
            val notificationPolicy = NotificationAccessPolicy(appContext)
            val bridge = AndroidDeviceAutomationBridge(appContext, screenEngine, notificationPolicy)
            val coordinator = AutonomousTaskCoordinator(
                appContext = appContext,
                repository = repo,
                providerRouter = router,
                webResearchEngine = WebResearchEngine(searchSettings = searchSettings),
                networkChecker = monitor,
                agentRegistry = AgentRegistry(appContext),
                deviceBridge = bridge
            )
            monitor.registerReconnectionListener { online ->
                if (online) {
                    AutonomousTaskScheduler(appContext).enqueueUniqueSweepWorker()
                }
            }
            return coordinator
        }
    }
}
