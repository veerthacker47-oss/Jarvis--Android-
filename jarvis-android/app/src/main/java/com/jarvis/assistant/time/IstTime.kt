package com.jarvis.assistant.time

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone

/**
 * Canonical India Standard Time (Asia/Kolkata, UTC+05:30) utility shared across all
 * J.A.R.V.I.S. scheduling, task planning, reminders, reports, timestamps, and chat contexts.
 */
object IstTime {

    const val ZONE_ID_STRING: String = "Asia/Kolkata"
    const val DISPLAY_LABEL: String = "Asia/Kolkata (IST, UTC+05:30)"

    val ZONE_ID: ZoneId = ZoneId.of(ZONE_ID_STRING)
    val TIME_ZONE: TimeZone = TimeZone.getTimeZone(ZONE_ID_STRING)

    private val fullFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEE, MMM d yyyy 'at' h:mm a 'IST'", Locale.ENGLISH)

    private val shortFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d, hh:mm a 'IST'", Locale.ENGLISH)

    private val clockFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("hh:mm a 'IST'", Locale.ENGLISH)

    private val dateKeyFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ENGLISH)

    fun nowMs(): Long = System.currentTimeMillis()

    fun nowZoned(nowMs: Long = System.currentTimeMillis()): ZonedDateTime =
        Instant.ofEpochMilli(nowMs).atZone(ZONE_ID)

    fun atIst(epochMs: Long): ZonedDateTime =
        Instant.ofEpochMilli(epochMs).atZone(ZONE_ID)

    /**
     * Resolves a stored timezone ID cleanly while always falling back to IST (Asia/Kolkata)
     * rather than an arbitrary device/server system default.
     */
    fun resolveZone(timezoneId: String?): ZoneId {
        if (timezoneId.isNullOrBlank()) return ZONE_ID
        return runCatching { ZoneId.of(timezoneId) }.getOrDefault(ZONE_ID)
    }

    fun formatFull(epochMs: Long, timezoneId: String? = ZONE_ID_STRING): String {
        val zone = resolveZone(timezoneId)
        val zdt = Instant.ofEpochMilli(epochMs).atZone(zone)
        return if (zone == ZONE_ID) {
            fullFormatter.format(zdt)
        } else {
            DateTimeFormatter.ofPattern("EEE, MMM d yyyy 'at' h:mm a z", Locale.ENGLISH).format(zdt)
        }
    }

    fun formatShort(epochMs: Long, timezoneId: String? = ZONE_ID_STRING): String {
        val zone = resolveZone(timezoneId)
        val zdt = Instant.ofEpochMilli(epochMs).atZone(zone)
        return if (zone == ZONE_ID) {
            shortFormatter.format(zdt)
        } else {
            DateTimeFormatter.ofPattern("MMM d, hh:mm a z", Locale.ENGLISH).format(zdt)
        }
    }

    fun formatClock(epochMs: Long): String = clockFormatter.format(atIst(epochMs))

    fun dateKey(epochMs: Long): String = dateKeyFormatter.format(atIst(epochMs))

    fun todayDate(nowMs: Long = System.currentTimeMillis()): LocalDate =
        atIst(nowMs).toLocalDate()

    fun atIstDateAndTime(date: LocalDate, hour24: Int, minute: Int): ZonedDateTime =
        ZonedDateTime.of(
            date,
            LocalTime.of(hour24.coerceIn(0, 23), minute.coerceIn(0, 59)),
            ZONE_ID
        )
}
