package com.jarvis.assistant.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object JarvisDatabaseMigrations {
    /**
     * Non-destructive schema migration from v1 to v2 adding recurrence metadata,
     * cancellation/missed tracking, trigger timestamps, and task result details.
     */
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE reminders ADD COLUMN recurrenceRule TEXT NOT NULL DEFAULT 'NONE'")
            db.execSQL("ALTER TABLE reminders ADD COLUMN recurrenceDayOfWeek INTEGER")
            db.execSQL("ALTER TABLE reminders ADD COLUMN cancelled INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE reminders ADD COLUMN missed INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE reminders ADD COLUMN lastTriggeredMs INTEGER")
            db.execSQL("ALTER TABLE reminders ADD COLUMN createdAtMs INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE execution_history ADD COLUMN resultDetails TEXT NOT NULL DEFAULT ''")
        }
    }

    /**
     * Non-destructive schema migration from v2 to v3 adding persistent autonomous task plans,
     * subtasks/checkpoints, and verified browser/research observation history.
     */
    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS scheduled_tasks (
                    id TEXT NOT NULL PRIMARY KEY,
                    planId TEXT NOT NULL,
                    title TEXT NOT NULL,
                    description TEXT NOT NULL,
                    goalPrompt TEXT NOT NULL,
                    assignedAgentId TEXT NOT NULL,
                    assignedAgentName TEXT NOT NULL,
                    category TEXT NOT NULL DEFAULT 'GENERAL',
                    resourceLockGroup TEXT NOT NULL DEFAULT 'NONE',
                    scheduledStartMs INTEGER NOT NULL,
                    expectedDurationMinutes INTEGER NOT NULL DEFAULT 15,
                    actualStartMs INTEGER,
                    actualEndMs INTEGER,
                    status TEXT NOT NULL DEFAULT 'SCHEDULED',
                    continueBeyondExpectedWindow INTEGER NOT NULL DEFAULT 1,
                    dependsOnTaskIdsJson TEXT NOT NULL DEFAULT '[]',
                    targetUrlsJson TEXT NOT NULL DEFAULT '[]',
                    resultSummary TEXT NOT NULL DEFAULT '',
                    resultDetails TEXT NOT NULL DEFAULT '',
                    sourceReferencesJson TEXT NOT NULL DEFAULT '[]',
                    interruptionReason TEXT,
                    errorMessage TEXT,
                    retryCount INTEGER NOT NULL DEFAULT 0,
                    reportedToUser INTEGER NOT NULL DEFAULT 0,
                    timezoneId TEXT NOT NULL DEFAULT 'Asia/Kolkata',
                    createdAtMs INTEGER NOT NULL DEFAULT 0,
                    updatedAtMs INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_scheduled_tasks_scheduledStartMs ON scheduled_tasks (scheduledStartMs)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_scheduled_tasks_planId ON scheduled_tasks (planId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_scheduled_tasks_status ON scheduled_tasks (status)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS task_subtasks (
                    id TEXT NOT NULL PRIMARY KEY,
                    taskId TEXT NOT NULL,
                    orderIndex INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'PENDING',
                    outputNote TEXT NOT NULL DEFAULT '',
                    updatedAtMs INTEGER NOT NULL DEFAULT 0,
                    FOREIGN KEY(taskId) REFERENCES scheduled_tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_task_subtasks_taskId_orderIndex ON task_subtasks (taskId, orderIndex)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS browser_research_history (
                    id TEXT NOT NULL PRIMARY KEY,
                    taskId TEXT,
                    agentName TEXT NOT NULL,
                    url TEXT NOT NULL,
                    pageTitle TEXT NOT NULL,
                    extractedFacts TEXT NOT NULL,
                    observedAtMs INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_browser_research_history_observedAtMs ON browser_research_history (observedAtMs)")
        }
    }

    /**
     * Non-destructive schema migration from v3 to v4 adding automatic captured knowledge,
     * cross-app clustering metadata, WhatsApp watch rules, and WhatsApp action outcome logs.
     */
    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS captured_knowledge (
                    id TEXT NOT NULL PRIMARY KEY,
                    title TEXT NOT NULL,
                    summary TEXT NOT NULL,
                    topic TEXT NOT NULL,
                    sourceType TEXT NOT NULL,
                    sourceApp TEXT NOT NULL,
                    sourceUrl TEXT NOT NULL DEFAULT '',
                    observedAtMs INTEGER NOT NULL,
                    linkedTaskId TEXT,
                    linkedTaskTitle TEXT,
                    verificationStatus TEXT NOT NULL,
                    confidenceScore REAL NOT NULL,
                    contentHash TEXT NOT NULL,
                    crossAppGroupId TEXT,
                    evidenceClassification TEXT NOT NULL DEFAULT '',
                    updatedAtMs INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_captured_knowledge_observedAtMs ON captured_knowledge (observedAtMs)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_captured_knowledge_topic ON captured_knowledge (topic)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_captured_knowledge_contentHash ON captured_knowledge (contentHash)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_captured_knowledge_crossAppGroupId ON captured_knowledge (crossAppGroupId)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS whatsapp_watch_rules (
                    id TEXT NOT NULL PRIMARY KEY,
                    name TEXT NOT NULL,
                    contactOrGroupFilter TEXT NOT NULL DEFAULT '',
                    topicKeywordsJson TEXT NOT NULL DEFAULT '[]',
                    replyTemplate TEXT NOT NULL,
                    autoSendApproved INTEGER NOT NULL DEFAULT 0,
                    captureNotesAutomatically INTEGER NOT NULL DEFAULT 1,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    updatedAtMs INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_whatsapp_watch_rules_updatedAtMs ON whatsapp_watch_rules (updatedAtMs)")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS whatsapp_action_logs (
                    id TEXT NOT NULL PRIMARY KEY,
                    senderOrGroup TEXT NOT NULL,
                    messagePreview TEXT NOT NULL,
                    matchedRuleId TEXT,
                    matchedRuleName TEXT,
                    draftedReply TEXT NOT NULL DEFAULT '',
                    outcomeStatus TEXT NOT NULL,
                    outcomeNote TEXT NOT NULL,
                    observedAtMs INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_whatsapp_action_logs_observedAtMs ON whatsapp_action_logs (observedAtMs)")
        }
    }

    /**
     * Non-destructive schema migration from v4 to v5 adding rich chat attachment/research/citation/image
     * metadata, 5-category memory scoping, and persistent countdown timers.
     */
    val MIGRATION_4_5: Migration = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN attachmentsJson TEXT NOT NULL DEFAULT '[]'")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN generatedImagesJson TEXT NOT NULL DEFAULT '[]'")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN researchMetaJson TEXT")
            db.execSQL("ALTER TABLE chat_messages ADD COLUMN citationsJson TEXT NOT NULL DEFAULT '[]'")

            db.execSQL("ALTER TABLE memories ADD COLUMN canonicalCategory TEXT NOT NULL DEFAULT 'USER_MEMORY'")
            db.execSQL("ALTER TABLE memories ADD COLUMN source TEXT NOT NULL DEFAULT 'manual'")
            db.execSQL("ALTER TABLE memories ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS timers (
                    id TEXT NOT NULL PRIMARY KEY,
                    label TEXT NOT NULL,
                    durationMs INTEGER NOT NULL,
                    targetEpochMs INTEGER NOT NULL,
                    completed INTEGER NOT NULL DEFAULT 0,
                    cancelled INTEGER NOT NULL DEFAULT 0,
                    createdAtMs INTEGER NOT NULL DEFAULT 0,
                    statusNote TEXT NOT NULL DEFAULT 'Running'
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_timers_targetEpochMs ON timers (targetEpochMs)")
        }
    }

    /**
     * Non-destructive schema migration from v5 to v6 adding persistent multimodal agent
     * execution checkpoints (`agent_task_checkpoints`) including pending approval gating state.
     */
    val MIGRATION_5_6: Migration = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS agent_task_checkpoints (
                    taskId TEXT NOT NULL PRIMARY KEY,
                    goal TEXT NOT NULL,
                    planJson TEXT NOT NULL DEFAULT '[]',
                    completedStepsJson TEXT NOT NULL DEFAULT '[]',
                    currentStepIndex INTEGER NOT NULL DEFAULT 0,
                    lastScreenDigest TEXT NOT NULL DEFAULT '',
                    lastScreenStateVersion INTEGER NOT NULL DEFAULT 0,
                    lastActionJson TEXT NOT NULL DEFAULT '',
                    lastActionOutcome TEXT NOT NULL DEFAULT '',
                    activeProviderName TEXT NOT NULL DEFAULT '',
                    activeModelId TEXT NOT NULL DEFAULT '',
                    pendingApprovalJson TEXT,
                    status TEXT NOT NULL DEFAULT 'RUNNING',
                    sequenceCounter INTEGER NOT NULL DEFAULT 0,
                    updatedAtMs INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_task_checkpoints_updatedAtMs ON agent_task_checkpoints (updatedAtMs)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_task_checkpoints_status ON agent_task_checkpoints (status)")
        }
    }
}

