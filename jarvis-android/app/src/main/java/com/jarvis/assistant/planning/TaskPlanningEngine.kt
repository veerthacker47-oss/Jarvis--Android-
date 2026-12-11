package com.jarvis.assistant.planning

import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.agents.FinancialSafetyGuard
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.TaskCategory
import com.jarvis.assistant.domain.model.TaskResourceLockGroup
import com.jarvis.assistant.domain.model.TaskSubtask
import com.jarvis.assistant.time.IstTime
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

data class TaskPlanOutcome(
    val planId: String,
    val tasks: List<ScheduledTask>,
    val missingInfoNotes: List<String>,
    val blockedReasons: List<String>,
    val wantsReturnReport: Boolean,
    val summaryForUser: String
) {
    val isScheduledMultiTask: Boolean
        get() = tasks.isNotEmpty()
}

/**
 * Parses natural-language single or multi-task autonomous schedules in India Standard Time
 * (Asia/Kolkata, UTC+05:30), decomposing clauses, assigning specialized agents, creating
 * subtasks/dependencies, and detecting incomplete or unsafe requests honestly.
 */
object TaskPlanningEngine {

    private val scheduleCueRegex = Regex(
        """(?i)\b(at\s+\d{1,2}(:\d{2})?\s*(am|pm|a\.m\.|p\.m\.)?|tomorrow|today|schedule\s+tasks?|plan\s+tasks?|start\s+.{1,40}\s+at\s+\d|when\s+i\s+return|while\s+i(?:'m|\s+am)\s+(away|busy)|observe\s+.*tradingview)\b"""
    )

    private val timeTokenRegex = Regex(
        """(?i)\b(?:at\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm|a\.m\.|p\.m\.)?\b"""
    )
    private val militaryTimeRegex = Regex(
        """(?i)\b(?:at\s+)?([01]?\d|2[0-3]):([0-5]\d)\s*(am|pm|a\.m\.|p\.m\.)?\b"""
    )
    private val relativeInRegex = Regex(
        """(?i)\bin\s+(\d+)\s+(minutes?|mins?|hours?|hrs?)\b"""
    )
    private val durationRegex = Regex(
        """(?i)\bfor\s+(\d+)\s*(minutes?|mins?|hours?|hrs?)\b"""
    )
    private val urlRegex = Regex("""https?://[^\s<>"'\)]+""")
    private val isoDateRegex = Regex("""\b(\d{4})-(\d{2})-(\d{2})\b""")

    private val returnReportRegex = Regex(
        """(?i)\b(when i return|when i come back|when i'm back|when i am back|report everything completed|summary when i return)\b"""
    )

    private val dependencyCueRegex = Regex(
        """(?i)\b(after that|afterwards|once completed|after completion|then generate|following that|based on (that|previous|earlier))\b"""
    )

    private val vaguePlaceholderRegex = Regex(
        """(?i)\b(another task|some task|something else|other work|tbd)\b"""
    )

    private val backgroundCueRegex = Regex(
        """(?i)\b(in\s+the\s+background|in\s+background|run\s+in\s+background|continue\s+in\s+background|process\s+in\s+background|when\s+i\s+switch\s+apps?|even\s+if\s+i\s+close)\b"""
    )

    fun isLikelyAutonomousTaskPlanCommand(input: String): Boolean {
        val lower = input.trim().lowercase(Locale.ENGLISH)
        if (lower.isEmpty()) return false
        if (lower.startsWith("remind me") || lower.startsWith("set a reminder") || lower.startsWith("set reminder")) {
            return false
        }
        val timeMatches = timeTokenRegex.findAll(lower).count { match ->
            val raw = match.value.lowercase(Locale.ENGLISH)
            raw.contains("am") || raw.contains("pm") || raw.contains(":") || raw.startsWith("at ")
        }
        if (timeMatches >= 2) return true
        if (backgroundCueRegex.containsMatchIn(lower) && (
                lower.contains("research") ||
                    lower.contains("report") ||
                    lower.contains("analy") ||
                    lower.contains("task") ||
                    lower.contains("news") ||
                    lower.contains("market") ||
                    lower.contains("search") ||
                    lower.contains("agent")
                )
        ) {
            return true
        }
        return scheduleCueRegex.containsMatchIn(lower) && (
            lower.contains("research") ||
                lower.contains("tradingview") ||
                lower.contains("chart") ||
                lower.contains("news") ||
                lower.contains("report") ||
                lower.contains("task") ||
                lower.contains("monitor") ||
                lower.contains("collect") ||
                lower.contains("reels") ||
                lower.contains("instagram") ||
                lower.contains("cross-app") ||
                lower.contains("whatsapp")
            )
    }

