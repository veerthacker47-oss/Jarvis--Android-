package com.jarvis.assistant.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.domain.model.AgentTaskCheckpoint
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.BrowserResearchHistoryEntry
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.ChatAttachment
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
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
import com.jarvis.assistant.domain.model.TaskCategory
import com.jarvis.assistant.domain.model.TaskResourceLockGroup
import com.jarvis.assistant.domain.model.TaskSourceReference
import com.jarvis.assistant.domain.model.TaskSubtask
import com.jarvis.assistant.domain.model.TaskSubtaskStatus
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.domain.model.WhatsAppActionLogEntry
import com.jarvis.assistant.domain.model.WhatsAppActionOutcomeStatus
import com.jarvis.assistant.domain.model.WhatsAppWatchRule
import com.jarvis.assistant.time.IstTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val entityJson = Json { ignoreUnknownKeys = true }

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val updatedAtMs: Long
) {
    fun toDomain(messages: List<ChatMessage>): ChatConversation = ChatConversation(
        id = id,
        title = title,
        messages = messages,
        updatedAtMs = updatedAtMs
    )
}

@Entity(
    tableName = "chat_messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversationId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["conversationId", "timestampMs"])]
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    val sender: String,
    val content: String,
    val timestampMs: Long,
    val viaVoice: Boolean,
    val providerUsed: String?,
    val modelUsed: String?,
    val attachmentsJson: String = "[]",
    val generatedImagesJson: String = "[]",
    val researchMetaJson: String? = null,
    val citationsJson: String = "[]"
) {
    fun toDomain(): ChatMessage {
        val attachments = runCatching {
            entityJson.decodeFromString<List<ChatAttachment>>(attachmentsJson)
        }.getOrDefault(emptyList())
        val generatedImages = runCatching {
            entityJson.decodeFromString<List<GeneratedImageArtifact>>(generatedImagesJson)
        }.getOrDefault(emptyList())
        val researchActivity = researchMetaJson?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { entityJson.decodeFromString<ResearchActivitySummary>(raw) }.getOrNull()
        }
        val citations = runCatching {
            entityJson.decodeFromString<List<SourceCitation>>(citationsJson)
        }.getOrDefault(emptyList())

        return ChatMessage(
            id = id,
            sender = runCatching { MessageSender.valueOf(sender) }.getOrDefault(MessageSender.ASSISTANT),
            content = content,
            timestampMs = timestampMs,
            viaVoice = viaVoice,
            providerUsed = providerUsed,
            modelUsed = modelUsed,
            attachments = attachments,
            generatedImages = generatedImages,
            researchActivity = researchActivity,
            citations = citations
        )
    }

    companion object {
        fun fromDomain(conversationId: String, msg: ChatMessage): ChatMessageEntity = ChatMessageEntity(
            id = msg.id,
            conversationId = conversationId,
            sender = msg.sender.name,
            content = msg.content,
            timestampMs = msg.timestampMs,
            viaVoice = msg.viaVoice,
            providerUsed = msg.providerUsed,
            modelUsed = msg.modelUsed,
            attachmentsJson = entityJson.encodeToString(msg.attachments),
            generatedImagesJson = entityJson.encodeToString(msg.generatedImages),
            researchMetaJson = msg.researchActivity?.let { entityJson.encodeToString(it) },
            citationsJson = entityJson.encodeToString(msg.citations)
        )
    }
}

@Entity(
    tableName = "memories",
    indices = [Index(value = ["updatedAtMs"])]
)
data class MemoryEntity(
    @PrimaryKey val id: String,
    val category: String,
    val content: String,
    val updatedAtMs: Long,
    val canonicalCategory: String = MemoryCategory.USER_MEMORY.name,
    val source: String = "manual",
    val pinned: Boolean = false
) {
    fun toDomain(): MemoryEntry {
        val parsedScope = runCatching { MemoryCategory.valueOf(canonicalCategory) }
            .getOrElse { MemoryCategory.fromLabel(category) }
        return MemoryEntry(
            id = id,
            category = category,
            content = content,
            updatedAtMs = updatedAtMs,
            canonicalCategory = parsedScope,
            source = source,
            pinned = pinned
        )
    }

    companion object {
        fun fromDomain(entry: MemoryEntry): MemoryEntity = MemoryEntity(
            id = entry.id,
            category = entry.category,
            content = entry.content,
            updatedAtMs = entry.updatedAtMs,
            canonicalCategory = entry.canonicalCategory.name,
            source = entry.source,
            pinned = entry.pinned
        )
    }
}

