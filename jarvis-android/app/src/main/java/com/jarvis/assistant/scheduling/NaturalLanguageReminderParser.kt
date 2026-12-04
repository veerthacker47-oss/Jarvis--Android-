package com.jarvis.assistant.scheduling

import com.jarvis.assistant.domain.model.RecurrenceRule
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

data class ParsedReminderSchedule(
    val title: String,
    val description: String,
    val scheduledEpochMs: Long,
    val timezoneId: String,
    val recurrenceRule: RecurrenceRule,
    val recurrenceDayOfWeek: Int?,
    val isAmbiguous: Boolean,
    val ambiguityReason: String?,
    val formattedDateTime: String,
    val originalCommand: String
)

sealed class ReminderParseOutcome {
    data class Parsed(val schedule: ParsedReminderSchedule) : ReminderParseOutcome()
    data class Failed(val reason: String) : ReminderParseOutcome()
}

/**
 * Pure-Kotlin natural-language English reminder parser with device timezone awareness,
 * DST-safe recurring schedule math, and explicit ambiguity detection.
 */
object NaturalLanguageReminderParser {

    private val displayFormatter = DateTimeFormatter.ofPattern("EEE, MMM d yyyy 'at' h:mm a z", Locale.ENGLISH)

    private val relativeDurationRegex = Regex(
        """(?i)\bin\s+(\d+)\s+(seconds?|secs?|minutes?|mins?|hours?|hrs?|days?)\b"""
    )
    private val isoDateRegex = Regex("""\b(\d{4})-(\d{2})-(\d{2})\b""")
    private val everyWeekdayRegex = Regex("""(?i)\bevery\s+week\s*days?\b|\bweekdays?\b""")
    private val everyDayRegex = Regex("""(?i)\bevery\s+day\b|\bdaily\b""")
    private val everyNamedDayRegex = Regex(
        """(?i)\bevery\s+(monday|mon|tuesday|tue|tues|wednesday|wed|thursday|thu|thur|thurs|friday|fri|saturday|sat|sunday|sun)\b"""
    )
    private val singleNamedDayRegex = Regex(
        """(?i)\b(?:on\s+|next\s+)?(monday|mon|tuesday|tue|tues|wednesday|wed|thursday|thu|thur|thurs|friday|fri|saturday|sat|sunday|sun)\b"""
    )
    private val explicitTimeRegex = Regex(
        """(?i)(?:\bat\s+)?\b(\d{1,2})(?::(\d{2}))?\s*(am|pm|a\.m\.|p\.m\.)?\b"""
    )
    private val militaryColonTimeRegex = Regex(
        """(?i)(?:\bat\s+)?\b([01]?\d|2[0-3]):([0-5]\d)\b(?:\s*(am|pm|a\.m\.|p\.m\.))?"""
    )

    fun isLikelyReminderCommand(input: String): Boolean {
        val lower = input.trim().lowercase(Locale.ENGLISH)
        return lower.startsWith("remind me") ||
            lower.startsWith("set a reminder") ||
            lower.startsWith("set reminder") ||
            lower.startsWith("create a reminder") ||
            lower.startsWith("schedule a reminder") ||
            lower.contains("remind me ")
    }