    fun planFromNaturalLanguage(
        input: String,
        registry: AgentRegistry? = null,
        nowEpochMs: Long = IstTime.nowMs()
    ): TaskPlanOutcome {
        val raw = input.trim()
        val planId = UUID.randomUUID().toString()
        val nowZdt = IstTime.atIst(nowEpochMs)
        val wantsReturnReport = returnReportRegex.containsMatchIn(raw)

        val blockedReasons = mutableListOf<String>()
        FinancialSafetyGuard.detectProhibitedTradingAction(raw)?.let { blockedReasons.add(it) }

        val sharedBaseDate = detectBaseDate(raw, nowZdt.toLocalDate()) ?: nowZdt.toLocalDate()
        val clauses = splitIntoTaskClauses(raw)

        val planned = mutableListOf<ScheduledTask>()
        val missingInfoNotes = mutableListOf<String>()
        var previousTaskId: String? = null
        var runningDate = sharedBaseDate
        var lastHour24 = nowZdt.hour

        for ((index, clause) in clauses.withIndex()) {
            val cleanClause = clause.trim().trim('.', ',', ';')
            if (cleanClause.isEmpty()) continue

            // Ignore pure meta-request clauses like "and report everything completed when I return"
            // if it carries no standalone task action/time; attach reporting flag to plan instead.
            if (isPureReturnReportMetaClause(cleanClause) && clauses.size > 1) {
                continue
            }

            FinancialSafetyGuard.detectProhibitedTradingAction(cleanClause)?.let { reason ->
                blockedReasons.add(reason)
            }

            val clauseDate = detectBaseDate(cleanClause, runningDate) ?: runningDate
            runningDate = clauseDate

            val parsedTime = extractClauseTime(cleanClause, nowZdt, clauseDate)
            if (parsedTime.isAmbiguous && !parsedTime.ambiguityNote.isNullOrBlank()) {
                missingInfoNotes.add("Task ${index + 1} ('${cleanClause.take(40)}'): ${parsedTime.ambiguityNote}")
            }

            val wantsImmediateBackground = backgroundCueRegex.containsMatchIn(raw) && parsedTime.zdt == null
            var scheduledZdt = parsedTime.zdt ?: if (wantsImmediateBackground) {
                nowZdt.plusSeconds((index + 1) * 2L)
            } else {
                val offsetMin = (index + 1) * 15L
                nowZdt.plusMinutes(offsetMin)
            }
            if (!parsedTime.explicitDateMentioned &&
                index == 0 &&
                !scheduledZdt.isAfter(nowZdt) &&
                parsedTime.relativeApplied.not() &&
                !wantsImmediateBackground
            ) {
                // Single today task whose clock time already passed -> roll safely to tomorrow IST
                scheduledZdt = scheduledZdt.plusDays(1)
            } else if (parsedTime.zdt != null && scheduledZdt.hour < lastHour24 && !parsedTime.explicitDateMentioned && index > 0) {
                // Keep chronological forward order if clause omits date after noon->morning wrap
                scheduledZdt = scheduledZdt.plusDays(1)
            }
            lastHour24 = scheduledZdt.hour

            val category = classifyCategory(cleanClause)
            val lockGroup = if (category == TaskCategory.CHART_OBSERVATION ||
                category == TaskCategory.INSTAGRAM_REELS_RESEARCH ||
                cleanClause.contains("screen", ignoreCase = true) ||
                cleanClause.contains("tradingview", ignoreCase = true) ||
                cleanClause.contains("open app", ignoreCase = true)
            ) {
                TaskResourceLockGroup.SCREEN_BROWSER
            } else {
                TaskResourceLockGroup.NONE
            }

            val (agentId, agentName) = selectAgentForCategory(category, cleanClause, registry)
            val urls = urlRegex.findAll(cleanClause).map { it.value.trimEnd('.', ',', ';') }.distinct().toList()
            val explicitDuration = extractDurationMinutes(cleanClause)

            val taskTitle = buildCleanTitle(cleanClause, category)
            if (vaguePlaceholderRegex.containsMatchIn(cleanClause)) {
                missingInfoNotes.add(
                    "'$taskTitle' has a placeholder description — edit this task in Schedule Plan with your exact topic or URL."
                )
            }

            val taskId = UUID.randomUUID().toString()
            val dependsOn = if (previousTaskId != null &&
                (dependencyCueRegex.containsMatchIn(cleanClause) || category == TaskCategory.REPORT_GENERATION)
            ) {
                listOf(previousTaskId)
            } else {
                emptyList()
            }

            val subtasks = buildDefaultSubtasks(taskId, category, taskTitle, urls)

            planned += ScheduledTask(
                id = taskId,
                planId = planId,
                title = taskTitle,
                description = buildTaskDescription(cleanClause, category, wantsReturnReport),
                goalPrompt = cleanClause,
                assignedAgentId = agentId,
                assignedAgentName = agentName,
                category = category,
                resourceLockGroup = lockGroup,
                scheduledStartMs = scheduledZdt.toInstant().toEpochMilli(),
                expectedDurationMinutes = explicitDuration ?: defaultDurationFor(category),
                status = AutonomousTaskStatus.SCHEDULED,
                continueBeyondExpectedWindow = true,
                dependsOnTaskIds = dependsOn,
                targetUrls = urls,
                timezoneId = IstTime.ZONE_ID_STRING,
                subtasks = subtasks,
                createdAtMs = nowEpochMs,
                updatedAtMs = nowEpochMs
            )
            previousTaskId = taskId
        }

        // Compute realistic expected slot duration from consecutive task gaps when not explicitly provided
        val finalized = planned.mapIndexed { idx, task ->
            val next = planned.getOrNull(idx + 1)
            val gapMin = if (next != null) {
                ((next.scheduledStartMs - task.scheduledStartMs) / 60_000L).toInt().coerceIn(5, 120)
            } else {
                task.expectedDurationMinutes
            }
            val effectiveDuration = if (durationRegex.containsMatchIn(task.goalPrompt)) {
                task.expectedDurationMinutes
            } else {
                gapMin
            }
            task.copy(expectedDurationMinutes = effectiveDuration)
        }

        // If user specifically asked to report everything when they return and no report task exists,
        // add a final synthesis/report task dependent on the earlier tasks if >= 2 tasks exist.
        val withReturnReportTask = if (wantsReturnReport &&
            finalized.size >= 2 &&
            finalized.none { it.category == TaskCategory.REPORT_GENERATION }
        ) {
            val lastTask = finalized.last()
            val reportStart = lastTask.scheduledStartMs + (lastTask.expectedDurationMinutes.coerceAtLeast(10) * 60_000L)
            val reportId = UUID.randomUUID().toString()
            val (repAgentId, repAgentName) = selectAgentForCategory(
                TaskCategory.REPORT_GENERATION,
                "Generate completion summary report",
                registry
            )
            finalized + ScheduledTask(
                id = reportId,
                planId = planId,
                title = "Compile Return Completion Report",
                description = "Synthesize completed findings, verified sources, pending items, and interruptions in IST.",
                goalPrompt = "Compile a concise verified report of all scheduled tasks completed during this session with citations and IST timestamps.",
                assignedAgentId = repAgentId,
                assignedAgentName = repAgentName,
                category = TaskCategory.REPORT_GENERATION,
                resourceLockGroup = TaskResourceLockGroup.NONE,
                scheduledStartMs = reportStart,
                expectedDurationMinutes = 10,
                status = AutonomousTaskStatus.SCHEDULED,
                continueBeyondExpectedWindow = true,
                dependsOnTaskIds = finalized.map { it.id },
                timezoneId = IstTime.ZONE_ID_STRING,
                subtasks = buildDefaultSubtasks(
                    reportId,
                    TaskCategory.REPORT_GENERATION,
                    "Compile Return Completion Report",
                    emptyList()
                ),
                createdAtMs = nowEpochMs,
                updatedAtMs = nowEpochMs
            )
        } else {
            finalized
        }

        val summary = buildUserPlanSummary(withReturnReportTask, missingInfoNotes, blockedReasons)
        return TaskPlanOutcome(
            planId = planId,
            tasks = withReturnReportTask,
            missingInfoNotes = missingInfoNotes,
            blockedReasons = blockedReasons,
            wantsReturnReport = wantsReturnReport,
            summaryForUser = summary
        )
    }

