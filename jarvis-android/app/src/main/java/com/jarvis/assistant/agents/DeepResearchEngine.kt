package com.jarvis.assistant.agents

import com.jarvis.assistant.domain.model.ResearchActivitySummary
import com.jarvis.assistant.domain.model.SourceCitation
import com.jarvis.assistant.security.SecretRedactor
import java.net.URI

data class DeepResearchResult(
    val structuredContextBlock: String,
    val activitySummary: ResearchActivitySummary,
    val citations: List<SourceCitation>
)

/**
 * Coordinates single-pass Web Search and multi-step Deep Research using real WebResearchEngine
 * searches, query decomposition, conflict detection across sources, and verified source citations.
 * Emits only genuine live events as each step completes.
 */
class DeepResearchEngine(
    private val webResearch: WebResearchEngine
) {

    suspend fun executeResearch(
        topic: String,
        deepMode: Boolean,
        onLiveActivityUpdate: (ResearchActivitySummary) -> Unit = {}
    ): DeepResearchResult {
        val cleanTopic = SecretRedactor.redact(topic.trim())
        val steps = mutableListOf<String>()
        val modeLabel = if (deepMode) "Deep Research" else "Web Search"

        fun emitUpdate(step: String, sourcesCount: Int, finished: Boolean = false) {
            val safeStep = SecretRedactor.redact(step)
            if (safeStep.isNotBlank()) steps.add(safeStep)
            onLiveActivityUpdate(
                ResearchActivitySummary(
                    mode = modeLabel,
                    steps = steps.toList(),
                    sourcesCount = sourcesCount,
                    finished = finished
                )
            )
        }

        val subQueries = if (deepMode) decomposeTopic(cleanTopic) else listOf(cleanTopic)
        emitUpdate(
            step = if (deepMode) {
                "Planned ${subQueries.size} research angle(s): ${subQueries.joinToString(" | ")}"
            } else {
                "Searching live public web sources for: $cleanTopic"
            },
            sourcesCount = 0
        )

        val collectedDocs = linkedMapOf<String, WebSourceDocument>()
        val skippedAll = mutableListOf<SkippedSource>()
        var lastProvider = "DuckDuckGo / Jsoup"

        for ((idx, subQuery) in subQueries.withIndex()) {
            val report = webResearch.researchTopic(
                query = subQuery,
                maxSources = if (deepMode) 3 else 4
            ) { liveEvent ->
                emitUpdate(liveEvent, collectedDocs.size)
            }
            lastProvider = report.searchProviderUsed
            for (src in report.sources) {
                if (!collectedDocs.containsKey(src.url)) {
                    collectedDocs[src.url] = src
                }
            }
            skippedAll.addAll(report.skippedSources)
            emitUpdate(
                step = "Pass ${idx + 1}/${subQueries.size} ($lastProvider): verified ${report.sources.size} source page(s).",
                sourcesCount = collectedDocs.size
            )
        }

        val finalDocs = collectedDocs.values.take(if (deepMode) 6 else 4)
        val citations = finalDocs.map { doc ->
            val host = runCatching { URI(doc.url).host.orEmpty().removePrefix("www.") }.getOrDefault("")
            SourceCitation(
                title = doc.title.take(120),
                url = doc.url,
                publisher = host,
                publishedDate = doc.publishedDate,
                snippet = doc.snippet
            )
        }

        val conflictNote = detectPotentialSourceConflicts(finalDocs)
        if (conflictNote != null) {
            emitUpdate(conflictNote, citations.size)
        }

        val finishedSummary = ResearchActivitySummary(
            mode = modeLabel,
            steps = (steps + "Completed verification across ${citations.size} source(s).").distinct(),
            sourcesCount = citations.size,
            finished = true
        )
        onLiveActivityUpdate(finishedSummary)

        val structuredBlock = buildString {
            appendLine("=== $modeLabel VERIFIED SOURCE BRIEF ($lastProvider) ===")
            if (finalDocs.isEmpty()) {
                appendLine("No accessible public web sources returned readable content for '$cleanTopic'.")
            } else {
                finalDocs.forEachIndexed { idx, doc ->
                    val dateStr = if (doc.publishedDate.isNotBlank()) " • Date: ${doc.publishedDate}" else ""
                    appendLine("[Source ${idx + 1}] ${doc.title}$dateStr")
                    appendLine("URL: ${doc.url}")
                    doc.retrievedFacts.take(5).forEach { fact ->
                        appendLine("  • $fact")
                    }
                    appendLine()
                }
            }
            if (conflictNote != null) {
                appendLine("Cross-source note: $conflictNote")
            }
            if (skippedAll.isNotEmpty()) {
                appendLine("Skipped/Restricted URLs (${skippedAll.size}):")
                skippedAll.distinctBy { it.url }.take(4).forEach { skip ->
                    appendLine("- ${skip.url}: ${skip.reason}")
                }
            }
            appendLine("Instruction: Synthesize findings accurately, mention any conflicting figures or recency differences, use clean headings/tables where helpful, and cite verified source numbers/URLs without fabricating unverified URLs.")
        }.trim()

        return DeepResearchResult(
            structuredContextBlock = structuredBlock,
            activitySummary = finishedSummary,
            citations = citations
        )
    }

    private fun decomposeTopic(topic: String): List<String> {
        val clean = topic.trim()
        if (clean.length < 18) {
            return listOf(clean, "$clean official documentation OR latest updates")
        }
        val lower = clean.lowercase()
        val secondary = when {
            lower.contains("vs") || lower.contains("compare") -> "$clean specifications benchmark comparison"
            lower.contains("price") || lower.contains("cost") || lower.contains("buy") -> "$clean official pricing review 2025 2026"
            lower.contains("why") || lower.contains("how") -> "$clean technical details analysis evidence"
            else -> "$clean recent updates key facts verification"
        }
        return listOf(clean, secondary)
    }

    private fun detectPotentialSourceConflicts(docs: List<WebSourceDocument>): String? {
        if (docs.size < 2) return null
        val datedCount = docs.count { it.publishedDate.isNotBlank() }
        val years = docs.mapNotNull { Regex("""20[12]\d""").find(it.publishedDate)?.value }.distinct()
        return when {
            years.size > 1 -> "Sources span multiple publication years (${years.joinToString(", ")}); highlight latest figures clearly."
            datedCount == 0 -> "Publication dates were unavailable on retrieved pages; verify time-sensitivity carefully."
            else -> null
        }
    }

    companion object {
        private val RESEARCH_TRIGGER_REGEX = Regex(
            """(?i)\b(search online|web search|look up online|google|latest|recent|news|today|2025|2026|current price|compare online|deep research|research online|find sources|fact check|verify online)\b"""
        )
        private val DEEP_RESEARCH_TRIGGER_REGEX = Regex(
            """(?i)\b(deep research|thorough research|multi-source|comprehensive research|investigate deeply|in-depth report|compare all sources)\b"""
        )

        fun shouldTriggerWebSearch(userPrompt: String): Boolean {
            val lower = userPrompt.lowercase()
            if (lower.contains("what's on my screen") || lower.contains("what is on my screen") || lower.contains("read my screen")) {
                return false
            }
            return RESEARCH_TRIGGER_REGEX.containsMatchIn(userPrompt) ||
                Regex("""https?://[^\s]+""").containsMatchIn(userPrompt)
        }

        fun shouldUseDeepMode(userPrompt: String): Boolean =
            DEEP_RESEARCH_TRIGGER_REGEX.containsMatchIn(userPrompt)
    }
}
