package com.jarvis.assistant.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.ChatConversation
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.ExecutionHistoryEntry
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.MemoryCategory
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.domain.model.SourceCitation
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.domain.model.WhatsAppActionLogEntry
import com.jarvis.assistant.domain.model.WhatsAppActionOutcomeStatus
import com.jarvis.assistant.domain.model.WhatsAppWatchRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JarvisDatabaseAndMemoryTest {

    private lateinit var context: Context
    private lateinit var db: JarvisDatabase
    private lateinit var repository: AssistantPersistenceRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = AssistantPersistenceRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun persistsConversationsMessagesCascadeDeletesAndSearch() = runBlocking {
        val conv1 = ChatConversation(
            id = "conv-1",
            title = "Morning Briefing",
            messages = listOf(
                ChatMessage(id = "m1", sender = MessageSender.USER, content = "Check battery stats", timestampMs = 1000L),
                ChatMessage(id = "m2", sender = MessageSender.ASSISTANT, content = "Battery is healthy.", timestampMs = 2000L, providerUsed = "Gemini")
            ),
            updatedAtMs = 2000L
        )
        val conv2 = ChatConversation(
            id = "conv-2",
            title = "Weekend Plan",
            messages = listOf(
                ChatMessage(id = "m3", sender = MessageSender.USER, content = "Plan hiking gear list", timestampMs = 3000L)
            ),
            updatedAtMs = 3000L
        )

        repository.createConversation(conv1)
        repository.createConversation(conv2)

        val appended = ChatMessage(id = "m4", sender = MessageSender.USER, content = "Add trekking poles", timestampMs = 4000L)
        repository.appendMessages("conv-2", "Weekend Hike", listOf(appended), updatedAtMs = 4000L)

        val loaded = repository.loadConversations()
        assertEquals(2, loaded.size)
        assertEquals("Weekend Hike", loaded.first().title)
        assertEquals(2, loaded.first().messages.size)

        val searchHits = repository.searchMessages("trekking")
        assertEquals(1, searchHits.size)
        assertEquals("m4", searchHits.single().id)

        repository.deleteConversation("conv-1")
        assertEquals(1, repository.loadConversations().size)
        assertTrue(db.conversationDao().getMessagesForConversation("conv-1").isEmpty())
    }

    @Test
    fun enforcesMemoryCrudRelevanceRetrievalAndBlocksSecretPersistence() = runBlocking {
        // Refuses raw secrets / passwords / OTPs / API keys
        val apiKeyRes = repository.saveOrUpdateMemory(null, "Credentials", "My OpenAI key is sk-proj-1234567890abcdef1234")
        assertTrue(apiKeyRes.isFailure)

        val passwordRes = repository.saveOrUpdateMemory(null, "Login", "password: mySecretPass99")
        assertTrue(passwordRes.isFailure)

        val otpRes = repository.saveOrUpdateMemory(null, "Bank", "Verification code is 482910")
        assertTrue(otpRes.isFailure)

        assertTrue(repository.loadMemories().isEmpty())

        // Safe memories save, update, search, retrieve cleanly
        val mem1 = repository.saveOrUpdateMemory(null, "Preference", "User prefers concise morning briefings in IST").getOrThrow()
        val mem2 = repository.saveOrUpdateMemory(null, "Device", "Target test phone is Samsung Galaxy A17 running Android 16").getOrThrow()

        val updated = repository.saveOrUpdateMemory(mem1.id, "Preference", "User prefers spoken concise briefings in IST").getOrThrow()
        assertEquals(mem1.id, updated.id)

        val relevant = repository.retrieveRelevantMemories(
            query = "What Android version does my Samsung Galaxy A17 run?",
            allMemories = repository.loadMemories(),
            limit = 1
        )
        assertEquals(1, relevant.size)
        assertEquals(mem2.id, relevant.single().id)

        repository.deleteMemory(mem2.id)
        assertEquals(1, repository.searchMemories("briefings").size)
    }

    @Test
    fun persistsNotesRemindersAndExecutionHistoryWithSearch() = runBlocking {
        val note = repository.saveNote(null, "Trip Checklist", "Passport, charger, power bank")!!
        val editedNote = repository.saveNote(note.id, "Trip Checklist v2", "Passport, USB-C cable")!!
        assertEquals(1, repository.searchNotes("USB-C").size)
        assertEquals(editedNote.id, repository.loadNotes().single().id)

        val rem = ReminderEntry(
            id = "rem-1",
            title = "Weekly Standup",
            description = "Sync team priorities",
            scheduledEpochMs = 1_800_000_000_000L,
            timezoneId = "Asia/Kolkata",
            recurrenceRule = RecurrenceRule.WEEKLY,
            recurrenceDayOfWeek = 1
        )
        repository.upsertReminder(rem)
        assertEquals(1, repository.searchReminders("Standup").size)

        repository.recordExecutionHistory(
            ExecutionHistoryEntry(
                id = "hist-1",
                agentName = "Research Agent",
                summary = "Compared Android 16 notes",
                status = "Completed",
                resultDetails = "Verified 3 sources"
            )
        )
        val historyHits = repository.searchExecutionHistory("3 sources")
        assertEquals(1, historyHits.size)
    }

    @Test
    fun migratesV1SchemaToV2SafelyWithoutDestroyingExistingData() = runBlocking {
        val dbName = "jarvis_migration_v1_to_v2_test.db"
        context.deleteDatabase(dbName)

        // Create authentic v1 SQLite tables and insert v1 rows before Room v2 opens
        val v1Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS conversations (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS chat_messages (id TEXT NOT NULL PRIMARY KEY, conversationId TEXT NOT NULL, sender TEXT NOT NULL, content TEXT NOT NULL, timestampMs INTEGER NOT NULL, viaVoice INTEGER NOT NULL, providerUsed TEXT, modelUsed TEXT, FOREIGN KEY(conversationId) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_chat_messages_conversationId_timestampMs ON chat_messages (conversationId, timestampMs)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS memories (id TEXT NOT NULL PRIMARY KEY, category TEXT NOT NULL, content TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_memories_updatedAtMs ON memories (updatedAtMs)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS notes (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, body TEXT NOT NULL, updatedAtMs INTEGER NOT NULL)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_notes_updatedAtMs ON notes (updatedAtMs)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS reminders (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, description TEXT NOT NULL, scheduledEpochMs INTEGER NOT NULL, timezoneId TEXT NOT NULL, completed INTEGER NOT NULL, statusNote TEXT NOT NULL)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_reminders_scheduledEpochMs ON reminders (scheduledEpochMs)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS execution_history (id TEXT NOT NULL PRIMARY KEY, agentName TEXT NOT NULL, summary TEXT NOT NULL, status TEXT NOT NULL, timestampMs INTEGER NOT NULL)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS index_execution_history_timestampMs ON execution_history (timestampMs)")

                        db.execSQL("INSERT INTO reminders VALUES ('v1-rem', 'Old Alarm', 'Take pill', 1790000000000, 'UTC', 0, 'Scheduled')")
                        db.execSQL("INSERT INTO execution_history VALUES ('v1-hist', 'Reminder Agent', 'Created v1 reminder', 'Completed', 1700000000000)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        v1Helper.writableDatabase.close()
        v1Helper.close()

        val migratedDb = Room.databaseBuilder(context, JarvisDatabase::class.java, dbName)
            .addMigrations(
                JarvisDatabaseMigrations.MIGRATION_1_2,
                JarvisDatabaseMigrations.MIGRATION_2_3,
                JarvisDatabaseMigrations.MIGRATION_3_4,
                JarvisDatabaseMigrations.MIGRATION_4_5,
                JarvisDatabaseMigrations.MIGRATION_5_6
            )
            .allowMainThreadQueries()
            .build()

        try {
            val migratedRepo = AssistantPersistenceRepository(migratedDb)
            val existingRem = migratedRepo.findReminderById("v1-rem")
            assertNotNull(existingRem)
            assertEquals("Old Alarm", existingRem!!.title)
            assertEquals(RecurrenceRule.NONE, existingRem.recurrenceRule)
            assertFalse(existingRem.cancelled)
            assertFalse(existingRem.missed)

            val history = migratedRepo.loadExecutionHistory()
            assertEquals(1, history.size)
            assertEquals("", history.single().resultDetails)

            // Verify v5 tables & columns work cleanly after v1->v5 migration
            val timer = TimerEntry(
                id = "timer-v5",
                label = "Focus Sprint",
                durationMs = 300_000L,
                targetEpochMs = System.currentTimeMillis() + 300_000L
            )
            migratedRepo.upsertTimer(timer)
            assertEquals(1, migratedRepo.getActiveTimers().size)
            assertEquals("Focus Sprint", migratedRepo.findTimerById("timer-v5")?.label)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun persistsDeduplicatedCapturedKnowledgeWhatsAppRulesAndActionLogs() = runBlocking {
        val first = repository.upsertCapturedKnowledge(
            item = CapturedKnowledgeItem(
                title = "RBI Liquidity Briefing",
                summary = "Central bank maintained policy repo rate and injected durable liquidity.",
                topic = "Market & Finance",
                sourceType = KnowledgeSourceType.WEB_ARTICLE,
                sourceApp = "Google Chrome",
                sourceUrl = "https://example.org/rbi-policy-brief"
            ),
            alsoSyncToNotes = true
        )
        val duplicateByUrl = repository.upsertCapturedKnowledge(
            item = CapturedKnowledgeItem(
                title = "RBI Liquidity Briefing Updated",
                summary = "Central bank maintained policy repo rate, projected balanced GDP growth, and noted food price risks.",
                topic = "Market & Finance",
                sourceType = KnowledgeSourceType.CHROME_SCREEN,
                sourceApp = "Google Chrome",
                sourceUrl = "https://example.org/rbi-policy-brief",
                verificationStatus = VerificationStatus.SCREEN_OBSERVED
            ),
            alsoSyncToNotes = true
        )

        assertEquals(first.id, duplicateByUrl.id)
        assertEquals(1, repository.loadCapturedKnowledge().size)
        assertEquals(1, repository.searchCapturedKnowledge("liquidity").size)
        assertEquals(1, repository.loadNotes().size)

        val rule = WhatsAppWatchRule(
            id = "wa-rule-tuition",
            name = "Tuition Schedule",
            contactOrGroupFilter = "Physics Tuition",
            topicKeywords = listOf("homework", "class"),
            replyTemplate = "Noted, thank you.",
            autoSendApproved = false
        )
        repository.upsertWhatsAppWatchRule(rule)
        assertEquals(1, repository.loadWhatsAppWatchRules().size)

        repository.recordWhatsAppActionLog(
            WhatsAppActionLogEntry(
                senderOrGroup = "Physics Tuition",
                messagePreview = "Homework chapter 4 due tomorrow",
                matchedRuleId = rule.id,
                matchedRuleName = rule.name,
                draftedReply = "Noted, thank you.",
                outcomeStatus = WhatsAppActionOutcomeStatus.DRAFT_PREPARED,
                outcomeNote = "Saved follow-up note"
            )
        )
        assertEquals(1, repository.loadWhatsAppActionLogs().size)
    }

    @Test
    fun supportsFiveCategoryMemoryDedupPriorityWeightingAutoCaptureAndCitationsPersistence() = runBlocking {
        // Near-duplicate in same canonical category updates existing entry instead of duplicating
        val m1 = repository.saveOrUpdateMemory(
            existingId = null,
            category = MemoryCategory.PROJECT_MEMORY.label,
            content = "Working on JARVIS Android Kotlin Jetpack Compose upgrade",
            canonicalCategory = MemoryCategory.PROJECT_MEMORY
        ).getOrThrow()
        val m1Dup = repository.saveOrUpdateMemory(
            existingId = null,
            category = MemoryCategory.PROJECT_MEMORY.label,
            content = "Working on JARVIS Android Kotlin Jetpack Compose upgrade v2",
            canonicalCategory = MemoryCategory.PROJECT_MEMORY
        ).getOrThrow()
        assertEquals(m1.id, m1Dup.id)

        // Priority weighting orders System Knowledge > User Memory > Conversation Memory on tie/no-query
        repository.saveOrUpdateMemory(
            existingId = null,
            category = MemoryCategory.CONVERSATION_MEMORY.label,
            content = "Discussed weather yesterday",
            canonicalCategory = MemoryCategory.CONVERSATION_MEMORY
        ).getOrThrow()
        val sysMem = repository.saveOrUpdateMemory(
            existingId = null,
            category = MemoryCategory.SYSTEM_KNOWLEDGE.label,
            content = "JARVIS supports online web research and timers",
            canonicalCategory = MemoryCategory.SYSTEM_KNOWLEDGE
        ).getOrThrow()

        val ranked = repository.retrieveRelevantMemories("", repository.loadMemories(), limit = 5)
        assertEquals(sysMem.id, ranked.first().id)

        // Auto-capture rejects secrets and stores safe preferences
        repository.captureAutoMemoryFromTurn("I prefer password: topsecret99", "Noted.")
        repository.captureAutoMemoryFromTurn("I prefer concise IST bullet summaries", "Understood.")
        val allMem = repository.loadMemories()
        assertFalse(allMem.any { it.content.contains("topsecret99") })
        assertTrue(allMem.any { it.canonicalCategory == MemoryCategory.USER_MEMORY && it.source == "auto" })

        // Citations persist on ChatMessage v5 columns
        val conv = ChatConversation(
            id = "conv-cite",
            title = "Research Chat",
            messages = listOf(
                ChatMessage(
                    id = "m-cite",
                    sender = MessageSender.ASSISTANT,
                    content = "Summary ready.",
                    citations = listOf(
                        SourceCitation(
                            title = "Android 16 Docs",
                            url = "https://developer.android.com/about/versions/16",
                            publisher = "developer.android.com",
                            publishedDate = "2026-01-10"
                        )
                    )
                )
            )
        )
        repository.createConversation(conv)
        val reloaded = repository.loadConversations().first { it.id == "conv-cite" }
        assertEquals(1, reloaded.messages.single().citations.size)
        assertEquals("Android 16 Docs", reloaded.messages.single().citations.single().title)
    }
}
