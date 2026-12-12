package com.jarvis.assistant.ui.state

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.agents.ApprovalDecision
import com.jarvis.assistant.ai.ImageGenerationClient
import com.jarvis.assistant.ai.JarvisCapabilitySnapshot
import com.jarvis.assistant.ai.model.ModelSelectionPolicy
import com.jarvis.assistant.automation.AccessibilityBridge
import com.jarvis.assistant.automation.PermissionCatalog
import com.jarvis.assistant.automation.PermissionItemId
import com.jarvis.assistant.automation.ScreenCaptureConsentManager
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.BackgroundVoiceServiceState
import com.jarvis.assistant.domain.model.ChatAttachment
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.MemoryCategory
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ModelCostPolicy
import com.jarvis.assistant.domain.model.ModelCostTier
import com.jarvis.assistant.domain.model.PrivacyLevel
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.SelectionMode
import com.jarvis.assistant.domain.model.TaskCategory
import com.jarvis.assistant.domain.model.TaskResourceLockGroup
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.domain.model.VoiceAudioQuality
import com.jarvis.assistant.domain.model.VoiceCapability
import com.jarvis.assistant.domain.model.VoiceProviderConfig
import com.jarvis.assistant.domain.model.VoiceProviderFeatureSupport
import com.jarvis.assistant.domain.model.VoiceProviderKind
import com.jarvis.assistant.domain.model.WhatsAppWatchRule
import com.jarvis.assistant.media.MediaAttachmentProcessor
import com.jarvis.assistant.planning.TaskPlanningEngine
import com.jarvis.assistant.runtime.JarvisRuntimeContainer
import com.jarvis.assistant.scheduling.NaturalLanguageReminderParser
import com.jarvis.assistant.scheduling.ParsedReminderSchedule
import com.jarvis.assistant.scheduling.ReminderNotificationHelper
import com.jarvis.assistant.scheduling.ReminderParseOutcome
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.time.IstTime
import com.jarvis.assistant.voice.JarvisVoiceService
import com.jarvis.assistant.voice.JarvisVoiceServiceBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZonedDateTime
import java.util.UUID

class JarvisMainViewModel(application: Application) : AndroidViewModel(application) {

    private val runtime = JarvisRuntimeContainer.getInstance(application)
    private val providerRepository = runtime.providerRepository
    private val providerRouter = runtime.providerRouter
    private val searchSettings = runtime.searchSettings
    private val voiceProviderRepository = runtime.voiceProviderRepository
    private val voiceProviderManager = runtime.voiceProviderManager

    private val persistenceRepo = runtime.persistenceRepo
    private val reminderScheduler = runtime.reminderScheduler
    private val timerScheduler = runtime.timerScheduler
    private val taskScheduler = runtime.taskScheduler
    private val networkMonitor = runtime.networkMonitor
    private val taskCoordinator = runtime.taskCoordinator

    private val agentRegistry = runtime.agentRegistry
    private val approvalGate = runtime.approvalGate
    private val imageGenClient = runtime.imageGenClient
    private val latestLiveCameraFrame = runtime.latestLiveCameraFrame
    private val mediaProcessor = runtime.mediaProcessor

    private val notificationPolicy = runtime.notificationPolicy
    private val awarenessPolicy = runtime.awarenessPolicy
    private val knowledgeCaptureEngine = runtime.knowledgeCaptureEngine
    private val overlayController = runtime.overlayController
    private val agentOrchestrator = runtime.agentOrchestrator
    private val agentEngine = runtime.agentEngine
    private val voiceCoordinator = runtime.voiceCoordinator
    private val voiceDiagnosticsStore = runtime.voiceDiagnosticsStore

    private var declinedOptionalPermissions: Set<String> = emptySet()
    private var activeTurnJob: Job? = null

    // Runtime voice, agent, and workspace engines live in Application-scoped JarvisRuntimeContainer

    private val _uiState = MutableStateFlow(initialState())
    val uiState: StateFlow<JarvisUiState> = _uiState.asStateFlow()