@Entity(
    tableName = "timers",
    indices = [Index(value = ["targetEpochMs"])]
)
data class TimerEntity(
    @PrimaryKey val id: String,
    val label: String,
    val durationMs: Long,
    val targetEpochMs: Long,
    val completed: Boolean = false,
    val cancelled: Boolean = false,
    val createdAtMs: Long = 0L,
    val statusNote: String = "Running"
) {
    fun toDomain(): TimerEntry = TimerEntry(
        id = id,
        label = label,
        durationMs = durationMs,
        targetEpochMs = targetEpochMs,
        completed = completed,
        cancelled = cancelled,
        createdAtMs = createdAtMs,
        statusNote = statusNote
    )

    companion object {
        fun fromDomain(entry: TimerEntry): TimerEntity = TimerEntity(
            id = entry.id,
            label = entry.label,
            durationMs = entry.durationMs,
            targetEpochMs = entry.targetEpochMs,
            completed = entry.completed,
            cancelled = entry.cancelled,
            createdAtMs = entry.createdAtMs,
            statusNote = entry.statusNote
        )
    }
}

@Entity(
    tableName = "notes",
    indices = [Index(value = ["updatedAtMs"])]
)
data class NoteEntity(
    @PrimaryKey val id: String,
    val title: String,
    val body: String,
    val updatedAtMs: Long
) {
    fun toDomain(): NoteEntry = NoteEntry(
        id = id,
        title = title,
        body = body,
        updatedAtMs = updatedAtMs
    )

    companion object {
        fun fromDomain(entry: NoteEntry): NoteEntity = NoteEntity(
            id = entry.id,
            title = entry.title,
            body = entry.body,
            updatedAtMs = entry.updatedAtMs
        )
    }
}

@Entity(
    tableName = "reminders",
    indices = [Index(value = ["scheduledEpochMs"])]
)
data class ReminderEntity(
    @PrimaryKey val id: String,
    val title: String,
    val description: String,
    val scheduledEpochMs: Long,
    val timezoneId: String,
    val recurrenceRule: String = RecurrenceRule.NONE.name,
    val recurrenceDayOfWeek: Int? = null,
    val completed: Boolean = false,
    val cancelled: Boolean = false,
    val missed: Boolean = false,
    val lastTriggeredMs: Long? = null,
    val createdAtMs: Long = 0L,
    val statusNote: String = "Scheduled"
) {
    fun toDomain(): ReminderEntry = ReminderEntry(
        id = id,
        title = title,
        description = description,
        scheduledEpochMs = scheduledEpochMs,
        timezoneId = timezoneId,
        recurrenceRule = runCatching { RecurrenceRule.valueOf(recurrenceRule) }.getOrDefault(RecurrenceRule.NONE),
        recurrenceDayOfWeek = recurrenceDayOfWeek,
        completed = completed,
        cancelled = cancelled,
        missed = missed,
        lastTriggeredMs = lastTriggeredMs,
        createdAtMs = createdAtMs,
        statusNote = statusNote
    )

    companion object {
        fun fromDomain(entry: ReminderEntry): ReminderEntity = ReminderEntity(
            id = entry.id,
            title = entry.title,
            description = entry.description,
            scheduledEpochMs = entry.scheduledEpochMs,
            timezoneId = entry.timezoneId,
            recurrenceRule = entry.recurrenceRule.name,
            recurrenceDayOfWeek = entry.recurrenceDayOfWeek,
            completed = entry.completed,
            cancelled = entry.cancelled,
            missed = entry.missed,
            lastTriggeredMs = entry.lastTriggeredMs,
            createdAtMs = entry.createdAtMs,
            statusNote = entry.statusNote
        )
    }
}