    /**
     * Non-intrusive, fully editable sample morning template aligned with IST (Asia/Kolkata)
     * demonstrating the 9:00 AM / 9:15 AM / 10:00 AM / 11:00 AM autonomous multi-agent workflow.
     */
    fun createEditableMorningTemplate(
        registry: AgentRegistry? = null,
        nowEpochMs: Long = IstTime.nowMs()
    ): List<ScheduledTask> {
        val nowIst = IstTime.atIst(nowEpochMs)
        val firstSlotToday = IstTime.atIstDateAndTime(nowIst.toLocalDate(), 9, 0)
        val targetDate = if (firstSlotToday.isAfter(nowIst)) nowIst.toLocalDate() else nowIst.toLocalDate().plusDays(1)
        val planId = "template-${UUID.randomUUID().toString().take(8)}"

        val t1Id = UUID.randomUUID().toString()
        val t2Id = UUID.randomUUID().toString()
        val t3Id = UUID.randomUUID().toString()
        val t4Id = UUID.randomUUID().toString()

        val marketAgent = selectAgentForCategory(TaskCategory.MARKET_RESEARCH, "", registry)
        val chartAgent = selectAgentForCategory(TaskCategory.CHART_OBSERVATION, "", registry)
        val aiNewsAgent = selectAgentForCategory(TaskCategory.AI_NEWS, "", registry)
        val researchAgent = selectAgentForCategory(TaskCategory.WEB_RESEARCH, "", registry)

        return listOf(
            ScheduledTask(
                id = t1Id,
                planId = planId,
                title = "Research Global & Indian Market Movements",
                description = "Autonomous pre-market & macro web research digest (educational summary with verified sources).",
                goalPrompt = "Research today's major global and Indian equity, index, and macro market movements using verified public sources. Include exact URLs. Educational summary only.",
                assignedAgentId = marketAgent.first,
                assignedAgentName = marketAgent.second,
                category = TaskCategory.MARKET_RESEARCH,
                resourceLockGroup = TaskResourceLockGroup.NONE,
                scheduledStartMs = IstTime.atIstDateAndTime(targetDate, 9, 0).toInstant().toEpochMilli(),
                expectedDurationMinutes = 15,
                continueBeyondExpectedWindow = true,
                subtasks = buildDefaultSubtasks(t1Id, TaskCategory.MARKET_RESEARCH, "Research Market Movements", emptyList()),
                createdAtMs = nowEpochMs,
                updatedAtMs = nowEpochMs
            ),
            ScheduledTask(
                id = t2Id,
                planId = planId,
                title = "Observe TradingView Charts (Educational Notes)",
                description = "Inspect user-selected TradingView chart & note educational support/resistance, trend structure, and volume concepts (zero trade execution).",
                goalPrompt = "Observe user-selected TradingView chart URLs or visible screen and document educational structure notes: support/resistance levels, trend direction, volume profile, and liquidity zones.",
                assignedAgentId = chartAgent.first,
                assignedAgentName = chartAgent.second,
                category = TaskCategory.CHART_OBSERVATION,
                resourceLockGroup = TaskResourceLockGroup.SCREEN_BROWSER,
                scheduledStartMs = IstTime.atIstDateAndTime(targetDate, 9, 15).toInstant().toEpochMilli(),
                expectedDurationMinutes = 30,
                continueBeyondExpectedWindow = true,
                targetUrls = listOf("https://www.tradingview.com/chart/"),
                subtasks = buildDefaultSubtasks(t2Id, TaskCategory.CHART_OBSERVATION, "Observe TradingView Charts", listOf("https://www.tradingview.com/chart/")),
                createdAtMs = nowEpochMs,
                updatedAtMs = nowEpochMs
            ),
            ScheduledTask(
                id = t3Id,
                planId = planId,
                title = "Research Latest AI News & Releases",
                description = "Gather breaking AI model, SDK, and research announcements with clickable references.",
                goalPrompt = "Research the latest AI news, foundation model releases, and Android AI tooling developments with verifiable source URLs.",
                assignedAgentId = aiNewsAgent.first,
                assignedAgentName = aiNewsAgent.second,
                category = TaskCategory.AI_NEWS,
                resourceLockGroup = TaskResourceLockGroup.NONE,
                scheduledStartMs = IstTime.atIstDateAndTime(targetDate, 10, 0).toInstant().toEpochMilli(),
                expectedDurationMinutes = 30,
                continueBeyondExpectedWindow = true,
                subtasks = buildDefaultSubtasks(t3Id, TaskCategory.AI_NEWS, "Research Latest AI News", emptyList()),
                createdAtMs = nowEpochMs,
                updatedAtMs = nowEpochMs
            ),
            ScheduledTask(
                id = t4Id,
                planId = planId,
                title = "Deep-Dive Follow-Up Topic (Editable)",
                description = "Editable follow-up slot — customize the topic, URL, or research prompt anytime.",
                goalPrompt = "Collect structured research notes and generate a morning completion briefing covering key takeaways from earlier tasks.",
                assignedAgentId = researchAgent.first,
                assignedAgentName = researchAgent.second,
                category = TaskCategory.DATA_COLLECTION,
                resourceLockGroup = TaskResourceLockGroup.NONE,
                scheduledStartMs = IstTime.atIstDateAndTime(targetDate, 11, 0).toInstant().toEpochMilli(),
                expectedDurationMinutes = 30,
                continueBeyondExpectedWindow = true,
                dependsOnTaskIds = listOf(t1Id, t3Id),
                subtasks = buildDefaultSubtasks(t4Id, TaskCategory.DATA_COLLECTION, "Deep-Dive Follow-Up Topic", emptyList()),
                createdAtMs = nowEpochMs,
                updatedAtMs = nowEpochMs
            )
        )
    }

