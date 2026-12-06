package com.jarvis.assistant.research

import com.jarvis.assistant.automation.ContinuousAwarenessPolicy
import com.jarvis.assistant.automation.DeviceSecurityGuard
import com.jarvis.assistant.automation.PlatformAutomationOps
import com.jarvis.assistant.domain.model.InstagramReelFinding
import com.jarvis.assistant.domain.model.InstagramReelsResearchSessionResult
import com.jarvis.assistant.domain.model.KnowledgeSourceType
import com.jarvis.assistant.domain.model.VerificationStatus
import com.jarvis.assistant.knowledge.AutomaticKnowledgeCaptureEngine
import kotlinx.coroutines.delay

/**
 * Conducts bounded, educational Instagram Reels research within explicitly user-authorized
 * com.instagram.android limits: expands captions, inspects accessible text/OCR captions,
 * filters promotional fluff/buzzwords, distinguishes facts vs creator opinion, and reports
 * any OS/platform restrictions honestly.
 */
class InstagramReelsResearchEngine(
    private val automationOps: PlatformAutomationOps,
    private val awarenessPolicy: ContinuousAwarenessPolicy,
    private val knowledgeEngine: AutomaticKnowledgeCaptureEngine? = null
) {

    suspend fun inspectAssignedReelsTopic(
        topic: String,
        ownPackageName: String = "com.jarvis.assistant",
        linkedTaskId: String? = null,
        linkedTaskTitle: String? = null,
        nowProvider: () -> Long = { System.currentTimeMillis() },
        stepDelayMs: Long = 350L
    ): InstagramReelsResearchSessionResult {
        val maxReels = awarenessPolicy.maxReelsPerSession()
        val maxMinutes = awarenessPolicy.maxReelDurationMinutes()
        val deadlineMs = nowProvider() + (maxMinutes * 60_000L)
        val limitations = mutableListOf<String>()

        if (!automationOps.isPackageInstalled(INSTAGRAM_PACKAGE)) {
            return InstagramReelsResearchSessionResult(
                topic = topic,
                maxReelsLimit = maxReels,
                maxDurationMinutes = maxMinutes,
                reelsInspected = 0,
                educationalSavedCount = 0,
                skippedFluffCount = 0,
                findings = emptyList(),
                limitations = listOf("Instagram (com.instagram.android) is not installed on this device."),
                completedCleanly = false
            )
        }

        if (!awarenessPolicy.isAwarenessEnabled() ||
            !awarenessPolicy.isPackageAuthorized(INSTAGRAM_PACKAGE, ownPackageName)
        ) {
            return InstagramReelsResearchSessionResult(
                topic = topic,
                maxReelsLimit = maxReels,
                maxDurationMinutes = maxMinutes,
                reelsInspected = 0,
                educationalSavedCount = 0,
                skippedFluffCount = 0,
                findings = emptyList(),
                limitations = listOf("Continuous Awareness for Instagram is disabled by user policy. Authorize com.instagram.android in Permissions first."),
                completedCleanly = false
            )
        }

        if (!automationOps.isAccessibilityConnected()) {
            return InstagramReelsResearchSessionResult(
                topic = topic,
                maxReelsLimit = maxReels,
                maxDurationMinutes = maxMinutes,
                reelsInspected = 0,
                educationalSavedCount = 0,
                skippedFluffCount = 0,
                findings = emptyList(),
                limitations = listOf("Accessibility Service is disabled; cannot inspect Instagram Reels captions or scroll feed."),
                completedCleanly = false
            )
        }

        val currentBeforeLaunch = automationOps.inspectScreen().verifiedSnapshot
        if (currentBeforeLaunch?.packageName != INSTAGRAM_PACKAGE) {
            val launchResult = automationOps.launchAppPackage(INSTAGRAM_PACKAGE)
            if (launchResult.isFailure) {
                return InstagramReelsResearchSessionResult(
                    topic = topic,
                    maxReelsLimit = maxReels,
                    maxDurationMinutes = maxMinutes,
                    reelsInspected = 0,
                    educationalSavedCount = 0,
                    skippedFluffCount = 0,
                    findings = emptyList(),
                    limitations = listOf("Failed to open Instagram: ${launchResult.exceptionOrNull()?.message ?: "unavailable"}"),
                    completedCleanly = false
                )
            }
            if (stepDelayMs > 0) delay(stepDelayMs)
        }

        val findings = mutableListOf<InstagramReelFinding>()
        var savedCount = 0
        var skippedFluff = 0
        var blocked = false
        val seenFingerprints = mutableSetOf<String>()

        for (index in 1..maxReels) {
            if (nowProvider() >= deadlineMs) {
                limitations.add("Stopped safely after reaching max session duration cap ($maxMinutes min).")
                break
            }

            // Expand collapsed captions ("more" / "...more" / "Show more") before reading
            val snapBeforeExpand = automationOps.inspectScreen().verifiedSnapshot
            if (snapBeforeExpand == null) {
                limitations.add("Instagram window unavailable at Reel #$index.")
                blocked = true
                break
            }
            if (snapBeforeExpand.packageName != INSTAGRAM_PACKAGE) {
                limitations.add("Left Instagram window (active: ${snapBeforeExpand.packageName}); halted Reels inspection.")
                blocked = true
                break
            }
            val authReason = DeviceSecurityGuard.containsRestrictedAuthOrChallenge(snapBeforeExpand.toCompactSummary())
            if (authReason != null) {
                limitations.add("Instagram requested authentication or challenge ($authReason); refusing to bypass.")
                blocked = true
                break
            }

            if (snapBeforeExpand.extractExpandableControls().isNotEmpty()) {
                automationOps.expandContent("more")
                if (stepDelayMs > 0) delay(stepDelayMs)
            }

            val screenUnderstanding = automationOps.understandScreen(
                includeOcr = true,
                imageUri = null,
                explainPrompt = null
            )
            if (!screenUnderstanding.success) {
                limitations.addAll(screenUnderstanding.limitations.ifEmpty {
                    listOf("Instagram restricted caption/screen reading at Reel #$index.")
                })
                blocked = true
                break
            }

            val latestTree = automationOps.inspectScreen().verifiedSnapshot
            val treeBody = latestTree?.extractReadableBodyText().orEmpty()
            val ocrBody = screenUnderstanding.extractedText
            val url = (screenUnderstanding.detectedUrls + latestTree?.extractDetectedUrls().orEmpty())
                .firstOrNull { it.contains("instagram.com", ignoreCase = true) }
                ?: "instagram://reel/$index"
            val hook = screenUnderstanding.headings.firstOrNull()
                ?: treeBody.lineSequence().firstOrNull { it.length in 10..100 }
                ?: "Instagram Reel #$index ($topic)"

            val fingerprint = "${hook.lowercase()}|${treeBody.take(120).lowercase().hashCode()}"
            if (!seenFingerprints.add(fingerprint)) {
                limitations.add("Feed appears unchanged or looped after Reel #$index; stopped bounded scrolling.")
                break
            }

            val evaluated = evaluateReelContent(
                reelIndex = index,
                titleOrHook = hook,
                captionText = treeBody,
                subtitleOrOcrText = ocrBody,
                sourceUrl = url,
                topic = topic,
                observedAtMs = nowProvider()
            )

            var savedId: String? = null
            if (!evaluated.isPromotionalOrFluff && evaluated.educationalSubstanceScore >= MIN_EDUCATIONAL_SCORE) {
                val captured = knowledgeEngine?.captureStructuredFinding(
                    title = evaluated.titleOrHook,
                    summary = buildString {
                        appendLine("Topic: $topic")
                        appendLine("Educational Score: ${(evaluated.educationalSubstanceScore * 100).toInt()}%")
                        appendLine("Facts vs Opinion: ${evaluated.factsVsOpinionNote}")
                        appendLine()
                        append(evaluated.captionText.take(600))
                        if (evaluated.subtitleOrOnScreenText.isNotBlank()) {
                            appendLine()
                            appendLine("Subtitles/OCR: ${evaluated.subtitleOrOnScreenText.take(350)}")
                        }
                    }.trim(),
                    topic = topic,
                    sourceType = KnowledgeSourceType.INSTAGRAM_REEL,
                    sourceApp = "Instagram",
                    sourceUrl = evaluated.sourceUrl,
                    observedAtMs = evaluated.observedAtMs,
                    linkedTaskId = linkedTaskId,
                    linkedTaskTitle = linkedTaskTitle,
                    verificationStatus = VerificationStatus.SCREEN_OBSERVED,
                    confidenceScore = evaluated.educationalSubstanceScore,
                    alsoSyncToNotes = true
                )
                savedId = captured?.id ?: "in-memory-reel-$index"
                savedCount++
            } else {
                skippedFluff++
            }

            findings.add(evaluated.copy(savedKnowledgeId = savedId))

            if (index < maxReels) {
                val scrollOutcome = automationOps.scroll("down")
                if (!scrollOutcome.success) {
                    limitations.add("Unable to advance past Reel #$index: ${scrollOutcome.message}")
                    break
                }
                if (stepDelayMs > 0) delay(stepDelayMs)
            }
        }

        return InstagramReelsResearchSessionResult(
            topic = topic,
            maxReelsLimit = maxReels,
            maxDurationMinutes = maxMinutes,
            reelsInspected = findings.size,
            educationalSavedCount = savedCount,
            skippedFluffCount = skippedFluff,
            findings = findings,
            limitations = limitations.distinct(),
            completedCleanly = !blocked
        )
    }

    companion object {
        const val INSTAGRAM_PACKAGE = "com.instagram.android"
        const val MIN_EDUCATIONAL_SCORE = 0.42f

        private val PROMO_FLUFF_PATTERNS = listOf(
            "link in bio",
            "comment ",
            "dm me",
            "follow for part 2",
            "follow me",
            "100x",
            "guaranteed profit",
            "get rich quick",
            "use code",
            "sponsored",
            "paid partnership"
        )

        private val EDUCATIONAL_INDICATORS = listOf(
            "because", "means", "works by", "example", "formula", "step", "principle",
            "study", "research", "metric", "ratio", "architecture", "algorithm", "reason",
            "difference between", "how to", "explain", "summary", "takeaway", "lesson"
        )

        private val OPINION_MARKERS = listOf(
            "i think", "in my opinion", "best ever", "everyone must", "you should", "insane", "crazy"
        )

        fun evaluateReelContent(
            reelIndex: Int,
            titleOrHook: String,
            captionText: String,
            subtitleOrOcrText: String,
            sourceUrl: String,
            topic: String,
            observedAtMs: Long = System.currentTimeMillis()
        ): InstagramReelFinding {
            val cleanCaption = DeviceSecurityGuard.redactSensitiveText(captionText.trim())
            val cleanOcr = DeviceSecurityGuard.redactSensitiveText(subtitleOrOcrText.trim())
            val combined = "$titleOrHook\n$cleanCaption\n$cleanOcr".trim()
            val lower = combined.lowercase()

            val promoHits = PROMO_FLUFF_PATTERNS.count { lower.contains(it) }
            val eduHits = EDUCATIONAL_INDICATORS.count { lower.contains(it) }
            val opinionHits = OPINION_MARKERS.count { lower.contains(it) }
            val topicTokens = topic.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }
            val topicHits = topicTokens.count { lower.contains(it) }
            val meaningfulWordCount = combined.split(Regex("\\s+")).count { it.length >= 4 }

            var score = 0.25f
            score += (eduHits * 0.12f).coerceAtMost(0.36f)
            score += (topicHits * 0.10f).coerceAtMost(0.25f)
            if (meaningfulWordCount >= 18) score += 0.15f
            if (meaningfulWordCount < 8) score -= 0.20f
            score -= (promoHits * 0.22f)
            score = score.coerceIn(0.05f, 0.95f)

            val isFluff = (promoHits >= 2 && eduHits == 0) ||
                meaningfulWordCount < 6 ||
                score < MIN_EDUCATIONAL_SCORE

            val factsVsOpinion = when {
                isFluff -> "Low educational substance; contains promotional CTA, shallow hook, or sparse text."
                opinionHits > eduHits -> "Mix of factual concepts and creator opinion/commentary; treat claims as creator perspective unless verified."
                else -> "Primarily structured explanatory concepts/steps; verify numeric or technical claims with primary documentation."
            }

            return InstagramReelFinding(
                reelIndex = reelIndex,
                titleOrHook = DeviceSecurityGuard.redactSensitiveText(titleOrHook.trim()).take(100),
                captionText = cleanCaption.take(900),
                subtitleOrOnScreenText = cleanOcr.take(600),
                sourceUrl = sourceUrl,
                topic = topic,
                educationalSubstanceScore = score,
                factsVsOpinionNote = factsVsOpinion,
                isPromotionalOrFluff = isFluff,
                observedAtMs = observedAtMs
            )
        }
    }
}