@Entity(
    tableName = "execution_history",
    indices = [Index(value = ["timestampMs"])]
)
data class ExecutionHistoryEntity(
    @PrimaryKey val id: String,
    val agentName: String,
    val summary: String,
    val status: String,
    val resultDetails: String = "",
    val timestampMs: Long
) {
    fun toDomain(): ExecutionHistoryEntry = ExecutionHistoryEntry(
        id = id,
        agentName = agentName,
        summary = summary,
        status = status,
        resultDetails = resultDetails,
        timestampMs = timestampMs
    )

    companion object {
        fun fromDomain(entry: ExecutionHistoryEntry): ExecutionHistoryEntity = ExecutionHistoryEntity(
            id = entry.id,
            agentName = entry.agentName,
            summary = entry.summary,
            status = entry.status,
            resultDetails = entry.resultDetails,
            timestampMs = entry.timestampMs
        )
    }
}

@Entity(
    tableName = "scheduled_tasks",
    indices = [
        Index(value = ["scheduledStartMs"]),
        Index(value = ["planId"]),
        Index(value = ["status"])
    ]
)
data class ScheduledTaskEntity(
    @PrimaryKey val id: String,
    val planId: String,
    val title: String,
    val description: String,
    val goalPrompt: String,
    val assignedAgentId: String,
    val assignedAgentName: String,
    val category: String = TaskCategory.GENERAL.name,
    val resourceLockGroup: String = TaskResourceLockGroup.NONE.name,
    val scheduledStartMs: Long,
    val expectedDurationMinutes: Int = 15,
    val actualStartMs: Long? = null,
    val actualEndMs: Long? = null,
    val status: String = AutonomousTaskStatus.SCHEDULED.name,
    val continueBeyondExpectedWindow: Boolean = true,
    val dependsOnTaskIdsJson: String = "[]",
    val targetUrlsJson: String = "[]",
    val resultSummary: String = "",
    val resultDetails: String = "",
    val sourceReferencesJson: String = "[]",
    val interruptionReason: String? = null,
    val errorMessage: String? = null,
    val retryCount: Int = 0,
    val reportedToUser: Boolean = false,
    val timezoneId: String = IstTime.ZONE_ID_STRING,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L
) {
    fun toDomain(subtasks: List<TaskSubtask> = emptyList()): ScheduledTask {
        val deps = runCatching {
            entityJson.decodeFromString<List<String>>(dependsOnTaskIdsJson)
        }.getOrDefault(emptyList())
        val urls = runCatching {
            entityJson.decodeFromString<List<String>>(targetUrlsJson)
        }.getOrDefault(emptyList())
        val refs = runCatching {
            entityJson.decodeFromString<List<TaskSourceReference>>(sourceReferencesJson)
        }.getOrDefault(emptyList())

        return ScheduledTask(
            id = id,
            planId = planId,
            title = title,
            description = description,
            goalPrompt = goalPrompt,
            assignedAgentId = assignedAgentId,
            assignedAgentName = assignedAgentName,
            category = runCatching { TaskCategory.valueOf(category) }.getOrDefault(TaskCategory.GENERAL),
            resourceLockGroup = runCatching { TaskResourceLockGroup.valueOf(resourceLockGroup) }
                .getOrDefault(TaskResourceLockGroup.NONE),
            scheduledStartMs = scheduledStartMs,
            expectedDurationMinutes = expectedDurationMinutes,
            actualStartMs = actualStartMs,
            actualEndMs = actualEndMs,
            status = runCatching { AutonomousTaskStatus.valueOf(status) }
                .getOrDefault(AutonomousTaskStatus.SCHEDULED),
            continueBeyondExpectedWindow = continueBeyondExpectedWindow,
            dependsOnTaskIds = deps,
            targetUrls = urls,
            resultSummary = resultSummary,
            resultDetails = resultDetails,
            sourceReferences = refs,
            interruptionReason = interruptionReason,
            errorMessage = errorMessage,
            retryCount = retryCount,
            reportedToUser = reportedToUser,
            timezoneId = timezoneId.ifBlank { IstTime.ZONE_ID_STRING },
            subtasks = subtasks.sortedBy { it.orderIndex },
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs
        )
    }

    companion object {
        fun fromDomain(task: ScheduledTask): ScheduledTaskEntity = ScheduledTaskEntity(
            id = task.id,
            planId = task.planId,
            title = task.title,
            description = task.description,
            goalPrompt = task.goalPrompt,
            assignedAgentId = task.assignedAgentId,
            assignedAgentName = task.assignedAgentName,
            category = task.category.name,
            resourceLockGroup = task.resourceLockGroup.name,
            scheduledStartMs = task.scheduledStartMs,
            expectedDurationMinutes = task.expectedDurationMinutes,
            actualStartMs = task.actualStartMs,
            actualEndMs = task.actualEndMs,
            status = task.status.name,
            continueBeyondExpectedWindow = task.continueBeyondExpectedWindow,
            dependsOnTaskIdsJson = entityJson.encodeToString(task.dependsOnTaskIds),
            targetUrlsJson = entityJson.encodeToString(task.targetUrls),
            resultSummary = task.resultSummary,
            resultDetails = task.resultDetails,
            sourceReferencesJson = entityJson.encodeToString(task.sourceReferences),
            interruptionReason = task.interruptionReason,
            errorMessage = task.errorMessage,
            retryCount = task.retryCount,
            reportedToUser = task.reportedToUser,
            timezoneId = task.timezoneId.ifBlank { IstTime.ZONE_ID_STRING },
            createdAtMs = task.createdAtMs,
            updatedAtMs = task.updatedAtMs
        )
    }
}

