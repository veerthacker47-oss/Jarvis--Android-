package com.jarvis.assistant.knowledge

import com.jarvis.assistant.automation.DeviceSecurityGuard
import com.jarvis.assistant.automation.ScreenObservationEvent
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.CrossAppResearchGroup
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.time.IstTime
import java.security.MessageDigest
import java.util.UUID

data class SubstanceEvaluation(
    val worthy: Boolean,
    val confidenceScore: Float,
    val cleanTitle: String,
    val summary: String,
    val topic: String,
    val rejectionReason: String? = null
)

/**
 * Evaluates passive observations from authorized foreground apps and active autonomous tasks,
 * saves substantive findings automatically without repeated user prompts, deduplicates them,
 * and links related items across Chrome, Instagram Reels, WhatsApp, Docs, and web reports.
 */
class AutomaticKnowledgeCaptureEngine(
    private val repository: AssistantPersistenceRepository
) {

    suspend fun captureFromScreenObservation(
        event: ScreenObservationEvent,
        linkedTaskId: String? = null,
        linkedTaskTitle: String? = null,
        alsoSyncToNotes: Boolean = false
    ): CapturedKnowledgeItem? {
        val evaluation = evaluateScreenObservation(event)
        if (!evaluation.worthy) return null

        val sourceType = classifySourceTypeForPackage(event.packageName)
        val sourceApp = friendlyAppName(event.packageName)
        val primaryUrl = event.detectedUrls.firstOrNull().orEmpty()

        return captureStructuredFinding(
            title = evaluation.cleanTitle,
            summary = evaluation.summary,
            topic = evaluation.topic,
            sourceType = sourceType,
            sourceApp = sourceApp,
            sourceUrl = primaryUrl,
            observedAtMs = event.observedAtMs,
            linkedTaskId = linkedTaskId,
            linkedTaskTitle = linkedTaskTitle,
            verificationStatus = VerificationStatus.SCREEN_OBSERVED,
            confidenceScore = evaluation.confidenceScore,
            alsoSyncToNotes = alsoSyncToNotes
        )
    }

    suspend fun captureStructuredFinding(
        title: String,
        summary: String,
        topic: String,
        sourceType: KnowledgeSourceType,
        sourceApp: String,
        sourceUrl: String = "",
        observedAtMs: Long = System.currentTimeMillis(),
        linkedTaskId: String? = null,
        linkedTaskTitle: String? = null,
        verificationStatus: VerificationStatus = VerificationStatus.VERIFIED_SOURCE,
        confidenceScore: Float = 0.8f,
        evidenceClassification: String = "",
        alsoSyncToNotes: Boolean = false
    ): CapturedKnowledgeItem? {
        val cleanSummary = DeviceSecurityGuard.redactSensitiveText(SecretRedactor.redact(summary.trim()))
        if (cleanSummary.length < 30) return null
        if (DeviceSecurityGuard.containsRestrictedAuthOrChallenge(cleanSummary) != null) return null

        val item = CapturedKnowledgeItem(
            id = UUID.randomUUID().toString(),
            title = DeviceSecurityGuard.redactSensitiveText(title.trim()).ifBlank { topic.ifBlank { "Captured Finding" } },
            summary = cleanSummary,
            topic = DeviceSecurityGuard.redactSensitiveText(topic.trim()).ifBlank { inferTopicFromText("$title $cleanSummary") },
            sourceType = sourceType,
            sourceApp = sourceApp.trim().ifBlank { "J.A.R.V.I.S." },
            sourceUrl = SecretRedactor.redact(sourceUrl.trim()),
            observedAtMs = observedAtMs,
            linkedTaskId = linkedTaskId,
            linkedTaskTitle = linkedTaskTitle,
            verificationStatus = verificationStatus,
            confidenceScore = confidenceScore.coerceIn(0.1f, 1.0f),
            evidenceClassification = evidenceClassification
        )

        val saved = repository.upsertCapturedKnowledge(item, alsoSyncToNotes = alsoSyncToNotes)
        linkRelatedCrossAppKnowledge(saved)
        return repository.findCapturedKnowledgeById(saved.id) ?: saved
    }

    /**
     * Finds items captured across different apps or source types sharing >= 2 domain concept tokens
     * (or an identical non-generic topic), links them via crossAppGroupId, promotes corroborated
     * status cleanly, and synthesizes a unified cross-app note.
     */
    suspend fun linkRelatedCrossAppKnowledge(anchor: CapturedKnowledgeItem): CrossAppResearchGroup? {
        val all = repository.loadCapturedKnowledge(limit = 300)
        if (all.size < 2) return null

        val anchorConcepts = extractConceptTokens("${anchor.topic} ${anchor.title} ${anchor.summary}")
        val matching = mutableListOf(anchor)

        for (candidate in all) {
            if (candidate.id == anchor.id) continue
            val sameTopic = !anchor.topic.equals("General", ignoreCase = true) &&
                anchor.topic.equals(candidate.topic, ignoreCase = true)
            val candidateConcepts = extractConceptTokens("${candidate.topic} ${candidate.title} ${candidate.summary}")
            val overlapCount = anchorConcepts.intersect(candidateConcepts).size
            if (overlapCount >= 2 || (sameTopic && overlapCount >= 1)) {
                matching.add(candidate)
            }
        }

        val distinctApps = matching.map { it.sourceApp }.toSet()
        val distinctSourceTypes = matching.map { it.sourceType }.toSet()
        if (distinctApps.size < 2 && distinctSourceTypes.size < 2) {
            return null
        }

        val groupId = matching.firstNotNullOfOrNull { it.crossAppGroupId }
            ?: "xapp-${stableShortHash((anchor.topic + "|" + anchorConcepts.sorted().take(4).joinToString(",")))}"
        val groupTopic = anchor.topic.takeIf { !it.equals("General", ignoreCase = true) }
            ?: matching.firstOrNull { !it.topic.equals("General", ignoreCase = true) }?.topic
            ?: anchor.title.take(48)

        val updatedItems = matching.map { item ->
            val updated = item.copy(
                crossAppGroupId = groupId,
                verificationStatus = VerificationStatus.MIXED_SOURCES,
                updatedAtMs = System.currentTimeMillis()
            )
            repository.upsertCapturedKnowledge(updated, alsoSyncToNotes = false)
        }

        val distinctSourcesLabel = updatedItems.map { "${it.sourceApp} (${it.sourceType.label})" }.distinct().joinToString(", ")
        val synthesizedSummary = buildString {
            appendLine("Cross-App Research Link — Topic: $groupTopic")
            appendLine("Sources linked (${distinctApps.size} apps): $distinctSourcesLabel")
            appendLine("Last corroborated: ${IstTime.formatShort(System.currentTimeMillis())}")
            appendLine()
            updatedItems.sortedByDescending { it.observedAtMs }.take(5).forEachIndexed { idx, entry ->
                appendLine("${idx + 1}. [${entry.sourceApp}] ${entry.title}")
                appendLine("   ${entry.summary.replace("\n", " ").take(200)}")
                if (entry.sourceUrl.isNotBlank()) {
                    appendLine("   Link: ${entry.sourceUrl}")
                }
            }
        }.trim()

        repository.saveNote(
            existingId = "xapp-note-$groupId",
            title = "Cross-App Synthesis: $groupTopic",
            body = synthesizedSummary
        )

        return CrossAppResearchGroup(
            groupId = groupId,
            topic = groupTopic,
            items = updatedItems,
            distinctApps = distinctApps,
            combinedSummary = synthesizedSummary,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    fun buildCrossAppGroups(items: List<CapturedKnowledgeItem>): List<CrossAppResearchGroup> {
        return items
            .filter { !it.crossAppGroupId.isNullOrBlank() }
            .groupBy { it.crossAppGroupId!! }
            .mapNotNull { (groupId, groupItems) ->
                val apps = groupItems.map { it.sourceApp }.toSet()
                if (groupItems.size < 2) return@mapNotNull null
                val topic = groupItems.firstOrNull { !it.topic.equals("General", ignoreCase = true) }?.topic
                    ?: groupItems.first().title.take(40)
                val summary = groupItems.sortedByDescending { it.observedAtMs }.joinToString("\n") { entry ->
                    "• [${entry.sourceApp}] ${entry.title}: ${entry.summary.take(140)}"
                }
                CrossAppResearchGroup(
                    groupId = groupId,
                    topic = topic,
                    items = groupItems.sortedByDescending { it.observedAtMs },
                    distinctApps = apps,
                    combinedSummary = summary,
                    updatedAtMs = groupItems.maxOf { it.updatedAtMs }
                )
            }
            .sortedByDescending { it.updatedAtMs }
    }

    companion object {
        private val UI_CHROME_NOISE = setOf(
            "home", "search", "profile", "likes", "comments", "share", "send", "follow", "following",
            "subscribe", "menu", "settings", "back", "next", "previous", "skip", "cancel", "close",
            "refresh", "reload", "downloads", "bookmarks", "history", "tabs", "incognito", "more"
        )

        private val CONCEPT_STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "what", "when", "where", "how", "why",
            "from", "into", "about", "after", "before", "your", "their", "they", "them", "there",
            "here", "have", "has", "had", "will", "would", "could", "should", "been", "being",
            "were", "more", "some", "such", "only", "also", "very", "just", "over", "than", "then",
            "chrome", "instagram", "whatsapp", "screen", "observed", "source", "found", "summary",
            "note", "general", "https", "http", "www", "com"
        )

        fun evaluateScreenObservation(event: ScreenObservationEvent): SubstanceEvaluation {
            val combined = buildString {
                if (event.headings.isNotEmpty()) appendLine(event.headings.joinToString(" | "))
                append(event.readableText)
            }.trim()

            DeviceSecurityGuard.containsRestrictedAuthOrChallenge(combined)?.let { reason ->
                return SubstanceEvaluation(false, 0f, "", "", "General", "Protected auth screen ($reason)")
            }

            val cleanLines = combined
                .lineSequence()
                .map { DeviceSecurityGuard.redactSensitiveText(it.trim()) }
                .filter { line ->
                    val lower = line.lowercase()
                    line.length >= 16 && lower !in UI_CHROME_NOISE && !line.startsWith("http", ignoreCase = true)
                }
                .distinct()
                .toList()

            val joinedBody = cleanLines.joinToString("\n").take(1_200)
            val meaningfulTokens = extractConceptTokens(joinedBody)
            if (joinedBody.length < 55 || meaningfulTokens.size < 4) {
                return SubstanceEvaluation(false, 0.2f, "", "", "General", "Insufficient substantive text on screen")
            }

            val title = event.headings.firstOrNull { it.length in 6..120 }
                ?: cleanLines.firstOrNull()?.take(90)
                ?: "Observed ${friendlyAppName(event.packageName)} Content"
            val topic = inferTopicFromText("$title $joinedBody")
            val confidence = (0.45f + (meaningfulTokens.size.coerceAtMost(12) * 0.03f) +
                (if (event.detectedUrls.isNotEmpty()) 0.1f else 0f)).coerceIn(0.45f, 0.92f)

            return SubstanceEvaluation(
                worthy = true,
                confidenceScore = confidence,
                cleanTitle = title,
                summary = joinedBody.take(750),
                topic = topic
            )
        }

        fun extractConceptTokens(text: String): Set<String> {
            return text.lowercase()
                .replace(Regex("""https?://\S+"""), " ")
                .split(Regex("[^a-z0-9]+"))
                .filter { token ->
                    token.length >= 4 &&
                        token !in CONCEPT_STOP_WORDS &&
                        token !in UI_CHROME_NOISE &&
                        !token.all { it.isDigit() }
                }
                .toSet()
        }

        fun inferTopicFromText(text: String): String {
            val lower = text.lowercase()
            return when {
                lower.containsAny("nifty", "sensex", "stock", "equity", "market", "gdp", "inflation", "rbi", "fed", "earnings", "tradingview") ->
                    "Market & Finance"
                lower.containsAny("homework", "tuition", "exam", "assignment", "study", "lecture", "syllabus", "notes") ->
                    "Study & Classes"
                lower.containsAny("kotlin", "compose", "android", "ai", "llm", "gemini", "python", "algorithm", "software") ->
                    "Tech & AI"
                else -> {
                    val topTokens = extractConceptTokens(text).take(2)
                    if (topTokens.isEmpty()) "General"
                    else topTokens.joinToString(" & ") { t -> t.replaceFirstChar { it.uppercase() } }
                }
            }
        }

        fun classifySourceTypeForPackage(packageName: String): KnowledgeSourceType = when {
            packageName.contains("instagram", ignoreCase = true) -> KnowledgeSourceType.INSTAGRAM_REEL
            packageName.contains("whatsapp", ignoreCase = true) -> KnowledgeSourceType.WHATSAPP_NOTIFICATION
            packageName.contains("tradingview", ignoreCase = true) -> KnowledgeSourceType.CHART_OBSERVATION
            packageName.contains("chrome", ignoreCase = true) ||
                packageName.contains("sbrowser", ignoreCase = true) ||
                packageName.contains("firefox", ignoreCase = true) -> KnowledgeSourceType.CHROME_SCREEN
            else -> KnowledgeSourceType.WEB_ARTICLE
        }

        fun friendlyAppName(packageName: String): String = when (packageName) {
            "com.android.chrome" -> "Google Chrome"
            "com.sec.android.app.sbrowser" -> "Samsung Internet"
            "org.mozilla.firefox" -> "Firefox"
            "com.whatsapp", "com.whatsapp.w4b" -> "WhatsApp"
            "com.instagram.android" -> "Instagram"
            "com.tradingview.tradingviewapp" -> "TradingView"
            "com.google.android.apps.docs" -> "Google Docs"
            else -> packageName.substringAfterLast(".").replaceFirstChar { it.uppercase() }.ifBlank { "Android App" }
        }

        private fun String.containsAny(vararg needles: String): Boolean = needles.any { this.contains(it) }

        private fun stableShortHash(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toLowerCaseSafe().toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(10)
        }

        private fun String.toLowerCaseSafe(): String = this.lowercase()
    }
}