@Database(
    entities = [
        ConversationEntity::class,
        ChatMessageEntity::class,
        MemoryEntity::class,
        NoteEntity::class,
        ReminderEntity::class,
        ExecutionHistoryEntity::class,
        ScheduledTaskEntity::class,
        TaskSubtaskEntity::class,
        BrowserResearchHistoryEntity::class,
        CapturedKnowledgeEntity::class,
        WhatsAppWatchRuleEntity::class,
        WhatsAppActionLogEntity::class,
        TimerEntity::class,
        AgentTaskCheckpointEntity::class
    ],
    version = 6,
    exportSchema = true
)
abstract class JarvisDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun memoryDao(): MemoryDao
    abstract fun noteDao(): NoteDao
    abstract fun reminderDao(): ReminderDao
    abstract fun executionHistoryDao(): ExecutionHistoryDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao
    abstract fun browserResearchHistoryDao(): BrowserResearchHistoryDao
    abstract fun capturedKnowledgeDao(): CapturedKnowledgeDao
    abstract fun whatsAppWatchRuleDao(): WhatsAppWatchRuleDao
    abstract fun whatsAppActionLogDao(): WhatsAppActionLogDao
    abstract fun timerDao(): TimerDao
    abstract fun agentCheckpointDao(): AgentCheckpointDao

    companion object {
        const val DATABASE_NAME = "jarvis_assistant.db"

        @Volatile
        private var instance: JarvisDatabase? = null

        fun getInstance(context: Context): JarvisDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    JarvisDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(
                        JarvisDatabaseMigrations.MIGRATION_1_2,
                        JarvisDatabaseMigrations.MIGRATION_2_3,
                        JarvisDatabaseMigrations.MIGRATION_3_4,
                        JarvisDatabaseMigrations.MIGRATION_4_5,
                        JarvisDatabaseMigrations.MIGRATION_5_6
                    )
                    .build()
                    .also { instance = it }
            }
        }
    }
}