    fun parse(
        command: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
        nowEpochMs: Long = System.currentTimeMillis(),
        explicitTitleOverride: String? = null
    ): ReminderParseOutcome {
        val raw = command.trim()
        if (raw.isEmpty()) {
            return ReminderParseOutcome.Failed("Reminder command cannot be empty.")
        }

        val nowZdt = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
        var workText = raw
        val consumedSpans = mutableListOf<String>()

        var recurrenceRule = RecurrenceRule.NONE
        var recurrenceDow: DayOfWeek? = null
        var isAmbiguous = false
        val ambiguityNotes = mutableListOf<String>()

        // 1. Check pure relative duration ("in 30 minutes", "in 2 hours", "in 2 days")
        val relMatch = relativeDurationRegex.find(workText)
        if (relMatch != null) {
            val amount = relMatch.groupValues[1].toLongOrNull()
            val unit = relMatch.groupValues[2].lowercase(Locale.ENGLISH)
            if (amount == null || amount <= 0L) {
                return ReminderParseOutcome.Failed("Duration amount must be positive.")
            }
            consumedSpans += relMatch.value

            val isDaysWithClock = unit.startsWith("day")
            if (!isDaysWithClock) {
                val targetZdt = when {
                    unit.startsWith("sec") -> nowZdt.plusSeconds(amount)
                    unit.startsWith("min") -> nowZdt.plusMinutes(amount)
                    unit.startsWith("h") -> nowZdt.plusHours(amount)
                    else -> nowZdt.plusMinutes(amount)
                }
                val title = extractTitle(raw, consumedSpans, explicitTitleOverride)
                return ReminderParseOutcome.Parsed(
                    buildResult(
                        title = title,
                        targetZdt = targetZdt,
                        zoneId = zoneId,
                        recurrenceRule = RecurrenceRule.NONE,
                        recurrenceDayOfWeek = null,
                        isAmbiguous = false,
                        ambiguityReason = null,
                        originalCommand = raw
                    )
                )
            }
        }

        // 2. Detect recurrence patterns
        everyNamedDayRegex.find(workText)?.let { match ->
            recurrenceRule = RecurrenceRule.WEEKLY
            recurrenceDow = parseDayOfWeek(match.groupValues[1])
            consumedSpans += match.value
        } ?: everyWeekdayRegex.find(workText)?.let { match ->
            recurrenceRule = RecurrenceRule.WEEKDAYS
            consumedSpans += match.value
        } ?: everyDayRegex.find(workText)?.let { match ->
            recurrenceRule = RecurrenceRule.DAILY
            consumedSpans += match.value
        }

        // 3. Detect explicit time first so we remove time digits before scanning day numbers
        val timeExtraction = extractTime(workText)
        if (timeExtraction != null) {
            consumedSpans += timeExtraction.matchedSpan
            workText = workText.replaceFirst(timeExtraction.matchedSpan, " ")
            if (timeExtraction.ambiguousReason != null) {
                isAmbiguous = true
                ambiguityNotes += timeExtraction.ambiguousReason
            }
        } else {
            // Check vague time-of-day phrases
            when {
                Regex("""(?i)\bnoon\b""").containsMatchIn(workText) -> {
                    val m = Regex("""(?i)\b(?:at\s+)?noon\b""").find(workText)!!
                    consumedSpans += m.value
                    workText = workText.replaceFirst(m.value, " ")
                }
                Regex("""(?i)\bmidnight\b""").containsMatchIn(workText) -> {
                    val m = Regex("""(?i)\b(?:at\s+)?midnight\b""").find(workText)!!
                    consumedSpans += m.value
                    workText = workText.replaceFirst(m.value, " ")
                }
                Regex("""(?i)\b(morning|afternoon|evening|tonight|later|soon)\b""").containsMatchIn(workText) -> {
                    val m = Regex("""(?i)\b(?:this\s+|in\s+the\s+|tomorrow\s+)?(morning|afternoon|evening|tonight|later|soon)\b""").find(workText)!!
                    consumedSpans += m.value
                    isAmbiguous = true
                    ambiguityNotes += "Vague time '${m.groupValues[1]}' was interpreted using a standard default hour."
                }
                else -> {
                    isAmbiguous = true
                    ambiguityNotes += "No specific clock time was provided; defaulted to 9:00 AM (${zoneId.id})."
                }
            }
        }

        val resolvedTime: LocalTime = timeExtraction?.time ?: when {
            Regex("""(?i)\bnoon\b""").containsMatchIn(raw) -> LocalTime.NOON
            Regex("""(?i)\bmidnight\b""").containsMatchIn(raw) -> LocalTime.MIDNIGHT
            Regex("""(?i)\bafternoon\b""").containsMatchIn(raw) -> LocalTime.of(14, 0)
            Regex("""(?i)\bevening\b""").containsMatchIn(raw) -> LocalTime.of(18, 0)
            Regex("""(?i)\btonight\b""").containsMatchIn(raw) -> LocalTime.of(20, 0)
            Regex("""(?i)\b(later|soon)\b""").containsMatchIn(raw) -> nowZdt.plusHours(2).toLocalTime().withSecond(0).withNano(0)
            else -> LocalTime.of(9, 0)
        }

        // 4. Determine target LocalDate
        var explicitTodayRequested = false
        val targetDate: LocalDate = when {
            relMatch != null && relMatch.groupValues[2].lowercase(Locale.ENGLISH).startsWith("day") -> {
                val days = relMatch.groupValues[1].toLong()
                nowZdt.toLocalDate().plusDays(days)
            }

            isoDateRegex.containsMatchIn(raw) -> {
                val m = isoDateRegex.find(raw)!!
                consumedSpans += m.value
                val parsed = runCatching {
                    LocalDate.of(
                        m.groupValues[1].toInt(),
                        m.groupValues[2].toInt(),
                        m.groupValues[3].toInt()
                    )
                }.getOrNull() ?: return ReminderParseOutcome.Failed("Invalid calendar date '${m.value}'.")
                parsed
            }

            Regex("""(?i)\bday\s+after\s+tomorrow\b""").containsMatchIn(raw) -> {
                val m = Regex("""(?i)\b(?:on\s+)?day\s+after\s+tomorrow\b""").find(raw)!!
                consumedSpans += m.value
                nowZdt.toLocalDate().plusDays(2)
            }

            Regex("""(?i)\btomorrow\b""").containsMatchIn(raw) -> {
                val m = Regex("""(?i)\b(?:on\s+)?tomorrow\b""").find(raw)!!
                consumedSpans += m.value
                nowZdt.toLocalDate().plusDays(1)
            }

            Regex("""(?i)\btoday\b|\btonight\b""").containsMatchIn(raw) -> {
                val m = Regex("""(?i)\b(?:today|tonight)\b""").find(raw)!!
                consumedSpans += m.value
                explicitTodayRequested = true
                nowZdt.toLocalDate()
            }

            recurrenceRule == RecurrenceRule.WEEKLY && recurrenceDow != null -> {
                nextDateForDayOfWeek(nowZdt, recurrenceDow!!, resolvedTime)
            }

            recurrenceRule == RecurrenceRule.WEEKDAYS -> {
                nextWeekdayDate(nowZdt, resolvedTime)
            }

            recurrenceRule == RecurrenceRule.DAILY -> {
                val candidate = ZonedDateTime.of(nowZdt.toLocalDate(), resolvedTime, zoneId)
                if (candidate.isAfter(nowZdt)) nowZdt.toLocalDate() else nowZdt.toLocalDate().plusDays(1)
            }

            singleNamedDayRegex.containsMatchIn(workText) -> {
                val m = singleNamedDayRegex.find(workText)!!
                consumedSpans += m.value
                val dow = parseDayOfWeek(m.groupValues[1])
                if (m.value.lowercase(Locale.ENGLISH).startsWith("next ")) {
                    nowZdt.toLocalDate().with(TemporalAdjusters.next(dow))
                } else {
                    nextDateForDayOfWeek(nowZdt, dow, resolvedTime)
                }
            }

            else -> {
                val todayCandidate = ZonedDateTime.of(nowZdt.toLocalDate(), resolvedTime, zoneId)
                if (todayCandidate.isAfter(nowZdt)) {
                    nowZdt.toLocalDate()
                } else {
                    nowZdt.toLocalDate().plusDays(1)
                }
            }
        }

        // Handle "at 7" ambiguity (no AM/PM specified): choose next future occurrence if ambiguous
        var candidateZdt = ZonedDateTime.of(targetDate, resolvedTime, zoneId)
        if (timeExtraction != null && !timeExtraction.explicitMeridiem && timeExtraction.rawHour in 1..11) {
            if (targetDate == nowZdt.toLocalDate() && !candidateZdt.isAfter(nowZdt)) {
                val pmTime = resolvedTime.plusHours(12)
                val pmCandidate = ZonedDateTime.of(targetDate, pmTime, zoneId)
                if (pmCandidate.isAfter(nowZdt)) {
                    candidateZdt = pmCandidate
                }
            }
        }

        if (explicitTodayRequested && !candidateZdt.isAfter(nowZdt)) {
            candidateZdt = candidateZdt.plusDays(1)
            isAmbiguous = true
            ambiguityNotes += "That time today has already passed; shifted to tomorrow (${candidateZdt.format(displayFormatter)})."
        }

        if (recurrenceRule == RecurrenceRule.NONE && !candidateZdt.isAfter(nowZdt) && timeExtraction == null) {
            candidateZdt = ZonedDateTime.of(nowZdt.toLocalDate().plusDays(1), resolvedTime, zoneId)
        }

        val hasAnyTemporalCue = consumedSpans.isNotEmpty()
        if (!hasAnyTemporalCue) {
            return ReminderParseOutcome.Failed(
                "Could not find a date, time, or duration (for example: 'tomorrow at 7 AM', 'every Monday at 6 PM', or 'in 30 minutes')."
            )
        }

        val title = extractTitle(raw, consumedSpans, explicitTitleOverride)
        return ReminderParseOutcome.Parsed(
            buildResult(
                title = title,
                targetZdt = candidateZdt,
                zoneId = zoneId,
                recurrenceRule = recurrenceRule,
                recurrenceDayOfWeek = recurrenceDow?.value,
                isAmbiguous = isAmbiguous,
                ambiguityReason = ambiguityNotes.takeIf { it.isNotEmpty() }?.joinToString(" "),
                originalCommand = raw
            )
        )
    }