    private fun splitIntoTaskClauses(raw: String): List<String> {
        // Split cleanly at sentence punctuation or repeated "at <time>" / "then at <time>" boundaries
        val sentenceSplit = raw.split(Regex("""(?<=[.!?])\s+|\n+|;\s*"""))
            .flatMap { segment ->
                // Further split compound clauses like "research X at 9 AM and at 10 AM do Y"
                segment.split(Regex("""(?i)\s+(?:and\s+)?(?:then\s+)?(?=(?:at|around)\s+\d{1,2}(?::\d{2})?\s*(?:am|pm|a\.m\.|p\.m\.)?\b)"""))
            }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        return if (sentenceSplit.isEmpty()) listOf(raw) else sentenceSplit
    }

    private fun isPureReturnReportMetaClause(clause: String): Boolean {
        val lower = clause.lowercase(Locale.ENGLISH)
        val hasReturnPhrase = returnReportRegex.containsMatchIn(lower)
        val hasTime = timeTokenRegex.containsMatchIn(lower) &&
            (lower.contains("am") || lower.contains("pm") || lower.contains(":"))
        val hasResearchOrChart = lower.contains("research") ||
            lower.contains("tradingview") ||
            lower.contains("chart") ||
            lower.contains("news")
        return hasReturnPhrase && !hasTime && !hasResearchOrChart
    }

