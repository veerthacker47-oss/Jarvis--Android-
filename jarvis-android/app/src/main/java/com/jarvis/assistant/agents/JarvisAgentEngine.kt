package com.jarvis.assistant.agents

import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.automation.AccessibilityActionOutcome
import com.jarvis.assistant.automation.DeviceSecurityGuard
import com.jarvis.assistant.automation.JarvisOverlayController
import com.jarvis.assistant.automation.OverlayAutomationPhase
import com.jarvis.assistant.automation.PlatformAutomationOps
import com.jarvis.assistant.automation.ScreenTreeSnapshot
import com.jarvis.assistant.automation.ScreenUnderstandingResult
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.AgentTaskCheckpoint
import com.jarvis.assistant.domain.model.AgentTaskClass
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.SensitiveActionRequest
import com.jarvis.assistant.domain.model.SensitiveCategory
import com.jarvis.assistant.security.SecretRedactor
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

data class AgentEngineRunResult(
    val taskId: String,
    val status: AgentRunStatus,
    val summary: String,
    val stepsExecuted: Int,
    val lastProviderName: String = "",
    val lastModelId: String = ""
)

@Serializable
private data class PendingApprovalEnvelope(
    val action: UnifiedAgentAction,
    val reason: String,
    val categoryName: String,
    val targetLabel: String
)

/**
 * Closed-loop autonomous multimodal Android agent coordinator:
 * Observe live screen (Accessibility tree + OCR/Screenshot) -> Reason structured UnifiedAgentAction
 * (with automatic Vision-to-Reasoning relay if primary model lacks VISION) -> Independent ActionValidator
 * -> ApprovalGate pause & Room checkpointing for sensitive actions -> Platform execution ->
 * Post-execution Panda ripple & Room checkpoint update.
 */