    init {
        refreshPermissions()
        hydratePersistentData()
        viewModelScope.launch {
            runtime.isOnline.collect { online ->
                _uiState.update { it.copy(isOnline = online) }
            }
        }

        viewModelScope.launch {
            providerRepository.providers.collect { savedProviders ->
                _uiState.update { it.copy(providers = savedProviders) }
            }
        }
        viewModelScope.launch {
            agentRegistry.agents.collect { savedAgents ->
                _uiState.update { it.copy(agents = savedAgents) }
            }
        }
        viewModelScope.launch {
            agentOrchestrator.runs.collect { runs ->
                _uiState.update { it.copy(agentRuns = runs) }
                val activeRun = runs.firstOrNull { !it.status.isTerminal }
                if (activeRun != null) {
                    overlayController.updateAutomationStatus(
                        activeRunId = activeRun.id,
                        activeAgentName = activeRun.agentName,
                        statusText = "${activeRun.status.label}: ${activeRun.taskTitle}",
                        isPaused = activeRun.status == AgentRunStatus.PAUSED
                    )
                } else {
                    overlayController.updateAutomationStatus(
                        activeRunId = null,
                        activeAgentName = null,
                        statusText = "Standby",
                        isPaused = false
                    )
                }
            }
        }
        viewModelScope.launch {
            AccessibilityBridge.lastNotice.collect { notice ->
                if (!notice.isNullOrBlank()) {
                    _uiState.update { it.copy(statusNotice = notice) }
                }
            }
        }
        viewModelScope.launch {
            overlayController.state.collect { overlayState ->
                _uiState.update { it.copy(overlayReducedMotion = overlayState.reducedMotionEnabled) }
                refreshPermissions()
            }
        }
        viewModelScope.launch {
            providerRouter.recentDiagnostics.collect { diagnostics ->
                _uiState.update { it.copy(recentRoutingDiagnostics = diagnostics) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.resumableAgentCheckpointsFlow.collect { checkpoints ->
                _uiState.update { it.copy(resumableAgentCheckpoints = checkpoints) }
            }
        }
        viewModelScope.launch {
            approvalGate.currentPending.collect { pending ->
                _uiState.update { it.copy(pendingApproval = pending) }
            }
        }
        viewModelScope.launch {
            voiceCoordinator.phase.collect { voicePhase ->
                _uiState.update { it.copy(phase = voicePhase) }
            }
        }
        viewModelScope.launch {
            voiceCoordinator.audioLevel.collect { level ->
                _uiState.update { it.copy(audioLevel = level) }
            }
        }
        viewModelScope.launch {
            voiceCoordinator.partialTranscript.collect { partial ->
                _uiState.update { it.copy(liveVoicePartial = partial) }
            }
        }
        viewModelScope.launch {
            voiceProviderRepository.providers.collect { savedVoiceProviders ->
                _uiState.update { it.copy(voiceProviders = savedVoiceProviders) }
            }
        }
        viewModelScope.launch {
            voiceProviderRepository.voiceSettings.collect { savedVoiceSettings ->
                _uiState.update { it.copy(voiceSettings = savedVoiceSettings) }
            }
        }
        viewModelScope.launch {
            voiceDiagnosticsStore.snapshot.collect { diag ->
                _uiState.update { it.copy(voiceDiagnostics = diag) }
            }
        }
        viewModelScope.launch {
            runtime.statusNotice.collect { notice ->
                if (notice != null) {
                    _uiState.update { it.copy(statusNotice = notice) }
                }
            }
        }
        viewModelScope.launch {
            runtime.activeResearchSummary.collect { summary ->
                _uiState.update { it.copy(activeResearchSummary = summary) }
            }
        }
        viewModelScope.launch {
            runtime.activeImageGenPrompt.collect { prompt ->
                _uiState.update { it.copy(activeImageGenPrompt = prompt) }
            }
        }
        viewModelScope.launch {
            runtime.pendingReminderConfirmation.collect { pending ->
                if (pending != null) {
                    _uiState.update { it.copy(pendingReminderConfirmation = pending) }
                }
            }
        }
        viewModelScope.launch {
            runtime.agentDashboardExpandRequests.collect { reqCount ->
                if (reqCount > 0) {
                    _uiState.update { it.copy(agentDashboardExpanded = true) }
                }
            }
        }
        viewModelScope.launch {
            runtime.backgroundAudioLevel.collect { bgLvl ->
                if (_uiState.value.phase == AssistantPhase.IDLE) {
                    _uiState.update { it.copy(audioLevel = bgLvl) }
                }
            }
        }
        viewModelScope.launch {
            runtime.streamingDrafts.collect { drafts ->
                if (drafts.isNotEmpty()) {
                    _uiState.update { applyStreamingDrafts(it, drafts) }
                }
            }
        }
        viewModelScope.launch {
            voiceCoordinator.realtimeSessionActive.collect { active ->
                _uiState.update { it.copy(realtimeVoiceActive = active) }
            }
        }
        viewModelScope.launch {
            voiceCoordinator.realtimeSessionSupportsVision.collect { supportsVision ->
                _uiState.update { it.copy(realtimeVoiceSupportsVision = supportsVision) }
            }
        }
        viewModelScope.launch {
            searchSettings.snapshot.collect { snap ->
                _uiState.update {
                    it.copy(
                        tavilyConfigured = snap.tavilyConfigured,
                        braveConfigured = snap.braveConfigured,
                        searchModeSummary = snap.activeSummary()
                    )
                }
            }
        }
        viewModelScope.launch {
            ScreenCaptureConsentManager.needsReauth.collect {
                refreshPermissions()
            }
        }
        viewModelScope.launch {
            while (isActive) {
                val hasActiveTimer = _uiState.value.activeTimersCount > 0
                if (hasActiveTimer) {
                    _uiState.update { it.copy(timerTickerEpochMs = System.currentTimeMillis()) }
                    delay(1_000L)
                } else {
                    delay(3_000L)
                }
            }
        }
    }

    private fun hydratePersistentData() {
        viewModelScope.launch(Dispatchers.IO) {
            val existingConversations = persistenceRepo.loadConversations()
            if (existingConversations.isEmpty()) {
                val initial = _uiState.value.conversations.firstOrNull() ?: createWelcomeConversation()
                persistenceRepo.createConversation(initial)
            } else {
                val mostRecentId = existingConversations.first().id
                _uiState.update { state ->
                    state.copy(
                        conversations = existingConversations,
                        activeConversationId = if (existingConversations.any { it.id == state.activeConversationId }) {
                            state.activeConversationId
                        } else {
                            mostRecentId
                        }
                    )
                }
            }

            val sweep = reminderScheduler.sweepAndReschedule(persistenceRepo)
            runCatching { timerScheduler.sweepAndRecoverTimers(persistenceRepo) }
            val taskRecovery = runCatching {
                taskScheduler.sweepAndRescheduleAfterBootOrRestart(persistenceRepo)
            }.getOrNull()
            runCatching {
                persistenceRepo.deliverCompletedBackgroundTaskResultsToConversations(_uiState.value.activeConversationId)
            }

            if (sweep.missedCount > 0) {
                _uiState.update {
                    it.copy(
                        statusNotice = "${sweep.missedCount} reminder(s) missed while inactive; inspect Assistant Data -> Reminders."
                    )
                }
            } else if (taskRecovery != null && taskRecovery.interruptedRecoveredCount > 0) {
                _uiState.update {
                    it.copy(
                        statusNotice = "${taskRecovery.interruptedRecoveredCount} interrupted task(s) queued to resume automatically."
                    )
                }
            }
        }

        viewModelScope.launch {
            persistenceRepo.conversationsFlow.collect { savedConvs ->
                if (savedConvs.isNotEmpty()) {
                    _uiState.update { state ->
                        val activeExists = savedConvs.any { it.id == state.activeConversationId }
                        val resolvedActiveId = if (activeExists) state.activeConversationId else savedConvs.first().id
                        runtime.setActiveConversationId(resolvedActiveId)
                        applyStreamingDrafts(
                            state.copy(
                                conversations = savedConvs,
                                activeConversationId = resolvedActiveId
                            ),
                            runtime.streamingDrafts.value
                        )
                    }
                }
            }
        }
        viewModelScope.launch {
            persistenceRepo.memoriesFlow.collect { savedMemories ->
                _uiState.update { it.copy(memories = savedMemories) }
            }
        }
        viewModelScope.launch {
            persistenceRepo.notesFlow.collect { savedNotes ->
                _uiState.update { it.copy(notes = savedNotes) }
            }
        }
        viewModelScope.launch {
            persistenceRepo.remindersFlow.collect { savedReminders ->
                _uiState.update { it.copy(reminders = savedReminders) }
            }
        }
        viewModelScope.launch {
            persistenceRepo.timersFlow.collect { savedTimers ->
                _uiState.update {
                    it.copy(
                        timers = savedTimers,
                        timerTickerEpochMs = System.currentTimeMillis()
                    )
                }
            }
        }
        viewModelScope.launch {
            persistenceRepo.scheduledTasksFlow.collect { savedTasks ->
                val report = withContext(Dispatchers.IO) {
                    if (savedTasks.any { it.status == AutonomousTaskStatus.COMPLETED }) {
                        persistenceRepo.deliverCompletedBackgroundTaskResultsToConversations(
                            preferredConversationId = _uiState.value.activeConversationId
                        )
                    }
                    persistenceRepo.buildExecutionReturnReport(savedTasks)
                }
                _uiState.update { state ->
                    state.copy(
                        scheduledTasks = savedTasks,
                        returnReport = report
                    )
                }
            }
        }
        viewModelScope.launch {
            persistenceRepo.browserResearchHistoryFlow.collect { entries ->
                _uiState.update { it.copy(browserResearchHistory = entries) }
            }
        }
        viewModelScope.launch {
            persistenceRepo.executionHistoryFlow.collect { savedHistory ->
                _uiState.update { it.copy(executionHistory = savedHistory) }
            }
        }
        viewModelScope.launch {
            persistenceRepo.capturedKnowledgeFlow.collect { items ->
                val groups = knowledgeCaptureEngine.buildCrossAppGroups(items)
                _uiState.update {
                    it.copy(
                        capturedKnowledge = items,
                        crossAppGroups = groups
                    )
                }
            }
        }
        viewModelScope.launch {
            persistenceRepo.whatsAppWatchRulesFlow.collect { rules ->
                _uiState.update { it.copy(whatsAppWatchRules = rules) }
            }
        }
        viewModelScope.launch {
            persistenceRepo.whatsAppActionLogsFlow.collect { logs ->
                _uiState.update { it.copy(whatsAppActionLogs = logs) }
            }
        }
    }

    private fun createWelcomeConversation(): ChatConversation {
        val hasEnabledKey = providerRepository.snapshot().any { it.enabled && it.keys.any { k -> k.enabled } }
        return ChatConversation(
            title = "Primary Session",
            messages = listOf(
                ChatMessage(
                    sender = MessageSender.SYSTEM,
                    content = if (hasEnabledKey) {
                        "J.A.R.V.I.S. online (${IstTime.DISPLAY_LABEL}). Persistent memory, web research, vision, timers, and specialist agents ready."
                    } else {
                        "J.A.R.V.I.S. ready (${IstTime.DISPLAY_LABEL}). Configure an online AI provider key in Settings -> AI & Routing to begin."
                    }
                )
            )
        )
    }

    private fun initialState(): JarvisUiState {
        val savedProviders = providerRepository.snapshot()
        val hasEnabledKey = savedProviders.any { it.enabled && it.keys.any { k -> k.enabled } }
        val initialConversation = createWelcomeConversation()
        val searchSnap = searchSettings.currentSnapshot()
        return JarvisUiState(
            showOnboarding = !hasEnabledKey,
            conversations = listOf(initialConversation),
            activeConversationId = initialConversation.id,
            providers = savedProviders,
            agents = agentRegistry.snapshot(),
            voiceSettings = voiceProviderRepository.snapshotSettings(),
            voiceProviders = voiceProviderRepository.snapshotProviders(),
            voiceDiagnostics = voiceDiagnosticsStore.current(),
            permissions = PermissionStatusChecker.inspect(getApplication()),
            maxReelsPerSession = awarenessPolicy.maxReelsPerSession(),
            maxReelDurationMinutes = awarenessPolicy.maxReelDurationMinutes(),
            isOnline = networkMonitor.isOnline(),
            activeTimeZoneLabel = IstTime.DISPLAY_LABEL,
            tavilyConfigured = searchSnap.tavilyConfigured,
            braveConfigured = searchSnap.braveConfigured,
            searchModeSummary = searchSnap.activeSummary()
        )
    }

    private fun buildCapabilitySnapshot(): JarvisCapabilitySnapshot = runtime.buildCapabilitySnapshot()

    fun refreshPermissions() {
        val snapshot = PermissionStatusChecker.inspect(
            context = getApplication(),
            overlayFeatureEnabled = overlayController.state.value.featureEnabled,
            declinedOptionalIds = declinedOptionalPermissions
        )
        voiceDiagnosticsStore.refreshEnvironment(
            offlineSpeechAvailable = runtime.wakeWordDetector.isOfflineRecognitionAvailable()
        )
        _uiState.update {
            it.copy(
                permissions = snapshot,
                voiceDiagnostics = voiceDiagnosticsStore.current()
            )
        }
    }

    fun onAppForegrounded() {
        runtime.uiForegrounded.set(true)
        if (_uiState.value.pendingApproval == null) {
            ReminderNotificationHelper.cancelPendingApprovalNotification(getApplication())
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                taskScheduler.sweepAndRescheduleAfterBootOrRestart(persistenceRepo)
            }
            val delivered = runCatching {
                persistenceRepo.deliverCompletedBackgroundTaskResultsToConversations(
                    preferredConversationId = _uiState.value.activeConversationId
                )
            }.getOrDefault(0)
            if (delivered > 0) {
                _uiState.update {
                    it.copy(statusNotice = "$delivered background task result(s) delivered to your conversation.")
                }
            }
        }
    }

    fun onAppBackgrounded() {
        runtime.uiForegrounded.set(false)
    }

    fun setOverlayEnabled(enabled: Boolean) {
        val ok = overlayController.setOverlayEnabled(enabled)
        if (enabled && !ok) {
            _uiState.update {
                it.copy(statusNotice = "Grant Display Over Other Apps permission before enabling the HUD overlay.")
            }
        }
        refreshPermissions()
    }

    fun setOverlayReducedMotion(enabled: Boolean) {
        overlayController.setReducedMotion(enabled)
        _uiState.update { it.copy(overlayReducedMotion = enabled) }
    }

    fun setModelSelectionPolicy(
        selectionMode: SelectionMode = _uiState.value.selectionMode,
        costPolicy: ModelCostPolicy = _uiState.value.modelCostPolicy,
        privacyLevel: PrivacyLevel = _uiState.value.privacyLevel,
        preferredProviderId: String? = _uiState.value.preferredProviderId
    ) {
        val effectivePreferred = if (selectionMode == SelectionMode.PREFERRED_PROVIDER) {
            preferredProviderId ?: _uiState.value.providers.firstOrNull { it.enabled && it.keys.any { k -> k.enabled } }?.id
        } else {
            preferredProviderId
        }
        providerRouter.updateDefaultSelectionPolicy(
            ModelSelectionPolicy(
                mode = selectionMode,
                preferredProviderId = effectivePreferred,
                costPolicy = costPolicy,
                privacyPolicy = privacyLevel
            )
        )
        _uiState.update {
            it.copy(
                selectionMode = selectionMode,
                modelCostPolicy = costPolicy,
                privacyLevel = privacyLevel,
                preferredProviderId = effectivePreferred,
                statusNotice = "Updated routing policy: ${selectionMode.label} • ${costPolicy.label} • ${privacyLevel.label}"
            )
        }
    }

    fun resumeAgentCheckpoint(taskId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = agentEngine.resumeCheckpoint(taskId) { progress ->
                _uiState.update { it.copy(statusNotice = progress) }
            }
            _uiState.update {
                it.copy(statusNotice = "Resumed agent task (${res.status.label}): ${res.summary.take(120)}")
            }
        }
    }

