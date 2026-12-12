package com.jarvis.assistant.runtime

import android.content.Context
import android.content.Intent
import com.jarvis.assistant.agents.AgentOrchestrator
import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.agents.AgentWorkspaceBridge
import com.jarvis.assistant.agents.ApprovalDecision
import com.jarvis.assistant.agents.ApprovalGate
import com.jarvis.assistant.agents.ChatToolExecutor
import com.jarvis.assistant.agents.DeepResearchEngine
import com.jarvis.assistant.agents.DeepResearchResult
import com.jarvis.assistant.agents.JarvisAgentEngine
import com.jarvis.assistant.agents.ToolSandbox
import com.jarvis.assistant.agents.WebResearchEngine
import com.jarvis.assistant.ai.ConversationEngine
import com.jarvis.assistant.ai.ImageGenerationClient
import com.jarvis.assistant.ai.JarvisCapabilitySnapshot
import com.jarvis.assistant.ai.JarvisSystemProfile
import com.jarvis.assistant.ai.routing.ProviderRepository
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.automation.AccessibilityBridge
import com.jarvis.assistant.automation.AndroidDeviceAutomationBridge
import com.jarvis.assistant.automation.ContinuousAwarenessPolicy
import com.jarvis.assistant.automation.JarvisOverlayController
import com.jarvis.assistant.automation.NotificationAccessPolicy
import com.jarvis.assistant.automation.NotificationBridge
import com.jarvis.assistant.automation.ScreenCaptureConsentManager
import com.jarvis.assistant.automation.ScreenUnderstandingEngine
import com.jarvis.assistant.automation.WhatsAppAwarenessEngine
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.AgentRun
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.BackgroundVoiceServiceState
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.ChatAttachment
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.MemoryCategory
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.NoteEntry
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.domain.model.ResearchActivitySummary
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.TaskCategory
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.domain.model.WakeWordEngineState
import com.jarvis.assistant.knowledge.AutomaticKnowledgeCaptureEngine
import com.jarvis.assistant.media.MediaAttachmentProcessor
import com.jarvis.assistant.planning.TaskPlanningEngine
import com.jarvis.assistant.research.SearchSettingsRepository
import com.jarvis.assistant.scheduling.AutonomousTaskCoordinator
import com.jarvis.assistant.scheduling.AutonomousTaskScheduler
import com.jarvis.assistant.scheduling.NaturalLanguageReminderParser
import com.jarvis.assistant.scheduling.NetworkConnectivityMonitor
import com.jarvis.assistant.scheduling.ParsedReminderSchedule
import com.jarvis.assistant.scheduling.ReminderNotificationHelper
import com.jarvis.assistant.scheduling.ReminderParseOutcome
import com.jarvis.assistant.scheduling.ReminderScheduler
import com.jarvis.assistant.scheduling.TimerScheduler
import com.jarvis.assistant.security.EncryptedKeyVault
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.time.IstTime
import com.jarvis.assistant.ui.state.ActiveModal
import com.jarvis.assistant.ui.state.PermissionStatusChecker
import com.jarvis.assistant.voice.JarvisVoiceService
import com.jarvis.assistant.voice.JarvisVoiceServiceBus
import com.jarvis.assistant.voice.OnDeviceWakeWordDetector
import com.jarvis.assistant.voice.UnlockGreetingManager
import com.jarvis.assistant.voice.UnlockGreetingOutcome
import com.jarvis.assistant.voice.VoiceRuntimeDiagnosticsStore
import com.jarvis.assistant.voice.VoiceSessionCoordinator
import com.jarvis.assistant.voice.provider.VoiceProviderManager
import com.jarvis.assistant.voice.provider.VoiceProviderRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Application-scoped headless runtime shared cleanly between `MainActivity`/`JarvisMainViewModel`,
 * `JarvisVoiceService`, `UnlockGreetingReceiver`, and `BootReceiver`.
 *
 * Ensures voice commands triggered while J.A.R.V.I.S. UI is closed or backgrounded execute the
 * exact same `ConversationEngine`, `ProviderRouter`, `JarvisAgentEngine`, `ApprovalGate`, and
 * Room v6 persistence without duplicating state or bypassing safety gates.
 */
