package com.jarvis.assistant.ui.state

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jarvis.assistant.agents.AgentOrchestrator
import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.agents.AgentWorkspaceBridge
import com.jarvis.assistant.agents.ApprovalDecision
import com.jarvis.assistant.agents.ApprovalGate
import com.jarvis.assistant.agents.ToolSandbox
import com.jarvis.assistant.agents.WebResearchEngine
import com.jarvis.assistant.ai.ConversationEngine
import com.jarvis.assistant.ai.routing.ProviderRepository
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.automation.AccessibilityBridge
import com.jarvis.assistant.automation.AndroidDeviceAutomationBridge
import com.jarvis.assistant.automation.JarvisOverlayController
import com.jarvis.assistant.automation.NotificationAccessPolicy
import com.jarvis.assistant.automation.PermissionCatalog
import com.jarvis.assistant.automation.PermissionItemId
import com.jarvis.assistant.automation.ScreenCaptureConsentManager
import com.jarvis.assistant.automation.ScreenUnderstandingEngine
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.AgentRun
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ProviderKind
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.scheduling.NaturalLanguageReminderParser
import com.jarvis.assistant.scheduling.ParsedReminderSchedule
import com.jarvis.assistant.scheduling.ReminderParseOutcome
import com.jarvis.assistant.scheduling.ReminderScheduler
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.voice.VoiceSessionCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import java.util.UUID

class JarvisMainViewModel(application: Application) : AndroidViewModel(application) {

    private val keyVault = EncryptedKeyVault(application)
    private val providerRepository = ProviderRepository(application, keyVault)
    private val providerRouter = ProviderRouter(providerRepository)
    private val conversationEngine = ConversationEngine(providerRouter)

    private val persistenceRepo = AssistantPersistenceRepository(application)
    private val reminderScheduler = ReminderScheduler(application)

    private val agentRegistry = AgentRegistry(application)
    private val approvalGate = ApprovalGate()
    private val webResearchEngine = WebResearchEngine()

    private val workspaceBridge = object : AgentWorkspaceBridge {
        override fun saveNote(title: String, body: String): String {
            saveNote(existingId = null, title = title, body = body)
            return "Saved note '$title'."
        }

        override fun searchNotes(query: String): List<String> {
            val q = query.trim().lowercase()
            return _uiState.value.notes
                .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.body.lowercase().contains(q) }
                .map { "${it.title}: ${it.body}" }
        }

        override fun saveMemory(category: String, content: String): String {
            val result = runBlocking(Dispatchers.IO) {
                persistenceRepo.saveOrUpdateMemory(existingId = null, category = category, content = content)
            }
            return result.fold(
                onSuccess = { "Saved persistent memory entry under '${it.category}'." },
                onFailure = { err -> err.message ?: "Refused to save memory entry." }
            )
        }

