package com.jarvis.assistant.research

import com.jarvis.assistant.agents.FinancialSafetyGuard
import com.jarvis.assistant.agents.WebResearchEngine
import com.jarvis.assistant.agents.WebResearchReport
import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.MarketEvidenceClassification
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.knowledge.AutomaticKnowledgeCaptureEngine
import com.jarvis.assistant.time.IstTime

data class MarketResearchOutcome(
    val topic: String,
    val classification: MarketEvidenceClassification,
    val verifiedFacts: List<String>,
    val speculationOrForwardClaims: List<String>,
    val favourableFactors: List<String>,
    val unfavourableFactors: List<String>,
    val sourceConflicts: List<String>,
    val watchlistItems: List<String>,
    val sourceUrls: List<String>,
    val formattedReport: String,
    val blockedBySafety: Boolean = false
)

/**
 * Conducts comprehensive multi-source educational financial & economic research:
 * aggregates multiple public web sources, detects conflicting claims, distinguishes
 * verified facts from speculation, classifies evidence strictly into the 4 permitted
 * analytical categories, and enforces FinancialSafetyGuard (zero trades/advice).
 */
class FinancialMarketResearchEngine(
    private val webResearch: WebResearchEngine,
    private val providerRouter: ProviderRouter? = null,
    private val knowledgeEngine: AutomaticKnowledgeCaptureEngine? = null
) {

    suspend fun conductMarketResearch(
        query: String,
        watchlist: List<String> = emptyList(),
        linkedTaskId: String? = null,
        linkedTaskTitle: String? = null,
        maxSources: Int = 4
    ): MarketResearchOutcome {
        val safetyViolation = FinancialSafetyGuard.detectProhibitedTradingAction(query)
        if (safetyViolation != null) {
            return MarketResearchOutcome(
                topic = query,
                classification = MarketEvidenceClassification.INSUFFICIENT_EVIDENCE,
                verifiedFacts = emptyList(),
                speculationOrForwardClaims = emptyList(),
                favourableFactors = emptyList(),
                unfavourableFactors = emptyList(),
                sourceConflicts = emptyList(),
                watchlistItems = watchlist,
                sourceUrls = emptyList(),
                formattedReport = "$safetyViolation\n\n${FinancialSafetyGuard.EDUCATIONAL_DISCLAIMER}",
                blockedBySafety = true
            )
        }

        val enrichedQuery = buildString {
            append(query.trim())
            if (watchlist.isNotEmpty()) {
                append(" ")
                append(watchlist.take(4).joinToString(" "))
            }
        }

        val webReport = webResearch.researchTopic(enrichedQuery, maxSources = maxSources)
        val analyzed = analyzeReport(query = query, report = webReport, watchlist = watchlist)

        val aiSupplement = if (webReport.sources.isNotEmpty() && providerRouter != null) {
            synthesizeWithOnlineModel(query, webReport, analyzed)
        } else null

        val finalBody = buildFormattedReport(analyzed, webReport, aiSupplement)
        val safeReportText = FinancialSafetyGuard.enforceEducationalFraming(finalBody, isMarketOrChartOutput = true)

        knowledgeEngine?.captureStructuredFinding(
            title = "Market Research: ${query.take(72)}",
            summary = safeReportText.take(1_400),
            topic = "Market & Finance",
            sourceType = KnowledgeSourceType.MARKET_REPORT,
            sourceApp = "Multi-Source Web Research",
            sourceUrl = analyzed.sourceUrls.firstOrNull().orEmpty(),
            linkedTaskId = linkedTaskId,
            linkedTaskTitle = linkedTaskTitle,
            verificationStatus = if (analyzed.sourceUrls.size >= 2) {
                VerificationStatus.VERIFIED_SOURCE
            } else {
                VerificationStatus.UNVERIFIED_DRAFT
            },
            confidenceScore = when (analyzed.classification) {
                MarketEvidenceClassification.INSUFFICIENT_EVIDENCE -> 0.35f
                MarketEvidenceClassification.MIXED_OR_UNCERTAIN -> 0.72f
                else -> 0.85f
            },
            evidenceClassification = analyzed.classification.label,
            alsoSyncToNotes = true
        )

        return analyzed.copy(formattedReport = safeReportText)
    }

    fun analyzeReport(
        query: String,
        report: WebResearchReport,
        watchlist: List<String> = emptyList()
    ): MarketResearchOutcome {
        val allSentences = report.sources.flatMap { doc ->
            doc.retrievedFacts.map { fact -> doc.title to fact }
        }

        val verifiedFacts = mutableListOf<String>()
        val speculation = mutableListOf<String>()
        val favourable = mutableListOf<String>()
        val unfavourable = mutableListOf<String>()

        for ((srcTitle, sentence) in allSentences) {
            val lower = sentence.lowercase()
            if (SPECULATION_REGEX.containsMatchIn(lower)) {
                speculation.add("[$srcTitle] $sentence")
            } else {
                verifiedFacts.add("[$srcTitle] $sentence")
            }

            if (FAVOURABLE_KEYWORDS.any { lower.contains(it) }) {
                favourable.add("[$srcTitle] $sentence")
            }
            if (UNFAVOURABLE_KEYWORDS.any { lower.contains(it) }) {
                unfavourable.add("[$srcTitle] $sentence")
            }
        }

        val conflicts = detectSourceConflicts(report)

        val classification = when {
            report.sources.isEmpty() || allSentences.size < 2 ->
                MarketEvidenceClassification.INSUFFICIENT_EVIDENCE
            conflicts.isNotEmpty() || (favourable.isNotEmpty() && unfavourable.isNotEmpty()) ->
                MarketEvidenceClassification.MIXED_OR_UNCERTAIN
            favourable.isNotEmpty() ->
                MarketEvidenceClassification.FAVOURABLE_FACTORS
            unfavourable.isNotEmpty() ->
                MarketEvidenceClassification.UNFAVOURABLE_FACTORS
            else ->
                MarketEvidenceClassification.MIXED_OR_UNCERTAIN
        }

        val extractedWatchlist = (watchlist + extractTickerOrIndexMentions(query + " " + allSentences.joinToString(" ") { it.second }))
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(8)

        return MarketResearchOutcome(
            topic = query,
            classification = classification,
            verifiedFacts = verifiedFacts.take(8),
            speculationOrForwardClaims = speculation.take(6),
            favourableFactors = favourable.take(6),
            unfavourableFactors = unfavourable.take(6),
            sourceConflicts = conflicts,
            watchlistItems = extractedWatchlist,
            sourceUrls = report.sources.map { it.url },
            formattedReport = ""
        )
    }

    private fun detectSourceConflicts(report: WebResearchReport): List<String> {
        if (report.sources.size < 2) return emptyList()
        val perSourceSentiment = report.sources.map { doc ->
            val text = doc.retrievedFacts.joinToString(" ").lowercase()
            val pos = FAVOURABLE_KEYWORDS.count { text.contains(it) }
            val neg = UNFAVOURABLE_KEYWORDS.count { text.contains(it) }
            Triple(doc.title, pos, neg)
        }
        val positives = perSourceSentiment.filter { it.second > it.third }
        val negatives = perSourceSentiment.filter { it.third > it.second }
        if (positives.isEmpty() || negatives.isEmpty()) return emptyList()
        return listOf(
            "Divergent source signals: '${positives.first().first}' highlights positive drivers while '${negatives.first().first}' emphasizes contraction or risk factors."
        )
    }

    private suspend fun synthesizeWithOnlineModel(
        query: String,
        report: WebResearchReport,
        analyzed: MarketResearchOutcome
    ): String? {
        val router = providerRouter ?: return null
        val prompt = buildString {
            appendLine("Summarize this multi-source market & economic research strictly for educational review.")
            appendLine("Research focus: $query")
            appendLine("Required evidence classification: ${analyzed.classification.label}")
            appendLine("Rules:")
            appendLine("1. Separate observed facts from speculation/analyst expectations.")
            appendLine("2. Note conflicting sources if present.")
            appendLine("3. NEVER give buy/sell calls, entry/exit prices, or profit promises.")
            appendLine()
            appendLine(report.toStructuredFactsBlock())
        }
        val req = AiChatRequest(
            systemPrompt = "You are J.A.R.V.I.S. Provide neutral educational financial analysis grounded strictly in the provided public sources. Never issue buy/sell recommendations.",
            messages = listOf(AiChatMessage(role = AiRole.USER, content = prompt)),
            requiredCapabilities = setOf(ModelCapability.CHAT),
            temperature = 0.2,
            maxTokens = 700
        )
        return when (val res = router.routeAndComplete(req) { }) {
            is ProviderRouter.RoutingOutcome.Success ->
                FinancialSafetyGuard.enforceEducationalFraming(res.response.text, isMarketOrChartOutput = false)
            is ProviderRouter.RoutingOutcome.Failure -> null
        }
    }

    private fun buildFormattedReport(
        analyzed: MarketResearchOutcome,
        report: WebResearchReport,
        aiSupplement: String?
    ): String = buildString {
        appendLine("=== COMPREHENSIVE MARKET RESEARCH REPORT ===")
        appendLine("Generated: ${IstTime.formatFull(System.currentTimeMillis())}")
        appendLine("Evidence Classification: ${analyzed.classification.label}")
        if (analyzed.watchlistItems.isNotEmpty()) {
            appendLine("Watchlist Monitored: ${analyzed.watchlistItems.joinToString(", ")}")
        }
        appendLine("Sources Reviewed: ${report.sources.size} public source(s)")
        report.sources.forEachIndexed { idx, s ->
            appendLine("  [${idx + 1}] ${s.title} (${s.url})")
        }
        if (!aiSupplement.isNullOrBlank()) {
            appendLine()
            appendLine("Analytical Synthesis:")
            appendLine(aiSupplement)
        }
        appendLine()
        appendLine("Observed Facts & Events:")
        if (analyzed.verifiedFacts.isEmpty()) {
            appendLine("- Limited factual statements extracted from accessible sources.")
        } else {
            analyzed.verifiedFacts.forEach { appendLine("- $it") }
        }
        if (analyzed.speculationOrForwardClaims.isNotEmpty()) {
            appendLine()
            appendLine("Speculation / Forward-Looking Claims (unverified):")
            analyzed.speculationOrForwardClaims.forEach { appendLine("- $it") }
        }
        if (analyzed.favourableFactors.isNotEmpty()) {
            appendLine()
            appendLine("Favourable Drivers Observed:")
            analyzed.favourableFactors.forEach { appendLine("+ $it") }
        }
        if (analyzed.unfavourableFactors.isNotEmpty()) {
            appendLine()
            appendLine("Unfavourable / Risk Drivers Observed:")
            analyzed.unfavourableFactors.forEach { appendLine("- $it") }
        }
        if (analyzed.sourceConflicts.isNotEmpty()) {
            appendLine()
            appendLine("Conflicting Information Detected:")
            analyzed.sourceConflicts.forEach { appendLine("! $it") }
        }
        if (report.skippedSources.isNotEmpty()) {
            appendLine()
            appendLine("Skipped / Restricted Sources:")
            report.skippedSources.forEach { appendLine("- ${it.url}: ${it.reason}") }
        }
    }.trim()

    companion object {
        private val SPECULATION_REGEX = Regex(
            """\b(may|might|could|expected to|projected|rumour|rumor|forecast|likely|speculat|target price|predict)\b"""
        )
        private val FAVOURABLE_KEYWORDS = listOf(
            "growth", "expansion", "beat estimates", "surplus", "rate cut", "inflow",
            "rally", "cooling inflation", "strong earnings", "recovery", "record revenue", "upgrades"
        )
        private val UNFAVOURABLE_KEYWORDS = listOf(
            "contraction", "recession", "rate hike", "outflow", "miss", "downgrade",
            "inflation spike", "deficit", "decline", "slump", "slowdown", "default", "volatility"
        )
        private val WATCHLIST_MATCHES = Regex("""\b(NIFTY|SENSEX|BANKNIFTY|GOLD|CRUDE|USDINR|BTC|NASDAQ|SPX)\b""")

        private fun extractTickerOrIndexMentions(text: String): List<String> =
            WATCHLIST_MATCHES.findAll(text.uppercase()).map { it.value }.distinct().toList()
    }
}
