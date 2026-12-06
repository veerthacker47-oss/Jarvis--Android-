package com.jarvis.assistant.domain.model

import java.util.UUID

enum class KnowledgeSourceType(val label: String) {
    WEB_ARTICLE("Web Article"),
    CHROME_SCREEN("Browser Screen"),
    WHATSAPP_NOTIFICATION("WhatsApp"),
    INSTAGRAM_REEL("Instagram Reel"),
    MARKET_REPORT("Market Report"),
    CHART_OBSERVATION("Chart Observation"),
    CROSS_APP_SYNTHESIS("Cross-App Synthesis"),
    AGENT_NOTE("Agent Note")
}

enum class VerificationStatus(val label: String) {
    VERIFIED_SOURCE("Verified Public Source"),
    SCREEN_OBSERVED("Screen Observed"),
    MIXED_SOURCES("Cross-App Corroborated"),
    UNVERIFIED_DRAFT("Needs Review")
}

enum class MarketEvidenceClassification(val label: String) {
    FAVOURABLE_FACTORS("Favourable factors observed"),
    UNFAVOURABLE_FACTORS("Unfavourable factors observed"),
    MIXED_OR_UNCERTAIN("Mixed or uncertain"),
    INSUFFICIENT_EVIDENCE("Insufficient evidence")
}

data class CapturedKnowledgeItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val summary: String,
    val topic: String,
    val sourceType: KnowledgeSourceType,
    val sourceApp: String,
    val sourceUrl: String = "",
    val observedAtMs: Long = System.currentTimeMillis(),
    val linkedTaskId: String? = null,
    val linkedTaskTitle: String? = null,
    val verificationStatus: VerificationStatus = VerificationStatus.VERIFIED_SOURCE,
    val confidenceScore: Float = 0.8f,
    val contentHash: String = "",
    val crossAppGroupId: String? = null,
    val evidenceClassification: String = "",
    val updatedAtMs: Long = observedAtMs
)

data class CrossAppResearchGroup(
    val groupId: String,
    val topic: String,
    val items: List<CapturedKnowledgeItem>,
    val distinctApps: Set<String>,
    val combinedSummary: String,
    val updatedAtMs: Long
)

data class WhatsAppWatchRule(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val contactOrGroupFilter: String = "",
    val topicKeywords: List<String> = emptyList(),
    val replyTemplate: String,
    val autoSendApproved: Boolean = false,
    val captureNotesAutomatically: Boolean = true,
    val enabled: Boolean = true,
    val updatedAtMs: Long = System.currentTimeMillis()
)

enum class WhatsAppActionOutcomeStatus(val label: String) {
    AUTO_SENT("Auto-replied"),
    DRAFT_PREPARED("Draft saved (approval required)"),
    NOTE_CAPTURED("Captured follow-up note"),
    BLOCKED_POLICY("Blocked by privacy/policy"),
    SKIPPED_IRRELEVANT("Ignored non-matching notification")
}

data class WhatsAppActionLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val senderOrGroup: String,
    val messagePreview: String,
    val matchedRuleId: String? = null,
    val matchedRuleName: String? = null,
    val draftedReply: String = "",
    val outcomeStatus: WhatsAppActionOutcomeStatus,
    val outcomeNote: String,
    val observedAtMs: Long = System.currentTimeMillis()
)

data class InstagramReelFinding(
    val reelIndex: Int,
    val titleOrHook: String,
    val captionText: String,
    val subtitleOrOnScreenText: String,
    val sourceUrl: String,
    val topic: String,
    val educationalSubstanceScore: Float,
    val factsVsOpinionNote: String,
    val isPromotionalOrFluff: Boolean,
    val savedKnowledgeId: String? = null,
    val observedAtMs: Long = System.currentTimeMillis()
)

data class InstagramReelsResearchSessionResult(
    val topic: String,
    val maxReelsLimit: Int,
    val maxDurationMinutes: Int,
    val reelsInspected: Int,
    val educationalSavedCount: Int,
    val skippedFluffCount: Int,
    val findings: List<InstagramReelFinding>,
    val limitations: List<String>,
    val completedCleanly: Boolean
)