        override fun createReminder(title: String, description: String, delayMinutes: Long): String {
            val triggerAt = System.currentTimeMillis() + (delayMinutes.coerceAtLeast(1L) * 60_000L)
            val tz = TimeZone.getDefault().id
            val entry = ReminderEntry(
                title = title.trim().ifEmpty { "Scheduled Reminder" },
                description = description.trim(),
                scheduledEpochMs = triggerAt,
                timezoneId = tz
            )
            val outcome = reminderScheduler.scheduleReminder(entry)
            runBlocking(Dispatchers.IO) {
                persistenceRepo.upsertReminder(outcome.reminder)
            }
            return "Scheduled '${outcome.reminder.title}' for ${
                NaturalLanguageReminderParser.formatForDisplay(triggerAt, tz)
            } (${outcome.userNotice})."
        }

        override fun createNaturalReminder(command: String, titleOverride: String?): String {
            return when (val parsed = NaturalLanguageReminderParser.parse(command, explicitTitleOverride = titleOverride)) {
                is ReminderParseOutcome.Failed -> "Could not parse reminder time: ${parsed.reason}"
                is ReminderParseOutcome.Parsed -> {
                    val s = parsed.schedule
                    val entry = ReminderEntry(
                        title = s.title,
                        description = s.description,
                        scheduledEpochMs = s.scheduledEpochMs,
                        timezoneId = s.timezoneId,
                        recurrenceRule = s.recurrenceRule,
                        recurrenceDayOfWeek = s.recurrenceDayOfWeek
                    )
                    val outcome = reminderScheduler.scheduleReminder(entry)
                    runBlocking(Dispatchers.IO) {
                        persistenceRepo.upsertReminder(outcome.reminder)
                    }
                    "Scheduled '${s.title}' for ${s.formattedDateTime}. ${outcome.userNotice}"
                }
            }
        }
    }

    private val notificationPolicy = NotificationAccessPolicy(application)
    private val screenUnderstandingEngine = ScreenUnderstandingEngine(
        context = application,
        providerRouter = providerRouter
    )
    private val deviceAutomationBridge = AndroidDeviceAutomationBridge(
        context = application,
        screenEngine = screenUnderstandingEngine,
        notificationPolicy = notificationPolicy
    )

    private var declinedOptionalPermissions: Set<String> = emptySet()

    private val overlayController = JarvisOverlayController(
        context = application,
        onPauseOrResumeRun = { runId -> pauseOrResumeRun(runId) },
        onCancelRun = { runId -> cancelRun(runId) }
    )

    private val toolSandbox = ToolSandbox(
        webResearch = webResearchEngine,
        approvalGate = approvalGate,
        workspaceBridge = workspaceBridge,
        deviceBridge = deviceAutomationBridge
    )

    private val agentOrchestrator = AgentOrchestrator(
        agentRegistry = agentRegistry,
        providerRouter = providerRouter,
        toolSandbox = toolSandbox,
        approvalGate = approvalGate,
        onHistoryRecorded = { entry ->
            viewModelScope.launch(Dispatchers.IO) {
                persistenceRepo.recordExecutionHistory(entry)
            }
        },
        onRunFinishedNotice = { finishedRun ->
            postAgentCompletionToActiveChat(finishedRun)
        }
    )

    private var activeTurnJob: Job? = null

    private val voiceCoordinator = VoiceSessionCoordinator(
        context = application,
        onUserUtterance = { spokenText ->
            submitUserTurn(rawInput = spokenText, viaVoice = true)
        },
        onStatusNotice = { notice ->
            _uiState.update { it.copy(statusNotice = notice) }
        },
        onBargeInRequested = {
            activeTurnJob?.cancel()
            activeTurnJob = null
        },
        onServiceStoppedExternally = {
            _uiState.update { state ->
                state.copy(
                    voiceSettings = state.voiceSettings.copy(handsFreeEnabled = false)
                )
            }
        }
    )

    private val _uiState = MutableStateFlow(initialState())
    val uiState: StateFlow<JarvisUiState> = _uiState.asStateFlow()

    init {
        refreshPermissions()
        hydratePersistentData()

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
            overlayController.state.collect {
                refreshPermissions()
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
            if (sweep.missedCount > 0) {
                _uiState.update {
                    it.copy(
                        statusNotice = "${sweep.missedCount} reminder(s) missed while inactive; inspect Assistant Data -> Reminders."
                    )
                }
            }
        }

        viewModelScope.launch {
            persistenceRepo.conversationsFlow.collect { savedConvs ->
                if (savedConvs.isNotEmpty()) {
                    _uiState.update { state ->
                        val activeExists = savedConvs.any { it.id == state.activeConversationId }
                        state.copy(
                            conversations = savedConvs,
                            activeConversationId = if (activeExists) state.activeConversationId else savedConvs.first().id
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
            persistenceRepo.executionHistoryFlow.collect { savedHistory ->
                _uiState.update { it.copy(executionHistory = savedHistory) }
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
                        "J.A.R.V.I.S. online. Persistent database, encrypted credentials, and independent agents ready."
                    } else {
                        "J.A.R.V.I.S. ready. Configure an online AI provider key in Settings -> AI & Routing to begin."
                    }
                )
            )
        )
    }

    private fun initialState(): JarvisUiState {
        val savedProviders = providerRepository.snapshot()
        val hasEnabledKey = savedProviders.any { it.enabled && it.keys.any { k -> k.enabled } }
        val initialConversation = createWelcomeConversation()
        return JarvisUiState(
            showOnboarding = !hasEnabledKey,
            conversations = listOf(initialConversation),
            activeConversationId = initialConversation.id,
            providers = savedProviders,
            agents = agentRegistry.snapshot(),
            permissions = PermissionStatusChecker.inspect(getApplication())
        )
    }

    fun refreshPermissions() {
        val snapshot = PermissionStatusChecker.inspect(
            context = getApplication(),
            overlayFeatureEnabled = overlayController.state.value.featureEnabled,
            declinedOptionalIds = declinedOptionalPermissions
        )
        _uiState.update { it.copy(permissions = snapshot) }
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

    fun setNotificationReaderEnabled(enabled: Boolean) {
        notificationPolicy.setReaderEnabled(enabled)
        refreshPermissions()
    }

    fun setNotificationPackageAllowed(packageName: String, allowed: Boolean) {
        notificationPolicy.setPackageAllowed(packageName, allowed)
        refreshPermissions()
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
        refreshPermissions()
    }

    fun clearDeclinedOptionalPermission(item: PermissionItemId) {
        declinedOptionalPermissions = PermissionCatalog.clearDeclined(declinedOptionalPermissions, item)
        refreshPermissions()
    }

    fun dismissOnboarding() {
        _uiState.update { it.copy(showOnboarding = false) }
    }

    fun reopenOnboarding() {
        _uiState.update { it.copy(showOnboarding = true, activeModal = ActiveModal.NONE) }
    }

    fun openModal(modal: ActiveModal) {
        if (modal == ActiveModal.SETTINGS_API || modal == ActiveModal.PERMISSION_WIZARD) {
            refreshPermissions()
        }
        _uiState.update { it.copy(activeModal = modal) }
    }

    fun closeModal() {
        _uiState.update { it.copy(activeModal = ActiveModal.NONE) }
    }

    fun toggleAgentDashboard() {
        _uiState.update { it.copy(agentDashboardExpanded = !it.agentDashboardExpanded) }
    }

    fun toggleExpandedRun(runId: String) {
        _uiState.update { state ->
            state.copy(expandedRunId = if (state.expandedRunId == runId) null else runId)
        }
    }

    fun updateComposerText(text: String) {
        _uiState.update { it.copy(composerText = text) }
    }

    fun submitComposerMessage() {
        val trimmed = _uiState.value.composerText.trim()
        if (trimmed.isEmpty()) return
        _uiState.update { it.copy(composerText = "") }
        submitUserTurn(rawInput = trimmed, viaVoice = false)
    }

    private fun submitUserTurn(rawInput: String, viaVoice: Boolean) {
        val trimmed = SecretRedactor.redact(rawInput.trim())
        if (trimmed.isEmpty()) return

        val stateSnapshot = _uiState.value
        val activeConv = stateSnapshot.activeConversation ?: return
        val userMsg = ChatMessage(sender = MessageSender.USER, content = trimmed, viaVoice = viaVoice)

        val updatedTitle = if (activeConv.messages.none { it.sender == MessageSender.USER }) {
            trimmed.take(36)
        } else {
            activeConv.title
        }

        // Direct natural-language reminder command handling (works via text & voice with ambiguity guard)
        if (NaturalLanguageReminderParser.isLikelyReminderCommand(trimmed)) {
            handleNaturalLanguageReminderTurn(
                rawCommand = trimmed,
                conversationId = activeConv.id,
                conversationTitle = updatedTitle,
                userMsg = userMsg,
                viaVoice = viaVoice
            )
            return
        }

        // Explicit user memory command ("Remember that ...") guarded against secrets
        if (trimmed.lowercase().startsWith("remember that ")) {
            val memoryFact = trimmed.substringAfter("that ").trim()
            viewModelScope.launch {
                val res = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    persistenceRepo.saveOrUpdateMemory(existingId = null, category = "User Memory", content = memoryFact)
                }
                val replyText = res.fold(
                    onSuccess = { "Saved to persistent memory: \"${it.content}\"." },
                    onFailure = { err -> err.message ?: "Refused to save credential in memory." }
                )
                val assistantMsg = ChatMessage(
                    sender = MessageSender.ASSISTANT,
                    content = replyText,
                    viaVoice = viaVoice
                )
                appendMessagesToConversation(activeConv.id, updatedTitle, listOf(userMsg, assistantMsg))
                if (viaVoice) {
                    voiceCoordinator.speakReply(replyText, wasVoiceTurn = true)
                }
            }
            return
        }

        if (!stateSnapshot.hasConfiguredProvider) {
            val noProviderMsg = ChatMessage(
                sender = MessageSender.SYSTEM,
                content = "No enabled AI provider key is configured. Open Settings -> AI & Routing to add an API key."
            )
            appendMessagesToConversation(activeConv.id, updatedTitle, listOf(userMsg, noProviderMsg))
            if (viaVoice) {
                voiceCoordinator.onTurnFailed(wasVoiceTurn = true)
            }
            return
        }

        // Check if user command targets a specialist agent task to run asynchronously
        val matchedAgent = agentRegistry.matchAgentForUserCommand(trimmed)
        if (matchedAgent != null) {
            val dispatch = agentOrchestrator.dispatchTask(matchedAgent.id, trimmed)
            val replyText = dispatch.fold(
                onSuccess = { run ->
                    _uiState.update { it.copy(agentDashboardExpanded = true) }
                    "Assigned to ${run.agentName} (${run.status.label}). Inspect progress in the Agent Activity panel while we continue chatting."
                },
                onFailure = { err ->
                    err.message ?: "Could not dispatch task."
                }
            )
            val ackMessage = ChatMessage(
                sender = MessageSender.ASSISTANT,
                content = replyText,
                viaVoice = viaVoice
            )
            appendMessagesToConversation(activeConv.id, updatedTitle, listOf(userMsg, ackMessage))
            if (viaVoice) {
                voiceCoordinator.speakReply(replyText, wasVoiceTurn = true)
            }
            return
        }

        // Cancel any previous in-flight turn safely (e.g. if user sent a rapid follow-up or interrupted)
        activeTurnJob?.cancel()

        val assistantPlaceholderId = UUID.randomUUID().toString()
        val streamingPlaceholder = ChatMessage(
            id = assistantPlaceholderId,
            sender = MessageSender.ASSISTANT,
            content = "Thinking...",
            viaVoice = viaVoice
        )
        appendMessagesToConversation(activeConv.id, updatedTitle, listOf(userMsg, streamingPlaceholder))

        val historySnapshot = (activeConv.messages + userMsg)
        val relevantMemories = persistenceRepo.retrieveRelevantMemories(trimmed, stateSnapshot.memories)
        voiceCoordinator.markThinking()

        activeTurnJob = viewModelScope.launch {
            try {
                when (
                    val result = conversationEngine.generateReply(
                        history = historySnapshot,
                        memories = relevantMemories,
                        viaVoice = viaVoice,
                        onPartialText = { partial ->
                            updateMessageContent(
                                conversationId = activeConv.id,
                                messageId = assistantPlaceholderId,
                                newContent = partial.ifBlank { "..." },
                                providerUsed = null,
                                modelUsed = null,
                                persist = false
                            )
                        }
                    )
                ) {
                    is ConversationEngine.TurnResult.Completed -> {
                        updateMessageContent(
                            conversationId = activeConv.id,
                            messageId = assistantPlaceholderId,
                            newContent = result.text,
                            providerUsed = result.providerName,
                            modelUsed = result.modelId,
                            persist = true
                        )
                        if (result.fallbackNotes.isNotEmpty()) {
                            _uiState.update {
                                it.copy(statusNotice = result.fallbackNotes.last())
                            }
                        }
                        voiceCoordinator.speakReply(result.text, wasVoiceTurn = viaVoice)
                    }

                    is ConversationEngine.TurnResult.Failed -> {
                        updateMessageContent(
                            conversationId = activeConv.id,
                            messageId = assistantPlaceholderId,
                            newContent = result.errorMessage,
                            providerUsed = null,
                            modelUsed = null,
                            forceSender = MessageSender.SYSTEM,
                            persist = true
                        )
                        voiceCoordinator.onTurnFailed(wasVoiceTurn = viaVoice)
                    }
                }
            } catch (_: CancellationException) {
                updateMessageContent(
                    conversationId = activeConv.id,
                    messageId = assistantPlaceholderId,
                    newContent = "[Interrupted]",
                    providerUsed = null,
                    modelUsed = null,
                    forceSender = MessageSender.SYSTEM,
                    persist = true
                )
            }
        }
    }

    private fun handleNaturalLanguageReminderTurn(
        rawCommand: String,
        conversationId: String,
        conversationTitle: String,
        userMsg: ChatMessage,
        viaVoice: Boolean
    ) {
        when (val parsed = NaturalLanguageReminderParser.parse(rawCommand)) {
            is ReminderParseOutcome.Failed -> {
                val msg = ChatMessage(
                    sender = MessageSender.ASSISTANT,
                    content = parsed.reason,
                    viaVoice = viaVoice,
                    providerUsed = "Reminder Parser"
                )
                appendMessagesToConversation(conversationId, conversationTitle, listOf(userMsg, msg))
                if (viaVoice) voiceCoordinator.speakReply(parsed.reason, wasVoiceTurn = true)
            }

            is ReminderParseOutcome.Parsed -> {
                val schedule = parsed.schedule
                if (schedule.isAmbiguous) {
                    _uiState.update { it.copy(pendingReminderConfirmation = schedule) }
                    val reply = "Interpreted reminder '${schedule.title}' for ${schedule.formattedDateTime}. " +
                        "${schedule.ambiguityReason} Please confirm or adjust the time before I schedule it."
                    val msg = ChatMessage(
                        sender = MessageSender.ASSISTANT,
                        content = reply,
                        viaVoice = viaVoice,
                        providerUsed = "Reminder Parser"
                    )
                    appendMessagesToConversation(conversationId, conversationTitle, listOf(userMsg, msg))
                    if (viaVoice) voiceCoordinator.speakReply(reply, wasVoiceTurn = true)
                } else {
                    viewModelScope.launch {
                        val outcome = commitParsedReminder(schedule)
                        val reply = "Reminder scheduled: '${schedule.title}' on ${schedule.formattedDateTime}. ${outcome.userNotice}"
                        val msg = ChatMessage(
                            sender = MessageSender.ASSISTANT,
                            content = reply,
                            viaVoice = viaVoice,
                            providerUsed = "Reminder Scheduler"
                        )
                        appendMessagesToConversation(conversationId, conversationTitle, listOf(userMsg, msg))
                        if (viaVoice) voiceCoordinator.speakReply(reply, wasVoiceTurn = true)
                    }
                }
            }
        }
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

    fun confirmPendingReminder(overrideTitle: String? = null, overrideHour24: Int? = null, overrideMinute: Int? = null) {
        val pending = _uiState.value.pendingReminderConfirmation ?: return
        _uiState.update { it.copy(pendingReminderConfirmation = null) }

        val zone = runCatching { ZoneId.of(pending.timezoneId) }.getOrDefault(ZoneId.systemDefault())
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

    private fun updateMessageContent(
        conversationId: String,
        messageId: String,
        newContent: String,
        providerUsed: String?,
        modelUsed: String?,
        forceSender: MessageSender? = null,
        persist: Boolean
    ) {
        var resolvedSender = forceSender ?: MessageSender.ASSISTANT
        var resolvedProvider = providerUsed
        var resolvedModel = modelUsed

        _uiState.update { current ->
            val updatedConversations = current.conversations.map { conv ->
                if (conv.id == conversationId) {
                    conv.copy(
                        messages = conv.messages.map { msg ->
                            if (msg.id == messageId) {
                                resolvedSender = forceSender ?: msg.sender
                                resolvedProvider = providerUsed ?: msg.providerUsed
                                resolvedModel = modelUsed ?: msg.modelUsed
                                msg.copy(
                                    sender = resolvedSender,
                                    content = newContent,
                                    providerUsed = resolvedProvider,
                                    modelUsed = resolvedModel
                                )
                            } else {
                                msg
                            }
                        },
                        updatedAtMs = System.currentTimeMillis()
                    )
                } else {
                    conv
                }
            }
            current.copy(conversations = updatedConversations)
        }

        if (persist) {
            viewModelScope.launch(Dispatchers.IO) {
                persistenceRepo.updateMessage(
                    messageId = messageId,
                    sender = resolvedSender,
                    content = newContent,
                    providerUsed = resolvedProvider,
                    modelUsed = resolvedModel
                )
            }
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
        voiceCoordinator.interruptCurrentTurn()
    }

    fun clearStatusNotice() {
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
        omniRouteFallback: Boolean = true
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
            capabilities = capabilities,
            priority = priority,
            apiKeyInput = apiKeyInput,
            apiKeyLabel = apiKeyLabel,
            omniRouteFallback = omniRouteFallback
        )
        _uiState.update { it.copy(showOnboarding = false) }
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

    private fun postAgentCompletionToActiveChat(run: AgentRun) {
        val conv = _uiState.value.activeConversation ?: return
        val content = when (run.status) {
            AgentRunStatus.COMPLETED ->
                "[${run.agentName} Completed — ${run.taskTitle}]\n${run.outputSummary.orEmpty()}"
            AgentRunStatus.FAILED ->
                "[${run.agentName} Failed — ${run.taskTitle}]\n${run.errorMessage ?: "Task failed."}"
            else -> return
        }
        val msg = ChatMessage(
            sender = MessageSender.ASSISTANT,
            content = content,
            providerUsed = run.agentName
        )
        appendMessagesToConversation(conv.id, conv.title, listOf(msg))
    }

    // ---- Memory, Notes & Reminders CRUD (Room-Backed)

    fun saveMemory(existingId: String?, category: String, content: String) {
        viewModelScope.launch {
            val res = kotlinx.coroutines.withContext(Dispatchers.IO) {
                persistenceRepo.saveOrUpdateMemory(existingId = existingId, category = category, content = content)
            }
            res.onFailure { err ->
                _uiState.update {
                    it.copy(statusNotice = err.message ?: "Refused to store sensitive credential in memory.")
                }
            }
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
        val tz = TimeZone.getDefault().id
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

    // ---- Voice Settings

    fun updateVoiceSettings(
        handsFree: Boolean? = null,
        wakePhrase: String? = null,
        bargeIn: Boolean? = null,
        autoListen: Boolean? = null,
        quietMode: Boolean? = null,
        speechRate: Float? = null
    ) {
        var nextSettings = _uiState.value.voiceSettings
        _uiState.update { state ->
            val cur = state.voiceSettings
            nextSettings = cur.copy(
                handsFreeEnabled = handsFree ?: cur.handsFreeEnabled,
                wakePhrase = wakePhrase ?: cur.wakePhrase,
                bargeInEnabled = bargeIn ?: cur.bargeInEnabled,
                autoListenAfterReply = autoListen ?: cur.autoListenAfterReply,
                quietMode = quietMode ?: cur.quietMode,
                speechRate = speechRate?.coerceIn(0.6f, 2.0f) ?: cur.speechRate
            )
            state.copy(voiceSettings = nextSettings)
        }
        voiceCoordinator.updateSettings(nextSettings)
    }

    override fun onCleared() {
        activeTurnJob?.cancel()
        overlayController.hideAndDisable()
        agentOrchestrator.release()
        voiceCoordinator.release()
        super.onCleared()
    }
}
