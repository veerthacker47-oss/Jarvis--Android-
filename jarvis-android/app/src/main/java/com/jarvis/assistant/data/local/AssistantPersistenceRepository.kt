package com.jarvis.assistant.data.local

import android.content.Context
import com.jarvis.assistant.automation.DeviceSecurityGuard
import com.jarvis.assistant.domain.model.AgentTaskCheckpoint
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.BrowserResearchHistoryEntry
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.ExecutionReturnReport
import com.jarvis.assistant.domain.model.GeneratedImageArtifact
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.MemoryCategory
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.NoteEntry
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.domain.model.ResearchActivitySummary
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.SourceCitation
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.domain.model.WhatsAppActionLogEntry
import com.jarvis.assistant.domain.model.WhatsAppWatchRule
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.time.IstTime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * Unified SQLite/Room persistence repository for conversations, messages, memories,
 * notes, reminders, and agent execution history.
 *
 * Enforces strict separation between conversation history and explicit assistant memory,
 * and refuses saving credentials, API keys, OTPs, PINs, or payment card secrets into memory.
 */
class AssistantPersistenceRepository(
    private val db: JarvisDatabase
) {
    constructor(context: Context) : this(JarvisDatabase.getInstance(context))

    private val conversationDao = db.conversationDao()
    private val memoryDao = db.memoryDao()
    private val noteDao = db.noteDao()
    private val reminderDao = db.reminderDao()
    private val historyDao = db.executionHistoryDao()
    private val scheduledTaskDao = db.scheduledTaskDao()
    private val browserHistoryDao = db.browserResearchHistoryDao()
    private val capturedKnowledgeDao = db.capturedKnowledgeDao()
    private val whatsAppRuleDao = db.whatsAppWatchRuleDao()
    private val whatsAppLogDao = db.whatsAppActionLogDao()
    private val timerDao = db.timerDao()
    private val agentCheckpointDao = db.agentCheckpointDao()
    private val metaJson = Json { ignoreUnknownKeys = true }
    private val conversationDeliveryMutex = Mutex()

    val conversationsFlow: Flow<List<ChatConversation>> = combine(
        conversationDao.observeConversations(),
        conversationDao.observeAllMessages()
    ) { conversations, messages ->
        val grouped = messages.groupBy { it.conversationId }
        conversations.map { conv ->
            val domainMessages = grouped[conv.id].orEmpty()
                .sortedBy { it.timestampMs }
                .map { it.toDomain() }
            conv.toDomain(domainMessages)
        }
    }

    val memoriesFlow: Flow<List<MemoryEntry>> = memoryDao.observeAll().map { list ->
        list.map { it.toDomain() }
    }

    val notesFlow: Flow<List<NoteEntry>> = noteDao.observeAll().map { list ->
        list.map { it.toDomain() }
    }

    val remindersFlow: Flow<List<ReminderEntry>> = reminderDao.observeAll().map { list ->
        list.map { it.toDomain() }
    }

    val executionHistoryFlow: Flow<List<ExecutionHistoryEntry>> = historyDao.observeRecent().map { list ->
        list.map { it.toDomain() }
    }

    val scheduledTasksFlow: Flow<List<ScheduledTask>> = combine(
        scheduledTaskDao.observeAllTasks(),
        scheduledTaskDao.observeAllSubtasks()
    ) { tasks, subtasks ->
        val grouped = subtasks.groupBy { it.taskId }
        tasks.map { entity ->
            entity.toDomain(grouped[entity.id].orEmpty().map { it.toDomain() })
        }
    }

    val browserResearchHistoryFlow: Flow<List<BrowserResearchHistoryEntry>> =
        browserHistoryDao.observeRecent().map { list -> list.map { it.toDomain() } }

    val capturedKnowledgeFlow: Flow<List<CapturedKnowledgeItem>> =
        capturedKnowledgeDao.observeAll().map { list -> list.map { it.toDomain() } }

    val whatsAppWatchRulesFlow: Flow<List<WhatsAppWatchRule>> =
        whatsAppRuleDao.observeAll().map { list -> list.map { it.toDomain() } }

    val whatsAppActionLogsFlow: Flow<List<WhatsAppActionLogEntry>> =
        whatsAppLogDao.observeRecent().map { list -> list.map { it.toDomain() } }

    val timersFlow: Flow<List<TimerEntry>> =
        timerDao.observeAll().map { list -> list.map { it.toDomain() } }

    val resumableAgentCheckpointsFlow: Flow<List<AgentTaskCheckpoint>> =
        agentCheckpointDao.observeResumable().map { list -> list.map { it.toDomain() } }

    // ---- Conversations & Messages

    suspend fun loadConversations(): List<ChatConversation> {
        val convs = conversationDao.getAllConversations()
        val msgs = conversationDao.getAllMessages().groupBy { it.conversationId }
        return convs.map { conv ->
            conv.toDomain(msgs[conv.id].orEmpty().sortedBy { it.timestampMs }.map { it.toDomain() })
        }
    }

    suspend fun createConversation(conversation: ChatConversation) {
        conversationDao.upsertConversation(
            ConversationEntity(
                id = conversation.id,
                title = conversation.title,
                updatedAtMs = conversation.updatedAtMs
            )
        )
        if (conversation.messages.isNotEmpty()) {
            conversationDao.upsertMessages(
                conversation.messages.map {
                    ChatMessageEntity.fromDomain(
                        conversationId = conversation.id,
                        msg = it.copy(content = DeviceSecurityGuard.redactSensitiveText(it.content))
                    )
                }
            )
        }
    }

    suspend fun appendMessages(
        conversationId: String,
        title: String,
        messages: List<ChatMessage>,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        val entities = messages.map {
            ChatMessageEntity.fromDomain(
                conversationId = conversationId,
                msg = it.copy(content = DeviceSecurityGuard.redactSensitiveText(it.content))
            )
        }
        conversationDao.appendMessagesAndUpdateMeta(conversationId, title, updatedAtMs, entities)
    }

    suspend fun updateMessage(
        messageId: String,
        sender: MessageSender,
        content: String,
        providerUsed: String?,
        modelUsed: String?,
        generatedImages: List<GeneratedImageArtifact> = emptyList(),
        researchActivity: ResearchActivitySummary? = null,
        citations: List<SourceCitation> = emptyList()
    ) {
        conversationDao.updateMessage(
            messageId = messageId,
            sender = sender.name,
            content = DeviceSecurityGuard.redactSensitiveText(content),
            providerUsed = providerUsed,
            modelUsed = modelUsed,
            generatedImagesJson = metaJson.encodeToString(generatedImages),
            researchMetaJson = researchActivity?.let { metaJson.encodeToString(it) },
            citationsJson = metaJson.encodeToString(citations)
        )
    }

    suspend fun deleteConversation(conversationId: String) {
        conversationDao.deleteConversationById(conversationId)
    }

    suspend fun searchMessages(query: String): List<ChatMessage> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        return conversationDao.searchMessages(clean).map { it.toDomain() }
    }

    // ---- Assistant Memory (Strict secret rejection)

    suspend fun loadMemories(): List<MemoryEntry> = memoryDao.getAll().map { it.toDomain() }

    suspend fun searchMemories(query: String): List<MemoryEntry> {
        val clean = query.trim()
        return if (clean.isEmpty()) loadMemories() else memoryDao.search(clean).map { it.toDomain() }
    }

    suspend fun saveOrUpdateMemory(
        existingId: String?,
        category: String,
        content: String,
        canonicalCategory: MemoryCategory = MemoryCategory.fromLabel(category),
        source: String = "manual",
        pinned: Boolean = false
    ): Result<MemoryEntry> {
        val cleanCategory = category.trim().ifEmpty { canonicalCategory.label }
        val cleanContent = content.trim()
        if (cleanContent.isEmpty()) {
            return Result.failure(IllegalArgumentException("Memory content cannot be blank."))
        }
        val secretReason = detectDisallowedSecretReason(cleanContent)
        if (secretReason != null) {
            return Result.failure(
                SecurityException("Refused to store sensitive credential in assistant memory ($secretReason). Store API keys only in Encrypted Key Vault.")
            )
        }
        val now = System.currentTimeMillis()
        val dedupMatchId = if (existingId != null) {
            existingId
        } else {
            findNearDuplicateMemoryId(
                canonicalCategory = canonicalCategory,
                candidateText = cleanContent,
                existing = memoryDao.getAll().map { it.toDomain() }
            )
        }
        val entry = if (dedupMatchId != null) {
            MemoryEntry(
                id = dedupMatchId,
                category = cleanCategory,
                content = cleanContent,
                updatedAtMs = now,
                canonicalCategory = canonicalCategory,
                source = source,
                pinned = pinned
            )
        } else {
            MemoryEntry(
                category = cleanCategory,
                content = cleanContent,
                updatedAtMs = now,
                canonicalCategory = canonicalCategory,
                source = source,
                pinned = pinned
            )
        }
        memoryDao.upsert(MemoryEntity.fromDomain(entry))
        return Result.success(entry)
    }

    suspend fun captureAutoMemoryFromTurn(userText: String, assistantText: String) {
        val cleanUser = userText.trim()
        if (cleanUser.length < 10) return
        if (detectDisallowedSecretReason(cleanUser) != null) return

        val lower = cleanUser.lowercase()
        val candidate: Pair<MemoryCategory, String>? = when {
            lower.startsWith("i prefer ") || lower.startsWith("my preference ") || lower.contains("always reply") || lower.contains("call me ") ->
                MemoryCategory.USER_MEMORY to "User preference: ${cleanUser.take(220)}"
            lower.contains("working on project ") || lower.contains("my project ") || lower.contains("this repo") || lower.contains("codebase") ->
                MemoryCategory.PROJECT_MEMORY to "Project context: ${cleanUser.take(220)}"
            lower.contains("my goal is ") || lower.contains("every morning ") || lower.contains("deadline ") ->
                MemoryCategory.TASK_MEMORY to "Task context: ${cleanUser.take(220)}"
            else -> null
        }

        if (candidate != null) {
            saveOrUpdateMemory(
                existingId = null,
                category = candidate.first.label,
                content = candidate.second,
                canonicalCategory = candidate.first,
                source = "auto"
            )
        }
        // Keep brief conversation continuity summary when substantive research/planning occurs
        if (assistantText.length > 260 && (lower.contains("plan") || lower.contains("project") || lower.contains("research"))) {
            val summaryLine = "Session focus: ${cleanUser.take(90)} -> ${assistantText.lineSequence().firstOrNull().orEmpty().take(120)}"
            if (detectDisallowedSecretReason(summaryLine) == null) {
                saveOrUpdateMemory(
                    existingId = null,
                    category = MemoryCategory.CONVERSATION_MEMORY.label,
                    content = summaryLine,
                    canonicalCategory = MemoryCategory.CONVERSATION_MEMORY,
                    source = "auto"
                )
            }
        }
    }

    private fun findNearDuplicateMemoryId(
        canonicalCategory: MemoryCategory,
        candidateText: String,
        existing: List<MemoryEntry>
    ): String? {
        val normalizedCandidate = candidateText.lowercase().replace(Regex("\\s+"), " ").trim()
        val candidateTokens = normalizedCandidate.split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()
        for (item in existing) {
            if (item.canonicalCategory != canonicalCategory) continue
            val normalizedItem = item.content.lowercase().replace(Regex("\\s+"), " ").trim()
            if (normalizedItem == normalizedCandidate) return item.id
            if (candidateTokens.size >= 4) {
                val itemTokens = normalizedItem.split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()
                val union = (candidateTokens + itemTokens).size
                val intersection = candidateTokens.intersect(itemTokens).size
                if (union > 0 && intersection.toFloat() / union.toFloat() >= 0.72f) {
                    return item.id
                }
            }
        }
        return null
    }

    suspend fun deleteMemory(id: String) {
        memoryDao.deleteById(id)
    }

    suspend fun clearAllMemories() {
        memoryDao.deleteAll()
    }

    /**
     * Retrieves the top relevant saved memories across the 5 canonical categories without mixing
     * raw conversation transcripts into the memory store.
     */
    fun retrieveRelevantMemories(
        query: String,
        allMemories: List<MemoryEntry>,
        limit: Int = 10
    ): List<MemoryEntry> {
        if (allMemories.isEmpty()) return emptyList()
        val tokens = query.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in STOP_WORDS }
            .toSet()

        if (tokens.isEmpty()) {
            return allMemories
                .sortedWith(
                    compareByDescending<MemoryEntry> { it.pinned }
                        .thenByDescending { it.canonicalCategory.priorityWeight }
                        .thenByDescending { it.updatedAtMs }
                )
                .take(limit)
        }

        val scored = allMemories.map { mem ->
            val hay = "${mem.canonicalCategory.label} ${mem.category} ${mem.content}".lowercase()
            val hits = tokens.count { token -> hay.contains(token) }
            val score = (hits * 10) + (if (mem.pinned) 8 else 0) + mem.canonicalCategory.priorityWeight
            Triple(mem, hits, score)
        }

        val matched = scored.filter { it.second > 0 }
            .sortedWith(compareByDescending<Triple<MemoryEntry, Int, Int>> { it.third }.thenByDescending { it.first.updatedAtMs })
            .map { it.first }

        return if (matched.size >= limit) {
            matched.take(limit)
        } else {
            val matchedIds = matched.mapTo(mutableSetOf()) { it.id }
            val pinnedOrRecent = allMemories
                .filter { it.id !in matchedIds }
                .sortedWith(
                    compareByDescending<MemoryEntry> { it.pinned }
                        .thenByDescending { it.canonicalCategory.priorityWeight }
                        .thenByDescending { it.updatedAtMs }
                )
                .take(limit - matched.size)
            matched + pinnedOrRecent
        }
    }

    // ---- Countdown Timers

    suspend fun loadTimers(): List<TimerEntry> = timerDao.getAll().map { it.toDomain() }

    suspend fun findTimerById(id: String): TimerEntry? = timerDao.findById(id)?.toDomain()

    suspend fun getActiveTimers(): List<TimerEntry> = timerDao.getActiveTimers().map { it.toDomain() }

    suspend fun upsertTimer(entry: TimerEntry) {
        timerDao.upsert(TimerEntity.fromDomain(entry))
    }

    suspend fun deleteTimer(id: String) {
        timerDao.deleteById(id)
    }

    // ---- Notes

    suspend fun loadNotes(): List<NoteEntry> = noteDao.getAll().map { it.toDomain() }

    suspend fun searchNotes(query: String): List<NoteEntry> {
        val clean = query.trim()
        return if (clean.isEmpty()) loadNotes() else noteDao.search(clean).map { it.toDomain() }
    }

    suspend fun saveNote(existingId: String?, title: String, body: String): NoteEntry? {
        val cleanTitle = DeviceSecurityGuard.redactSensitiveText(title.trim())
        val cleanBody = DeviceSecurityGuard.redactSensitiveText(body.trim())
        if (cleanTitle.isEmpty() && cleanBody.isEmpty()) return null
        val entry = if (existingId != null) {
            NoteEntry(
                id = existingId,
                title = cleanTitle.ifEmpty { "Untitled Note" },
                body = cleanBody,
                updatedAtMs = System.currentTimeMillis()
            )
        } else {
            NoteEntry(
                title = cleanTitle.ifEmpty { "Untitled Note" },
                body = cleanBody
            )
        }
        noteDao.upsert(NoteEntity.fromDomain(entry))
        return entry
    }

    suspend fun deleteNote(id: String) {
        noteDao.deleteById(id)
    }

    // ---- Reminders

    suspend fun loadReminders(): List<ReminderEntry> = reminderDao.getAll().map { it.toDomain() }

    suspend fun findReminderById(id: String): ReminderEntry? = reminderDao.findById(id)?.toDomain()

    suspend fun getActiveReminders(): List<ReminderEntry> = reminderDao.getActiveReminders().map { it.toDomain() }

    suspend fun getOverdueActiveReminders(nowMs: Long): List<ReminderEntry> =
        reminderDao.getOverdueActiveReminders(nowMs).map { it.toDomain() }

    suspend fun searchReminders(query: String): List<ReminderEntry> {
        val clean = query.trim()
        return if (clean.isEmpty()) loadReminders() else reminderDao.search(clean).map { it.toDomain() }
    }

    suspend fun upsertReminder(entry: ReminderEntry) {
        val safe = entry.copy(
            title = DeviceSecurityGuard.redactSensitiveText(entry.title),
            description = DeviceSecurityGuard.redactSensitiveText(entry.description),
            statusNote = DeviceSecurityGuard.redactSensitiveText(entry.statusNote)
        )
        reminderDao.upsert(ReminderEntity.fromDomain(safe))
    }

    suspend fun deleteReminder(id: String) {
        reminderDao.deleteById(id)
    }

    // ---- Agent Execution History

    suspend fun loadExecutionHistory(limit: Int = 200): List<ExecutionHistoryEntry> =
        historyDao.getRecent(limit).map { it.toDomain() }

    suspend fun searchExecutionHistory(query: String): List<ExecutionHistoryEntry> {
        val clean = query.trim()
        return if (clean.isEmpty()) loadExecutionHistory() else historyDao.search(clean).map { it.toDomain() }
    }

    suspend fun recordExecutionHistory(entry: ExecutionHistoryEntry) {
        val safe = entry.copy(
            summary = DeviceSecurityGuard.redactSensitiveText(entry.summary),
            resultDetails = DeviceSecurityGuard.redactSensitiveText(entry.resultDetails)
        )
        historyDao.insert(ExecutionHistoryEntity.fromDomain(safe))
    }

    suspend fun clearExecutionHistory() {
        historyDao.deleteAll()
    }

    // ---- Scheduled Autonomous Tasks, Subtasks & Browser Research History

    suspend fun loadScheduledTasks(): List<ScheduledTask> {
        val tasks = scheduledTaskDao.getAllTasks()
        val subtasksByTask = scheduledTaskDao.getAllSubtasks().groupBy { it.taskId }
        return tasks.map { entity ->
            entity.toDomain(subtasksByTask[entity.id].orEmpty().map { it.toDomain() })
        }
    }

    suspend fun findScheduledTaskById(taskId: String): ScheduledTask? {
        val entity = scheduledTaskDao.findTaskById(taskId) ?: return null
        val subs = scheduledTaskDao.getSubtasksForTask(taskId).map { it.toDomain() }
        return entity.toDomain(subs)
    }

    suspend fun upsertScheduledTask(task: ScheduledTask) {
        val safe = sanitizeScheduledTask(task)
        scheduledTaskDao.upsertTaskWithSubtasks(
            ScheduledTaskEntity.fromDomain(safe),
            safe.subtasks.mapIndexed { idx, sub ->
                TaskSubtaskEntity.fromDomain(sub.copy(taskId = safe.id, orderIndex = idx))
            }
        )
    }

    suspend fun upsertScheduledPlan(tasks: List<ScheduledTask>) {
        for (task in tasks) {
            upsertScheduledTask(task)
        }
    }

    suspend fun deleteScheduledTask(taskId: String) {
        scheduledTaskDao.deleteTaskById(taskId)
    }

    suspend fun markAllCompletedTasksReported() {
        scheduledTaskDao.markAllCompletedReported(System.currentTimeMillis())
    }

    suspend fun clearCompletedAndCancelledTasks() {
        scheduledTaskDao.clearCompletedAndCancelled()
    }

    suspend fun recoverInterruptedRunningTasks(reason: String = "Interrupted by app or system restart — queued to resume."): Int {
        val all = loadScheduledTasks()
        var recovered = 0
        for (task in all) {
            if (task.status == AutonomousTaskStatus.RUNNING) {
                recovered++
                upsertScheduledTask(
                    task.copy(
                        status = AutonomousTaskStatus.INTERRUPTED,
                        interruptionReason = reason,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
            }
        }
        return recovered
    }

    /**
     * Finds any already-active (non-terminal) scheduled task with an equivalent goal/title
     * so repeated chat/tool/worker dispatches never spawn duplicate background runs.
     */
    suspend fun findActiveDuplicateScheduledTask(goalPrompt: String): ScheduledTask? {
        val clean = goalPrompt.trim().lowercase()
        if (clean.isEmpty()) return null
        return loadScheduledTasks().firstOrNull { existing ->
            !existing.status.isTerminal &&
                (existing.goalPrompt.trim().equals(clean, ignoreCase = true) ||
                    existing.title.trim().equals(clean, ignoreCase = true))
        }
    }

    /**
     * Idempotently delivers completed background/autonomous task results into the active
     * JARVIS conversation using deterministic message ID ("bg-task-result-${task.id}").
     * Safe to invoke from WorkManager, ViewModel startup, or ON_RESUME without duplicates.
     */
    suspend fun deliverCompletedBackgroundTaskResultsToConversations(
        preferredConversationId: String? = null
    ): Int = conversationDeliveryMutex.withLock {
        val completed = loadScheduledTasks()
            .filter { it.status == AutonomousTaskStatus.COMPLETED }
            .sortedBy { it.actualEndMs ?: it.updatedAtMs }
        if (completed.isEmpty()) return@withLock 0

        val allConversations = conversationDao.getAllConversations()
        val targetConv = if (!preferredConversationId.isNullOrBlank()) {
            allConversations.firstOrNull { it.id == preferredConversationId } ?: allConversations.firstOrNull()
        } else {
            allConversations.firstOrNull()
        } ?: run {
            val fresh = ChatConversation(
                title = "Primary Session",
                updatedAtMs = System.currentTimeMillis()
            )
            createConversation(fresh)
            ConversationEntity(id = fresh.id, title = fresh.title, updatedAtMs = fresh.updatedAtMs)
        }

        val toInsert = mutableListOf<ChatMessageEntity>()
        var latestTimestamp = targetConv.updatedAtMs

        for (task in completed) {
            val deterministicId = "bg-task-result-${task.id}"
            if (conversationDao.findMessageById(deterministicId) != null) {
                continue
            }
            val finishedAt = task.actualEndMs ?: task.updatedAtMs
            val citations = task.sourceReferences.map { ref ->
                SourceCitation(
                    title = ref.title,
                    url = ref.url
                )
            }
            val formattedBody = buildString {
                appendLine("[Background Task Completed • ${IstTime.formatShort(finishedAt)}]")
                appendLine("Task: ${task.title} (${task.assignedAgentName})")
                if (task.resultDetails.isNotBlank()) {
                    appendLine()
                    appendLine(task.resultDetails.trim())
                } else if (task.resultSummary.isNotBlank()) {
                    appendLine()
                    appendLine(task.resultSummary.trim())
                }
                if (!task.interruptionReason.isNullOrBlank()) {
                    appendLine()
                    appendLine("Note: ${task.interruptionReason}")
                }
            }.trim()

            val msg = ChatMessage(
                id = deterministicId,
                sender = MessageSender.ASSISTANT,
                content = DeviceSecurityGuard.redactSensitiveText(formattedBody),
                timestampMs = finishedAt,
                viaVoice = false,
                providerUsed = task.assignedAgentName,
                modelUsed = "Background Autonomous Runner",
                citations = citations
            )
            toInsert += ChatMessageEntity.fromDomain(targetConv.id, msg)
            if (finishedAt > latestTimestamp) {
                latestTimestamp = finishedAt
            }
        }

        if (toInsert.isNotEmpty()) {
            conversationDao.insertMessagesIfAbsent(toInsert)
            conversationDao.updateConversationMeta(targetConv.id, targetConv.title, latestTimestamp)
        }
        toInsert.size
    }

    suspend fun buildExecutionReturnReport(tasks: List<ScheduledTask>? = null): ExecutionReturnReport {
        val list = tasks ?: loadScheduledTasks()
        val completed = list.filter { it.status == AutonomousTaskStatus.COMPLETED }
            .sortedByDescending { it.actualEndMs ?: it.updatedAtMs }
        val inProgress = list.filter { it.status == AutonomousTaskStatus.RUNNING }
        val pending = list.filter {
            it.status == AutonomousTaskStatus.SCHEDULED ||
                it.status == AutonomousTaskStatus.PENDING ||
                it.status == AutonomousTaskStatus.WAITING_NETWORK ||
                it.status == AutonomousTaskStatus.WAITING_RESOURCE ||
                it.status == AutonomousTaskStatus.WAITING_DEPENDENCY ||
                it.status == AutonomousTaskStatus.PAUSED
        }
        val interruptedOrFailed = list.filter {
            it.status == AutonomousTaskStatus.INTERRUPTED ||
                it.status == AutonomousTaskStatus.FAILED ||
                it.status == AutonomousTaskStatus.CANCELLED
        }
        return ExecutionReturnReport(
            generatedAtMs = System.currentTimeMillis(),
            timezoneLabel = IstTime.DISPLAY_LABEL,
            completedTasks = completed,
            inProgressTasks = inProgress,
            pendingTasks = pending,
            interruptedOrFailedTasks = interruptedOrFailed,
            unreadCompletionCount = completed.count { !it.reportedToUser }
        )
    }

    suspend fun recordBrowserResearchHistory(entry: BrowserResearchHistoryEntry) {
        val safe = entry.copy(
            url = SecretRedactor.redact(entry.url),
            pageTitle = DeviceSecurityGuard.redactSensitiveText(entry.pageTitle),
            extractedFacts = DeviceSecurityGuard.redactSensitiveText(entry.extractedFacts)
        )
        browserHistoryDao.insert(BrowserResearchHistoryEntity.fromDomain(safe))
    }

    suspend fun loadBrowserResearchHistory(limit: Int = 200): List<BrowserResearchHistoryEntry> =
        browserHistoryDao.getRecent(limit).map { it.toDomain() }

    // ---- Automatic Knowledge Capture & Cross-App Research Memory

    suspend fun loadCapturedKnowledge(limit: Int = 300): List<CapturedKnowledgeItem> =
        capturedKnowledgeDao.getAll(limit).map { it.toDomain() }

    suspend fun searchCapturedKnowledge(query: String): List<CapturedKnowledgeItem> {
        val clean = query.trim()
        return if (clean.isEmpty()) loadCapturedKnowledge()
        else capturedKnowledgeDao.search(clean).map { it.toDomain() }
    }

    suspend fun findCapturedKnowledgeById(id: String): CapturedKnowledgeItem? =
        capturedKnowledgeDao.findById(id)?.toDomain()

    /**
     * Upserts automatically captured research/awareness findings with secret redaction
     * and deduplication by normalized URL or normalized content fingerprint.
     */
    suspend fun upsertCapturedKnowledge(
        item: CapturedKnowledgeItem,
        alsoSyncToNotes: Boolean = false
    ): CapturedKnowledgeItem {
        val cleanTitle = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(item.title.trim()))
            .ifBlank { "Captured Finding" }
        val cleanSummary = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(item.summary.trim()))
        val cleanUrl = SecretRedactor.redact(item.sourceUrl.trim())
        val cleanTopic = DeviceSecurityGuard.redactSensitiveText(item.topic.trim()).ifBlank { "General" }
        val hash = item.contentHash.ifBlank {
            computeKnowledgeHash(cleanTopic, cleanTitle, cleanSummary, cleanUrl)
        }

        val existingByUrl = if (cleanUrl.isNotBlank()) capturedKnowledgeDao.findByUrl(cleanUrl) else null
        val existingByHash = capturedKnowledgeDao.findByHash(hash)
        val duplicate = existingByUrl ?: existingByHash

        val now = System.currentTimeMillis()
        val finalized = if (duplicate != null) {
            val prev = duplicate.toDomain()
            val mergedSummary = if (cleanSummary.length > prev.summary.length) cleanSummary else prev.summary
            prev.copy(
                title = cleanTitle.ifBlank { prev.title },
                summary = mergedSummary,
                topic = if (cleanTopic != "General") cleanTopic else prev.topic,
                sourceUrl = cleanUrl.ifBlank { prev.sourceUrl },
                linkedTaskId = item.linkedTaskId ?: prev.linkedTaskId,
                linkedTaskTitle = item.linkedTaskTitle ?: prev.linkedTaskTitle,
                verificationStatus = if (prev.verificationStatus == VerificationStatus.MIXED_SOURCES) {
                    VerificationStatus.MIXED_SOURCES
                } else {
                    item.verificationStatus
                },
                confidenceScore = maxOf(prev.confidenceScore, item.confidenceScore),
                crossAppGroupId = item.crossAppGroupId ?: prev.crossAppGroupId,
                evidenceClassification = item.evidenceClassification.ifBlank { prev.evidenceClassification },
                contentHash = hash,
                updatedAtMs = now
            )
        } else {
            item.copy(
                title = cleanTitle,
                summary = cleanSummary,
                topic = cleanTopic,
                sourceUrl = cleanUrl,
                contentHash = hash,
                updatedAtMs = now
            )
        }

        capturedKnowledgeDao.upsert(CapturedKnowledgeEntity.fromDomain(finalized))

        if (alsoSyncToNotes && finalized.sourceType != KnowledgeSourceType.AGENT_NOTE) {
            val noteBody = buildString {
                appendLine("Topic: ${finalized.topic} • App: ${finalized.sourceApp}")
                appendLine("Verification: ${finalized.verificationStatus.label} • Time: ${IstTime.formatShort(finalized.observedAtMs)}")
                if (finalized.evidenceClassification.isNotBlank()) {
                    appendLine("Classification: ${finalized.evidenceClassification}")
                }
                appendLine()
                appendLine(finalized.summary)
                if (finalized.sourceUrl.isNotBlank()) {
                    appendLine()
                    appendLine("Source: ${finalized.sourceUrl}")
                }
                if (!finalized.linkedTaskTitle.isNullOrBlank()) {
                    appendLine("Linked Task: ${finalized.linkedTaskTitle}")
                }
            }.trim()
            saveNote(
                existingId = "kc-note-${finalized.id}",
                title = "[${finalized.sourceType.label}] ${finalized.title}",
                body = noteBody
            )
        }
        return finalized
    }

    suspend fun updateCapturedKnowledgeFields(
        id: String,
        title: String,
        summary: String,
        topic: String
    ): CapturedKnowledgeItem? {
        val existing = capturedKnowledgeDao.findById(id)?.toDomain() ?: return null
        val updated = existing.copy(
            title = DeviceSecurityGuard.redactSensitiveText(title.trim()).ifBlank { existing.title },
            summary = DeviceSecurityGuard.redactSensitiveText(summary.trim()).ifBlank { existing.summary },
            topic = DeviceSecurityGuard.redactSensitiveText(topic.trim()).ifBlank { existing.topic },
            updatedAtMs = System.currentTimeMillis()
        )
        capturedKnowledgeDao.upsert(CapturedKnowledgeEntity.fromDomain(updated))
        return updated
    }

    suspend fun deleteCapturedKnowledge(id: String) {
        capturedKnowledgeDao.deleteById(id)
    }

    suspend fun clearAllCapturedKnowledge() {
        capturedKnowledgeDao.deleteAll()
    }

    // ---- WhatsApp Watch Rules & Action Logs

    suspend fun loadWhatsAppWatchRules(): List<WhatsAppWatchRule> =
        whatsAppRuleDao.getAll().map { it.toDomain() }

    suspend fun upsertWhatsAppWatchRule(rule: WhatsAppWatchRule) {
        val safe = rule.copy(
            name = DeviceSecurityGuard.redactSensitiveText(rule.name.trim()).ifBlank { "WhatsApp Rule" },
            contactOrGroupFilter = DeviceSecurityGuard.redactSensitiveText(rule.contactOrGroupFilter.trim()),
            replyTemplate = DeviceSecurityGuard.redactSensitiveText(rule.replyTemplate.trim()),
            updatedAtMs = System.currentTimeMillis()
        )
        whatsAppRuleDao.upsert(WhatsAppWatchRuleEntity.fromDomain(safe))
    }

    suspend fun deleteWhatsAppWatchRule(id: String) {
        whatsAppRuleDao.deleteById(id)
    }

    suspend fun loadWhatsAppActionLogs(limit: Int = 120): List<WhatsAppActionLogEntry> =
        whatsAppLogDao.getRecent(limit).map { it.toDomain() }

    suspend fun recordWhatsAppActionLog(entry: WhatsAppActionLogEntry) {
        val safe = entry.copy(
            senderOrGroup = DeviceSecurityGuard.redactSensitiveText(entry.senderOrGroup),
            messagePreview = DeviceSecurityGuard.redactSensitiveText(entry.messagePreview),
            draftedReply = DeviceSecurityGuard.redactSensitiveText(entry.draftedReply),
            outcomeNote = DeviceSecurityGuard.redactSensitiveText(entry.outcomeNote)
        )
        whatsAppLogDao.insert(WhatsAppActionLogEntity.fromDomain(safe))
    }

    suspend fun clearWhatsAppActionLogs() {
        whatsAppLogDao.deleteAll()
    }

    // ---- Resumable Multimodal Agent Checkpoints

    suspend fun saveAgentCheckpoint(checkpoint: AgentTaskCheckpoint): AgentTaskCheckpoint {
        val safe = checkpoint.copy(
            goal = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(checkpoint.goal)),
            completedStepsJson = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(checkpoint.completedStepsJson)),
            lastActionJson = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(checkpoint.lastActionJson)),
            lastActionOutcome = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(checkpoint.lastActionOutcome)),
            pendingApprovalJson = checkpoint.pendingApprovalJson?.let {
                DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(it))
            },
            updatedAtMs = if (checkpoint.updatedAtMs > 0L) checkpoint.updatedAtMs else System.currentTimeMillis()
        )
        agentCheckpointDao.upsert(AgentTaskCheckpointEntity.fromDomain(safe))
        return safe
    }

    suspend fun loadAgentCheckpoint(taskId: String): AgentTaskCheckpoint? =
        agentCheckpointDao.findById(taskId)?.toDomain()

    suspend fun loadResumableAgentCheckpoints(): List<AgentTaskCheckpoint> =
        agentCheckpointDao.getResumable().map { it.toDomain() }

    /**
     * Converts any RUNNING agent checkpoint stranded by an OS kill or device reboot into
     * INTERRUPTED while strictly preserving `pendingApprovalJson`, `completedStepsJson`,
     * and `sequenceCounter` so sensitive confirmations are never bypassed on resume.
     */
    suspend fun recoverInterruptedAgentCheckpointsAfterRestart(
        reason: String,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val resumable = loadResumableAgentCheckpoints()
        var transitioned = 0
        for (cp in resumable) {
            if (cp.status == com.jarvis.assistant.domain.model.AgentRunStatus.RUNNING) {
                val safeReason = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(reason))
                val updated = cp.copy(
                    status = com.jarvis.assistant.domain.model.AgentRunStatus.INTERRUPTED,
                    lastActionOutcome = if (cp.pendingApprovalJson != null) {
                        "$safeReason (Pending approval preserved — manual confirmation required)"
                    } else {
                        safeReason
                    },
                    updatedAtMs = nowMs
                )
                agentCheckpointDao.upsert(AgentTaskCheckpointEntity.fromDomain(updated))
                transitioned++
            }
        }
        return transitioned
    }

    suspend fun deleteAgentCheckpoint(taskId: String) {
        agentCheckpointDao.deleteById(taskId)
    }

    private fun computeKnowledgeHash(topic: String, title: String, summary: String, url: String): String {
        val basis = "${topic.lowercase()}|${title.lowercase()}|${summary.lowercase().take(240)}|${url.lowercase()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(basis.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun sanitizeScheduledTask(task: ScheduledTask): ScheduledTask = task.copy(
        title = DeviceSecurityGuard.redactSensitiveText(task.title),
        description = DeviceSecurityGuard.redactSensitiveText(task.description),
        goalPrompt = DeviceSecurityGuard.redactSensitiveText(task.goalPrompt),
        resultSummary = DeviceSecurityGuard.redactSensitiveText(task.resultSummary),
        resultDetails = DeviceSecurityGuard.redactSensitiveText(task.resultDetails),
        interruptionReason = task.interruptionReason?.let { DeviceSecurityGuard.redactSensitiveText(it) },
        errorMessage = task.errorMessage?.let { DeviceSecurityGuard.redactSensitiveText(it) },
        timezoneId = IstTime.ZONE_ID_STRING,
        subtasks = task.subtasks.map { sub ->
            sub.copy(
                title = DeviceSecurityGuard.redactSensitiveText(sub.title),
                outputNote = DeviceSecurityGuard.redactSensitiveText(sub.outputNote)
            )
        }
    )

    companion object {
        private val SECRET_KEYVALUE_PATTERN = Regex(
            """(?i)\b(password|passcode|passwd|pin|otp|one[\s-]*time[\s-]*password|api[\s_-]*key|secret[\s_-]*key|access[\s_-]*token|private[\s_-]*key|cvv|security[\s-]*code)\b\s*[:=is]+\s*\S+"""
        )
        private val INLINE_OTP_PATTERN = Regex(
            """(?i)\b(otp|verification[\s-]*code|pin|passcode|cvv)\b[^0-9\n]{0,16}\b\d{4,8}\b"""
        )
        private val STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "what", "when", "where", "how",
            "can", "you", "your", "are", "was", "were", "have", "has", "about", "from"
        )

        fun detectDisallowedSecretReason(text: String): String? {
            if (SecretRedactor.redact(text) != text) {
                return "API key or bearer token pattern detected"
            }
            if (DeviceSecurityGuard.redactSensitiveText(text) != text) {
                return "OTP, PIN, or payment card number detected"
            }
            if (SECRET_KEYVALUE_PATTERN.containsMatchIn(text)) {
                return "password, PIN, OTP, or API secret phrase detected"
            }
            if (INLINE_OTP_PATTERN.containsMatchIn(text)) {
                return "OTP or verification PIN detected"
            }
            return null
        }
    }
}