    /**
     * Advances a recurring reminder safely across device timezone and DST boundaries.
     */
    fun computeNextOccurrenceMillis(
        currentScheduledMs: Long,
        recurrenceRule: RecurrenceRule,
        recurrenceDayOfWeek: Int?,
        timezoneId: String,
        referenceNowMs: Long = System.currentTimeMillis()
    ): Long? {
        if (recurrenceRule == RecurrenceRule.NONE) return null
        val zone = runCatching { ZoneId.of(timezoneId) }.getOrDefault(ZoneId.systemDefault())
        var next = Instant.ofEpochMilli(currentScheduledMs).atZone(zone)
        val nowZdt = Instant.ofEpochMilli(referenceNowMs).atZone(zone)
        val wallTime = next.toLocalTime()

        var guard = 0
        while (!next.isAfter(nowZdt) && guard < 10_000) {
            guard++
            next = when (recurrenceRule) {
                RecurrenceRule.DAILY -> next.plusDays(1)
                RecurrenceRule.WEEKDAYS -> {
                    var candidate = next.plusDays(1)
                    while (candidate.dayOfWeek == DayOfWeek.SATURDAY || candidate.dayOfWeek == DayOfWeek.SUNDAY) {
                        candidate = candidate.plusDays(1)
                    }
                    candidate
                }
                RecurrenceRule.WEEKLY -> {
                    val targetDow = recurrenceDayOfWeek
                        ?.let { runCatching { DayOfWeek.of(it) }.getOrNull() }
                        ?: next.dayOfWeek
                    val nextDate = next.toLocalDate().with(TemporalAdjusters.next(targetDow))
                    ZonedDateTime.of(nextDate, wallTime, zone)
                }
                RecurrenceRule.NONE -> return null
            }
        }
        return next.toInstant().toEpochMilli()
    }