    private data class ClauseTimeResult(
        val zdt: ZonedDateTime?,
        val explicitDateMentioned: Boolean,
        val relativeApplied: Boolean,
        val isAmbiguous: Boolean,
        val ambiguityNote: String?
    )

    private fun extractClauseTime(
        clause: String,
        nowZdt: ZonedDateTime,
        baseDate: LocalDate
    ): ClauseTimeResult {
        val lower = clause.lowercase(Locale.ENGLISH)
        val explicitDate = lower.contains("tomorrow") ||
            lower.contains("today") ||
            isoDateRegex.containsMatchIn(lower)

        val rel = relativeInRegex.find(clause)
        if (rel != null) {
            val amount = rel.groupValues[1].toLongOrNull() ?: 15L
            val unit = rel.groupValues[2].lowercase(Locale.ENGLISH)
            val target = if (unit.startsWith("h")) nowZdt.plusHours(amount) else nowZdt.plusMinutes(amount)
            return ClauseTimeResult(target, explicitDateMentioned = true, relativeApplied = true, isAmbiguous = false, ambiguityNote = null)
        }

        val milMatch = militaryTimeRegex.find(clause)
        if (milMatch != null) {
            val rawHour = milMatch.groupValues[1].toInt()
            val minute = milMatch.groupValues[2].toInt()
            val meridiem = milMatch.groupValues[3].lowercase(Locale.ENGLISH).replace(".", "")
            val hasMeridiem = meridiem.isNotEmpty()
            val h24 = when {
                meridiem == "pm" && rawHour in 1..11 -> rawHour + 12
                meridiem == "am" && rawHour == 12 -> 0
                else -> rawHour
            }
            val zdt = IstTime.atIstDateAndTime(baseDate, h24, minute)
            val ambiguous = !hasMeridiem && rawHour in 1..12 && !lower.contains("hrs")
            val note = if (ambiguous) "Assumed ${String.format(Locale.ENGLISH, "%02d:%02d", h24, minute)} IST (confirm AM/PM if needed)." else null
            return ClauseTimeResult(zdt, explicitDate, false, ambiguous, note)
        }

        val timeMatch = timeTokenRegex.findAll(clause).firstOrNull { m ->
            val whole = m.value.lowercase(Locale.ENGLISH)
            val num = m.groupValues[1].toIntOrNull() ?: 99
            num in 0..23 && (whole.contains("am") || whole.contains("pm") || whole.startsWith("at "))
        }
        if (timeMatch != null) {
            val rawHour = timeMatch.groupValues[1].toInt().coerceIn(0, 23)
            val minute = timeMatch.groupValues[2].toIntOrNull()?.coerceIn(0, 59) ?: 0
            val meridiem = timeMatch.groupValues[3].lowercase(Locale.ENGLISH).replace(".", "")
            val hasMeridiem = meridiem.isNotEmpty()
            val h24 = when {
                meridiem == "pm" && rawHour in 1..11 -> rawHour + 12
                meridiem == "am" && rawHour == 12 -> 0
                else -> rawHour
            }
            val zdt = IstTime.atIstDateAndTime(baseDate, h24, minute)
            val ambiguous = !hasMeridiem && rawHour in 1..12
            val note = if (ambiguous) "Missing AM/PM around '$rawHour'; clarify in Schedule Plan if evening was intended." else null
            return ClauseTimeResult(zdt, explicitDate, false, ambiguous, note)
        }

        return ClauseTimeResult(
            zdt = null,
            explicitDateMentioned = explicitDate,
            relativeApplied = false,
            isAmbiguous = true,
            ambiguityNote = "No start clock time specified; scheduled sequentially in IST."
        )
    }

