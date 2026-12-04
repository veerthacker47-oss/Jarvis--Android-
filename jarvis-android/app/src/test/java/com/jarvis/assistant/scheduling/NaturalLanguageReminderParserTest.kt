package com.jarvis.assistant.scheduling

import com.jarvis.assistant.domain.model.RecurrenceRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class NaturalLanguageReminderParserTest {

    // Base reference: Wednesday, 2026-06-10 10:00 AM Asia/Kolkata
    private val kolkataZone = ZoneId.of("Asia/Kolkata")
    private val baseNowMs = ZonedDateTime.of(2026, 6, 10, 10, 0, 0, 0, kolkataZone)
        .toInstant()
        .toEpochMilli()

    @Test
    fun parsesTomorrowAt7AmWithDeviceTimezone() {
        val outcome = NaturalLanguageReminderParser.parse(
            command = "Remind me tomorrow at 7 AM to take vitamins.",
            zoneId = kolkataZone,
            nowEpochMs = baseNowMs
        )
        assertTrue(outcome is ReminderParseOutcome.Parsed)
        val schedule = (outcome as ReminderParseOutcome.Parsed).schedule

        val expectedZdt = ZonedDateTime.of(2026, 6, 11, 7, 0, 0, 0, kolkataZone)
        assertEquals(expectedZdt.toInstant().toEpochMilli(), schedule.scheduledEpochMs)
        assertEquals("Asia/Kolkata", schedule.timezoneId)
        assertEquals(RecurrenceRule.NONE, schedule.recurrenceRule)
        assertFalse(schedule.isAmbiguous)
        assertTrue(schedule.title.contains("vitamins", ignoreCase = true))
    }

    @Test
    fun parsesEveryMondayAt6PmRecurring() {
        val outcome = NaturalLanguageReminderParser.parse(
            command = "Remind me every Monday at 6 PM to call Mom.",
            zoneId = kolkataZone,
            nowEpochMs = baseNowMs
        )
        assertTrue(outcome is ReminderParseOutcome.Parsed)
        val schedule = (outcome as ReminderParseOutcome.Parsed).schedule

        // 2026-06-10 is Wednesday -> next Monday is 2026-06-15 at 18:00 IST
        val expectedZdt = ZonedDateTime.of(2026, 6, 15, 18, 0, 0, 0, kolkataZone)
        assertEquals(expectedZdt.toInstant().toEpochMilli(), schedule.scheduledEpochMs)
        assertEquals(RecurrenceRule.WEEKLY, schedule.recurrenceRule)
        assertEquals(DayOfWeek.MONDAY.value, schedule.recurrenceDayOfWeek)
        assertFalse(schedule.isAmbiguous)
        assertTrue(schedule.title.contains("call Mom", ignoreCase = true))
    }

    @Test
    fun parsesIn30MinutesRelativeOffset() {
        val outcome = NaturalLanguageReminderParser.parse(
            command = "Remind me in 30 minutes to check the stove.",
            zoneId = kolkataZone,
            nowEpochMs = baseNowMs
        )
        assertTrue(outcome is ReminderParseOutcome.Parsed)
        val schedule = (outcome as ReminderParseOutcome.Parsed).schedule

        assertEquals(baseNowMs + 30 * 60_000L, schedule.scheduledEpochMs)
        assertEquals(RecurrenceRule.NONE, schedule.recurrenceRule)
        assertFalse(schedule.isAmbiguous)
        assertTrue(schedule.title.contains("check the stove", ignoreCase = true))
    }

    @Test
    fun flagsAmbiguousTimeOrMissingAmPmBeforeScheduling() {
        val missingMeridiem = NaturalLanguageReminderParser.parse(
            command = "Remind me tomorrow at 7 to stretch",
            zoneId = kolkataZone,
            nowEpochMs = baseNowMs
        ) as ReminderParseOutcome.Parsed
        assertTrue(missingMeridiem.schedule.isAmbiguous)
        assertNotNull(missingMeridiem.schedule.ambiguityReason)

        val missingClock = NaturalLanguageReminderParser.parse(
            command = "Remind me tomorrow to submit report",
            zoneId = kolkataZone,
            nowEpochMs = baseNowMs
        ) as ReminderParseOutcome.Parsed
        assertTrue(missingClock.schedule.isAmbiguous)
        assertNotNull(missingClock.schedule.ambiguityReason)
    }

    @Test
    fun preservesWallClockTimeAcrossDstTransition() {
        val nyZone = ZoneId.of("America/New_York")
        // 2026-03-08 02:00 AM is US DST spring-forward gap
        val beforeDst = ZonedDateTime.of(2026, 3, 7, 7, 0, 0, 0, nyZone)
        val afterFireRef = beforeDst.plusMinutes(1).toInstant().toEpochMilli()

        val nextMs = NaturalLanguageReminderParser.computeNextOccurrenceMillis(
            currentScheduledMs = beforeDst.toInstant().toEpochMilli(),
            recurrenceRule = RecurrenceRule.DAILY,
            recurrenceDayOfWeek = null,
            timezoneId = nyZone.id,
            referenceNowMs = afterFireRef
        )!!

        val nextZdt = Instant.ofEpochMilli(nextMs).atZone(nyZone)
        assertEquals(2026, nextZdt.year)
        assertEquals(3, nextZdt.monthValue)
        assertEquals(8, nextZdt.dayOfMonth)
        assertEquals(7, nextZdt.hour)
        assertEquals(0, nextZdt.minute)
    }
}
