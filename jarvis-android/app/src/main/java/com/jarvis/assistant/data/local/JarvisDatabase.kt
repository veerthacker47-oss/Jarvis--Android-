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
}

@Database(
    entities = [
        ConversationEntity::class,
        ChatMessageEntity::class,
        MemoryEntity::class,
        NoteEntity::class,
        ReminderEntity::class,
        ExecutionHistoryEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class JarvisDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun memoryDao(): MemoryDao
    abstract fun noteDao(): NoteDao
    abstract fun reminderDao(): ReminderDao
    abstract fun executionHistoryDao(): ExecutionHistoryDao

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
                    .addMigrations(JarvisDatabaseMigrations.MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