@Entity(
    tableName = "task_subtasks",
    foreignKeys = [
        ForeignKey(
            entity = ScheduledTaskEntity::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["taskId", "orderIndex"])]
)
data class TaskSubtaskEntity(
    @PrimaryKey val id: String,
    val taskId: String,
    val orderIndex: Int,
    val title: String,
    val status: String = TaskSubtaskStatus.PENDING.name,
    val outputNote: String = "",
    val updatedAtMs: Long = 0L
) {
    fun toDomain(): TaskSubtask = TaskSubtask(
        id = id,
        taskId = taskId,
        orderIndex = orderIndex,
        title = title,
        status = runCatching { TaskSubtaskStatus.valueOf(status) }.getOrDefault(TaskSubtaskStatus.PENDING),
        outputNote = outputNote,
        updatedAtMs = updatedAtMs
    )

    companion object {
        fun fromDomain(subtask: TaskSubtask): TaskSubtaskEntity = TaskSubtaskEntity(
            id = subtask.id,
            taskId = subtask.taskId,
            orderIndex = subtask.orderIndex,
            title = subtask.title,
            status = subtask.status.name,
            outputNote = subtask.outputNote,
            updatedAtMs = subtask.updatedAtMs
        )
    }
}

@Entity(
    tableName = "browser_research_history",
    indices = [Index(value = ["observedAtMs"])]
)
data class BrowserResearchHistoryEntity(
    @PrimaryKey val id: String,
    val taskId: String? = null,
    val agentName: String,
    val url: String,
    val pageTitle: String,
    val extractedFacts: String,
    val observedAtMs: Long
) {
    fun toDomain(): BrowserResearchHistoryEntry = BrowserResearchHistoryEntry(
        id = id,
        taskId = taskId,
        agentName = agentName,
        url = url,
        pageTitle = pageTitle,
        extractedFacts = extractedFacts,
        observedAtMs = observedAtMs
    )

    companion object {
        fun fromDomain(entry: BrowserResearchHistoryEntry): BrowserResearchHistoryEntity =
            BrowserResearchHistoryEntity(
                id = entry.id,
                taskId = entry.taskId,
                agentName = entry.agentName,
                url = entry.url,
                pageTitle = entry.pageTitle,
                extractedFacts = entry.extractedFacts,
                observedAtMs = entry.observedAtMs
            )
    }
}