    fun dismissAgentCheckpoint(taskId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.deleteAgentCheckpoint(taskId)
        }
    }

    fun setNotificationReaderEnabled(enabled: Boolean) {
        notificationPolicy.setReaderEnabled(enabled)
        refreshPermissions()
    }

    fun setNotificationPackageAllowed(packageName: String, allowed: Boolean) {
        notificationPolicy.setPackageAllowed(packageName, allowed)
        refreshPermissions()
    }

    fun setContinuousAwarenessEnabled(enabled: Boolean) {
        awarenessPolicy.setAwarenessEnabled(enabled)
        if (enabled) awarenessPolicy.resumeAwareness()
        refreshPermissions()
    }

    fun pauseContinuousAwareness(durationMs: Long = 60L * 60L * 1000L) {
        awarenessPolicy.pauseAwareness(durationMs)
        _uiState.update { it.copy(statusNotice = "Phone awareness paused for ${durationMs / 60_000L} minute(s).") }
        refreshPermissions()
    }

    fun resumeContinuousAwareness() {
        awarenessPolicy.resumeAwareness()
        _uiState.update { it.copy(statusNotice = "Phone awareness resumed.") }
        refreshPermissions()
    }

    fun setAwarenessPackageAuthorized(packageName: String, authorized: Boolean) {
        awarenessPolicy.setPackageAuthorized(packageName, authorized)
        refreshPermissions()
    }

    fun updateReelLimits(maxReels: Int, maxMinutes: Int) {
        awarenessPolicy.setReelLimits(maxReels, maxMinutes)
        _uiState.update {
            it.copy(
                maxReelsPerSession = awarenessPolicy.maxReelsPerSession(),
                maxReelDurationMinutes = awarenessPolicy.maxReelDurationMinutes()
            )
        }
    }

    fun updateCapturedKnowledgeItem(id: String, title: String, summary: String, topic: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val updated = persistenceRepo.updateCapturedKnowledgeFields(id, title, summary, topic)
            if (updated != null) {
                knowledgeCaptureEngine.linkRelatedCrossAppKnowledge(updated)
            }
        }
    }

    fun deleteCapturedKnowledgeItem(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.deleteCapturedKnowledge(id)
        }
    }

    fun clearAllCapturedKnowledge() {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.clearAllCapturedKnowledge()
        }
    }

    fun rebuildCrossAppKnowledgeLinks() {
        viewModelScope.launch(Dispatchers.IO) {
            val all = persistenceRepo.loadCapturedKnowledge(limit = 300)
            all.take(25).forEach { knowledgeCaptureEngine.linkRelatedCrossAppKnowledge(it) }
            _uiState.update { it.copy(statusNotice = "Updated cross-app knowledge links.") }
        }
    }

    fun saveWhatsAppWatchRule(
        existingId: String? = null,
        name: String,
        contactOrGroupFilter: String,
        keywordsRaw: String,
        replyTemplate: String,
        autoSendApproved: Boolean,
        captureNotesAutomatically: Boolean = true
    ) {
        val keywords = keywordsRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val rule = WhatsAppWatchRule(
            id = existingId ?: UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "WhatsApp Watch Rule" },
            contactOrGroupFilter = contactOrGroupFilter.trim(),
            topicKeywords = keywords,
            replyTemplate = replyTemplate.trim(),
            autoSendApproved = autoSendApproved,
            captureNotesAutomatically = captureNotesAutomatically,
            enabled = true
        )
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.upsertWhatsAppWatchRule(rule)
        }
    }

    fun toggleWhatsAppRuleEnabled(id: String) {
        val existing = _uiState.value.whatsAppWatchRules.firstOrNull { it.id == id } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.upsertWhatsAppWatchRule(existing.copy(enabled = !existing.enabled))
        }
    }

    fun toggleWhatsAppRuleAutoSend(id: String) {
        val existing = _uiState.value.whatsAppWatchRules.firstOrNull { it.id == id } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.upsertWhatsAppWatchRule(existing.copy(autoSendApproved = !existing.autoSendApproved))
        }
    }

    fun deleteWhatsAppWatchRule(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.deleteWhatsAppWatchRule(id)
        }
    }

    fun clearWhatsAppActionLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.clearWhatsAppActionLogs()
        }
    }

    fun onMediaProjectionConsentResult(resultCode: Int, data: Intent?) {
        ScreenCaptureConsentManager.onConsentResult(resultCode, data)
        refreshPermissions()
    }

    fun revokeScreenCaptureConsent() {
        ScreenCaptureConsentManager.clearConsent()
        refreshPermissions()
    }

    fun declineOptionalPermission(item: PermissionItemId) {
        declinedOptionalPermissions = PermissionCatalog.declineOptional(declinedOptionalPermissions, item)
        runtime.setDeclinedOptionalPermissions(declinedOptionalPermissions)
        refreshPermissions()
    }

    fun clearDeclinedOptionalPermission(item: PermissionItemId) {
        declinedOptionalPermissions = PermissionCatalog.clearDeclined(declinedOptionalPermissions, item)
        runtime.setDeclinedOptionalPermissions(declinedOptionalPermissions)
        refreshPermissions()
    }

    fun dismissOnboarding() {
        _uiState.update { it.copy(showOnboarding = false) }
    }

    fun reopenOnboarding() {
        runtime.setUiActiveModalHint(ActiveModal.NONE)
        _uiState.update {
            it.copy(
                showOnboarding = true,
                activeModal = ActiveModal.NONE,
                navigationStack = emptyList()
            )
        }
    }

    fun openModal(modal: ActiveModal) {
        if (modal == ActiveModal.NONE) {
            closeModal()
            return
        }
        if (modal == ActiveModal.SETTINGS_API || modal == ActiveModal.PERMISSION_WIZARD) {
            refreshPermissions()
        }
        runtime.setUiActiveModalHint(modal)
        _uiState.update { current ->
            if (current.activeModal == modal) return@update current
            val nextStack = if (current.activeModal == ActiveModal.NONE) {
                emptyList()
            } else {
                val base = current.navigationStack
                if (base.lastOrNull() == current.activeModal) base else base + current.activeModal
            }
            current.copy(
                activeModal = modal,
                navigationStack = nextStack
            )
        }
    }

    fun navigateBackInApp() {
        _uiState.update { current ->
            if (current.navigationStack.isEmpty()) {
                runtime.setUiActiveModalHint(ActiveModal.NONE)
                current.copy(activeModal = ActiveModal.NONE, navigationStack = emptyList())
            } else {
                val previous = current.navigationStack.last()
                runtime.setUiActiveModalHint(previous)
                current.copy(
                    activeModal = previous,
                    navigationStack = current.navigationStack.dropLast(1)
                )
            }
        }
    }

    fun closeModal() {
        runtime.setUiActiveModalHint(ActiveModal.NONE)
        _uiState.update { it.copy(activeModal = ActiveModal.NONE, navigationStack = emptyList()) }
    }

    fun toggleAgentDashboard() {
        _uiState.update { it.copy(agentDashboardExpanded = !it.agentDashboardExpanded) }
    }

    fun toggleExpandedRun(runId: String) {
        _uiState.update { state ->
            state.copy(expandedRunId = if (state.expandedRunId == runId) null else runId)
        }
    }

    fun updateLiveCameraFrame(base64Jpeg: String?) {
        latestLiveCameraFrame.set(base64Jpeg)
        if (!base64Jpeg.isNullOrBlank()) {
            voiceCoordinator.pushRealtimeVisionFrame(base64Jpeg)
        }
    }

    fun describeLiveCameraFrameNow() {
        val frame = latestLiveCameraFrame.get()
        if (frame.isNullOrBlank()) {
            _uiState.update { it.copy(statusNotice = "Waiting for a readable camera frame. Point camera steadily and try again.") }
            return
        }
        submitUserTurn(
            rawInput = "Look at the current live camera view and describe what you see concisely.",
            viaVoice = true,
            explicitAttachments = emptyList(),
            liveFrameOverride = frame
        )
    }

    fun addImageAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val currentCount = _uiState.value.pendingAttachments.size
            val slots = (MediaAttachmentProcessor.MAX_IMAGES_PER_TURN - currentCount).coerceAtLeast(0)
            if (slots == 0) {
                _uiState.update { it.copy(statusNotice = "Maximum ${MediaAttachmentProcessor.MAX_IMAGES_PER_TURN} attachments per turn reached.") }
                return@launch
            }
            val added = mutableListOf<ChatAttachment>()
            for (uri in uris.take(slots)) {
                mediaProcessor.prepareImageUri(uri)
                    .onSuccess { added.add(it.attachment) }
                    .onFailure { err ->
                        _uiState.update { it.copy(statusNotice = err.message ?: "Failed to attach image.") }
                    }
            }
            if (added.isNotEmpty()) {
                _uiState.update { state ->
                    state.copy(pendingAttachments = (state.pendingAttachments + added).take(MediaAttachmentProcessor.MAX_IMAGES_PER_TURN))
                }
            }
        }
    }

    fun addVideoAttachment(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(statusNotice = "Sampling key frames from selected video...") }
            mediaProcessor.prepareVideoUri(uri)
                .onSuccess { res ->
                    _uiState.update { state ->
                        state.copy(
                            pendingAttachments = (state.pendingAttachments + res.attachment).take(MediaAttachmentProcessor.MAX_IMAGES_PER_TURN),
                            statusNotice = res.note ?: "Video frames attached."
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(statusNotice = err.message ?: "Unable to process video attachment.") }
                }
        }
    }

    fun createCameraCaptureFile(): File = mediaProcessor.createCameraOutputFile()

    fun onCameraPhotoCaptured(file: File) {
        addImageAttachments(listOf(Uri.fromFile(file)))
    }

    fun removePendingAttachment(attachmentId: String) {
        _uiState.update { state ->
            state.copy(pendingAttachments = state.pendingAttachments.filterNot { it.id == attachmentId })
        }
    }

    fun updateComposerText(value: String) {
        _uiState.update { it.copy(composerText = value) }
    }

    fun submitComposerMessage() {
        val state = _uiState.value
        val trimmed = state.composerText.trim()
        val attachments = state.pendingAttachments
        if (trimmed.isEmpty() && attachments.isEmpty()) return
        val effectiveInput = trimmed.ifEmpty { "Please analyze the attached media." }
        _uiState.update { it.copy(composerText = "", pendingAttachments = emptyList()) }
        submitUserTurn(rawInput = effectiveInput, viaVoice = false, explicitAttachments = attachments)
    }

    private fun submitUserTurn(
        rawInput: String,
        viaVoice: Boolean,
        explicitAttachments: List<ChatAttachment> = emptyList(),
        liveFrameOverride: String? = null
    ) {
        _uiState.value.activeConversation?.id?.let { runtime.setActiveConversationId(it) }
        runtime.submitUserTurn(
            rawInput = rawInput,
            viaVoice = viaVoice,
            explicitAttachments = explicitAttachments,
            liveFrameOverride = liveFrameOverride
        )
    }

    private fun applyStreamingDrafts(state: JarvisUiState, drafts: Map<String, String>): JarvisUiState {
        if (drafts.isEmpty()) return state
        val updatedConvs = state.conversations.map { conv ->
            val hasDraft = conv.messages.any { it.id in drafts }
            if (!hasDraft) conv else conv.copy(
                messages = conv.messages.map { msg ->
                    val draftText = drafts[msg.id]
                    if (draftText != null) msg.copy(content = draftText) else msg
                }
            )
        }
        return state.copy(conversations = updatedConvs)
    }

    fun scheduleNaturalReminderFromUi(command: String, explicitTitle: String? = null) {
        when (val parsed = NaturalLanguageReminderParser.parse(command, explicitTitleOverride = explicitTitle)) {
            is ReminderParseOutcome.Failed -> {
                _uiState.update { it.copy(statusNotice = parsed.reason) }
            }
            is ReminderParseOutcome.Parsed -> {
                val schedule = parsed.schedule
                if (schedule.isAmbiguous) {
                    _uiState.update { it.copy(pendingReminderConfirmation = schedule) }
                } else {
                    viewModelScope.launch {
                        val outcome = commitParsedReminder(schedule)
                        _uiState.update {
                            it.copy(statusNotice = "Scheduled '${schedule.title}' (${schedule.formattedDateTime}) — ${outcome.userNotice}")
                        }
                    }
                }
            }
        }
    }

    fun scheduleNaturalTaskPlanFromUi(command: String) {
        val clean = SecretRedactor.redact(command.trim())
        if (clean.isEmpty()) return
        val outcome = TaskPlanningEngine.planFromNaturalLanguage(
            input = clean,
            registry = agentRegistry
        )
        if (outcome.tasks.isEmpty()) {
            val notice = outcome.blockedReasons.firstOrNull()
                ?: outcome.missingInfoNotes.firstOrNull()
                ?: "No valid tasks could be parsed from that command."
            _uiState.update { it.copy(statusNotice = notice) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            var addedOrKept = 0
            for (task in outcome.tasks) {
                val duplicate = persistenceRepo.findActiveDuplicateScheduledTask(task.goalPrompt)
                if (duplicate == null) {
                    persistenceRepo.upsertScheduledTask(task)
                    taskScheduler.scheduleTask(task, now)
                    if (task.scheduledStartMs <= now + 5_000L) {
                        taskScheduler.enqueueUniqueSweepWorker(task.id)
                    }
                }
                addedOrKept++
            }
            taskCoordinator.triggerImmediateSweep()
            _uiState.update {
                it.copy(
                    statusNotice = if (outcome.missingInfoNotes.isNotEmpty()) {
                        "Scheduled $addedOrKept task(s) (IST). Review ${outcome.missingInfoNotes.size} note(s)."
                    } else {
                        "Scheduled $addedOrKept persistent task(s) in ${IstTime.DISPLAY_LABEL}."
                    }
                )
            }
        }
    }

    fun loadEditableSamplePlan() {
        val sample = TaskPlanningEngine.createEditableMorningTemplate(registry = agentRegistry)
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.upsertScheduledPlan(sample)
            sample.forEach { task -> taskScheduler.scheduleTask(task) }
            _uiState.update {
                it.copy(statusNotice = "Loaded editable IST morning template (${sample.size} tasks). Tap any card to customize times or targets.")
            }
        }
    }

    fun saveOrEditScheduledTask(
        existingId: String?,
        title: String,
        description: String,
        goalPrompt: String,
        scheduledStartMs: Long,
        expectedDurationMinutes: Int,
        agentId: String,
        targetUrls: List<String>
    ) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        val matchedAgent = agentRegistry.snapshot().firstOrNull { it.id == agentId }
            ?: agentRegistry.snapshot().firstOrNull()
        val now = System.currentTimeMillis()
        viewModelScope.launch(Dispatchers.IO) {
            val existing = existingId?.let { persistenceRepo.findScheduledTaskById(it) }
            val lockGroup = if (existing?.category == TaskCategory.CHART_OBSERVATION ||
                cleanTitle.contains("chart", ignoreCase = true) ||
                cleanTitle.contains("tradingview", ignoreCase = true)
            ) {
                TaskResourceLockGroup.SCREEN_BROWSER
            } else {
                existing?.resourceLockGroup ?: TaskResourceLockGroup.NONE
            }

            val updated = if (existing != null) {
                existing.copy(
                    title = cleanTitle,
                    description = description.trim().ifEmpty { cleanTitle },
                    goalPrompt = goalPrompt.trim().ifEmpty { cleanTitle },
                    scheduledStartMs = scheduledStartMs,
                    expectedDurationMinutes = expectedDurationMinutes.coerceIn(5, 240),
                    assignedAgentId = matchedAgent?.id ?: existing.assignedAgentId,
                    assignedAgentName = matchedAgent?.name ?: existing.assignedAgentName,
                    resourceLockGroup = lockGroup,
                    targetUrls = targetUrls,
                    status = if (existing.status == AutonomousTaskStatus.RUNNING) {
                        AutonomousTaskStatus.RUNNING
                    } else {
                        AutonomousTaskStatus.SCHEDULED
                    },
                    timezoneId = IstTime.ZONE_ID_STRING,
                    updatedAtMs = now
                )
            } else {
                val category = if (lockGroup == TaskResourceLockGroup.SCREEN_BROWSER) {
                    TaskCategory.CHART_OBSERVATION
                } else {
                    TaskCategory.GENERAL
                }
                ScheduledTask(
                    title = cleanTitle,
                    description = description.trim().ifEmpty { cleanTitle },
                    goalPrompt = goalPrompt.trim().ifEmpty { cleanTitle },
                    assignedAgentId = matchedAgent?.id ?: AgentRegistry.ID_RESEARCH,
                    assignedAgentName = matchedAgent?.name ?: "Research Agent",
                    category = category,
                    resourceLockGroup = lockGroup,
                    scheduledStartMs = scheduledStartMs,
                    expectedDurationMinutes = expectedDurationMinutes.coerceIn(5, 240),
                    targetUrls = targetUrls,
                    timezoneId = IstTime.ZONE_ID_STRING,
                    createdAtMs = now,
                    updatedAtMs = now
                )
            }
            persistenceRepo.upsertScheduledTask(updated)
            if (updated.status == AutonomousTaskStatus.SCHEDULED) {
                taskScheduler.scheduleTask(updated)
            }
            _uiState.update {
                it.copy(statusNotice = "Saved '${updated.title}' for ${IstTime.formatShort(updated.scheduledStartMs)}.")
            }
        }
    }

    fun runScheduledTaskNow(taskId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = persistenceRepo.findScheduledTaskById(taskId) ?: return@launch
            persistenceRepo.upsertScheduledTask(
                existing.copy(
                    status = AutonomousTaskStatus.PENDING,
                    interruptionReason = null,
                    errorMessage = null,
                    updatedAtMs = System.currentTimeMillis()
                )
            )
            taskCoordinator.triggerImmediateSweep(specificTaskId = taskId)
        }
    }

    fun pauseOrResumeScheduledTask(taskId: String) {
        val current = _uiState.value.scheduledTasks.firstOrNull { it.id == taskId } ?: return
        if (current.status == AutonomousTaskStatus.PAUSED) {
            taskCoordinator.resumeTask(taskId)
        } else if (!current.status.isTerminal) {
            taskCoordinator.pauseTask(taskId)
        }
    }

    fun cancelScheduledTask(taskId: String) {
        taskCoordinator.cancelTask(taskId)
    }

    fun deleteScheduledTask(taskId: String) {
        taskCoordinator.cancelTask(taskId)
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.deleteScheduledTask(taskId)
        }
    }

    fun markReturnReportReviewed() {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.markAllCompletedTasksReported()
            _uiState.update { it.copy(statusNotice = "Marked completed task report as reviewed.") }
        }
    }

    fun clearCompletedScheduledTasks() {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.clearCompletedAndCancelledTasks()
            _uiState.update { it.copy(statusNotice = "Cleared completed and cancelled scheduled tasks.") }
        }
    }

    fun exportReportToNotes() {
        val report = _uiState.value.returnReport ?: return
        val body = buildString {
            appendLine("Generated: ${IstTime.formatFull(report.generatedAtMs)}")
            appendLine("Completed: ${report.completedTasks.size} • In Progress: ${report.inProgressTasks.size} • Pending: ${report.pendingTasks.size} • Interrupted/Failed: ${report.interruptedOrFailedTasks.size}")
            appendLine()
            if (report.completedTasks.isNotEmpty()) {
                appendLine("=== COMPLETED ===")
                report.completedTasks.forEach { task ->
                    appendLine("- ${task.title} (${IstTime.formatClock(task.actualEndMs ?: task.updatedAtMs)})")
                    if (task.resultSummary.isNotBlank()) appendLine("  Summary: ${task.resultSummary}")
                    task.sourceReferences.forEach { ref -> appendLine("  Source: ${ref.url}") }
                }
                appendLine()
            }
            if (report.inProgressTasks.isNotEmpty()) {
                appendLine("=== IN PROGRESS ===")
                report.inProgressTasks.forEach { task ->
                    appendLine("- ${task.title} [${task.assignedAgentName}]")
                }
                appendLine()
            }
            if (report.pendingTasks.isNotEmpty()) {
                appendLine("=== PENDING / SCHEDULED ===")
                report.pendingTasks.forEach { task ->
                    appendLine("- ${task.title} @ ${IstTime.formatShort(task.scheduledStartMs)} (${task.status.label})")
                }
                appendLine()
            }
            if (report.interruptedOrFailedTasks.isNotEmpty()) {
                appendLine("=== INTERRUPTED / FAILED ===")
                report.interruptedOrFailedTasks.forEach { task ->
                    appendLine("- ${task.title} (${task.status.label}): ${task.errorMessage ?: task.interruptionReason ?: "Needs review"}")
                }
            }
        }
        saveNote(
            existingId = "return-report-${IstTime.dateKey(report.generatedAtMs)}",
            title = "Return Report (${IstTime.formatShort(report.generatedAtMs)})",
            body = body.trim()
        )
        _uiState.update { it.copy(statusNotice = "Saved full IST return report to Notes.") }
    }

    fun confirmPendingReminder(overrideTitle: String? = null, overrideHour24: Int? = null, overrideMinute: Int? = null) {
        val pending = _uiState.value.pendingReminderConfirmation ?: return
        runtime.clearPendingReminderConfirmation()
        _uiState.update { it.copy(pendingReminderConfirmation = null) }

        val zone = IstTime.resolveZone(pending.timezoneId)
        val baseZdt = Instant.ofEpochMilli(pending.scheduledEpochMs).atZone(zone)
        val adjustedZdt = if (overrideHour24 != null && overrideMinute != null) {
            var candidate = ZonedDateTime.of(
                baseZdt.toLocalDate(),
                java.time.LocalTime.of(overrideHour24.coerceIn(0, 23), overrideMinute.coerceIn(0, 59)),
                zone
            )
            if (!candidate.isAfter(ZonedDateTime.now(zone))) {
                candidate = candidate.plusDays(1)
            }
            candidate
        } else {
            baseZdt
        }

        val finalized = pending.copy(
            title = overrideTitle?.trim()?.takeIf { it.isNotEmpty() } ?: pending.title,
            scheduledEpochMs = adjustedZdt.toInstant().toEpochMilli(),
            isAmbiguous = false,
            formattedDateTime = NaturalLanguageReminderParser.formatForDisplay(
                adjustedZdt.toInstant().toEpochMilli(),
                zone.id
            )
        )
        viewModelScope.launch {
            val outcome = commitParsedReminder(finalized)
            _uiState.update {
                it.copy(statusNotice = "Confirmed '${finalized.title}' for ${finalized.formattedDateTime} — ${outcome.userNotice}")
            }
        }
    }

    fun dismissPendingReminder() {
        runtime.clearPendingReminderConfirmation()
        _uiState.update {
            it.copy(
                pendingReminderConfirmation = null,
                statusNotice = "Reminder confirmation cancelled; nothing was scheduled."
            )
        }
    }

    private suspend fun commitParsedReminder(schedule: ParsedReminderSchedule) =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val entry = ReminderEntry(
                title = schedule.title,
                description = schedule.description,
                scheduledEpochMs = schedule.scheduledEpochMs,
                timezoneId = schedule.timezoneId,
                recurrenceRule = schedule.recurrenceRule,
                recurrenceDayOfWeek = schedule.recurrenceDayOfWeek
            )
            val outcome = reminderScheduler.scheduleReminder(entry)
            persistenceRepo.upsertReminder(outcome.reminder)
            persistenceRepo.recordExecutionHistory(
                ExecutionHistoryEntry(
                    agentName = "Reminder Scheduler",
                    summary = "Scheduled '${schedule.title}' for ${schedule.formattedDateTime}",
                    status = "Scheduled",
                    resultDetails = outcome.userNotice
                )
            )
            outcome
        }

    private fun appendMessagesToConversation(
        conversationId: String,
        newTitle: String,
        toAppend: List<ChatMessage>
    ) {
        val nowMs = System.currentTimeMillis()
        _uiState.update { current ->
            val updatedConversations = current.conversations.map { conv ->
                if (conv.id == conversationId) {
                    conv.copy(
                        title = newTitle,
                        messages = conv.messages + toAppend,
                        updatedAtMs = nowMs
                    )
                } else {
                    conv
                }
            }
            current.copy(conversations = updatedConversations)
        }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.appendMessages(conversationId, newTitle, toAppend, nowMs)
        }
    }

    fun startNewConversation() {
        val conv = ChatConversation(
            title = "New Session",
            messages = listOf(
                ChatMessage(
                    sender = MessageSender.SYSTEM,
                    content = "Started a new conversation session."
                )
            )
        )
        runtime.setActiveConversationId(conv.id)
        _uiState.update { state ->
            state.copy(
                conversations = listOf(conv) + state.conversations,
                activeConversationId = conv.id,
                activeModal = ActiveModal.NONE
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.createConversation(conv)
        }
    }

    fun selectConversation(conversationId: String) {
        runtime.setActiveConversationId(conversationId)
        _uiState.update { state ->
            state.copy(
                activeConversationId = conversationId,
                activeModal = ActiveModal.NONE
            )
        }
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.deleteConversation(conversationId)
            val remaining = persistenceRepo.loadConversations()
            if (remaining.isEmpty()) {
                val fresh = createWelcomeConversation()
                persistenceRepo.createConversation(fresh)
                runtime.setActiveConversationId(fresh.id)
                _uiState.update { state ->
                    state.copy(
                        conversations = listOf(fresh),
                        activeConversationId = fresh.id
                    )
                }
            }
        }
    }

    fun onVoiceButtonPressed() {
        refreshPermissions()
        voiceCoordinator.onVoiceButtonPressed()
    }

    fun interruptCurrentTurn() {
        activeTurnJob?.cancel()
        activeTurnJob = null
        runtime.cancelActiveTurn()
        voiceCoordinator.interruptCurrentTurn()
    }

    fun clearStatusNotice() {
        runtime.emitStatusNotice(null)
        _uiState.update { it.copy(statusNotice = null) }
    }

    // ---- AI Provider Configuration (Keystore-Encrypted Vault & Routing Repository)

    fun saveProviderFromOnboardingOrSettings(
        existingId: String?,
        kind: ProviderKind,
        displayName: String,
        endpointUrl: String,
        defaultModel: String,
        voiceModel: String,
        visionModel: String,
        reasoningModel: String,
        capabilities: Set<ModelCapability>,
        priority: Int,
        apiKeyInput: String?,
        apiKeyLabel: String = "Primary Key",
        omniRouteFallback: Boolean = true,
        imageGenerationModel: String = "",
        privacyLevel: PrivacyLevel = PrivacyLevel.STANDARD,
        costTier: ModelCostTier = ModelCostTier.BALANCED,
        supportsJsonMode: Boolean = true,
        isTrustedPrivate: Boolean = (kind == ProviderKind.OMNIROUTE || kind == ProviderKind.CUSTOM_OPENAI)
    ) {
        providerRepository.saveProvider(
            existingId = existingId,
            kind = kind,
            displayName = displayName,
            endpointUrl = endpointUrl,
            defaultModel = defaultModel,
            voiceModel = voiceModel,
            visionModel = visionModel,
            reasoningModel = reasoningModel,
            imageGenerationModel = imageGenerationModel,
            capabilities = capabilities,
            priority = priority,
            apiKeyInput = apiKeyInput,
            apiKeyLabel = apiKeyLabel,
            omniRouteFallback = omniRouteFallback,
            privacyLevel = privacyLevel,
            costTier = costTier,
            supportsJsonMode = supportsJsonMode,
            isTrustedPrivate = isTrustedPrivate
        )
        _uiState.update { it.copy(showOnboarding = false) }
    }

    // ---- Search API Keys (Tavily & Brave encrypted vault storage)

    fun saveTavilySearchKey(rawKey: String) {
        if (searchSettings.saveTavilyKey(rawKey)) {
            _uiState.update { it.copy(statusNotice = "Saved encrypted Tavily Search API key.") }
        }
    }

    fun clearTavilySearchKey() {
        searchSettings.clearTavilyKey()
        _uiState.update { it.copy(statusNotice = "Removed Tavily Search API key.") }
    }

    fun toggleTavilySearchEnabled(enabled: Boolean) {
        searchSettings.setTavilyEnabled(enabled)
    }

    fun saveBraveSearchKey(rawKey: String) {
        if (searchSettings.saveBraveKey(rawKey)) {
            _uiState.update { it.copy(statusNotice = "Saved encrypted Brave Search API key.") }
        }
    }

    fun clearBraveSearchKey() {
        searchSettings.clearBraveKey()
        _uiState.update { it.copy(statusNotice = "Removed Brave Search API key.") }
    }

    fun toggleBraveSearchEnabled(enabled: Boolean) {
        searchSettings.setBraveEnabled(enabled)
    }

    fun addKeyToProvider(providerId: String, label: String, rawKey: String) {
        providerRepository.addKey(providerId, label, rawKey)
    }

    fun replaceKeySecret(providerId: String, keyId: String, newRawKey: String) {
        providerRepository.replaceKeySecret(providerId, keyId, newRawKey)
    }

    fun toggleKeyEnabled(providerId: String, keyId: String) {
        providerRepository.toggleKeyEnabled(providerId, keyId)
    }

    fun removeKeyFromProvider(providerId: String, keyId: String) {
        providerRepository.removeKey(providerId, keyId)
    }

    fun toggleProviderEnabled(providerId: String) {
        providerRepository.toggleProviderEnabled(providerId)
    }

    fun deleteProvider(providerId: String) {
        providerRepository.deleteProvider(providerId)
    }

    fun moveProviderPriority(providerId: String, delta: Int) {
        providerRepository.moveProviderPriority(providerId, delta)
    }

    fun testProviderConnection(providerId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(testingProviderId = providerId) }
            val result = providerRouter.testConnection(providerId)
            _uiState.update {
                it.copy(
                    testingProviderId = null,
                    statusNotice = result.message
                )
            }
        }
    }

    // ---- Independent Agents CRUD & Run Controls

    fun saveAgent(
        existingId: String?,
        name: String,
        description: String,
        instructions: String,
        allowedTools: Set<com.jarvis.assistant.domain.model.ToolId>,
        requiredCapabilities: Set<ModelCapability>,
        requireSensitiveApproval: Boolean
    ) {
        if (name.isBlank()) return
        agentRegistry.saveAgent(
            existingId = existingId,
            name = name,
            description = description,
            instructions = instructions,
            allowedTools = allowedTools,
            requiredCapabilities = requiredCapabilities,
            requireSensitiveApproval = requireSensitiveApproval
        )
    }

    fun toggleAgentEnabled(agentId: String) {
        agentRegistry.toggleEnabled(agentId)
    }

    fun deleteAgent(agentId: String) {
        agentRegistry.deleteAgent(agentId)
    }

    fun dispatchAgentTaskFromUi(agentId: String, goal: String) {
        if (!_uiState.value.hasConfiguredProvider) {
            _uiState.update {
                it.copy(statusNotice = "Configure an AI provider key before running an agent task.")
            }
            return
        }
        val result = agentOrchestrator.dispatchTask(agentId, goal)
        result.onSuccess { run ->
            _uiState.update {
                it.copy(
                    activeModal = ActiveModal.NONE,
                    agentDashboardExpanded = true,
                    statusNotice = "Started ${run.agentName}: ${run.taskTitle}"
                )
            }
        }.onFailure { err ->
            _uiState.update {
                it.copy(statusNotice = err.message ?: "Unable to start agent task.")
            }
        }
    }

    fun pauseOrResumeRun(runId: String) {
        agentOrchestrator.pauseOrResume(runId)
    }

    fun cancelRun(runId: String) {
        agentOrchestrator.cancel(runId)
    }

    fun resolvePendingApproval(decision: ApprovalDecision) {
        val pending = _uiState.value.pendingApproval ?: return
        approvalGate.resolve(pending.id, decision)
        if (decision == ApprovalDecision.CANCELLED && pending.runId != null) {
            agentOrchestrator.cancel(pending.runId)
        }
    }

    // ---- Memory, Timers, Images, Notes & Reminders CRUD (Room-Backed)

    fun setMemoryCategoryFilter(category: MemoryCategory?) {
        _uiState.update { it.copy(memoryCategoryFilter = category) }
    }

    fun saveMemory(existingId: String?, category: String, content: String, pinned: Boolean = false) {
        viewModelScope.launch {
            val canonical = MemoryCategory.fromLabel(category)
            val res = withContext(Dispatchers.IO) {
                persistenceRepo.saveOrUpdateMemory(
                    existingId = existingId,
                    category = canonical.label,
                    content = content,
                    canonicalCategory = canonical,
                    source = "manual",
                    pinned = pinned
                )
            }
            res.onFailure { err ->
                _uiState.update {
                    it.copy(statusNotice = err.message ?: "Refused to store sensitive credential in memory.")
                }
            }
        }
    }

    fun startTimerFromUi(label: String, durationSeconds: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val notice = createAndScheduleTimerSync(label, durationSeconds)
            _uiState.update { it.copy(statusNotice = notice) }
        }
    }

    fun cancelTimer(timerId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = persistenceRepo.findTimerById(timerId) ?: return@launch
            timerScheduler.cancelTimerAlarm(timerId)
            persistenceRepo.upsertTimer(
                existing.copy(cancelled = true, statusNote = "Cancelled by user")
            )
        }
    }

    fun deleteTimer(timerId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            timerScheduler.cancelTimerAlarm(timerId)
            persistenceRepo.deleteTimer(timerId)
        }
    }

    fun retryImageGeneration(prompt: String) {
        val conv = _uiState.value.activeConversation ?: return
        activeTurnJob?.cancel()
        activeTurnJob = viewModelScope.launch {
            _uiState.update { it.copy(activeImageGenPrompt = prompt) }
            try {
                when (val outcome = imageGenClient.generateImage(prompt)) {
                    is ImageGenerationClient.GenerationOutcome.Success -> {
                        val art = outcome.artifact
                        val msg = ChatMessage(
                            sender = MessageSender.ASSISTANT,
                            content = "Generated image for \"$prompt\".",
                            providerUsed = art.providerName,
                            modelUsed = art.modelId,
                            generatedImages = listOf(art)
                        )
                        appendMessagesToConversation(conv.id, conv.title, listOf(msg))
                    }
                    is ImageGenerationClient.GenerationOutcome.Failure -> {
                        _uiState.update { it.copy(statusNotice = outcome.userMessage) }
                    }
                }
            } finally {
                _uiState.update { it.copy(activeImageGenPrompt = null) }
            }
        }
    }

    private fun createAndScheduleTimerSync(label: String, durationSeconds: Long): String {
        val cleanSec = durationSeconds.coerceIn(1L, 86_400L * 7L)
        val now = System.currentTimeMillis()
        val entry = TimerEntry(
            label = label.trim().ifBlank { "JARVIS Timer" },
            durationMs = cleanSec * 1000L,
            targetEpochMs = now + (cleanSec * 1000L),
            createdAtMs = now
        )
        val outcome = timerScheduler.scheduleTimer(entry, now)
        runBlocking(Dispatchers.IO) {
            persistenceRepo.upsertTimer(outcome.timer)
        }
        return "Started timer '${outcome.timer.label}' for ${formatDurationShort(cleanSec)}. ${outcome.userNotice}"
    }

    private fun formatDurationShort(totalSeconds: Long): String {
        val hrs = totalSeconds / 3600L
        val mins = (totalSeconds % 3600L) / 60L
        val secs = totalSeconds % 60L
        return when {
            hrs > 0 -> "${hrs}h ${mins}m ${secs}s"
            mins > 0 -> "${mins}m ${secs}s"
            else -> "${secs}s"
        }
    }

    fun addMemory(category: String, content: String) {
        saveMemory(existingId = null, category = category, content = content)
    }

    fun deleteMemory(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.deleteMemory(id)
        }
    }

    fun clearAllMemories() {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.clearAllMemories()
        }
    }

    fun saveNote(existingId: String?, title: String, body: String) {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.saveNote(existingId, title, body)
        }
    }

    fun deleteNote(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.deleteNote(id)
        }
    }

    fun saveReminder(
        existingId: String?,
        title: String,
        description: String,
        scheduledEpochMs: Long,
        recurrenceRule: RecurrenceRule = RecurrenceRule.NONE,
        recurrenceDayOfWeek: Int? = null
    ) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        val tz = IstTime.ZONE_ID_STRING
        viewModelScope.launch(Dispatchers.IO) {
            val existing = existingId?.let { persistenceRepo.findReminderById(it) }
            val draft = if (existing != null) {
                existing.copy(
                    title = cleanTitle,
                    description = description.trim(),
                    scheduledEpochMs = scheduledEpochMs,
                    timezoneId = tz,
                    recurrenceRule = recurrenceRule,
                    recurrenceDayOfWeek = recurrenceDayOfWeek,
                    cancelled = false,
                    missed = false
                )
            } else {
                ReminderEntry(
                    title = cleanTitle,
                    description = description.trim(),
                    scheduledEpochMs = scheduledEpochMs,
                    timezoneId = tz,
                    recurrenceRule = recurrenceRule,
                    recurrenceDayOfWeek = recurrenceDayOfWeek
                )
            }
            val outcome = reminderScheduler.scheduleReminder(draft)
            persistenceRepo.upsertReminder(outcome.reminder)
            _uiState.update { it.copy(statusNotice = outcome.userNotice) }
        }
    }

    fun toggleReminderCompleted(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = persistenceRepo.findReminderById(id) ?: return@launch
            val nextCompleted = !existing.completed
            val updated = if (nextCompleted) {
                reminderScheduler.cancelAlarm(id)
                existing.copy(
                    completed = true,
                    missed = false,
                    statusNote = "Completed"
                )
            } else {
                val restored = existing.copy(
                    completed = false,
                    cancelled = false,
                    missed = false
                )
                if (restored.scheduledEpochMs > System.currentTimeMillis()) {
                    reminderScheduler.scheduleReminder(restored).reminder
                } else {
                    restored.copy(statusNote = "Reopened (past scheduled time)")
                }
            }
            persistenceRepo.upsertReminder(updated)
        }
    }

    fun cancelReminder(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = persistenceRepo.findReminderById(id) ?: return@launch
            reminderScheduler.cancelAlarm(id)
            persistenceRepo.upsertReminder(
                existing.copy(
                    cancelled = true,
                    missed = false,
                    statusNote = "Cancelled by user"
                )
            )
        }
    }

    fun deleteReminder(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            reminderScheduler.cancelAlarm(id)
            persistenceRepo.deleteReminder(id)
        }
    }

    fun clearExecutionHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            persistenceRepo.clearExecutionHistory()
        }
    }

    // ---- Voice API Providers & Modular Configuration

    fun voiceFeatureSupportFor(config: VoiceProviderConfig): VoiceProviderFeatureSupport =
        voiceProviderManager.featureSupportFor(config)

    fun availableVoiceProvidersFor(capability: VoiceCapability): List<VoiceProviderConfig> =
        voiceProviderManager.availableProvidersFor(capability)

    fun saveAndVerifyVoiceProvider(
        existingId: String?,
        kind: VoiceProviderKind,
        displayName: String,
        endpointUrl: String,
        sttModel: String,
        ttsModel: String,
        realtimeModel: String,
        enabledCapabilities: Set<VoiceCapability>,
        rawApiKey: String?,
        priority: Int = 1
    ) {
        viewModelScope.launch {
            val savedPreview = voiceProviderRepository.saveProvider(
                existingId = existingId,
                kind = kind,
                displayName = displayName,
                endpointUrl = endpointUrl,
                sttModel = sttModel,
                ttsModel = ttsModel,
                realtimeModel = realtimeModel,
                enabledCapabilities = enabledCapabilities,
                rawApiKey = rawApiKey,
                priority = priority
            )
            _uiState.update {
                it.copy(
                    testingVoiceProviderId = savedPreview.id,
                    statusNotice = "Verifying connectivity to ${savedPreview.displayName}..."
                )
            }
            val result = voiceProviderManager.testProviderConnection(savedPreview.id)
            _uiState.update {
                it.copy(
                    testingVoiceProviderId = null,
                    statusNotice = result.message
                )
            }
        }
    }

    fun updateVoiceProviderKey(providerId: String, newRawKey: String) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    testingVoiceProviderId = providerId,
                    statusNotice = "Testing updated voice API key..."
                )
            }
            val result = voiceProviderManager.updateKeyAndVerify(providerId, newRawKey)
            _uiState.update {
                it.copy(
                    testingVoiceProviderId = null,
                    statusNotice = result.message
                )
            }
        }
    }

    fun removeVoiceProviderKey(providerId: String) {
        voiceProviderRepository.removeProviderApiKey(providerId)
        _uiState.update { it.copy(statusNotice = "Removed voice API key from encrypted vault.") }
    }

    fun testVoiceProviderConnection(providerId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(testingVoiceProviderId = providerId) }
            val result = voiceProviderManager.testProviderConnection(providerId)
            _uiState.update {
                it.copy(
                    testingVoiceProviderId = null,
                    statusNotice = result.message
                )
            }
        }
    }

    fun toggleVoiceProviderEnabled(providerId: String) {
        voiceProviderRepository.toggleProviderEnabled(providerId)
    }

    fun deleteVoiceProvider(providerId: String) {
        voiceProviderRepository.deleteProvider(providerId)
    }

    fun moveVoiceProviderPriority(providerId: String, delta: Int) {
        voiceProviderRepository.moveProviderPriority(providerId, delta)
    }

    fun refreshVoicesForProvider(providerId: String) {
        viewModelScope.launch {
            val voices = voiceProviderManager.refreshVoicesForProvider(providerId)
            _uiState.update {
                it.copy(
                    statusNotice = if (voices.isNotEmpty()) {
                        "Loaded ${voices.size} available voice(s)."
                    } else {
                        "No dynamic voice catalog returned; using supported defaults."
                    }
                )
            }
        }
    }

    fun startRealtimeVoiceSession(liveCameraActive: Boolean) {
        refreshPermissions()
        voiceCoordinator.startRealtimeVoiceSession(liveCameraActive)
    }

    fun stopRealtimeVoiceSession() {
        voiceCoordinator.stopRealtimeVoiceSession()
    }

    // ---- Voice Settings, Background Assistant & Unlock Greeting

    fun updateVoiceSettings(
        handsFree: Boolean? = null,
        wakePhrase: String? = null,
        bargeIn: Boolean? = null,
        autoListen: Boolean? = null,
        quietMode: Boolean? = null,
        speechRate: Float? = null,
        selectedSttProviderId: String? = null,
        selectedTtsProviderId: String? = null,
        selectedRealtimeProviderId: String? = null,
        selectedVoiceId: String? = null,
        languageTag: String? = null,
        audioQuality: VoiceAudioQuality? = null,
        autoFallbackEnabled: Boolean? = null,
        androidNativeFallbackEnabled: Boolean? = null,
        backgroundAssistantEnabled: Boolean? = null,
        wakeWordEnabled: Boolean? = null,
        unlockGreetingEnabled: Boolean? = null,
        unlockGreetingText: String? = null,
        unlockGreetingCooldownMinutes: Int? = null
    ) {
        val nextSettings = voiceProviderRepository.updateVoiceSettings { cur ->
            val nextBg = when {
                backgroundAssistantEnabled != null -> backgroundAssistantEnabled
                handsFree != null -> handsFree
                else -> cur.backgroundAssistantEnabled
            }
            val nextHandsFree = when {
                handsFree != null -> handsFree
                backgroundAssistantEnabled != null -> backgroundAssistantEnabled
                else -> cur.handsFreeEnabled
            }
            val nextWake = wakeWordEnabled ?: if (nextBg && !cur.wakeWordEnabled && (handsFree == true || backgroundAssistantEnabled == true)) true else cur.wakeWordEnabled
            cur.copy(
                handsFreeEnabled = nextHandsFree,
                wakePhrase = wakePhrase ?: cur.wakePhrase,
                bargeInEnabled = bargeIn ?: cur.bargeInEnabled,
                autoListenAfterReply = autoListen ?: cur.autoListenAfterReply,
                quietMode = quietMode ?: cur.quietMode,
                speechRate = speechRate?.coerceIn(0.5f, 2.0f) ?: cur.speechRate,
                selectedSttProviderId = selectedSttProviderId ?: cur.selectedSttProviderId,
                selectedTtsProviderId = selectedTtsProviderId ?: cur.selectedTtsProviderId,
                selectedRealtimeProviderId = selectedRealtimeProviderId ?: cur.selectedRealtimeProviderId,
                selectedVoiceId = selectedVoiceId ?: cur.selectedVoiceId,
                languageTag = languageTag ?: cur.languageTag,
                audioQuality = audioQuality ?: cur.audioQuality,
                autoFallbackEnabled = autoFallbackEnabled ?: cur.autoFallbackEnabled,
                androidNativeFallbackEnabled = androidNativeFallbackEnabled ?: cur.androidNativeFallbackEnabled,
                backgroundAssistantEnabled = nextBg,
                wakeWordEnabled = nextWake,
                unlockGreetingEnabled = unlockGreetingEnabled ?: cur.unlockGreetingEnabled,
                unlockGreetingText = unlockGreetingText ?: cur.unlockGreetingText,
                unlockGreetingCooldownMinutes = unlockGreetingCooldownMinutes ?: cur.unlockGreetingCooldownMinutes
            )
        }
        _uiState.update { it.copy(voiceSettings = nextSettings) }
        voiceCoordinator.updateSettings(nextSettings)

        // Synchronize wake-word detector dynamically if service is already running
        if ((nextSettings.backgroundAssistantEnabled || nextSettings.handsFreeEnabled) &&
            JarvisVoiceServiceBus.isRunning.value
        ) {
            if (nextSettings.wakeWordEnabled || nextSettings.handsFreeEnabled) {
                if (!voiceDiagnosticsStore.isPausedByUser()) {
                    runtime.wakeWordDetector.start()
                }
            } else {
                runtime.wakeWordDetector.stop()
            }
        }
        refreshPermissions()
    }

    fun startOrResumeBackgroundVoiceService() {
        refreshPermissions()
        val settings = voiceProviderRepository.snapshotSettings()
        if (!_uiState.value.permissions.microphoneGranted) {
            _uiState.update {
                it.copy(statusNotice = "Grant Microphone permission first before starting Background Voice Assistant.")
            }
            return
        }
        val next = voiceProviderRepository.updateVoiceSettings {
            it.copy(backgroundAssistantEnabled = true, handsFreeEnabled = true)
        }
        _uiState.update { it.copy(voiceSettings = next) }
        val statusMsg = if (next.wakeWordEnabled || next.handsFreeEnabled) {
            "Listening for \"${next.wakePhrase}\""
        } else {
            "Standby — tap Talk Now to speak"
        }
        val res = JarvisVoiceService.start(getApplication(), statusMsg)
        res.onFailure { err ->
            voiceDiagnosticsStore.updateServiceState(
                BackgroundVoiceServiceState.BLOCKED,
                pausedByUser = false,
                diagnosticEvent = err.message ?: "Unable to start foreground voice service."
            )
            _uiState.update {
                it.copy(statusNotice = "Could not start background voice service: ${err.message ?: "blocked by Android"}")
            }
        }
        refreshPermissions()
    }

    fun pauseBackgroundVoiceService() {
        JarvisVoiceService.pauseListening(getApplication())
        refreshPermissions()
    }

    fun stopBackgroundVoiceService() {
        val next = voiceProviderRepository.updateVoiceSettings {
            it.copy(backgroundAssistantEnabled = false, handsFreeEnabled = false)
        }
        _uiState.update { it.copy(voiceSettings = next) }
        JarvisVoiceService.stop(getApplication())
        refreshPermissions()
    }

    fun refreshVoiceDiagnostics() {
        refreshPermissions()
    }

    fun openBatteryOptimizationSettings() {
        PermissionStatusChecker.openBatteryOptimizationSettings(getApplication())
    }

    override fun onCleared() {
        activeTurnJob?.cancel()
        runtime.uiForegrounded.set(false)
        // Do NOT kill JarvisVoiceService or shared voiceCoordinator on ViewModel clear
        // when persistent Background Voice Assistant is active; only clean UI state safely.
        overlayController.hideAndDisable()
        super.onCleared()
    }
}
