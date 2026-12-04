package com.jarvis.assistant.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.NoteEntry
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry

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
    val modelUsed: String?
) {
    fun toDomain(): ChatMessage = ChatMessage(
        id = id,
        sender = runCatching { MessageSender.valueOf(sender) }.getOrDefault(MessageSender.ASSISTANT),
        content = content,
        timestampMs = timestampMs,
        viaVoice = viaVoice,
        providerUsed = providerUsed,
        modelUsed = modelUsed
    )

    companion object {
        fun fromDomain(conversationId: String, msg: ChatMessage): ChatMessageEntity = ChatMessageEntity(
            id = msg.id,
            conversationId = conversationId,
            sender = msg.sender.name,
            content = msg.content,
            timestampMs = msg.timestampMs,
            viaVoice = msg.viaVoice,
            providerUsed = msg.providerUsed,
            modelUsed = msg.modelUsed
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
    val updatedAtMs: Long
) {
    fun toDomain(): MemoryEntry = MemoryEntry(
        id = id,
        category = category,
        content = content,
        updatedAtMs = updatedAtMs
    )

    companion object {
        fun fromDomain(entry: MemoryEntry): MemoryEntity = MemoryEntity(
            id = entry.id,
            category = entry.category,
            content = entry.content,
            updatedAtMs = entry.updatedAtMs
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