@Entity(
    tableName = "captured_knowledge",
    indices = [
        Index(value = ["observedAtMs"]),
        Index(value = ["topic"]),
        Index(value = ["contentHash"]),
        Index(value = ["crossAppGroupId"])
    ]
)
data class CapturedKnowledgeEntity(
    @PrimaryKey val id: String,
    val title: String,
    val summary: String,
    val topic: String,
    val sourceType: String,
    val sourceApp: String,
    val sourceUrl: String = "",
    val observedAtMs: Long,
    val linkedTaskId: String? = null,
    val linkedTaskTitle: String? = null,
    val verificationStatus: String,
    val confidenceScore: Float,
    val contentHash: String,
    val crossAppGroupId: String? = null,
    val evidenceClassification: String = "",
    val updatedAtMs: Long
) {
    fun toDomain(): CapturedKnowledgeItem = CapturedKnowledgeItem(
        id = id,
        title = title,
        summary = summary,
        topic = topic,
        sourceType = runCatching { KnowledgeSourceType.valueOf(sourceType) }.getOrDefault(KnowledgeSourceType.AGENT_NOTE),
        sourceApp = sourceApp,
        sourceUrl = sourceUrl,
        observedAtMs = observedAtMs,
        linkedTaskId = linkedTaskId,
        linkedTaskTitle = linkedTaskTitle,
        verificationStatus = runCatching { VerificationStatus.valueOf(verificationStatus) }.getOrDefault(VerificationStatus.SCREEN_OBSERVED),
        confidenceScore = confidenceScore,
        contentHash = contentHash,
        crossAppGroupId = crossAppGroupId,
        evidenceClassification = evidenceClassification,
        updatedAtMs = updatedAtMs
    )

    companion object {
        fun fromDomain(item: CapturedKnowledgeItem): CapturedKnowledgeEntity = CapturedKnowledgeEntity(
            id = item.id,
            title = item.title,
            summary = item.summary,
            topic = item.topic,
            sourceType = item.sourceType.name,
            sourceApp = item.sourceApp,
            sourceUrl = item.sourceUrl,
            observedAtMs = item.observedAtMs,
            linkedTaskId = item.linkedTaskId,
            linkedTaskTitle = item.linkedTaskTitle,
            verificationStatus = item.verificationStatus.name,
            confidenceScore = item.confidenceScore,
            contentHash = item.contentHash,
            crossAppGroupId = item.crossAppGroupId,
            evidenceClassification = item.evidenceClassification,
            updatedAtMs = item.updatedAtMs
        )
    }
}

@Entity(
    tableName = "whatsapp_watch_rules",
    indices = [Index(value = ["updatedAtMs"])]
)
data class WhatsAppWatchRuleEntity(
    @PrimaryKey val id: String,
    val name: String,
    val contactOrGroupFilter: String = "",
    val topicKeywordsJson: String = "[]",
    val replyTemplate: String,
    val autoSendApproved: Boolean = false,
    val captureNotesAutomatically: Boolean = true,
    val enabled: Boolean = true,
    val updatedAtMs: Long = 0L
) {
    fun toDomain(): WhatsAppWatchRule {
        val keywords = runCatching {
            entityJson.decodeFromString<List<String>>(topicKeywordsJson)
        }.getOrDefault(emptyList())
        return WhatsAppWatchRule(
            id = id,
            name = name,
            contactOrGroupFilter = contactOrGroupFilter,
            topicKeywords = keywords,
            replyTemplate = replyTemplate,
            autoSendApproved = autoSendApproved,
            captureNotesAutomatically = captureNotesAutomatically,
            enabled = enabled,
            updatedAtMs = updatedAtMs
        )
    }

    companion object {
        fun fromDomain(rule: WhatsAppWatchRule): WhatsAppWatchRuleEntity = WhatsAppWatchRuleEntity(
            id = rule.id,
            name = rule.name,
            contactOrGroupFilter = rule.contactOrGroupFilter,
            topicKeywordsJson = entityJson.encodeToString(rule.topicKeywords),
            replyTemplate = rule.replyTemplate,
            autoSendApproved = rule.autoSendApproved,
            captureNotesAutomatically = rule.captureNotesAutomatically,
            enabled = rule.enabled,
            updatedAtMs = rule.updatedAtMs
        )
    }
}

