package com.jarvis.assistant.automation

import android.content.Context
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.domain.model.WhatsAppActionLogEntry
import com.jarvis.assistant.domain.model.WhatsAppActionOutcomeStatus
import com.jarvis.assistant.domain.model.WhatsAppWatchRule
import com.jarvis.assistant.time.IstTime
import java.util.Collections

/**
 * Monitors permitted WhatsApp notifications cleanly:
 * - Classifies important messages (e.g., tuition/homework/study follow-ups or user-configured watch rules).
 * - Captures structured follow-up notes automatically in Knowledge + Notes.
 * - Drafts replies and executes OS RemoteInput auto-reply ONLY when an enabled rule explicitly
 *   has autoSendApproved == true, active RemoteInput is exposed, and no OTP/security risk is present.
 * - Records every handled event and outcome transparently in WhatsAppActionLogEntry.
 */
class WhatsAppAwarenessEngine(
    private val context: Context? = null,
    private val repository: AssistantPersistenceRepository,
    private val directReplySender: ((notificationKey: String, replyText: String) -> Result<String>)? = null,
    private val notifier: ((sender: String, body: String, autoReplied: Boolean) -> Unit)? = null
) {
    private val processedKeys: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    suspend fun processNotification(
        item: CapturedNotificationItem,
        ownPackageName: String = "com.jarvis.assistant"
    ): WhatsAppActionLogEntry? {
        if (item.packageName !in WHATSAPP_PACKAGES || item.packageName == ownPackageName) {
            return null
        }

        val fingerprint = "${item.key}|${item.postedAtMs}|${item.text.hashCode()}"
        if (!processedKeys.add(fingerprint)) {
            return null
        }

        val sender = item.senderName.ifBlank { item.title }.ifBlank { "WhatsApp Contact" }
        val preview = DeviceSecurityGuard.redactSensitiveText(item.text).take(260)
        val conversationContext = item.conversationTitle.ifBlank { item.title }

        if (item.sensitiveRedacted || DeviceSecurityGuard.containsRestrictedAuthOrChallenge(item.text) != null) {
            val blocked = WhatsAppActionLogEntry(
                senderOrGroup = sender,
                messagePreview = preview,
                outcomeStatus = WhatsAppActionOutcomeStatus.BLOCKED_POLICY,
                outcomeNote = "Sensitive OTP/code/credential detected; auto-reply blocked and message redacted.",
                observedAtMs = item.postedAtMs
            )
            repository.recordWhatsAppActionLog(blocked)
            return blocked
        }

        val rules = repository.loadWhatsAppWatchRules().filter { it.enabled }
        val matchedRule = findMatchingRule(rules, sender, conversationContext, item.text)
        val isAcademicOrUrgent = containsImportantStudyOrFollowUpSignal("$conversationContext ${item.text}")

        if (matchedRule == null && !isAcademicOrUrgent) {
            return null
        }

        val replyDraft = buildReplyDraft(matchedRule, sender, item.text)

        val shouldCaptureNote = matchedRule?.captureNotesAutomatically ?: isAcademicOrUrgent
        if (shouldCaptureNote) {
            val noteTitle = "WhatsApp Follow-up: $conversationContext"
            val noteBody = buildString {
                appendLine("From: $sender (${IstTime.formatShort(item.postedAtMs)})")
                if (matchedRule != null) {
                    appendLine("Matched Rule: ${matchedRule.name}")
                }
                appendLine("Message: $preview")
                if (replyDraft.isNotBlank()) {
                    appendLine("Suggested/Sent Reply: $replyDraft")
                }
            }.trim()

            repository.upsertCapturedKnowledge(
                item = com.jarvis.assistant.domain.model.CapturedKnowledgeItem(
                    title = noteTitle,
                    summary = noteBody,
                    topic = if (isAcademicOrUrgent) "Study & Classes" else (matchedRule?.name ?: "WhatsApp Follow-up"),
                    sourceType = KnowledgeSourceType.WHATSAPP_NOTIFICATION,
                    sourceApp = if (item.packageName == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp",
                    observedAtMs = item.postedAtMs,
                    verificationStatus = VerificationStatus.SCREEN_OBSERVED,
                    confidenceScore = 0.85f
                ),
                alsoSyncToNotes = true
            )
        }

        val entry: WhatsAppActionLogEntry = when {
            matchedRule != null && matchedRule.autoSendApproved && replyDraft.isNotBlank() -> {
                if (!item.hasDirectReplyAction) {
                    WhatsAppActionLogEntry(
                        senderOrGroup = sender,
                        messagePreview = preview,
                        matchedRuleId = matchedRule.id,
                        matchedRuleName = matchedRule.name,
                        draftedReply = replyDraft,
                        outcomeStatus = WhatsAppActionOutcomeStatus.DRAFT_PREPARED,
                        outcomeNote = "Auto-send rule matched, but WhatsApp notification did not expose RemoteInput direct-reply; draft saved.",
                        observedAtMs = item.postedAtMs
                    )
                } else {
                    val sendRes = sendReply(item.key, replyDraft)
                    sendRes.fold(
                        onSuccess = { msg ->
                            WhatsAppActionLogEntry(
                                senderOrGroup = sender,
                                messagePreview = preview,
                                matchedRuleId = matchedRule.id,
                                matchedRuleName = matchedRule.name,
                                draftedReply = replyDraft,
                                outcomeStatus = WhatsAppActionOutcomeStatus.AUTO_SENT,
                                outcomeNote = msg,
                                observedAtMs = item.postedAtMs
                            )
                        },
                        onFailure = { err ->
                            WhatsAppActionLogEntry(
                                senderOrGroup = sender,
                                messagePreview = preview,
                                matchedRuleId = matchedRule.id,
                                matchedRuleName = matchedRule.name,
                                draftedReply = replyDraft,
                                outcomeStatus = WhatsAppActionOutcomeStatus.DRAFT_PREPARED,
                                outcomeNote = "Auto-reply could not dispatch (${err.message ?: "unavailable"}); draft preserved.",
                                observedAtMs = item.postedAtMs
                            )
                        }
                    )
                }
            }
            replyDraft.isNotBlank() -> {
                WhatsAppActionLogEntry(
                    senderOrGroup = sender,
                    messagePreview = preview,
                    matchedRuleId = matchedRule?.id,
                    matchedRuleName = matchedRule?.name,
                    draftedReply = replyDraft,
                    outcomeStatus = WhatsAppActionOutcomeStatus.DRAFT_PREPARED,
                    outcomeNote = if (matchedRule != null) {
                        "Rule '${matchedRule.name}' requires manual confirmation (auto-send disabled); note & draft saved."
                    } else {
                        "Important study/follow-up message detected; note captured & draft reply prepared."
                    },
                    observedAtMs = item.postedAtMs
                )
            }
            else -> {
                WhatsAppActionLogEntry(
                    senderOrGroup = sender,
                    messagePreview = preview,
                    matchedRuleId = matchedRule?.id,
                    matchedRuleName = matchedRule?.name,
                    outcomeStatus = WhatsAppActionOutcomeStatus.NOTE_CAPTURED,
                    outcomeNote = "Follow-up note saved from permitted WhatsApp notification.",
                    observedAtMs = item.postedAtMs
                )
            }
        }

        repository.recordWhatsAppActionLog(entry)
        notifier?.invoke(
            sender,
            entry.outcomeNote,
            entry.outcomeStatus == WhatsAppActionOutcomeStatus.AUTO_SENT
        )
        return entry
    }

    private fun sendReply(notificationKey: String, replyText: String): Result<String> {
        directReplySender?.let { return it(notificationKey, replyText) }
        val ctx = context ?: return Result.failure(IllegalStateException("Android Context unavailable for RemoteInput."))
        return NotificationReplyRegistry.sendDirectReply(ctx, notificationKey, replyText)
    }

    private fun findMatchingRule(
        rules: List<WhatsAppWatchRule>,
        sender: String,
        conversationTitle: String,
        body: String
    ): WhatsAppWatchRule? {
        val hay = "$sender $conversationTitle $body".lowercase()
        return rules.firstOrNull { rule ->
            val contactMatch = rule.contactOrGroupFilter.isBlank() ||
                sender.contains(rule.contactOrGroupFilter, ignoreCase = true) ||
                conversationTitle.contains(rule.contactOrGroupFilter, ignoreCase = true)
            val keywordMatch = rule.topicKeywords.isEmpty() ||
                rule.topicKeywords.any { kw -> kw.isNotBlank() && hay.contains(kw.trim().lowercase()) }
            contactMatch && keywordMatch
        }
    }

    private fun buildReplyDraft(
        rule: WhatsAppWatchRule?,
        sender: String,
        body: String
    ): String {
        if (rule != null && rule.replyTemplate.isNotBlank()) {
            return rule.replyTemplate
                .replace("{sender}", sender)
                .replace("{time}", IstTime.formatClock(System.currentTimeMillis()))
        }
        val lower = body.lowercase()
        return when {
            lower.contains("homework") || lower.contains("assignment") ->
                "Noted, thank you! I have saved the homework details and will complete it on time."
            lower.contains("tuition") || lower.contains("class") ->
                "Received, thank you for the class update."
            else -> ""
        }
    }

    companion object {
        val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

        private val IMPORTANT_STUDY_KEYWORDS = listOf(
            "homework", "assignment", "tuition", "class", "syllabus",
            "exam", "test tomorrow", "notes", "submit", "deadline", "lecture"
        )

        fun containsImportantStudyOrFollowUpSignal(text: String): Boolean {
            val lower = text.lowercase()
            return IMPORTANT_STUDY_KEYWORDS.any { lower.contains(it) }
        }
    }
}