    private fun detectBaseDate(text: String, fallbackDate: LocalDate): LocalDate? {
        val lower = text.lowercase(Locale.ENGLISH)
        isoDateRegex.find(lower)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y != null && mo != null && d != null) {
                runCatching { LocalDate.of(y, mo, d) }.getOrNull()?.let { return it }
            }
        }
        if (lower.contains("tomorrow")) return IstTime.todayDate().plusDays(1)
        if (lower.contains("today") || lower.contains("tonight")) return IstTime.todayDate()
        parseWeekdayName(lower)?.let { dow ->
            return IstTime.todayDate().with(TemporalAdjusters.nextOrSame(dow))
        }
        return fallbackDate
    }

    private fun parseWeekdayName(lower: String): DayOfWeek? = when {
        Regex("""\bmonday\b""").containsMatchIn(lower) -> DayOfWeek.MONDAY
        Regex("""\btuesday\b""").containsMatchIn(lower) -> DayOfWeek.TUESDAY
        Regex("""\bwednesday\b""").containsMatchIn(lower) -> DayOfWeek.WEDNESDAY
        Regex("""\bthursday\b""").containsMatchIn(lower) -> DayOfWeek.THURSDAY
        Regex("""\bfriday\b""").containsMatchIn(lower) -> DayOfWeek.FRIDAY
        Regex("""\bsaturday\b""").containsMatchIn(lower) -> DayOfWeek.SATURDAY
        Regex("""\bsunday\b""").containsMatchIn(lower) -> DayOfWeek.SUNDAY
        else -> null
    }

    private fun extractDurationMinutes(clause: String): Int? {
        val match = durationRegex.find(clause) ?: return null
        val qty = match.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: return null
        val unit = match.groupValues[2].lowercase(Locale.ENGLISH)
        return if (unit.startsWith("h")) (qty * 60).coerceAtMost(240) else qty.coerceAtMost(240)
    }

    private fun classifyCategory(clause: String): TaskCategory {
        val lower = clause.lowercase(Locale.ENGLISH)
        return when {
            lower.contains("instagram reel") || lower.contains("reels") ||
                (lower.contains("instagram") && (lower.contains("research") || lower.contains("watch") || lower.contains("topic"))) ->
                TaskCategory.INSTAGRAM_REELS_RESEARCH

            lower.contains("cross-app") || lower.contains("cross app") || lower.contains("corroborate") ->
                TaskCategory.CROSS_APP_RESEARCH

            lower.contains("whatsapp") && (lower.contains("watch") || lower.contains("tuition") || lower.contains("monitor") || lower.contains("reply")) ->
                TaskCategory.WHATSAPP_WATCH

            lower.contains("tradingview") || lower.contains("chart") ||
                lower.contains("support") || lower.contains("resistance") ||
                lower.contains("trendline") || lower.contains("liquidity") ->
                TaskCategory.CHART_OBSERVATION

            lower.contains("ai news") || lower.contains("artificial intelligence") ||
                (lower.contains("news") && lower.contains("ai")) ->
                TaskCategory.AI_NEWS

            lower.contains("market") || lower.contains("nifty") || lower.contains("sensex") ||
                lower.contains("nasdaq") || lower.contains("equity") || lower.contains("stock") ||
                lower.contains("crypto") ->
                TaskCategory.MARKET_RESEARCH

            lower.contains("report") || lower.contains("summary") || lower.contains("digest") ||
                lower.contains("when i return") ->
                TaskCategory.REPORT_GENERATION

            lower.contains("collect") || lower.contains("dataset") || lower.contains("compile") ->
                TaskCategory.DATA_COLLECTION

            lower.contains("research") || lower.contains("search") || lower.contains("browse") ||
                lower.contains("http://") || lower.contains("https://") ->
                TaskCategory.WEB_RESEARCH

            else -> TaskCategory.GENERAL
        }
    }

    private fun selectAgentForCategory(
        category: TaskCategory,
        clause: String,
        registry: AgentRegistry?
    ): Pair<String, String> {
        val enabled = registry?.snapshot()?.filter { it.enabled }.orEmpty()
        val preferredId = when (category) {
            TaskCategory.MARKET_RESEARCH -> AgentRegistry.ID_MARKET_RESEARCH
            TaskCategory.CHART_OBSERVATION -> AgentRegistry.ID_CHART_OBSERVER
            TaskCategory.AI_NEWS -> AgentRegistry.ID_AI_NEWS
            TaskCategory.DATA_COLLECTION -> AgentRegistry.ID_DATA_COLLECTOR
            TaskCategory.REPORT_GENERATION -> AgentRegistry.ID_REPORT_GENERATOR
            TaskCategory.INSTAGRAM_REELS_RESEARCH -> AgentRegistry.ID_INSTAGRAM_RESEARCH
            TaskCategory.CROSS_APP_RESEARCH -> AgentRegistry.ID_KNOWLEDGE_CURATOR
            TaskCategory.WHATSAPP_WATCH -> AgentRegistry.ID_WHATSAPP_AWARENESS
            TaskCategory.WEB_RESEARCH -> AgentRegistry.ID_RESEARCH
            TaskCategory.REMINDER -> AgentRegistry.ID_REMINDER
            TaskCategory.GENERAL -> if (clause.contains("http")) AgentRegistry.ID_BROWSER else AgentRegistry.ID_RESEARCH
        }
        val matched = enabled.firstOrNull { it.id == preferredId }
            ?: enabled.firstOrNull { it.id == AgentRegistry.ID_RESEARCH }
        if (matched != null) {
            return matched.id to matched.name
        }
        val fallbackName = when (preferredId) {
            AgentRegistry.ID_MARKET_RESEARCH -> "Market Research Agent"
            AgentRegistry.ID_CHART_OBSERVER -> "Chart Observation Agent"
            AgentRegistry.ID_AI_NEWS -> "AI News Research Agent"
            AgentRegistry.ID_DATA_COLLECTOR -> "Data Collection Agent"
            AgentRegistry.ID_REPORT_GENERATOR -> "Report Generation Agent"
            AgentRegistry.ID_INSTAGRAM_RESEARCH -> "Instagram Reels Research Agent"
            AgentRegistry.ID_KNOWLEDGE_CURATOR -> "Cross-App Knowledge Curator"
            AgentRegistry.ID_WHATSAPP_AWARENESS -> "WhatsApp Awareness Agent"
            else -> "Research Agent"
        }
        return preferredId to fallbackName
    }

    private fun buildCleanTitle(clause: String, category: TaskCategory): String {
        val stripped = clause
            .replace(Regex("""(?i)\b(tomorrow|today|at\s+\d{1,2}(:\d{2})?\s*(am|pm)?|start|please|can you)\b"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim(',', '.', ':')
        return if (stripped.length >= 6) {
            stripped.replaceFirstChar { it.titlecase(Locale.ENGLISH) }.take(68)
        } else {
            category.label
        }
    }

    private fun buildTaskDescription(
        clause: String,
        category: TaskCategory,
        wantsReturnReport: Boolean
    ): String {
        val suffix = if (category == TaskCategory.CHART_OBSERVATION || category == TaskCategory.MARKET_RESEARCH) {
            " • ${FinancialSafetyGuard.EDUCATIONAL_DISCLAIMER}"
        } else {
            ""
        }
        val returnTag = if (wantsReturnReport) " • Included in return report." else ""
        return "${clause.trim()}$suffix$returnTag"
    }

    private fun defaultDurationFor(category: TaskCategory): Int = when (category) {
        TaskCategory.MARKET_RESEARCH -> 20
        TaskCategory.CHART_OBSERVATION -> 30
        TaskCategory.AI_NEWS -> 20
        TaskCategory.DATA_COLLECTION -> 20
        TaskCategory.REPORT_GENERATION -> 10
        TaskCategory.INSTAGRAM_REELS_RESEARCH -> 5
        TaskCategory.CROSS_APP_RESEARCH -> 15
        TaskCategory.WHATSAPP_WATCH -> 10
        TaskCategory.WEB_RESEARCH -> 15
        TaskCategory.REMINDER -> 5
        TaskCategory.GENERAL -> 15
    }

    private fun buildDefaultSubtasks(
        taskId: String,
        category: TaskCategory,
        title: String,
        urls: List<String>
    ): List<TaskSubtask> {
        val steps = when (category) {
            TaskCategory.MARKET_RESEARCH -> listOf(
                "Gather public market & macroeconomic updates with verified URLs",
                "Detect conflicts and separate observed facts from speculation",
                "Classify evidence & save educational report to Knowledge + Notes"
            )
            TaskCategory.CHART_OBSERVATION -> listOf(
                if (urls.isNotEmpty()) "Inspect chart reference ${urls.first()}" else "Inspect active TradingView chart / screen OCR",
                "Identify structural support, resistance, trendlines, volume & liquidity context",
                "Record educational observation note to database"
            )
            TaskCategory.INSTAGRAM_REELS_RESEARCH -> listOf(
                "Verify user authorization & Accessibility availability for Instagram",
                "Inspect bounded Reels session, expand captions, filter promo fluff",
                "Persist educational summaries & honest platform limit notes"
            )
            TaskCategory.CROSS_APP_RESEARCH -> listOf(
                "Gather stored findings across Chrome, Reels, WhatsApp, and public web reports",
                "Link matching domain concepts & synthesize cross-app note"
            )
            TaskCategory.WHATSAPP_WATCH -> listOf(
                "Inspect permitted WhatsApp notifications against active watch rules",
                "Save follow-up notes and prepare approved draft replies cleanly"
            )
            TaskCategory.AI_NEWS -> listOf(
                "Search public AI announcements & research feeds",
                "Verify source URLs and extract core developments",
                "Compile cited AI news digest"
            )
            TaskCategory.DATA_COLLECTION -> listOf(
                "Collect structured facts across verified sources",
                "Normalize & store findings in notes/database"
            )
            TaskCategory.REPORT_GENERATION -> listOf(
                "Aggregate completed, active, pending, and interrupted task states",
                "Format return report with citations and IST timestamps"
            )
            else -> listOf(
                "Gather online/app context for: $title",
                "Execute agent reasoning & save verifiable summary"
            )
        }
        return steps.mapIndexed { idx, stepTitle ->
            TaskSubtask(
                taskId = taskId,
                orderIndex = idx,
                title = stepTitle
            )
        }
    }

    private fun buildUserPlanSummary(
        tasks: List<ScheduledTask>,
        missingInfoNotes: List<String>,
        blockedReasons: List<String>
    ): String = buildString {
        if (blockedReasons.isNotEmpty()) {
            appendLine("Safety boundaries applied:")
            blockedReasons.forEach { appendLine("- $it") }
            appendLine()
        }
        appendLine("Scheduled ${tasks.size} autonomous task(s) in ${IstTime.DISPLAY_LABEL}:")
        tasks.forEachIndexed { idx, task ->
            appendLine(
                "${idx + 1}. ${IstTime.formatShort(task.scheduledStartMs)} — ${task.title} " +
                    "[${task.assignedAgentName}, ~${task.expectedDurationMinutes}m slot, continues until complete]"
            )
        }
        if (missingInfoNotes.isNotEmpty()) {
            appendLine()
            appendLine("Clarifications / editable items:")
            missingInfoNotes.forEach { appendLine("- $it") }
        }
    }.trim()
}
