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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversation(entity: ConversationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(messages: List<ChatMessageEntity>)

    @Query("UPDATE chat_messages SET sender = :sender, content = :content, providerUsed = :providerUsed, modelUsed = :modelUsed WHERE id = :messageId")
    suspend fun updateMessage(
        messageId: String,
        sender: String,
        content: String,
        providerUsed: String?,
        modelUsed: String?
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
