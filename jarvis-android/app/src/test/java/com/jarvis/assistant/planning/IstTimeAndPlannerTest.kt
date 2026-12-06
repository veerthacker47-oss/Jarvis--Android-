package com.jarvis.assistant.planning

import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.agents.FinancialSafetyGuard
import com.jarvis.assistant.domain.model.TaskCategory
import com.jarvis.assistant.domain.model.TaskResourceLockGroup
import com.jarvis.assistant.time.IstTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime

class IstTimeAndPlannerTest {

    // Base reference: 2026-08-15 20:00 IST
    private val istZone = ZoneId.of("Asia/Kolkata")
    private val baseNowMs = ZonedDateTime.of(2026, 8, 15, 20, 0, 0, 0, istZone)
        .toInstant()
        .toEpochMilli()

    @Test
    fun istTimeUtilityUsesAsiaKolkataAndFallbacksSafely() {
        assertEquals("Asia/Kolkata", IstTime.ZONE_ID_STRING)
        assertEquals(istZone, IstTime.ZONE_ID)
        assertEquals(istZone, IstTime.resolveZone(null))
        assertEquals(istZone, IstTime.resolveZone("Invalid/Zone"))
        assertTrue(IstTime.formatFull(baseNowMs).contains("IST"))
        assertTrue(IstTime.formatShort(baseNowMs).contains("IST"))
        assertTrue(IstTime.formatClock(baseNowMs).contains("IST"))
    }

    @Test
    fun decomposesCompoundMorningWorkflowInIstWithDependenciesAndResourceLocks() {
        val tempDir = Files.createTempDirectory("planner_test").toFile()
        try {
            val registry = AgentRegistry(
                registryFile = File(tempDir, "agents.json"),
                includeAutonomousSpecialists = true
            )
            // Verify all 13 built-in specialists seed cleanly when autonomous specialists enabled
            assertEquals(13, registry.snapshot().size)

            val prompt = "Tomorrow at 9:00 AM research global and Indian market movements, " +
                "at 9:15 AM observe TradingView charts https://www.tradingview.com/chart/, " +
                "at 10:00 AM research latest AI news and announcements, " +
                "at 11:00 AM collect AI SDK release summary, and report everything completed when I return."

            assertTrue(TaskPlanningEngine.isLikelyAutonomousTaskPlanCommand(prompt))

            val outcome = TaskPlanningEngine.planFromNaturalLanguage(
                input = prompt,
                registry = registry,
                nowEpochMs = baseNowMs
            )

            assertTrue(outcome.wantsReturnReport)
            // 4 user tasks + 1 synthesized return report task
            assertEquals(5, outcome.tasks.size)

            val marketTask = outcome.tasks[0]
            assertEquals(TaskCategory.MARKET_RESEARCH, marketTask.category)
            assertEquals(AgentRegistry.ID_MARKET_RESEARCH, marketTask.assignedAgentId)
            assertEquals(TaskResourceLockGroup.NONE, marketTask.resourceLockGroup)
            val marketZdt = IstTime.atIst(marketTask.scheduledStartMs)
            assertEquals(16, marketZdt.dayOfMonth)
            assertEquals(9, marketZdt.hour)
            assertEquals(0, marketZdt.minute)
            assertTrue(marketTask.continueBeyondExpectedWindow)

            val chartTask = outcome.tasks[1]
            assertEquals(TaskCategory.CHART_OBSERVATION, chartTask.category)
            assertEquals(AgentRegistry.ID_CHART_OBSERVER, chartTask.assignedAgentId)
            assertEquals(TaskResourceLockGroup.SCREEN_BROWSER, chartTask.resourceLockGroup)
            assertTrue(chartTask.targetUrls.any { it.contains("tradingview.com") })
            val chartZdt = IstTime.atIst(chartTask.scheduledStartMs)
            assertEquals(16, chartZdt.dayOfMonth)
            assertEquals(9, chartZdt.hour)
            assertEquals(15, chartZdt.minute)

            val aiNewsTask = outcome.tasks[2]
            assertEquals(TaskCategory.AI_NEWS, aiNewsTask.category)
            assertEquals(AgentRegistry.ID_AI_NEWS, aiNewsTask.assignedAgentId)
            assertEquals(10, IstTime.atIst(aiNewsTask.scheduledStartMs).hour)

            val collectTask = outcome.tasks[3]
            assertEquals(AgentRegistry.ID_DATA_COLLECTOR, collectTask.assignedAgentId)
            assertEquals(11, IstTime.atIst(collectTask.scheduledStartMs).hour)

            val reportTask = outcome.tasks[4]
            assertEquals(TaskCategory.REPORT_GENERATION, reportTask.category)
            assertEquals(AgentRegistry.ID_REPORT_GENERATOR, reportTask.assignedAgentId)
            assertEquals(4, reportTask.dependsOnTaskIds.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun detectsMissingTimeAndVaguePlaceholderAndProvidesEditableTemplate() {
        val outcome = TaskPlanningEngine.planFromNaturalLanguage(
            input = "Tomorrow at 9 research AI news and do another task",
            nowEpochMs = baseNowMs
        )
        assertTrue(outcome.missingInfoNotes.isNotEmpty())
        assertTrue(outcome.missingInfoNotes.any { it.contains("AM/PM", ignoreCase = true) || it.contains("Vague", ignoreCase = true) })

        val template = TaskPlanningEngine.createEditableMorningTemplate(nowEpochMs = baseNowMs)
        assertEquals(4, template.size)
        assertTrue(template.all { it.timezoneId == IstTime.ZONE_ID_STRING })
        assertTrue(template.any { it.category == TaskCategory.CHART_OBSERVATION })
    }

    @Test
    fun financialSafetyGuardBlocksLiveTradingAndEnforcesEducationalFraming() {
        val unsafeReason = FinancialSafetyGuard.detectProhibitedTradingAction(
            "At 9:15 AM automatically place a buy order on Zerodha for NIFTY calls"
        )
        assertNotNull(unsafeReason)

        val safeReason = FinancialSafetyGuard.detectProhibitedTradingAction(
            "Observe TradingView chart and write educational notes on support and resistance"
        )
        assertNull(safeReason)

        val enforced = FinancialSafetyGuard.enforceEducationalFraming(
            rawOutput = "Suggested label: Buy Now near 24500 support.",
            isMarketOrChartOutput = true
        )
        assertTrue(enforced.contains("Educational Observation", ignoreCase = true))
        assertFalse(enforced.contains("Buy Now"))
        assertTrue(FinancialSafetyGuard.isProhibitedUiButtonLabel("Place Order"))
        assertFalse(FinancialSafetyGuard.isProhibitedUiButtonLabel("Open Planner"))
    }
}