    fun formatForDisplay(epochMs: Long, timezoneId: String): String {
        val zone = runCatching { ZoneId.of(timezoneId) }.getOrDefault(ZoneId.systemDefault())
        return Instant.ofEpochMilli(epochMs).atZone(zone).format(displayFormatter)
    }

    private fun buildResult(
        title: String,
        targetZdt: ZonedDateTime,
        zoneId: ZoneId,
        recurrenceRule: RecurrenceRule,
        recurrenceDayOfWeek: Int?,
        isAmbiguous: Boolean,
        ambiguityReason: String?,
        originalCommand: String
    ): ParsedReminderSchedule {
        return ParsedReminderSchedule(
            title = title,
            description = if (recurrenceRule == RecurrenceRule.NONE) {
                "Scheduled from: $originalCommand"
            } else {
                "Recurring (${recurrenceRule.label}) from: $originalCommand"
            },
            scheduledEpochMs = targetZdt.toInstant().toEpochMilli(),
            timezoneId = zoneId.id,
            recurrenceRule = recurrenceRule,
            recurrenceDayOfWeek = recurrenceDayOfWeek,
            isAmbiguous = isAmbiguous,
            ambiguityReason = ambiguityReason,
            formattedDateTime = targetZdt.format(displayFormatter),
            originalCommand = originalCommand
        )
    }

    private data class TimeExtraction(
        val time: LocalTime,
        val matchedSpan: String,
        val explicitMeridiem: Boolean,
        val rawHour: Int,
        val ambiguousReason: String?
    )

