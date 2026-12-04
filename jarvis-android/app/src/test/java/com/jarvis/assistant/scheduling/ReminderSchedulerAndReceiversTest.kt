package com.jarvis.assistant.scheduling

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.data.local.JarvisDatabase
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.ZoneId
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReminderSchedulerAndReceiversTest {

    private lateinit var app: Application
    private lateinit var db: JarvisDatabase
    private lateinit var repository: AssistantPersistenceRepository
    private lateinit var scheduler: ReminderScheduler

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        db = Room.inMemoryDatabaseBuilder(app, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = AssistantPersistenceRepository(db)
        scheduler = ReminderScheduler(app)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun schedulesAndCancelsAlarmManagerWithHonestExactAndInexactStatus() {
        val alarmManager = app.getSystemService(AlarmManager::class.java)
        val shadowAlarm = Shadows.shadowOf(alarmManager)
        val shadowApp = Shadows.shadowOf(app)

        // Exact alarm granted + notifications granted
        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val futureMs = System.currentTimeMillis() + 600_000L
        val reminder = ReminderEntry(
            id = "rem-exact",
            title = "Team Sync",
            description = "Open dial-in",
            scheduledEpochMs = futureMs,
            timezoneId = "UTC"
        )
        val exactOutcome = scheduler.scheduleReminder(reminder)
        assertTrue(exactOutcome.exactAlarmUsed)
        assertEquals(1, shadowAlarm.scheduledAlarms.size)

        // Exact alarm denied -> falls back honestly to OS inexact window
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val inexactOutcome = scheduler.scheduleReminder(reminder.copy(id = "rem-inexact"))
        assertFalse(inexactOutcome.exactAlarmUsed)
        assertTrue(inexactOutcome.userNotice.contains("inexact", ignoreCase = true))
        assertEquals(2, shadowAlarm.scheduledAlarms.size)

        scheduler.cancelAlarm("rem-exact")
        scheduler.cancelAlarm("rem-inexact")
        assertEquals(0, shadowAlarm.scheduledAlarms.size)
    }

    @Test
    fun receiverPostsNotificationAdvancesRecurringAndRespectsDeniedPermission() = runBlocking {
        val shadowApp = Shadows.shadowOf(app)
        val notifManager = app.getSystemService(NotificationManager::class.java)
        val shadowNotif = Shadows.shadowOf(notifManager)
        val alarmManager = app.getSystemService(AlarmManager::class.java)
        Shadows.shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val zone = ZoneId.of("UTC")
        val initialZdt = ZonedDateTime.of(2026, 7, 1, 9, 0, 0, 0, zone)
        val initialMs = initialZdt.toInstant().toEpochMilli()

        val recurring = ReminderEntry(
            id = "rem-daily",
            title = "Daily Stretch",
            description = "Mobility routine",
            scheduledEpochMs = initialMs,
            timezoneId = "UTC",
            recurrenceRule = RecurrenceRule.DAILY
        )
        repository.upsertReminder(recurring)

        // Case A: Notifications granted -> posts notification and schedules next day
        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val triggerIntent = Intent(app, ReminderReceiver::class.java).apply {
            action = ReminderReceiver.ACTION_TRIGGER_REMINDER
            putExtra(ReminderReceiver.EXTRA_REMINDER_ID, "rem-daily")
        }
        ReminderReceiver.handleIntent(app, triggerIntent, repository, scheduler, nowMs = initialMs + 1_000L)

        assertEquals(1, shadowNotif.allNotifications.size)
        val updatedDaily = repository.findReminderById("rem-daily")!!
        val expectedNextMs = initialZdt.plusDays(1).toInstant().toEpochMilli()
        assertEquals(expectedNextMs, updatedDaily.scheduledEpochMs)
        assertNotNull(updatedDaily.lastTriggeredMs)

        // Case B: Notifications denied -> skips notification honestly for one-time reminder
        notifManager.cancelAll()
        shadowApp.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val oneShot = ReminderEntry(
            id = "rem-once",
            title = "Doctor Call",
            description = "",
            scheduledEpochMs = initialMs,
            timezoneId = "UTC"
        )
        repository.upsertReminder(oneShot)

        ReminderReceiver.handleIntent(
            app,
            Intent(app, ReminderReceiver::class.java).apply {
                action = ReminderReceiver.ACTION_TRIGGER_REMINDER
                putExtra(ReminderReceiver.EXTRA_REMINDER_ID, "rem-once")
            },
            repository,
            scheduler,
            nowMs = initialMs + 2_000L
        )
        assertEquals(0, shadowNotif.allNotifications.size)
        val updatedOnce = repository.findReminderById("rem-once")!!
        assertTrue(updatedOnce.statusNote.contains("permission was denied", ignoreCase = true))
    }

    @Test
    fun bootReceiverAndMaintenanceWorkerDetectMissedAndRescheduleFuture() = runBlocking {
        val alarmManager = app.getSystemService(AlarmManager::class.java)
        val shadowAlarm = Shadows.shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val now = System.currentTimeMillis()
        val overdue = ReminderEntry(
            id = "rem-missed",
            title = "Overdue Task",
            description = "",
            scheduledEpochMs = now - 300_000L,
            timezoneId = "UTC"
        )
        val upcoming = ReminderEntry(
            id = "rem-future",
            title = "Future Task",
            description = "",
            scheduledEpochMs = now + 900_000L,
            timezoneId = "UTC"
        )
        repository.upsertReminder(overdue)
        repository.upsertReminder(upcoming)

        val recovery = BootReceiver.handleSystemEvent(
            action = Intent.ACTION_BOOT_COMPLETED,
            repository = repository,
            scheduler = scheduler,
            nowMs = now
        )!!
        assertEquals(1, recovery.missedCount)
        assertEquals(1, recovery.rescheduledCount)
        assertTrue(repository.findReminderById("rem-missed")!!.missed)
        assertEquals(1, shadowAlarm.scheduledAlarms.size)

        // Verify periodic WorkManager registration & direct Worker execution
        scheduler.ensurePeriodicMaintenance()
        val workInfos = WorkManager.getInstance(app)
            .getWorkInfosForUniqueWork(ReminderScheduler.MAINTENANCE_WORK_NAME)
            .get()
        assertEquals(1, workInfos.size)
        assertEquals(WorkInfo.State.ENQUEUED, workInfos.single().state)

        val worker = TestListenableWorkerBuilder.from(app, ReminderMaintenanceWorker::class.java).build()
        val workerResult = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), workerResult)
    }
}
