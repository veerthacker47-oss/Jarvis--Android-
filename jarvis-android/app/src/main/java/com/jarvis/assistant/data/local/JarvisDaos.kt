package com.jarvis.assistant.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY updatedAtMs DESC")
    suspend fun getAllConversations(): List<ConversationEntity>

    @Query("SELECT * FROM conversations ORDER BY updatedAtMs DESC")
    fun observeConversations(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM chat_messages WHERE conversationId = :conversationId ORDER BY timestampMs ASC")
    suspend fun getMessagesForConversation(conversationId: String): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages ORDER BY timestampMs ASC")
    suspend fun getAllMessages(): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages ORDER BY timestampMs ASC")
    fun observeAllMessages(): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE content LIKE '%' || :query || '%' ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun searchMessages(query: String, limit: Int = 50): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages WHERE id = :id LIMIT 1")
    suspend fun findMessageById(id: String): ChatMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversation(entity: ConversationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(messages: List<ChatMessageEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessagesIfAbsent(messages: List<ChatMessageEntity>)

    @Query(
        "UPDATE chat_messages SET sender = :sender, content = :content, providerUsed = :providerUsed, modelUsed = :modelUsed, " +
            "generatedImagesJson = :generatedImagesJson, researchMetaJson = :researchMetaJson, citationsJson = :citationsJson " +
            "WHERE id = :messageId"
    )
    suspend fun updateMessage(
        messageId: String,
        sender: String,
        content: String,
        providerUsed: String?,
        modelUsed: String?,
        generatedImagesJson: String = "[]",
        researchMetaJson: String? = null,
        citationsJson: String = "[]"
    )

    @Query("UPDATE conversations SET title = :title, updatedAtMs = :updatedAtMs WHERE id = :conversationId")
    suspend fun updateConversationMeta(conversationId: String, title: String, updatedAtMs: Long)

    @Query("DELETE FROM conversations WHERE id = :conversationId")
    suspend fun deleteConversationById(conversationId: String)

    @Transaction
    suspend fun appendMessagesAndUpdateMeta(
        conversationId: String,
        title: String,
        updatedAtMs: Long,
        messages: List<ChatMessageEntity>
    ) {
        updateConversationMeta(conversationId, title, updatedAtMs)
        upsertMessages(messages)
    }
}

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY updatedAtMs DESC")
    suspend fun getAll(): List<MemoryEntity>

    @Query(
        "SELECT * FROM memories WHERE category LIKE '%' || :query || '%' OR content LIKE '%' || :query || '%' ORDER BY updatedAtMs DESC"
    )
    suspend fun search(query: String): List<MemoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MemoryEntity)

    @Update
    suspend fun update(entity: MemoryEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM memories")
    suspend fun deleteAll()
}

@Dao
interface NoteDao {
    @Query("SELECT * FROM notes ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<NoteEntity>>

    @Query("SELECT * FROM notes ORDER BY updatedAtMs DESC")
    suspend fun getAll(): List<NoteEntity>

    @Query(
        "SELECT * FROM notes WHERE title LIKE '%' || :query || '%' OR body LIKE '%' || :query || '%' ORDER BY updatedAtMs DESC"
    )
    suspend fun search(query: String): List<NoteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: NoteEntity)

    @Update
    suspend fun update(entity: NoteEntity)

    @Query("DELETE FROM notes WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface ReminderDao {
    @Query("SELECT * FROM reminders ORDER BY scheduledEpochMs ASC")
    fun observeAll(): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders ORDER BY scheduledEpochMs ASC")
    suspend fun getAll(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): ReminderEntity?

    @Query("SELECT * FROM reminders WHERE completed = 0 AND cancelled = 0 ORDER BY scheduledEpochMs ASC")
    suspend fun getActiveReminders(): List<ReminderEntity>

    @Query("SELECT * FROM reminders WHERE completed = 0 AND cancelled = 0 AND scheduledEpochMs < :nowMs ORDER BY scheduledEpochMs ASC")
    suspend fun getOverdueActiveReminders(nowMs: Long): List<ReminderEntity>

    @Query(
        "SELECT * FROM reminders WHERE title LIKE '%' || :query || '%' OR description LIKE '%' || :query || '%' ORDER BY scheduledEpochMs ASC"
    )
    suspend fun search(query: String): List<ReminderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ReminderEntity)

    @Update
    suspend fun update(entity: ReminderEntity)

    @Query("DELETE FROM reminders WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface ExecutionHistoryDao {
    @Query("SELECT * FROM execution_history ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<ExecutionHistoryEntity>>

    @Query("SELECT * FROM execution_history ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 200): List<ExecutionHistoryEntity>

    @Query(
        "SELECT * FROM execution_history WHERE agentName LIKE '%' || :query || '%' OR summary LIKE '%' || :query || '%' OR status LIKE '%' || :query || '%' OR resultDetails LIKE '%' || :query || '%' ORDER BY timestampMs DESC"
    )
    suspend fun search(query: String): List<ExecutionHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ExecutionHistoryEntity)

    @Query("DELETE FROM execution_history WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM execution_history")
    suspend fun deleteAll()
}

@Dao
interface ScheduledTaskDao {
    @Query("SELECT * FROM scheduled_tasks ORDER BY scheduledStartMs ASC")
    fun observeAllTasks(): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM task_subtasks ORDER BY orderIndex ASC")
    fun observeAllSubtasks(): Flow<List<TaskSubtaskEntity>>

    @Query("SELECT * FROM scheduled_tasks ORDER BY scheduledStartMs ASC")
    suspend fun getAllTasks(): List<ScheduledTaskEntity>

    @Query("SELECT * FROM task_subtasks WHERE taskId = :taskId ORDER BY orderIndex ASC")
    suspend fun getSubtasksForTask(taskId: String): List<TaskSubtaskEntity>

    @Query("SELECT * FROM task_subtasks ORDER BY orderIndex ASC")
    suspend fun getAllSubtasks(): List<TaskSubtaskEntity>

    @Query("SELECT * FROM scheduled_tasks WHERE id = :taskId LIMIT 1")
    suspend fun findTaskById(taskId: String): ScheduledTaskEntity?

    @Query("SELECT * FROM scheduled_tasks WHERE status IN (:statuses) ORDER BY scheduledStartMs ASC")
    suspend fun getTasksByStatuses(statuses: List<String>): List<ScheduledTaskEntity>

    @Query(
        "SELECT * FROM scheduled_tasks WHERE title LIKE '%' || :query || '%' OR description LIKE '%' || :query || '%' OR resultSummary LIKE '%' || :query || '%' OR assignedAgentName LIKE '%' || :query || '%' ORDER BY scheduledStartMs ASC"
    )
    suspend fun searchTasks(query: String): List<ScheduledTaskEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(entity: ScheduledTaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTasks(entities: List<ScheduledTaskEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSubtasks(entities: List<TaskSubtaskEntity>)

    @Query("DELETE FROM task_subtasks WHERE taskId = :taskId")
    suspend fun deleteSubtasksForTask(taskId: String)

    @Query("DELETE FROM scheduled_tasks WHERE id = :taskId")
    suspend fun deleteTaskById(taskId: String)

    @Query("UPDATE scheduled_tasks SET reportedToUser = 1, updatedAtMs = :nowMs WHERE status = 'COMPLETED' AND reportedToUser = 0")
    suspend fun markAllCompletedReported(nowMs: Long)

    @Query("DELETE FROM scheduled_tasks WHERE status IN ('COMPLETED', 'CANCELLED')")
    suspend fun clearCompletedAndCancelled()

    @Transaction
    suspend fun upsertTaskWithSubtasks(task: ScheduledTaskEntity, subtasks: List<TaskSubtaskEntity>) {
        upsertTask(task)
        deleteSubtasksForTask(task.id)
        if (subtasks.isNotEmpty()) {
            upsertSubtasks(subtasks)
        }
    }
}

@Dao
interface BrowserResearchHistoryDao {
    @Query("SELECT * FROM browser_research_history ORDER BY observedAtMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<BrowserResearchHistoryEntity>>

    @Query("SELECT * FROM browser_research_history ORDER BY observedAtMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 200): List<BrowserResearchHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: BrowserResearchHistoryEntity)

    @Query("DELETE FROM browser_research_history")
    suspend fun deleteAll()
}

@Dao
interface CapturedKnowledgeDao {
    @Query("SELECT * FROM captured_knowledge ORDER BY observedAtMs DESC LIMIT :limit")
    fun observeAll(limit: Int = 300): Flow<List<CapturedKnowledgeEntity>>

    @Query("SELECT * FROM captured_knowledge ORDER BY observedAtMs DESC LIMIT :limit")
    suspend fun getAll(limit: Int = 300): List<CapturedKnowledgeEntity>

    @Query("SELECT * FROM captured_knowledge WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): CapturedKnowledgeEntity?

    @Query("SELECT * FROM captured_knowledge WHERE contentHash = :hash LIMIT 1")
    suspend fun findByHash(hash: String): CapturedKnowledgeEntity?

    @Query("SELECT * FROM captured_knowledge WHERE sourceUrl != '' AND LOWER(sourceUrl) = LOWER(:url) LIMIT 1")
    suspend fun findByUrl(url: String): CapturedKnowledgeEntity?

    @Query(
        "SELECT * FROM captured_knowledge WHERE title LIKE '%' || :query || '%' OR summary LIKE '%' || :query || '%' OR topic LIKE '%' || :query || '%' OR sourceApp LIKE '%' || :query || '%' ORDER BY observedAtMs DESC"
    )
    suspend fun search(query: String): List<CapturedKnowledgeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: CapturedKnowledgeEntity)

    @Query("DELETE FROM captured_knowledge WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM captured_knowledge")
    suspend fun deleteAll()
}

@Dao
interface WhatsAppWatchRuleDao {
    @Query("SELECT * FROM whatsapp_watch_rules ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<WhatsAppWatchRuleEntity>>

    @Query("SELECT * FROM whatsapp_watch_rules ORDER BY updatedAtMs DESC")
    suspend fun getAll(): List<WhatsAppWatchRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WhatsAppWatchRuleEntity)

    @Query("DELETE FROM whatsapp_watch_rules WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface WhatsAppActionLogDao {
    @Query("SELECT * FROM whatsapp_action_logs ORDER BY observedAtMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 120): Flow<List<WhatsAppActionLogEntity>>

    @Query("SELECT * FROM whatsapp_action_logs ORDER BY observedAtMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 120): List<WhatsAppActionLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: WhatsAppActionLogEntity)

    @Query("DELETE FROM whatsapp_action_logs")
    suspend fun deleteAll()
}

@Dao
interface TimerDao {
    @Query("SELECT * FROM timers ORDER BY targetEpochMs ASC")
    fun observeAll(): Flow<List<TimerEntity>>

    @Query("SELECT * FROM timers ORDER BY targetEpochMs ASC")
    suspend fun getAll(): List<TimerEntity>

    @Query("SELECT * FROM timers WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): TimerEntity?

    @Query("SELECT * FROM timers WHERE completed = 0 AND cancelled = 0 ORDER BY targetEpochMs ASC")
    suspend fun getActiveTimers(): List<TimerEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TimerEntity)

    @Query("DELETE FROM timers WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface AgentCheckpointDao {
    @Query("SELECT * FROM agent_task_checkpoints ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<AgentTaskCheckpointEntity>>

    @Query("SELECT * FROM agent_task_checkpoints WHERE status NOT IN ('COMPLETED', 'FAILED', 'CANCELLED') ORDER BY updatedAtMs DESC")
    fun observeResumable(): Flow<List<AgentTaskCheckpointEntity>>

    @Query("SELECT * FROM agent_task_checkpoints WHERE taskId = :taskId LIMIT 1")
    suspend fun findById(taskId: String): AgentTaskCheckpointEntity?

    @Query("SELECT * FROM agent_task_checkpoints WHERE status NOT IN ('COMPLETED', 'FAILED', 'CANCELLED') ORDER BY updatedAtMs DESC")
    suspend fun getResumable(): List<AgentTaskCheckpointEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: AgentTaskCheckpointEntity)

    @Query("DELETE FROM agent_task_checkpoints WHERE taskId = :taskId")
    suspend fun deleteById(taskId: String)
}