    private fun extractTime(text: String): TimeExtraction? {
        // First check HH:mm [am/pm]
        val colonMatch = militaryColonTimeRegex.find(text)
        if (colonMatch != null) {
            val h = colonMatch.groupValues[1].toInt()
            val m = colonMatch.groupValues[2].toInt()
            val meridiem = colonMatch.groupValues[3].lowercase(Locale.ENGLISH).replace(".", "")
            val hasMeridiem = meridiem.isNotEmpty()
            val resolvedHour = when {
                meridiem == "pm" && h in 1..11 -> h + 12
                meridiem == "am" && h == 12 -> 0
                else -> h
            }.coerceIn(0, 23)
            val ambiguous = if (!hasMeridiem && h in 1..12) {
                "AM/PM was not stated for '$h:${m.toString().padStart(2, '0')}'; interpreted as ${LocalTime.of(resolvedHour, m)}."
            } else {
                null
            }
            return TimeExtraction(
                time = LocalTime.of(resolvedHour, m),
                matchedSpan = colonMatch.value,
                explicitMeridiem = hasMeridiem || h >= 13 || h == 0,
                rawHour = h,
                ambiguousReason = ambiguous
            )
        }

        // Next check "7 AM", "at 6 PM", or bare "at 7" (only match when "at" OR am/pm is present so plain numbers aren't misread as hours)
        val match = explicitTimeRegex.findAll(text).firstOrNull { candidate ->
            val whole = candidate.value.lowercase(Locale.ENGLISH)
            val hasAt = whole.startsWith("at ")
            val hasMeridiem = candidate.groupValues[3].isNotEmpty()
            val h = candidate.groupValues[1].toIntOrNull() ?: 99
            (hasAt || hasMeridiem) && h in 0..23
        } ?: return null

        val rawHour = match.groupValues[1].toInt()
        val rawMin = match.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: 0
        val meridiem = match.groupValues[3].lowercase(Locale.ENGLISH).replace(".", "")
        val hasMeridiem = meridiem.isNotEmpty()
        if (!hasMeridiem && rawHour !in 0..23) return null

        val resolvedHour = when {
            meridiem == "pm" && rawHour in 1..11 -> rawHour + 12
            meridiem == "am" && rawHour == 12 -> 0
            else -> rawHour
        }.coerceIn(0, 23)

        val ambiguous = if (!hasMeridiem && rawHour in 1..12) {
            "AM or PM was not specified for '$rawHour'; please confirm the interpreted time."
        } else {
            null
        }

        return TimeExtraction(
            time = LocalTime.of(resolvedHour, rawMin),
            matchedSpan = match.value,
            explicitMeridiem = hasMeridiem || rawHour >= 13 || rawHour == 0,
            rawHour = rawHour,
            ambiguousReason = ambiguous
        )
    }

    private fun extractTitle(
        raw: String,
        consumedSpans: List<String>,
        override: String?
    ): String {
        val explicit = override?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit

        var cleaned = raw
            .replace(Regex("""(?i)^\s*(?:hey\s+jarvis[,!\s]*)?(?:please\s+)?(?:remind\s+me\s+(?:to\s+)?|set\s+a\s+reminder\s+(?:for\s+|to\s+)?|set\s+reminder\s+(?:for\s+|to\s+)?|create\s+a\s+reminder\s+(?:for\s+|to\s+)?|schedule\s+a\s+reminder\s+(?:for\s+|to\s+)?|schedule\s+a\s+task\s+(?:for\s+|to\s+)?)"""), "")

        for (span in consumedSpans.sortedByDescending { it.length }) {
            cleaned = cleaned.replace(span, " ", ignoreCase = true)
        }
        cleaned = cleaned
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '.', ',', '!', '?', ':', ';', '-')
            .replace(Regex("""(?i)^(?:to|for|about|that|on|at)\s+"""), "")
            .replace(Regex("""(?i)\s+(?:on|at|for|to)$"""), "")
            .trim(' ', '.', ',', '!', '?', ':', ';', '-')

        if (cleaned.isBlank()) return "Scheduled Reminder"
        return cleaned.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.ENGLISH) else ch.toString()
        }
    }

    private fun nextDateForDayOfWeek(nowZdt: ZonedDateTime, dow: DayOfWeek, time: LocalTime): LocalDate {
        val today = nowZdt.toLocalDate()
        if (today.dayOfWeek == dow) {
            val todayCandidate = ZonedDateTime.of(today, time, nowZdt.zone)
            if (todayCandidate.isAfter(nowZdt)) return today
        }
        return today.with(TemporalAdjusters.next(dow))
    }

    private fun nextWeekdayDate(nowZdt: ZonedDateTime, time: LocalTime): LocalDate {
        var date = nowZdt.toLocalDate()
        val firstCandidate = ZonedDateTime.of(date, time, nowZdt.zone)
        if (!firstCandidate.isAfter(nowZdt)) {
            date = date.plusDays(1)
        }
        while (date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY) {
            date = date.plusDays(1)
        }
        return date
    }

    private fun parseDayOfWeek(token: String): DayOfWeek = when (token.lowercase(Locale.ENGLISH)) {
        "mon", "monday" -> DayOfWeek.MONDAY
        "tue", "tues", "tuesday" -> DayOfWeek.TUESDAY
        "wed", "wednesday" -> DayOfWeek.WEDNESDAY
        "thu", "thur", "thurs", "thursday" -> DayOfWeek.THURSDAY
        "fri", "friday" -> DayOfWeek.FRIDAY
        "sat", "saturday" -> DayOfWeek.SATURDAY
        else -> DayOfWeek.SUNDAY
    }
}