@Entity(
    tableName = "whatsapp_action_logs",
    indices = [Index(value = ["observedAtMs"])]
)
data class WhatsAppActionLogEntity(
    @PrimaryKey val id: String,
    val senderOrGroup: String,
    val messagePreview: String,
    val matchedRuleId: String? = null,
    val matchedRuleName: String? = null,
    val draftedReply: String = "",
    val outcomeStatus: String,
    val outcomeNote: String,
    val observedAtMs: Long
) {
    fun toDomain(): WhatsAppActionLogEntry = WhatsAppActionLogEntry(
        id = id,
        senderOrGroup = senderOrGroup,
        messagePreview = messagePreview,
        matchedRuleId = matchedRuleId,
        matchedRuleName = matchedRuleName,
        draftedReply = draftedReply,
        outcomeStatus = runCatching { WhatsAppActionOutcomeStatus.valueOf(outcomeStatus) }
            .getOrDefault(WhatsAppActionOutcomeStatus.NOTE_CAPTURED),
        outcomeNote = outcomeNote,
        observedAtMs = observedAtMs
    )

    companion object {
        fun fromDomain(entry: WhatsAppActionLogEntry): WhatsAppActionLogEntity = WhatsAppActionLogEntity(
            id = entry.id,
            senderOrGroup = entry.senderOrGroup,
            messagePreview = entry.messagePreview,
            matchedRuleId = entry.matchedRuleId,
            matchedRuleName = entry.matchedRuleName,
            draftedReply = entry.draftedReply,
            outcomeStatus = entry.outcomeStatus.name,
            outcomeNote = entry.outcomeNote,
            observedAtMs = entry.observedAtMs
        )
    }
}

@Entity(
    tableName = "agent_task_checkpoints",
    indices = [
        Index(value = ["updatedAtMs"]),
        Index(value = ["status"])
    ]
)
data class AgentTaskCheckpointEntity(
    @PrimaryKey val taskId: String,
    val goal: String,
    val planJson: String = "[]",
    val completedStepsJson: String = "[]",
    val currentStepIndex: Int = 0,
    val lastScreenDigest: String = "",
    val lastScreenStateVersion: Long = 0L,
    val lastActionJson: String = "",
    val lastActionOutcome: String = "",
    val activeProviderName: String = "",
    val activeModelId: String = "",
    val pendingApprovalJson: String? = null,
    val status: String = AgentRunStatus.RUNNING.name,
    val sequenceCounter: Int = 0,
    val updatedAtMs: Long = 0L
) {
    fun toDomain(): AgentTaskCheckpoint = AgentTaskCheckpoint(
        taskId = taskId,
        goal = goal,
        planJson = planJson,
        completedStepsJson = completedStepsJson,
        currentStepIndex = currentStepIndex,
        lastScreenDigest = lastScreenDigest,
        lastScreenStateVersion = lastScreenStateVersion,
        lastActionJson = lastActionJson,
        lastActionOutcome = lastActionOutcome,
        activeProviderName = activeProviderName,
        activeModelId = activeModelId,
        pendingApprovalJson = pendingApprovalJson,
        status = runCatching { AgentRunStatus.valueOf(status) }.getOrDefault(AgentRunStatus.PAUSED),
        sequenceCounter = sequenceCounter,
        updatedAtMs = updatedAtMs
    )

    companion object {
        fun fromDomain(checkpoint: AgentTaskCheckpoint): AgentTaskCheckpointEntity = AgentTaskCheckpointEntity(
            taskId = checkpoint.taskId,
            goal = checkpoint.goal,
            planJson = checkpoint.planJson,
            completedStepsJson = checkpoint.completedStepsJson,
            currentStepIndex = checkpoint.currentStepIndex,
            lastScreenDigest = checkpoint.lastScreenDigest,
            lastScreenStateVersion = checkpoint.lastScreenStateVersion,
            lastActionJson = checkpoint.lastActionJson,
            lastActionOutcome = checkpoint.lastActionOutcome,
            activeProviderName = checkpoint.activeProviderName,
            activeModelId = checkpoint.activeModelId,
            pendingApprovalJson = checkpoint.pendingApprovalJson,
            status = checkpoint.status.name,
            sequenceCounter = checkpoint.sequenceCounter,
            updatedAtMs = checkpoint.updatedAtMs
        )
    }
}