class JarvisRuntimeContainer private constructor(
    context: Context
) {
    val appContext: Context = context.applicationContext
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val keyVault = EncryptedKeyVault(appContext)
    val providerRepository = ProviderRepository(appContext, keyVault)
    val providerRouter = ProviderRouter(providerRepository)
    val searchSettings = SearchSettingsRepository(appContext, keyVault)
    val voiceProviderRepository = VoiceProviderRepository(appContext, keyVault)
    val voiceProviderManager = VoiceProviderManager.buildDefault(appContext, voiceProviderRepository)

    val persistenceRepo = AssistantPersistenceRepository(appContext)
    val reminderScheduler = ReminderScheduler(appContext)
    val timerScheduler = TimerScheduler(appContext)
    val taskScheduler = AutonomousTaskScheduler(appContext)
    val networkMonitor = NetworkConnectivityMonitor(appContext)
    val taskCoordinator = AutonomousTaskCoordinator.shared(appContext)

    val agentRegistry = AgentRegistry(appContext)
    val approvalGate = ApprovalGate()
    val webResearchEngine = WebResearchEngine(searchSettings = searchSettings)
    val deepResearchEngine = DeepResearchEngine(webResearchEngine)
    val mediaProcessor = MediaAttachmentProcessor(appContext)
    val imageGenClient = ImageGenerationClient(appContext, providerRouter)
    val latestLiveCameraFrame = AtomicReference<String?>(null)

    val notificationPolicy = NotificationAccessPolicy(appContext)
    val awarenessPolicy = ContinuousAwarenessPolicy(appContext)
    val knowledgeCaptureEngine = AutomaticKnowledgeCaptureEngine(persistenceRepo)
    val voiceDiagnosticsStore = VoiceRuntimeDiagnosticsStore(appContext)

    private val _conversations = MutableStateFlow<List<ChatConversation>>(emptyList())
    val conversations: StateFlow<List<ChatConversation>> = _conversations.asStateFlow()

    private val _activeConversationId = MutableStateFlow("")
    val activeConversationId: StateFlow<String> = _activeConversationId.asStateFlow()

    private val _memories = MutableStateFlow<List<MemoryEntry>>(emptyList())
    val memories: StateFlow<List<MemoryEntry>> = _memories.asStateFlow()

    private val _notes = MutableStateFlow<List<NoteEntry>>(emptyList())
    val notes: StateFlow<List<NoteEntry>> = _notes.asStateFlow()

    private val _timers = MutableStateFlow<List<TimerEntry>>(emptyList())
    val timers: StateFlow<List<TimerEntry>> = _timers.asStateFlow()

    private val _reminders = MutableStateFlow<List<ReminderEntry>>(emptyList())
    val reminders: StateFlow<List<ReminderEntry>> = _reminders.asStateFlow()

    private val _capturedKnowledge = MutableStateFlow<List<CapturedKnowledgeItem>>(emptyList())
    val capturedKnowledge: StateFlow<List<CapturedKnowledgeItem>> = _capturedKnowledge.asStateFlow()

    private val _statusNotice = MutableStateFlow<String?>(null)
    val statusNotice: StateFlow<String?> = _statusNotice.asStateFlow()

    private val _isOnline = MutableStateFlow(networkMonitor.isOnline())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _activeResearchSummary = MutableStateFlow<ResearchActivitySummary?>(null)
    val activeResearchSummary: StateFlow<ResearchActivitySummary?> = _activeResearchSummary.asStateFlow()

    private val _activeImageGenPrompt = MutableStateFlow<String?>(null)
    val activeImageGenPrompt: StateFlow<String?> = _activeImageGenPrompt.asStateFlow()

    private val _pendingReminderConfirmation = MutableStateFlow<ParsedReminderSchedule?>(null)
    val pendingReminderConfirmation: StateFlow<ParsedReminderSchedule?> = _pendingReminderConfirmation.asStateFlow()

    private val _streamingDrafts = MutableStateFlow<Map<String, String>>(emptyMap())
    val streamingDrafts: StateFlow<Map<String, String>> = _streamingDrafts.asStateFlow()

    private val _agentDashboardExpandRequests = MutableStateFlow(0)
    val agentDashboardExpandRequests: StateFlow<Int> = _agentDashboardExpandRequests.asStateFlow()

    private val _activeModalHint = MutableStateFlow(ActiveModal.NONE)
    val uiForegrounded = AtomicBoolean(false)

    @Volatile
    private var declinedOptionalPermissions: Set<String> = emptySet()
    private var activeTurnJob: Job? = null

    val whatsAppAwarenessEngine = WhatsAppAwarenessEngine(
        context = appContext,
        repository = persistenceRepo,
        notifier = { sender, body, autoReplied ->
            ReminderNotificationHelper.showWhatsAppAwarenessNotification(
                context = appContext,
                senderOrGroup = sender,
                summary = body,
                autoReplied = autoReplied
            )
            emitStatusNotice(
                if (autoReplied) "WhatsApp auto-replied to $sender" else "WhatsApp follow-up saved from $sender"
            )
        }
    )

    val screenUnderstandingEngine = ScreenUnderstandingEngine(
        context = appContext,
        providerRouter = providerRouter
    )

    val deviceAutomationBridge = AndroidDeviceAutomationBridge(
        context = appContext,
        screenEngine = screenUnderstandingEngine,
        notificationPolicy = notificationPolicy
    )

    val overlayController: JarvisOverlayController by lazy {
        JarvisOverlayController(
            context = appContext,
            onPauseOrResumeRun = { runId -> agentOrchestrator.pauseOrResume(runId) },
            onCancelRun = { runId -> agentOrchestrator.cancel(runId) }
        )
    }

    val workspaceBridge: AgentWorkspaceBridge = object : AgentWorkspaceBridge {
        override fun saveNote(title: String, body: String): String {
            runtimeScope.launch(Dispatchers.IO) {
                persistenceRepo.saveNote(existingId = null, title = title, body = body)
            }
            return "Saved note '$title'."
        }

        override fun searchNotes(query: String): List<String> {
            val q = query.trim().lowercase()
            return _notes.value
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
            val tz = IstTime.ZONE_ID_STRING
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

        override fun saveKnowledgeFinding(
            title: String,
            summary: String,
            topic: String,
            sourceApp: String,
            sourceUrl: String
        ): String {
            val saved = runBlocking(Dispatchers.IO) {
                knowledgeCaptureEngine.captureStructuredFinding(
                    title = title,
                    summary = summary,
                    topic = topic,
                    sourceType = KnowledgeSourceType.AGENT_NOTE,
                    sourceApp = sourceApp,
                    sourceUrl = sourceUrl,
                    verificationStatus = if (sourceUrl.isNotBlank()) VerificationStatus.VERIFIED_SOURCE else VerificationStatus.SCREEN_OBSERVED,
                    alsoSyncToNotes = true
                )
            }
            return if (saved != null) {
                "Captured structured finding '${saved.title}' under '${saved.topic}'."
            } else {
                "Finding skipped (insufficient or restricted content)."
            }
        }

        override fun findCrossAppKnowledge(query: String): List<String> {
            val q = query.trim().lowercase()
            return _capturedKnowledge.value
                .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.topic.lowercase().contains(q) || it.summary.lowercase().contains(q) }
                .take(10)
                .map { "[${it.sourceApp} • ${it.topic}] ${it.title}: ${it.summary.take(180)}" }
        }

        override fun createTimer(label: String, durationSeconds: Long): String {
            return createAndScheduleTimerSync(label, durationSeconds)
        }

        override fun listActiveTimers(): String {
            val active = _timers.value.filter { !it.completed && !it.cancelled }
            return if (active.isEmpty()) {
                "No active countdown timers."
            } else {
                val now = System.currentTimeMillis()
                active.joinToString("\n") { timer ->
                    val remSec = ((timer.targetEpochMs - now) / 1000L).coerceAtLeast(0L)
                    "- ${timer.label}: ${formatDurationShort(remSec)} remaining (${timer.statusNote})"
                }
            }
        }

        override suspend fun runDeepResearch(query: String, deep: Boolean): DeepResearchResult? {
            return deepResearchEngine.executeResearch(query, deepMode = deep)
        }

        override suspend fun generateImageArtifact(
            prompt: String,
            aspectRatio: String
        ): ImageGenerationClient.GenerationOutcome? {
            return imageGenClient.generateImage(prompt, aspectRatio)
        }

        override suspend fun scheduleBackgroundTask(
            title: String,
            goal: String,
            agentNameOrId: String?,
            delayMinutes: Long
        ): String {
            val cleanGoal = SecretRedactor.redact(goal.trim())
            if (cleanGoal.isEmpty()) {
                return "Background task goal cannot be blank."
            }
            val existing = withContext(Dispatchers.IO) {
                persistenceRepo.findActiveDuplicateScheduledTask(cleanGoal)
            }
            if (existing != null) {
                taskScheduler.enqueueUniqueSweepWorker(existing.id)
                return "An active background task already exists for this goal: '${existing.title}' (${existing.status.label})."
            }

            val now = System.currentTimeMillis()
            val plannedOutcome = TaskPlanningEngine.planFromNaturalLanguage(cleanGoal, agentRegistry, now)
            val baseTask = plannedOutcome.tasks.firstOrNull()
            val requestedAgent = agentNameOrId?.takeIf { it.isNotBlank() }?.let { query ->
                agentRegistry.snapshot().firstOrNull {
                    it.id.equals(query, ignoreCase = true) ||
                        it.name.equals(query, ignoreCase = true) ||
                        it.name.contains(query, ignoreCase = true)
                }
            }
            val startAt = if (delayMinutes > 0L) now + (delayMinutes * 60_000L) else now + 1_000L
            val initialStatus = if (delayMinutes > 0L) AutonomousTaskStatus.SCHEDULED else AutonomousTaskStatus.PENDING
            val newTask = if (baseTask != null) {
                baseTask.copy(
                    title = title.trim().ifBlank { baseTask.title }.take(68),
                    goalPrompt = cleanGoal,
                    assignedAgentId = requestedAgent?.id ?: baseTask.assignedAgentId,
                    assignedAgentName = requestedAgent?.name ?: baseTask.assignedAgentName,
                    scheduledStartMs = startAt,
                    status = initialStatus,
                    updatedAtMs = now
                )
            } else {
                val fallbackAgent = requestedAgent ?: agentRegistry.findById(AgentRegistry.ID_RESEARCH)
                ScheduledTask(
                    title = title.trim().ifBlank { cleanGoal.take(64) },
                    description = cleanGoal,
                    goalPrompt = cleanGoal,
                    assignedAgentId = fallbackAgent?.id ?: AgentRegistry.ID_RESEARCH,
                    assignedAgentName = fallbackAgent?.name ?: "Research Agent",
                    category = TaskCategory.WEB_RESEARCH,
                    scheduledStartMs = startAt,
                    status = initialStatus,
                    timezoneId = IstTime.ZONE_ID_STRING,
                    createdAtMs = now,
                    updatedAtMs = now
                )
            }

            withContext(Dispatchers.IO) {
                persistenceRepo.upsertScheduledTask(newTask)
                taskScheduler.scheduleTask(newTask, now)
                if (delayMinutes == 0L) {
                    taskScheduler.enqueueUniqueSweepWorker(newTask.id)
                }
            }
            taskCoordinator.triggerImmediateSweep(newTask.id)
            return "Queued persistent background task '${newTask.title}' (${newTask.assignedAgentName}). It will continue safely in WorkManager even if you close JARVIS or switch apps, and deliver results here upon completion."
        }
    }

    val toolSandbox = ToolSandbox(
        webResearch = webResearchEngine,
        approvalGate = approvalGate,
        workspaceBridge = workspaceBridge,
        deviceBridge = deviceAutomationBridge
    )

    val agentOrchestrator: AgentOrchestrator by lazy {
        AgentOrchestrator(
            agentRegistry = agentRegistry,
            providerRouter = providerRouter,
            toolSandbox = toolSandbox,
            approvalGate = approvalGate,
            onHistoryRecorded = { entry ->
                runtimeScope.launch(Dispatchers.IO) {
                    persistenceRepo.recordExecutionHistory(entry)
                }
            },
            onRunFinishedNotice = { finishedRun ->
                postAgentCompletionToActiveChat(finishedRun)
            },
            onCaptureKnowledge = { doneRun ->
                val summary = doneRun.outputSummary.orEmpty()
                if (summary.length >= 40) {
                    knowledgeCaptureEngine.captureStructuredFinding(
                        title = doneRun.taskTitle,
                        summary = summary.take(1_200),
                        topic = AutomaticKnowledgeCaptureEngine.inferTopicFromText("${doneRun.taskTitle} $summary"),
                        sourceType = KnowledgeSourceType.WEB_ARTICLE,
                        sourceApp = doneRun.agentName,
                        linkedTaskId = doneRun.id,
                        linkedTaskTitle = doneRun.taskTitle,
                        verificationStatus = VerificationStatus.VERIFIED_SOURCE,
                        confidenceScore = 0.8f,
                        alsoSyncToNotes = false
                    )
                }
            }
        )
    }

    val agentEngine: JarvisAgentEngine by lazy {
        JarvisAgentEngine(
            providerRouter = providerRouter,
            platformOps = deviceAutomationBridge.platformOps,
            approvalGate = approvalGate,
            persistenceRepo = persistenceRepo,
            overlayController = overlayController,
            onApprovalStateChanged = { req ->
                if (req != null && !uiForegrounded.get()) {
                    ReminderNotificationHelper.showPendingApprovalNotification(appContext, req)
                } else if (req == null) {
                    ReminderNotificationHelper.cancelPendingApprovalNotification(appContext)
                }
            }
        )
    }

    val chatToolExecutor: ChatToolExecutor by lazy {
        ChatToolExecutor(
            deepResearchEngine = deepResearchEngine,
            webResearch = webResearchEngine,
            workspaceBridge = workspaceBridge,
            deviceBridge = deviceAutomationBridge,
            approvalGate = approvalGate,
            agentRegistry = agentRegistry,
            agentOrchestrator = agentOrchestrator,
            imageGenClient = imageGenClient,
            jarvisAgentEngine = agentEngine,
            onApprovalStateChanged = { req ->
                if (req != null && !uiForegrounded.get()) {
                    ReminderNotificationHelper.showPendingApprovalNotification(appContext, req)
                } else if (req == null) {
                    ReminderNotificationHelper.cancelPendingApprovalNotification(appContext)
                }
            }
        )
    }

    val conversationEngine: ConversationEngine by lazy {
        ConversationEngine(
            router = providerRouter,
            deepResearchEngine = deepResearchEngine,
            chatToolExecutor = chatToolExecutor,
            capabilitySnapshotProvider = { buildCapabilitySnapshot() }
        )
    }

    val wakeWordDetector: OnDeviceWakeWordDetector by lazy {
        OnDeviceWakeWordDetector(
            context = appContext,
            diagnosticsStore = voiceDiagnosticsStore,
            wakePhraseProvider = { voiceProviderRepository.snapshotSettings().wakePhrase },
            languageTagProvider = { voiceProviderRepository.snapshotSettings().languageTag },
            isAssistantSpeaking = {
                voiceCoordinator.phase.value == com.jarvis.assistant.domain.model.AssistantPhase.SPEAKING
            },
            onWakeDetected = { extractedCommand ->
                handleWakeWordTriggered(extractedCommand)
            },
            onAudioLevel = { lvl ->
                // Exposed cleanly via VoiceSessionCoordinator / wake level when needed
                if (voiceCoordinator.phase.value == com.jarvis.assistant.domain.model.AssistantPhase.IDLE) {
                    _backgroundAudioLevel.value = lvl
                }
            },
            onEngineStatusChanged = { state, detail ->
                if (JarvisVoiceServiceBus.isRunning.value &&
                    voiceCoordinator.phase.value == com.jarvis.assistant.domain.model.AssistantPhase.IDLE
                ) {
                    val notificationText = when (state) {
                        WakeWordEngineState.PAUSED_BY_USER -> "Listening paused — tap Resume or Talk Now"
                        WakeWordEngineState.PAUSED_MIC_CONTENTION -> detail
                        WakeWordEngineState.SCREEN_OFF_RESTRICTED -> "Standby — screen-off mic restricted by Android"
                        WakeWordEngineState.UNAVAILABLE -> "Standby — wake detector unavailable (tap Talk Now)"
                        WakeWordEngineState.ACTIVE_OFFLINE_VERIFIER,
                        WakeWordEngineState.ACTIVE_LOCAL_VAD_FALLBACK ->
                            "Listening for \"${voiceProviderRepository.snapshotSettings().wakePhrase}\""
                        WakeWordEngineState.INACTIVE -> "Background voice inactive"
                    }
                    JarvisVoiceService.updateStatus(appContext, notificationText)
                }
            }
        )
    }

    private val _backgroundAudioLevel = MutableStateFlow(0f)
    val backgroundAudioLevel: StateFlow<Float> = _backgroundAudioLevel.asStateFlow()

    val unlockGreetingManager: UnlockGreetingManager by lazy {
        UnlockGreetingManager(
            context = appContext,
            diagnosticsStore = voiceDiagnosticsStore,
            settingsProvider = { voiceProviderRepository.snapshotSettings() },
            onPauseWakeWordForSpeech = { paused ->
                if (isWakeWordDetectorActiveInService()) {
                    wakeWordDetector.setTemporarilyPausedForTurnOrTts(paused)
                }
            }
        )
    }

    val voiceCoordinator: VoiceSessionCoordinator by lazy {
        VoiceSessionCoordinator(
            context = appContext,
            onUserUtterance = { spokenText ->
                voiceDiagnosticsStore.recordListeningSession("Recognized voice command: ${spokenText.take(64)}")
                submitUserTurn(rawInput = spokenText, viaVoice = true)
            },
            onStatusNotice = { notice ->
                if (!notice.isNullOrBlank()) {
                    emitStatusNotice(notice)
                }
            },
            onBargeInRequested = {
                activeTurnJob?.cancel()
                activeTurnJob = null
            },
            onServiceStoppedExternally = {
                val next = voiceProviderRepository.updateVoiceSettings {
                    it.copy(handsFreeEnabled = false, backgroundAssistantEnabled = false)
                }
                voiceDiagnosticsStore.updateServiceState(
                    BackgroundVoiceServiceState.STOPPED,
                    pausedByUser = false,
                    diagnosticEvent = "Background voice assistant stopped."
                )
                wakeWordDetector.stop()
                emitStatusNotice(null)
                _voiceSettingsMirror.value = next
            },
            voiceProviderManager = voiceProviderManager,
            onRealtimeUserTranscript = { spoken ->
                runtimeScope.launch(Dispatchers.IO) {
                    val conv = ensureActiveConversationExists()
                    val clean = SecretRedactor.redact(spoken.trim())
                    if (clean.isNotEmpty()) {
                        val msg = ChatMessage(sender = MessageSender.USER, content = clean, viaVoice = true)
                        persistenceRepo.appendMessages(conv.id, conv.title, listOf(msg), System.currentTimeMillis())
                    }
                }
            },
            onRealtimeAssistantReply = { reply, providerName ->
                runtimeScope.launch(Dispatchers.IO) {
                    val conv = ensureActiveConversationExists()
                    val clean = SecretRedactor.redact(reply.trim())
                    if (clean.isNotEmpty()) {
                        val msg = ChatMessage(
                            sender = MessageSender.ASSISTANT,
                            content = clean,
                            viaVoice = true,
                            providerUsed = providerName
                        )
                        persistenceRepo.appendMessages(conv.id, conv.title, listOf(msg), System.currentTimeMillis())
                    }
                }
            },
            systemInstructionsProvider = {
                val snap = buildCapabilitySnapshot()
                val relevant = persistenceRepo.retrieveRelevantMemories("voice", _memories.value)
                JarvisSystemProfile.buildDynamicSystemPrompt(
                    snapshot = snap,
                    memories = relevant,
                    viaVoice = true,
                    liveVisionMode = _activeModalHint.value == ActiveModal.LIVE_VISION_VOICE
                )
            },
            isNetworkOnline = { networkMonitor.isOnline() },
            externalWakeWordActiveProvider = { isWakeWordDetectorActiveInService() },
            onPauseExternalWakeWord = { paused ->
                if (isWakeWordDetectorActiveInService()) {
                    wakeWordDetector.setTemporarilyPausedForTurnOrTts(paused)
                }
            }
        )
    }

    private val _voiceSettingsMirror = MutableStateFlow(voiceProviderRepository.snapshotSettings())

    init {
        voiceDiagnosticsStore.refreshEnvironment(offlineSpeechAvailable = wakeWordDetector.isOfflineRecognitionAvailable())

        networkMonitor.registerReconnectionListener { online ->
            _isOnline.value = online
            if (online) {
                taskScheduler.enqueueUniqueSweepWorker()
                taskCoordinator.triggerImmediateSweep()
            }
        }

        runtimeScope.launch(Dispatchers.IO) {
            hydrateInitialConversations()
        }

        runtimeScope.launch {
            persistenceRepo.conversationsFlow.collect { list ->
                if (list.isNotEmpty()) {
                    _conversations.value = list
                    val active = _activeConversationId.value
                    if (active.isBlank() || list.none { it.id == active }) {
                        _activeConversationId.value = list.first().id
                    }
                }
            }
        }
        runtimeScope.launch {
            persistenceRepo.memoriesFlow.collect { _memories.value = it }
        }
        runtimeScope.launch {
            persistenceRepo.notesFlow.collect { _notes.value = it }
        }
        runtimeScope.launch {
            persistenceRepo.timersFlow.collect { _timers.value = it }
        }
        runtimeScope.launch {
            persistenceRepo.remindersFlow.collect { _reminders.value = it }
        }
        runtimeScope.launch {
            persistenceRepo.capturedKnowledgeFlow.collect { _capturedKnowledge.value = it }
        }
        runtimeScope.launch {
            voiceProviderRepository.voiceSettings.collect { next ->
                _voiceSettingsMirror.value = next
                voiceCoordinator.updateSettings(next)
            }
        }
        runtimeScope.launch {
            approvalGate.currentPending.collect { req ->
                if (req != null && !uiForegrounded.get()) {
                    ReminderNotificationHelper.showPendingApprovalNotification(appContext, req)
                } else if (req == null) {
                    ReminderNotificationHelper.cancelPendingApprovalNotification(appContext)
                }
            }
        }
        runtimeScope.launch(Dispatchers.IO) {
            AccessibilityBridge.observationEvents.collect { event ->
                if (awarenessPolicy.isPackageAuthorized(event.packageName, appContext.packageName)) {
                    knowledgeCaptureEngine.captureFromScreenObservation(event)
                }
            }
        }
        runtimeScope.launch(Dispatchers.IO) {
            NotificationBridge.recentItems.collect { items ->
                if (notificationPolicy.isReaderEnabled()) {
                    val ownPkg = appContext.packageName
                    items.take(4).forEach { notif ->
                        whatsAppAwarenessEngine.processNotification(notif, ownPackageName = ownPkg)
                    }
                }
            }
        }
    }

    fun isWakeWordDetectorActiveInService(): Boolean {
        val settings = voiceProviderRepository.snapshotSettings()
        return JarvisVoiceServiceBus.isRunning.value &&
            (settings.wakeWordEnabled || settings.handsFreeEnabled) &&
            !voiceDiagnosticsStore.isPausedByUser()
    }

    private fun handleWakeWordTriggered(extractedCommand: String) {
        runtimeScope.launch {
            if (extractedCommand.isNotBlank()) {
                voiceDiagnosticsStore.recordListeningSession("Wake command: ${extractedCommand.take(64)}")
                submitUserTurn(rawInput = extractedCommand, viaVoice = true)
            } else {
                voiceDiagnosticsStore.recordListeningSession("Wake phrase detected — capturing voice command.")
                voiceCoordinator.beginCommandCaptureAfterWakePhrase()
            }
        }
    }

    fun handleUserPresentUnlock(source: String = "USER_PRESENT") {
        runtimeScope.launch {
            unlockGreetingManager.handleUnlockEvent(source)
        }
    }

    fun setActiveConversationId(conversationId: String) {
        _activeConversationId.value = conversationId
    }

    fun setUiActiveModalHint(modal: ActiveModal) {
        _activeModalHint.value = modal
    }

    fun setDeclinedOptionalPermissions(declined: Set<String>) {
        declinedOptionalPermissions = declined
    }

    fun emitStatusNotice(notice: String?) {
        _statusNotice.value = notice
    }

    fun clearPendingReminderConfirmation() {
        _pendingReminderConfirmation.value = null
    }

    fun startNewWelcomeConversationSync(): ChatConversation {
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

    private suspend fun hydrateInitialConversations() {
        val existing = persistenceRepo.loadConversations()
        if (existing.isEmpty()) {
            val welcome = startNewWelcomeConversationSync()
            persistenceRepo.createConversation(welcome)
            _conversations.value = listOf(welcome)
            _activeConversationId.value = welcome.id
        } else {
            _conversations.value = existing
            if (_activeConversationId.value.isBlank() || existing.none { it.id == _activeConversationId.value }) {
                _activeConversationId.value = existing.first().id
            }
        }
    }

    private suspend fun ensureActiveConversationExists(): ChatConversation {
        val activeId = _activeConversationId.value
        _conversations.value.firstOrNull { it.id == activeId }?.let { return it }
        val loaded = withContext(Dispatchers.IO) { persistenceRepo.loadConversations() }
        if (loaded.isNotEmpty()) {
            _conversations.value = loaded
            _activeConversationId.value = loaded.first().id
            return loaded.first()
        }
        val fresh = startNewWelcomeConversationSync()
        withContext(Dispatchers.IO) { persistenceRepo.createConversation(fresh) }
        _conversations.value = listOf(fresh)
        _activeConversationId.value = fresh.id
        return fresh
    }

    fun buildCapabilitySnapshot(): JarvisCapabilitySnapshot {
        val permissions = PermissionStatusChecker.inspect(
            context = appContext,
            overlayFeatureEnabled = overlayController.state.value.featureEnabled,
            declinedOptionalIds = declinedOptionalPermissions
        )
        val vs = voiceProviderRepository.snapshotSettings()
        val voiceSummary = buildString {
            append(if (vs.backgroundAssistantEnabled) "Background Voice ON" else "Foreground Voice")
            if (vs.wakeWordEnabled) append(" • Wake: \"${vs.wakePhrase}\"")
        }
        return JarvisSystemProfile.buildCapabilitySnapshot(
            providers = providerRepository.snapshot(),
            agents = agentRegistry.snapshot(),
            permissions = permissions,
            searchProvidersSummary = searchSettings.currentSnapshot().activeSummary(),
            activeTimersCount = _timers.value.count { !it.completed && !it.cancelled },
            activeRemindersCount = _reminders.value.count { !it.completed && !it.cancelled },
            voicePipelineSummary = voiceSummary
        )
    }

    fun submitUserTurn(
        rawInput: String,
        viaVoice: Boolean,
        explicitAttachments: List<ChatAttachment> = emptyList(),
        liveFrameOverride: String? = null
    ) {
        val trimmed = SecretRedactor.redact(rawInput.trim())
        if (trimmed.isEmpty()) return

        runtimeScope.launch {
            val activeConv = ensureActiveConversationExists()
            val liveModalActive = _activeModalHint.value == ActiveModal.LIVE_VISION_VOICE
            val activeLiveFrame = liveFrameOverride ?: if (liveModalActive) latestLiveCameraFrame.get() else null
            val liveVisionMode = liveModalActive || !liveFrameOverride.isNullOrBlank()

            val userMsg = ChatMessage(
                sender = MessageSender.USER,
                content = trimmed,
                viaVoice = viaVoice,
                attachments = explicitAttachments
            )

            val updatedTitle = if (activeConv.messages.none { it.sender == MessageSender.USER }) {
                trimmed.take(36)
            } else {
                activeConv.title
            }

            if (explicitAttachments.isEmpty() && !liveVisionMode && NaturalLanguageReminderParser.isLikelyReminderCommand(trimmed)) {
                handleNaturalLanguageReminderTurn(trimmed, activeConv.id, updatedTitle, userMsg, viaVoice)
                return@launch
            }

            if (explicitAttachments.isEmpty() && !liveVisionMode && TaskPlanningEngine.isLikelyAutonomousTaskPlanCommand(trimmed)) {
                handleAutonomousTaskPlanningTurn(trimmed, activeConv.id, updatedTitle, userMsg, viaVoice)
                return@launch
            }

            if (explicitAttachments.isEmpty() && trimmed.lowercase().startsWith("remember that ")) {
                val memoryFact = trimmed.substringAfter("that ").trim()
                val res = withContext(Dispatchers.IO) {
                    persistenceRepo.saveOrUpdateMemory(
                        existingId = null,
                        category = MemoryCategory.USER_MEMORY.label,
                        content = memoryFact,
                        canonicalCategory = MemoryCategory.USER_MEMORY,
                        source = "command"
                    )
                }
                val replyText = res.fold(
                    onSuccess = { "Saved to User Memory: \"${it.content}\"." },
                    onFailure = { err -> err.message ?: "Refused to save credential in memory." }
                )
                val assistantMsg = ChatMessage(sender = MessageSender.ASSISTANT, content = replyText, viaVoice = viaVoice)
                withContext(Dispatchers.IO) {
                    persistenceRepo.appendMessages(activeConv.id, updatedTitle, listOf(userMsg, assistantMsg))
                }
                if (viaVoice) voiceCoordinator.speakReply(replyText, wasVoiceTurn = true)
                return@launch
            }

            val hasProvider = providerRepository.snapshot().any { it.enabled && it.keys.any { k -> k.enabled } }
            if (!hasProvider) {
                val noProviderMsg = ChatMessage(
                    sender = MessageSender.SYSTEM,
                    content = "No enabled AI provider key is configured. Open Settings -> AI & Routing to add an API key."
                )
                withContext(Dispatchers.IO) {
                    persistenceRepo.appendMessages(activeConv.id, updatedTitle, listOf(userMsg, noProviderMsg))
                }
                if (viaVoice) {
                    voiceCoordinator.speakReply("No AI provider key is configured yet.", wasVoiceTurn = true)
                }
                return@launch
            }

            val matchedAgent = if (explicitAttachments.isEmpty() && !liveVisionMode) {
                agentRegistry.matchAgentForUserCommand(trimmed)
            } else null

            if (matchedAgent != null) {
                val dispatch = agentOrchestrator.dispatchTask(matchedAgent.id, trimmed)
                val replyText = dispatch.fold(
                    onSuccess = { run ->
                        _agentDashboardExpandRequests.update { it + 1 }
                        "Assigned to ${run.agentName} (${run.status.label}). Inspect progress in the Agent Activity panel while we continue chatting."
                    },
                    onFailure = { err -> err.message ?: "Could not dispatch task." }
                )
                val ackMessage = ChatMessage(sender = MessageSender.ASSISTANT, content = replyText, viaVoice = viaVoice)
                withContext(Dispatchers.IO) {
                    persistenceRepo.appendMessages(activeConv.id, updatedTitle, listOf(userMsg, ackMessage))
                }
                if (viaVoice) voiceCoordinator.speakReply(replyText, wasVoiceTurn = true)
                return@launch
            }

            activeTurnJob?.cancel()

            val assistantPlaceholderId = UUID.randomUUID().toString()
            val streamingPlaceholder = ChatMessage(
                id = assistantPlaceholderId,
                sender = MessageSender.ASSISTANT,
                content = "Thinking...",
                viaVoice = viaVoice
            )
            withContext(Dispatchers.IO) {
                persistenceRepo.appendMessages(activeConv.id, updatedTitle, listOf(userMsg, streamingPlaceholder))
            }

            val historySnapshot = (activeConv.messages + userMsg)
            val relevantMemories = persistenceRepo.retrieveRelevantMemories(trimmed, _memories.value)
            voiceCoordinator.markThinking()

            activeTurnJob = runtimeScope.launch {
                try {
                    val frameBase64List = withContext(Dispatchers.IO) {
                        val mediaFrames = if (explicitAttachments.isNotEmpty()) {
                            mediaProcessor.loadBase64FramesFromAttachments(explicitAttachments)
                        } else emptyList()
                        if (!activeLiveFrame.isNullOrBlank()) mediaFrames + activeLiveFrame else mediaFrames
                    }

                    when (
                        val result = conversationEngine.generateReply(
                            history = historySnapshot,
                            memories = relevantMemories,
                            viaVoice = viaVoice,
                            liveVisionMode = liveVisionMode,
                            currentAttachmentBase64List = frameBase64List,
                            onPartialText = { partial ->
                                val txt = partial.ifBlank { "..." }
                                _streamingDrafts.update { it + (assistantPlaceholderId to txt) }
                            },
                            onResearchProgress = { summary -> _activeResearchSummary.value = summary },
                            onImageGenStatus = { prompt -> _activeImageGenPrompt.value = prompt }
                        )
                    ) {
                        is ConversationEngine.TurnResult.Completed -> {
                            _activeResearchSummary.value = null
                            _activeImageGenPrompt.value = null
                            _streamingDrafts.update { it - assistantPlaceholderId }
                            withContext(Dispatchers.IO) {
                                persistenceRepo.updateMessage(
                                    messageId = assistantPlaceholderId,
                                    sender = MessageSender.ASSISTANT,
                                    content = result.text,
                                    providerUsed = result.providerName,
                                    modelUsed = result.modelId,
                                    generatedImages = result.generatedImages,
                                    researchActivity = result.researchActivity,
                                    citations = result.citations
                                )
                                persistenceRepo.captureAutoMemoryFromTurn(trimmed, result.text)
                            }
                            if (result.fallbackNotes.isNotEmpty()) {
                                emitStatusNotice(result.fallbackNotes.last())
                            }
                            if (viaVoice) {
                                voiceDiagnosticsStore.recordListeningSession("Completed voice turn via ${result.providerName}.")
                            }
                            voiceCoordinator.speakReply(result.text, wasVoiceTurn = viaVoice)
                        }

                        is ConversationEngine.TurnResult.Failed -> {
                            _activeResearchSummary.value = null
                            _activeImageGenPrompt.value = null
                            _streamingDrafts.update { it - assistantPlaceholderId }
                            withContext(Dispatchers.IO) {
                                persistenceRepo.updateMessage(
                                    messageId = assistantPlaceholderId,
                                    sender = MessageSender.SYSTEM,
                                    content = result.errorMessage,
                                    providerUsed = null,
                                    modelUsed = null
                                )
                            }
                            if (viaVoice) {
                                voiceDiagnosticsStore.recordListeningSession("Voice turn error: ${result.errorMessage.take(80)}")
                            }
                            voiceCoordinator.onTurnFailed(wasVoiceTurn = viaVoice)
                        }
                    }
                } catch (_: CancellationException) {
                    _activeResearchSummary.value = null
                    _activeImageGenPrompt.value = null
                    _streamingDrafts.update { it - assistantPlaceholderId }
                    withContext(Dispatchers.IO) {
                        persistenceRepo.updateMessage(
                            messageId = assistantPlaceholderId,
                            sender = MessageSender.SYSTEM,
                            content = "[Interrupted]",
                            providerUsed = null,
                            modelUsed = null
                        )
                    }
                }
            }
        }
    }

    fun cancelActiveTurn() {
        activeTurnJob?.cancel()
        activeTurnJob = null
    }

    private suspend fun handleNaturalLanguageReminderTurn(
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
                withContext(Dispatchers.IO) {
                    persistenceRepo.appendMessages(conversationId, conversationTitle, listOf(userMsg, msg))
                }
                if (viaVoice) voiceCoordinator.speakReply(parsed.reason, wasVoiceTurn = true)
            }

            is ReminderParseOutcome.Parsed -> {
                val schedule = parsed.schedule
                if (schedule.isAmbiguous) {
                    _pendingReminderConfirmation.value = schedule
                    val reply = "Interpreted reminder '${schedule.title}' for ${schedule.formattedDateTime}. " +
                        "${schedule.ambiguityReason} Please confirm or adjust the time before I schedule it."
                    val msg = ChatMessage(
                        sender = MessageSender.ASSISTANT,
                        content = reply,
                        viaVoice = viaVoice,
                        providerUsed = "Reminder Parser"
                    )
                    withContext(Dispatchers.IO) {
                        persistenceRepo.appendMessages(conversationId, conversationTitle, listOf(userMsg, msg))
                    }
                    if (viaVoice) voiceCoordinator.speakReply(reply, wasVoiceTurn = true)
                } else {
                    val outcome = commitParsedReminder(schedule)
                    val reply = "Reminder scheduled: '${schedule.title}' on ${schedule.formattedDateTime}. ${outcome.userNotice}"
                    val msg = ChatMessage(
                        sender = MessageSender.ASSISTANT,
                        content = reply,
                        viaVoice = viaVoice,
                        providerUsed = "Reminder Scheduler"
                    )
                    withContext(Dispatchers.IO) {
                        persistenceRepo.appendMessages(conversationId, conversationTitle, listOf(userMsg, msg))
                    }
                    if (viaVoice) voiceCoordinator.speakReply(reply, wasVoiceTurn = true)
                }
            }
        }
    }

    private suspend fun handleAutonomousTaskPlanningTurn(
        rawCommand: String,
        conversationId: String,
        conversationTitle: String,
        userMsg: ChatMessage,
        viaVoice: Boolean
    ) {
        val outcome = TaskPlanningEngine.planFromNaturalLanguage(input = rawCommand, registry = agentRegistry)
        val savedTasks = mutableListOf<ScheduledTask>()
        if (outcome.tasks.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                for (task in outcome.tasks) {
                    val duplicate = persistenceRepo.findActiveDuplicateScheduledTask(task.goalPrompt)
                    if (duplicate != null) {
                        savedTasks += duplicate
                    } else {
                        persistenceRepo.upsertScheduledTask(task)
                        taskScheduler.scheduleTask(task, now)
                        if (task.scheduledStartMs <= now + 5_000L) {
                            taskScheduler.enqueueUniqueSweepWorker(task.id)
                        }
                        savedTasks += task
                    }
                }
            }
            taskCoordinator.triggerImmediateSweep()
        }
        val replyText = when {
            savedTasks.isNotEmpty() -> outcome.summaryForUser
            outcome.blockedReasons.isNotEmpty() -> outcome.blockedReasons.joinToString("\n")
            else -> "Could not identify actionable scheduled tasks in that request. Open Schedule Planner to create or edit tasks directly."
        }
        val msg = ChatMessage(
            sender = MessageSender.ASSISTANT,
            content = replyText,
            viaVoice = viaVoice,
            providerUsed = "Task Planner (IST)"
        )
        withContext(Dispatchers.IO) {
            persistenceRepo.appendMessages(conversationId, conversationTitle, listOf(userMsg, msg))
        }
        if (savedTasks.isNotEmpty()) {
            emitStatusNotice("Scheduled ${savedTasks.size} persistent task(s) in IST. Safe to switch apps or close UI.")
        }
        if (viaVoice) voiceCoordinator.speakReply(replyText, wasVoiceTurn = true)
    }

    suspend fun commitParsedReminder(schedule: ParsedReminderSchedule) = withContext(Dispatchers.IO) {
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

    fun createAndScheduleTimerSync(label: String, durationSeconds: Long): String {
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

    private fun postAgentCompletionToActiveChat(run: AgentRun) {
        val content = when (run.status) {
            AgentRunStatus.COMPLETED ->
                "[${run.agentName} Completed — ${run.taskTitle}]\n${run.outputSummary.orEmpty()}"
            AgentRunStatus.FAILED ->
                "[${run.agentName} Failed — ${run.taskTitle}]\n${run.errorMessage ?: "Task failed."}"
            else -> return
        }
        runtimeScope.launch(Dispatchers.IO) {
            val conv = ensureActiveConversationExists()
            val msg = ChatMessage(
                sender = MessageSender.ASSISTANT,
                content = content,
                providerUsed = run.agentName
            )
            persistenceRepo.appendMessages(conv.id, conv.title, listOf(msg), System.currentTimeMillis())
        }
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

    companion object {
        @Volatile
        private var instance: JarvisRuntimeContainer? = null

        fun getInstance(context: Context): JarvisRuntimeContainer {
            return instance ?: synchronized(this) {
                instance ?: JarvisRuntimeContainer(context.applicationContext).also { instance = it }
            }
        }
    }
}