class JarvisAgentEngine(
    private val providerRouter: ProviderRouter,
    private val platformOps: PlatformAutomationOps,
    private val approvalGate: ApprovalGate,
    private val persistenceRepo: AssistantPersistenceRepository,
    private val overlayController: JarvisOverlayController? = null,
    private val onApprovalStateChanged: (SensitiveActionRequest?) -> Unit = {},
    private val maxSteps: Int = DEFAULT_MAX_STEPS
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun executeGoal(
        goal: String,
        taskId: String = UUID.randomUUID().toString(),
        onProgress: (String) -> Unit = {}
    ): AgentEngineRunResult {
        val cleanGoal = SecretRedactor.redact(goal.trim())
        if (cleanGoal.isEmpty()) {
            return AgentEngineRunResult(taskId, AgentRunStatus.FAILED, "Agent goal cannot be blank.", 0)
        }
        FinancialSafetyGuard.detectProhibitedTradingAction(cleanGoal)?.let { violation ->
            return AgentEngineRunResult(taskId, AgentRunStatus.FAILED, violation, 0)
        }
        if (platformOps.isDeviceLocked()) {
            return AgentEngineRunResult(
                taskId,
                AgentRunStatus.FAILED,
                "Device is locked. Unlock your device before running autonomous UI automation.",
                0
            )
        }

        val initialCheckpoint = AgentTaskCheckpoint(
            taskId = taskId,
            goal = cleanGoal,
            status = AgentRunStatus.RUNNING,
            updatedAtMs = System.currentTimeMillis()
        )
        persistenceRepo.saveAgentCheckpoint(initialCheckpoint)

        return runLoopFromCheckpoint(
            checkpoint = initialCheckpoint,
            completedSteps = mutableListOf(),
            recentSignatures = mutableListOf(),
            onProgress = onProgress
        )
    }

    /**
     * Resumes a persisted task checkpoint. If a pending sensitive action was saved prior to
     * interruption or provider switch, it is ALWAYS re-verified through ActionValidator and
     * ApprovalGate before execution.
     */
    suspend fun resumeCheckpoint(
        taskId: String,
        onProgress: (String) -> Unit = {}
    ): AgentEngineRunResult {
        val checkpoint = persistenceRepo.loadAgentCheckpoint(taskId)
            ?: return AgentEngineRunResult(taskId, AgentRunStatus.FAILED, "Checkpoint '$taskId' not found.", 0)

        if (checkpoint.status.isTerminal) {
            return AgentEngineRunResult(
                taskId = checkpoint.taskId,
                status = checkpoint.status,
                summary = checkpoint.lastActionOutcome.ifBlank { "Task already ${checkpoint.status.label}." },
                stepsExecuted = checkpoint.currentStepIndex,
                lastProviderName = checkpoint.activeProviderName,
                lastModelId = checkpoint.activeModelId
            )
        }

        val completedSteps = runCatching {
            json.decodeFromString<List<String>>(checkpoint.completedStepsJson).toMutableList()
        }.getOrDefault(mutableListOf())

        var workingCheckpoint = checkpoint

        // Never bypass pending approval across pause/resume or provider changes
        val pendingRaw = checkpoint.pendingApprovalJson
        if (!pendingRaw.isNullOrBlank()) {
            val envelope = runCatching { json.decodeFromString<PendingApprovalEnvelope>(pendingRaw) }.getOrNull()
            if (envelope != null) {
                val category = runCatching { SensitiveCategory.valueOf(envelope.categoryName) }
                    .getOrDefault(SensitiveCategory.EXTERNAL_ACTION)
                onProgress("Resuming approval check: ${envelope.reason}")
                overlayController?.markWaitingApproval(envelope.reason)

                val approved = requestUserApproval(
                    runId = checkpoint.taskId,
                    category = category,
                    summary = envelope.reason,
                    target = envelope.targetLabel
                )
                if (!approved) {
                    val cancelled = checkpoint.copy(
                        status = AgentRunStatus.CANCELLED,
                        pendingApprovalJson = null,
                        lastActionOutcome = "User declined pending sensitive action during resume.",
                        updatedAtMs = System.currentTimeMillis()
                    )
                    persistenceRepo.saveAgentCheckpoint(cancelled)
                    overlayController?.clearVisualFeedback(OverlayAutomationPhase.FAILED, "Action declined")
                    return AgentEngineRunResult(
                        taskId = cancelled.taskId,
                        status = AgentRunStatus.CANCELLED,
                        summary = cancelled.lastActionOutcome,
                        stepsExecuted = cancelled.currentStepIndex,
                        lastProviderName = cancelled.activeProviderName,
                        lastModelId = cancelled.activeModelId
                    )
                }

                // Re-observe current screen and re-validate before executing approved deferred action
                val liveScreen = observeScreenSafe(checkpoint.goal)
                val recheckAction = envelope.action.copy(
                    screenStateVersion = liveScreen.screenStateVersion.takeIf { it > 0L } ?: envelope.action.screenStateVersion
                )
                val revalidation = ActionValidator.validate(
                    action = recheckAction,
                    screen = liveScreen,
                    treeSnapshot = liveScreen.treeSnapshot,
                    isDeviceLocked = platformOps.isDeviceLocked(),
                    recentStepSignatures = emptyList(),
                    alreadyApprovedThisAction = true
                )
                if (!revalidation.allowed) {
                    val failed = checkpoint.copy(
                        status = AgentRunStatus.FAILED,
                        pendingApprovalJson = null,
                        lastActionOutcome = revalidation.hardBlockReason ?: "Blocked on resumed validation.",
                        updatedAtMs = System.currentTimeMillis()
                    )
                    persistenceRepo.saveAgentCheckpoint(failed)
                    overlayController?.clearVisualFeedback(OverlayAutomationPhase.FAILED, failed.lastActionOutcome)
                    return AgentEngineRunResult(
                        taskId = failed.taskId,
                        status = AgentRunStatus.FAILED,
                        summary = failed.lastActionOutcome,
                        stepsExecuted = failed.currentStepIndex
                    )
                }

                val outcome = executeActionWithOverlay(recheckAction, revalidation, liveScreen)
                completedSteps.add("Resumed approved ${recheckAction.action.name}: ${outcome.message}")
                workingCheckpoint = checkpoint.copy(
                    completedStepsJson = json.encodeToString(completedSteps),
                    currentStepIndex = checkpoint.currentStepIndex + 1,
                    sequenceCounter = checkpoint.sequenceCounter + 1,
                    lastScreenDigest = liveScreen.structuralDigest,
                    lastScreenStateVersion = liveScreen.screenStateVersion,
                    lastActionJson = json.encodeToString(recheckAction),
                    lastActionOutcome = outcome.message,
                    pendingApprovalJson = null,
                    status = AgentRunStatus.RUNNING,
                    updatedAtMs = System.currentTimeMillis()
                )
                persistenceRepo.saveAgentCheckpoint(workingCheckpoint)
                if (!outcome.success) {
                    return AgentEngineRunResult(
                        taskId = workingCheckpoint.taskId,
                        status = AgentRunStatus.FAILED,
                        summary = outcome.message,
                        stepsExecuted = workingCheckpoint.currentStepIndex,
                        lastProviderName = workingCheckpoint.activeProviderName,
                        lastModelId = workingCheckpoint.activeModelId
                    )
                }
            }
        }

        return runLoopFromCheckpoint(
            checkpoint = workingCheckpoint,
            completedSteps = completedSteps,
            recentSignatures = mutableListOf(),
            onProgress = onProgress
        )
    }

    private suspend fun runLoopFromCheckpoint(
        checkpoint: AgentTaskCheckpoint,
        completedSteps: MutableList<String>,
        recentSignatures: MutableList<String>,
        onProgress: (String) -> Unit
    ): AgentEngineRunResult {
        var current = checkpoint
        var lastOutcomeFeedback = checkpoint.lastActionOutcome

        while (current.currentStepIndex < maxSteps) {
            val stepNum = current.currentStepIndex + 1
            val counterText = "Step $stepNum/$maxSteps"
            onProgress("Observing screen ($counterText)...")
            overlayController?.beginScanning(
                runId = current.taskId,
                agentName = "JARVIS Agent",
                stepCounterText = counterText,
                statusText = "Scanning current screen..."
            )

            val screen = observeScreenSafe(current.goal)
            val stepSeq = current.sequenceCounter + 1

            val proposal = requestNextAction(
                taskId = current.taskId,
                goal = current.goal,
                stepNumber = stepNum,
                sequenceNumber = stepSeq,
                screen = screen,
                completedSteps = completedSteps,
                lastOutcomeFeedback = lastOutcomeFeedback
            )

            if (proposal == null) {
                val failed = current.copy(
                    status = AgentRunStatus.FAILED,
                    lastActionOutcome = "Unable to obtain a valid structured action from AI models.",
                    updatedAtMs = System.currentTimeMillis()
                )
                persistenceRepo.saveAgentCheckpoint(failed)
                overlayController?.clearVisualFeedback(OverlayAutomationPhase.FAILED, failed.lastActionOutcome)
                return AgentEngineRunResult(
                    taskId = failed.taskId,
                    status = AgentRunStatus.FAILED,
                    summary = failed.lastActionOutcome,
                    stepsExecuted = current.currentStepIndex,
                    lastProviderName = current.activeProviderName,
                    lastModelId = current.activeModelId
                )
            }

            val (action, providerName, modelId) = proposal
            current = current.copy(
                activeProviderName = providerName,
                activeModelId = modelId,
                sequenceCounter = stepSeq,
                updatedAtMs = System.currentTimeMillis()
            )

            if (action.action == AgentActionType.DONE) {
                val summary = action.reasoningSummary.ifBlank {
                    completedSteps.lastOrNull() ?: "Completed autonomous goal: ${current.goal}"
                }
                val done = current.copy(
                    status = AgentRunStatus.COMPLETED,
                    lastScreenDigest = screen.structuralDigest,
                    lastScreenStateVersion = screen.screenStateVersion,
                    lastActionJson = json.encodeToString(action),
                    lastActionOutcome = summary,
                    pendingApprovalJson = null,
                    updatedAtMs = System.currentTimeMillis()
                )
                persistenceRepo.saveAgentCheckpoint(done)
                overlayController?.clearVisualFeedback(OverlayAutomationPhase.COMPLETED, summary)
                return AgentEngineRunResult(
                    taskId = done.taskId,
                    status = AgentRunStatus.COMPLETED,
                    summary = summary,
                    stepsExecuted = done.currentStepIndex,
                    lastProviderName = providerName,
                    lastModelId = modelId
                )
            }

            if (action.action == AgentActionType.ERROR) {
                val errMsg = action.reasoningSummary.ifBlank { "Agent reported inability to proceed safely." }
                val failed = current.copy(
                    status = AgentRunStatus.FAILED,
                    lastScreenDigest = screen.structuralDigest,
                    lastScreenStateVersion = screen.screenStateVersion,
                    lastActionJson = json.encodeToString(action),
                    lastActionOutcome = errMsg,
                    updatedAtMs = System.currentTimeMillis()
                )
                persistenceRepo.saveAgentCheckpoint(failed)
                overlayController?.clearVisualFeedback(OverlayAutomationPhase.FAILED, errMsg)
                return AgentEngineRunResult(
                    taskId = failed.taskId,
                    status = AgentRunStatus.FAILED,
                    summary = errMsg,
                    stepsExecuted = failed.currentStepIndex,
                    lastProviderName = providerName,
                    lastModelId = modelId
                )
            }

            val validation = ActionValidator.validate(
                action = action,
                screen = screen,
                treeSnapshot = screen.treeSnapshot,
                isDeviceLocked = platformOps.isDeviceLocked(),
                recentStepSignatures = recentSignatures,
                alreadyApprovedThisAction = false
            )

            if (!validation.allowed) {
                val reason = validation.hardBlockReason ?: "Action failed safety validation."
                lastOutcomeFeedback = "VALIDATION_BLOCKED: $reason"
                completedSteps.add("Blocked ${action.action.name}: $reason")
                val blockedCheckpoint = current.copy(
                    completedStepsJson = json.encodeToString(completedSteps),
                    currentStepIndex = stepNum,
                    lastScreenDigest = screen.structuralDigest,
                    lastScreenStateVersion = screen.screenStateVersion,
                    lastActionJson = json.encodeToString(action),
                    lastActionOutcome = lastOutcomeFeedback,
                    updatedAtMs = System.currentTimeMillis()
                )
                persistenceRepo.saveAgentCheckpoint(blockedCheckpoint)

                // Immediately halt on loop guard or security/auth/financial blocks
                if (reason.contains("Loop guard", ignoreCase = true) ||
                    reason.contains("Blocked", ignoreCase = true) ||
                    reason.contains("Refused", ignoreCase = true) ||
                    reason.contains("locked", ignoreCase = true)
                ) {
                    val halted = blockedCheckpoint.copy(status = AgentRunStatus.FAILED)
                    persistenceRepo.saveAgentCheckpoint(halted)
                    overlayController?.clearVisualFeedback(OverlayAutomationPhase.FAILED, reason)
                    return AgentEngineRunResult(
                        taskId = halted.taskId,
                        status = AgentRunStatus.FAILED,
                        summary = reason,
                        stepsExecuted = halted.currentStepIndex,
                        lastProviderName = providerName,
                        lastModelId = modelId
                    )
                }
                current = blockedCheckpoint
                continue
            }

            // Show Panda targeting visual prior to approval or execution
            val (viewW, viewH) = resolveViewportDimensions(screen)
            val targetX = validation.resolvedBounds?.centerX ?: action.x ?: (viewW / 2f)
            val targetY = validation.resolvedBounds?.centerY ?: action.y ?: (viewH / 2f)
            val typingField = if (action.action == AgentActionType.TYPE_TEXT) {
                validation.resolvedTargetNode?.displayLabel() ?: action.targetLabel ?: "Input field"
            } else null

            overlayController?.showTargeting(
                bounds = validation.resolvedBounds,
                pointerX = targetX,
                pointerY = targetY,
                statusText = action.reasoningSummary.ifBlank { "${action.action.name} on ${action.targetLabel ?: screen.foregroundPackage ?: "screen"}" },
                typingFieldLabel = typingField,
                stepCounterText = counterText
            )

            if (validation.requiresConfirmation) {
                val approvalReason = validation.confirmationReason ?: "Confirm ${action.action.name}"
                val targetName = validation.resolvedTargetNode?.displayLabel()
                    ?: action.targetLabel
                    ?: action.packageNameOrApp
                    ?: screen.foregroundPackage
                    ?: "Active Screen"
                val envelope = PendingApprovalEnvelope(
                    action = action,
                    reason = approvalReason,
                    categoryName = validation.targetSensitiveCategory.name,
                    targetLabel = targetName
                )
                val waitingCheckpoint = current.copy(
                    status = AgentRunStatus.WAITING_APPROVAL,
                    pendingApprovalJson = json.encodeToString(envelope),
                    lastScreenDigest = screen.structuralDigest,
                    lastScreenStateVersion = screen.screenStateVersion,
                    lastActionJson = json.encodeToString(action),
                    lastActionOutcome = approvalReason,
                    updatedAtMs = System.currentTimeMillis()
                )
                persistenceRepo.saveAgentCheckpoint(waitingCheckpoint)
                overlayController?.markWaitingApproval(approvalReason)
                onProgress("Waiting user approval: $approvalReason")

                val approved = requestUserApproval(
                    runId = current.taskId,
                    category = validation.targetSensitiveCategory,
                    summary = approvalReason,
                    target = targetName
                )
                if (!approved) {
                    val cancelled = waitingCheckpoint.copy(
                        status = AgentRunStatus.CANCELLED,
                        pendingApprovalJson = null,
                        lastActionOutcome = "Action cancelled: user declined confirmation ($approvalReason).",
                        updatedAtMs = System.currentTimeMillis()
                    )
                    persistenceRepo.saveAgentCheckpoint(cancelled)
                    overlayController?.clearVisualFeedback(OverlayAutomationPhase.FAILED, "User declined confirmation")
                    return AgentEngineRunResult(
                        taskId = cancelled.taskId,
                        status = AgentRunStatus.CANCELLED,
                        summary = cancelled.lastActionOutcome,
                        stepsExecuted = cancelled.currentStepIndex,
                        lastProviderName = providerName,
                        lastModelId = modelId
                    )
                }
            }

            // Record action signature for loop detection
            if (screen.structuralDigest.isNotBlank()) {
                recentSignatures.add(action.actionSignature(screen.structuralDigest))
            }

            onProgress("Executing ${action.action.name}...")
            val execOutcome = executeActionWithOverlay(action, validation, screen)
            lastOutcomeFeedback = "${if (execOutcome.success) "SUCCESS" else "FAILED"}: ${execOutcome.message}"
            completedSteps.add("Step $stepNum [${action.action.name}]: ${execOutcome.message}")

            current = current.copy(
                completedStepsJson = json.encodeToString(completedSteps),
                currentStepIndex = stepNum,
                lastScreenDigest = screen.structuralDigest,
                lastScreenStateVersion = screen.screenStateVersion,
                lastActionJson = json.encodeToString(action),
                lastActionOutcome = lastOutcomeFeedback,
                pendingApprovalJson = null,
                status = AgentRunStatus.RUNNING,
                updatedAtMs = System.currentTimeMillis()
            )
            persistenceRepo.saveAgentCheckpoint(current)
        }

        val summary = "Reached max agent step budget ($maxSteps). Last outcome: $lastOutcomeFeedback"
        val finished = current.copy(
            status = AgentRunStatus.COMPLETED,
            lastActionOutcome = summary,
            updatedAtMs = System.currentTimeMillis()
        )
        persistenceRepo.saveAgentCheckpoint(finished)
        overlayController?.clearVisualFeedback(OverlayAutomationPhase.COMPLETED, "Agent finished $maxSteps steps")
        return AgentEngineRunResult(
            taskId = finished.taskId,
            status = AgentRunStatus.COMPLETED,
            summary = summary,
            stepsExecuted = finished.currentStepIndex,
            lastProviderName = finished.activeProviderName,
            lastModelId = finished.activeModelId
        )
    }

    private suspend fun observeScreenSafe(goal: String): ScreenUnderstandingResult {
        val understood = runCatching {
            platformOps.understandScreen(includeOcr = true, imageUri = null, explainPrompt = goal)
        }.getOrNull()
        if (understood != null && (understood.success || understood.treeSnapshot != null)) {
            return understood
        }
        val treeOutcome = platformOps.inspectScreen()
        val snap = treeOutcome.verifiedSnapshot
        val (w, h) = platformOps.screenDimensions()
        return ScreenUnderstandingResult(
            success = treeOutcome.success,
            sourcesUsed = emptySet(),
            foregroundPackage = snap?.packageName,
            extractedText = snap?.extractReadableBodyText().orEmpty(),
            uiSummary = snap?.toCompactSummary() ?: treeOutcome.message,
            explanation = null,
            limitations = emptyList(),
            screenWidthPx = snap?.screenWidthPx?.takeIf { it > 0 } ?: w,
            screenHeightPx = snap?.screenHeightPx?.takeIf { it > 0 } ?: h,
            screenStateVersion = snap?.screenStateVersion ?: 0L,
            structuralDigest = snap?.digestHash.orEmpty(),
            treeSnapshot = snap
        )
    }

    private suspend fun requestNextAction(
        taskId: String,
        goal: String,
        stepNumber: Int,
        sequenceNumber: Int,
        screen: ScreenUnderstandingResult,
        completedSteps: List<String>,
        lastOutcomeFeedback: String
    ): Triple<UnifiedAgentAction, String, String>? {
        val userPrompt = buildString {
            appendLine("GOAL: $goal")
            appendLine("TASK_ID: $taskId | STEP: $stepNumber | SEQUENCE: $sequenceNumber")
            appendLine("FOREGROUND_PACKAGE: ${screen.foregroundPackage ?: "unknown"} | SCREEN_STATE_VERSION: ${screen.screenStateVersion} | VIEWPORT: ${screen.screenWidthPx}x${screen.screenHeightPx}")
            if (completedSteps.isNotEmpty()) {
                appendLine("RECENT_STEPS:")
                completedSteps.takeLast(5).forEach { appendLine("  - $it") }
            }
            if (lastOutcomeFeedback.isNotBlank()) {
                appendLine("LAST_OUTCOME: $lastOutcomeFeedback")
            }
            appendLine()
            appendLine("LIVE_UI_TREE:")
            appendLine(screen.uiSummary.ifBlank { "No UI nodes captured." })
            if (screen.extractedText.isNotBlank()) {
                appendLine()
                appendLine("OCR_TEXT:")
                appendLine(screen.extractedText.take(1800))
            }
            appendLine()
            appendLine("Return ONLY a valid JSON object matching UnifiedAgentAction.")
        }

        val request = AiChatRequest(
            systemPrompt = ACTION_SYSTEM_PROMPT,
            messages = listOf(AiChatMessage(role = AiRole.USER, content = userPrompt)),
            requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.REASONING),
            taskClass = AgentTaskClass.STRUCTURED_ACTION,
            requireStructuredJsonOutput = true,
            jsonSchemaName = "unified_agent_action",
            temperature = 0.1,
            maxTokens = 700
        )

        val outcome = providerRouter.routeWithVisionRelayIfNeeded(
            request = request,
            screenImageBase64 = screen.screenshotBase64,
            screenContextNote = screen.uiSummary
        ) {}

        val firstSuccess = (outcome as? ProviderRouter.RoutingOutcome.Success)?.response ?: return null
        when (val parsed = ActionParser.parse(firstSuccess.text)) {
            is ActionParseResult.Success -> {
                return Triple(
                    parsed.action.copy(
                        taskId = taskId,
                        sequenceNumber = sequenceNumber,
                        screenStateVersion = if (parsed.action.screenStateVersion == 0L) screen.screenStateVersion else parsed.action.screenStateVersion
                    ),
                    firstSuccess.providerName,
                    firstSuccess.modelId
                )
            }
            is ActionParseResult.Failure -> {
                // Bounded single repair retry when model returns malformed JSON
                val repairReq = request.copy(
                    messages = request.messages + listOf(
                        AiChatMessage(AiRole.ASSISTANT, firstSuccess.text.take(600)),
                        AiChatMessage(
                            AiRole.USER,
                            "Your previous output could not be parsed (${parsed.errorMessage}). Return ONLY raw valid JSON matching UnifiedAgentAction with 'action' field."
                        )
                    )
                )
                val repairOutcome = providerRouter.routeAndComplete(repairReq) {}
                val repairedResp = (repairOutcome as? ProviderRouter.RoutingOutcome.Success)?.response ?: return null
                val reparsed = ActionParser.parse(repairedResp.text)
                if (reparsed is ActionParseResult.Success) {
                    return Triple(
                        reparsed.action.copy(
                            taskId = taskId,
                            sequenceNumber = sequenceNumber,
                            screenStateVersion = if (reparsed.action.screenStateVersion == 0L) screen.screenStateVersion else reparsed.action.screenStateVersion
                        ),
                        repairedResp.providerName,
                        repairedResp.modelId
                    )
                }
                return null
            }
        }
    }

    private suspend fun executeActionWithOverlay(
        action: UnifiedAgentAction,
        validation: ActionValidationResult,
        screen: ScreenUnderstandingResult
    ): AccessibilityActionOutcome {
        val (viewW, viewH) = resolveViewportDimensions(screen)
        val fallbackX = validation.resolvedBounds?.centerX ?: action.x ?: (viewW / 2f)
        val fallbackY = validation.resolvedBounds?.centerY ?: action.y ?: (viewH / 2f)

        val outcome = when (action.action) {
            AgentActionType.CLICK_ELEMENT -> platformOps.tapTarget(
                query = action.targetLabel ?: validation.resolvedTargetNode?.displayLabel(),
                elementId = action.targetElementId ?: validation.resolvedTargetNode?.viewIdResourceName,
                nodeIndex = action.targetNodeIndex ?: validation.resolvedTargetNode?.index
            )
            AgentActionType.TYPE_TEXT -> {
                val query = action.targetLabel ?: validation.resolvedTargetNode?.displayLabel()
                platformOps.typeText(query, action.textPayload.orEmpty())
            }
            AgentActionType.TAP_COORDINATES -> platformOps.tapCoordinates(action.x ?: fallbackX, action.y ?: fallbackY)
            AgentActionType.SWIPE -> {
                if (action.x != null && action.y != null && action.x2 != null && action.y2 != null) {
                    platformOps.swipe(action.x, action.y, action.x2, action.y2)
                } else {
                    platformOps.scroll(action.swipeDirection ?: "down")
                }
            }
            AgentActionType.GLOBAL_BACK -> platformOps.globalNavigation("back")
            AgentActionType.GLOBAL_HOME -> platformOps.globalNavigation("home")
            AgentActionType.OPEN_APP -> {
                val query = action.packageNameOrApp.orEmpty()
                val resolved = platformOps.resolveInstalledApp(query)
                val targetPkg = resolved?.packageName ?: query.takeIf { it.contains('.') }
                if (targetPkg == null) {
                    AccessibilityActionOutcome(false, "App '$query' is not installed on this device.")
                } else {
                    val launched = platformOps.launchAppPackage(targetPkg)
                    delay(450L)
                    AccessibilityActionOutcome(
                        success = launched.isSuccess,
                        message = launched.getOrElse { it.message ?: "Failed launching $targetPkg" },
                        executedX = viewW / 2f,
                        executedY = viewH / 2f
                    )
                }
            }
            AgentActionType.WAIT -> {
                val waitMs = (action.waitMs ?: action.constraints.maxWaitMs).coerceIn(150L, 10_000L)
                delay(waitMs)
                AccessibilityActionOutcome(true, "Waited ${waitMs}ms for UI update.", executedX = fallbackX, executedY = fallbackY)
            }
            AgentActionType.ASK_CONFIRMATION -> {
                AccessibilityActionOutcome(true, "Confirmation acknowledged by user.", executedX = fallbackX, executedY = fallbackY)
            }
            AgentActionType.DONE,
            AgentActionType.ERROR -> AccessibilityActionOutcome(true, action.reasoningSummary)
        }

        // Trigger execution ripple strictly AFTER concrete outcome completes
        val rx = outcome.executedX ?: fallbackX
        val ry = outcome.executedY ?: fallbackY
        overlayController?.recordExecutionRipple(
            x = rx,
            y = ry,
            success = outcome.success,
            statusText = outcome.message
        )
        return outcome
    }

    private fun resolveViewportDimensions(screen: ScreenUnderstandingResult): Pair<Int, Int> {
        val w = screen.screenWidthPx.takeIf { it > 0 }
            ?: screen.treeSnapshot?.screenWidthPx?.takeIf { it > 0 }
            ?: platformOps.screenDimensions().first.takeIf { it > 0 }
            ?: 1080
        val h = screen.screenHeightPx.takeIf { it > 0 }
            ?: screen.treeSnapshot?.screenHeightPx?.takeIf { it > 0 }
            ?: platformOps.screenDimensions().second.takeIf { it > 0 }
            ?: 2340
        return w to h
    }

    private suspend fun requestUserApproval(
        runId: String,
        category: SensitiveCategory,
        summary: String,
        target: String
    ): Boolean {
        val request = SensitiveActionRequest(
            runId = runId,
            agentName = "J.A.R.V.I.S. Multimodal Agent",
            category = category,
            summary = DeviceSecurityGuard.redactSensitiveText(summary),
            targetAppOrResource = DeviceSecurityGuard.redactSensitiveText(target),
            requiredPermissions = listOf("Accessibility UI Control")
        )
        onApprovalStateChanged(request)
        return try {
            approvalGate.requestApproval(request) == ApprovalDecision.APPROVED
        } finally {
            onApprovalStateChanged(null)
        }
    }

    companion object {
        private const val DEFAULT_MAX_STEPS = 12

        private val ACTION_SYSTEM_PROMPT = """
            You are the J.A.R.V.I.S. autonomous Android UI agent controller.
            Inspect the live UI tree, OCR text, and optional grounded visual summary, then emit ONE JSON object matching UnifiedAgentAction:
            {
              "screenStateVersion": <long matching SCREEN_STATE_VERSION>,
              "action": "CLICK_ELEMENT" | "TYPE_TEXT" | "TAP_COORDINATES" | "SWIPE" | "GLOBAL_BACK" | "GLOBAL_HOME" | "OPEN_APP" | "WAIT" | "ASK_CONFIRMATION" | "DONE" | "ERROR",
              "targetElementId": <optional resource id>,
              "targetNodeIndex": <optional integer index #N from LIVE_UI_TREE>,
              "targetLabel": <optional visible text/contentDescription>,
              "textPayload": <required for TYPE_TEXT>,
              "x": <optional float>, "y": <optional float>, "x2": <optional float>, "y2": <optional float>,
              "swipeDirection": <"up" | "down" | "left" | "right">,
              "packageNameOrApp": <app name or package for OPEN_APP>,
              "waitMs": <optional ms for WAIT>,
              "requiresConfirmation": <true if sending/deleting/purchasing/changing settings>,
              "confirmationReason": <short explanation when requiresConfirmation is true>,
              "reasoningSummary": <concise factual rationale>
            }
            Rules:
            - Only reference element IDs or node indices that ACTUALLY appear in LIVE_UI_TREE.
            - Never touch masked password/OTP/payment/CAPTCHA fields.
            - Set action="DONE" as soon as the goal is satisfied.
        """.trimIndent()
    }
}
