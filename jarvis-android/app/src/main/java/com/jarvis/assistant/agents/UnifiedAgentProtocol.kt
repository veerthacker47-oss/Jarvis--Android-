package com.jarvis.assistant.agents

import com.jarvis.assistant.automation.DeviceSecurityGuard
import com.jarvis.assistant.automation.ScreenTreeSnapshot
import com.jarvis.assistant.automation.ScreenUnderstandingResult
import com.jarvis.assistant.automation.UiNodeBounds
import com.jarvis.assistant.automation.UiNodeSnapshot
import com.jarvis.assistant.data.local.AssistantPersistenceRepository
import com.jarvis.assistant.domain.model.SensitiveCategory
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class AgentActionType {
    CLICK_ELEMENT,
    TYPE_TEXT,
    TAP_COORDINATES,
    SWIPE,
    GLOBAL_BACK,
    GLOBAL_HOME,
    OPEN_APP,
    WAIT,
    ASK_CONFIRMATION,
    DONE,
    ERROR
}

@Serializable
data class ActionConstraints(
    val maxWaitMs: Long = 2000L,
    val expectedPackage: String? = null,
    val allowFallbackTap: Boolean = false
)

@Serializable
data class UnifiedAgentAction(
    val taskId: String = "",
    val screenStateVersion: Long = 0L,
    val sequenceNumber: Int = 0,
    val action: AgentActionType,
    val targetElementId: String? = null,
    val targetNodeIndex: Int? = null,
    val targetLabel: String? = null,
    val textPayload: String? = null,
    val x: Float? = null,
    val y: Float? = null,
    val x2: Float? = null,
    val y2: Float? = null,
    val swipeDirection: String? = null,
    val packageNameOrApp: String? = null,
    val waitMs: Long? = null,
    val requiresConfirmation: Boolean = false,
    val confirmationReason: String? = null,
    val reasoningSummary: String = "",
    val constraints: ActionConstraints = ActionConstraints()
) {
    fun actionSignature(screenDigest: String): String {
        val targetPart = when (action) {
            AgentActionType.CLICK_ELEMENT,
            AgentActionType.TYPE_TEXT -> listOfNotNull(
                targetNodeIndex?.toString(),
                targetElementId?.lowercase(),
                targetLabel?.lowercase()?.take(36),
                textPayload?.take(24)
            ).joinToString(":")
            AgentActionType.TAP_COORDINATES -> "${x?.toInt()},${y?.toInt()}"
            AgentActionType.SWIPE -> "${swipeDirection.orEmpty()}:${x?.toInt()},${y?.toInt()}->${x2?.toInt()},${y2?.toInt()}"
            AgentActionType.OPEN_APP -> packageNameOrApp.orEmpty().lowercase()
            else -> ""
        }
        return "$screenDigest|${action.name}|$targetPart"
    }
}

sealed interface ActionParseResult {
    data class Success(val action: UnifiedAgentAction) : ActionParseResult
    data class Failure(val errorMessage: String, val rawSnippet: String) : ActionParseResult
}

/**
 * Strict structured JSON parser for model action proposals.
 * Handles markdown code fences and extracts the single top-level JSON object cleanly.
 */
object ActionParser {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        coerceInputValues = true
    }

    fun parse(rawText: String): ActionParseResult {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            return ActionParseResult.Failure("Model returned an empty action payload.", "")
        }

        val unfenced = stripMarkdownFence(trimmed)
        val jsonCandidate = extractFirstJsonObject(unfenced)
            ?: return ActionParseResult.Failure(
                "Response did not contain a valid JSON object matching UnifiedAgentAction.",
                trimmed.take(220)
            )

        val root = runCatching { json.parseToJsonElement(jsonCandidate).jsonObject }.getOrElse { err ->
            return ActionParseResult.Failure(
                "Malformed JSON in agent action: ${err.message ?: "parse error"}",
                jsonCandidate.take(220)
            )
        }

        val rawAction = root["action"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (rawAction.isEmpty()) {
            return ActionParseResult.Failure("Missing required 'action' field.", jsonCandidate.take(220))
        }

        val actionType = runCatching {
            AgentActionType.valueOf(rawAction.uppercase())
        }.getOrNull() ?: return ActionParseResult.Failure(
            "Unsupported action type '$rawAction'. Must be one of: ${AgentActionType.entries.joinToString()}",
            jsonCandidate.take(220)
        )

        val constraintsObj = (root["constraints"] as? JsonObject)
        val constraints = ActionConstraints(
            maxWaitMs = (constraintsObj?.get("maxWaitMs")?.jsonPrimitive?.longOrNull ?: 2000L).coerceIn(200L, 15_000L),
            expectedPackage = constraintsObj?.get("expectedPackage")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            allowFallbackTap = constraintsObj?.get("allowFallbackTap")?.jsonPrimitive?.booleanOrNull ?: false
        )

        val parsed = UnifiedAgentAction(
            taskId = root["taskId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            screenStateVersion = root["screenStateVersion"]?.jsonPrimitive?.longOrNull ?: 0L,
            sequenceNumber = root["sequenceNumber"]?.jsonPrimitive?.intOrNull ?: 0,
            action = actionType,
            targetElementId = root["targetElementId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            targetNodeIndex = root["targetNodeIndex"]?.jsonPrimitive?.intOrNull,
            targetLabel = root["targetLabel"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            textPayload = root["textPayload"]?.jsonPrimitive?.contentOrNull,
            x = root["x"]?.jsonPrimitive?.floatOrNull,
            y = root["y"]?.jsonPrimitive?.floatOrNull,
            x2 = root["x2"]?.jsonPrimitive?.floatOrNull,
            y2 = root["y2"]?.jsonPrimitive?.floatOrNull,
            swipeDirection = root["swipeDirection"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            packageNameOrApp = root["packageNameOrApp"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            waitMs = root["waitMs"]?.jsonPrimitive?.longOrNull,
            requiresConfirmation = root["requiresConfirmation"]?.jsonPrimitive?.booleanOrNull ?: false,
            confirmationReason = root["confirmationReason"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            reasoningSummary = root["reasoningSummary"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            constraints = constraints
        )

        return ActionParseResult.Success(parsed)
    }

    private fun stripMarkdownFence(text: String): String {
        val fenceRegex = Regex("""(?s)```(?:json)?\s*(.*?)\s*```""")
        val match = fenceRegex.find(text)
        return if (match != null) match.groupValues[1].trim() else text
    }

    private fun extractFirstJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return text.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }
}

data class ActionValidationResult(
    val allowed: Boolean,
    val requiresConfirmation: Boolean = false,
    val confirmationReason: String? = null,
    val hardBlockReason: String? = null,
    val resolvedTargetNode: UiNodeSnapshot? = null,
    val resolvedBounds: UiNodeBounds? = null,
    val targetSensitiveCategory: SensitiveCategory = SensitiveCategory.EXTERNAL_ACTION
)

/**
 * Independent Kotlin action validator & policy enforcer.
 * AI model outputs cannot suppress confirmation gates or bypass device/screen safety constraints.
 */
object ActionValidator {

    private val sendActionRegex = Regex(
        """(?i)\b(send|reply|submit|post|publish|tweet|comment|forward|share)\b"""
    )
    private val purchaseActionRegex = Regex(
        """(?i)\b(pay|buy|purchase|checkout|place order|confirm order|subscribe|transfer|donate|tip|upgrade)\b"""
    )
    private val deleteActionRegex = Regex(
        """(?i)\b(delete|remove|uninstall|erase|clear all|wipe|reset|factory)\b"""
    )
    private val settingsActionRegex = Regex(
        """(?i)\b(enable|disable|grant|revoke|permissions?|turn on|turn off|airplane|location|bluetooth|wifi|hotspot)\b"""
    )

    fun validate(
        action: UnifiedAgentAction,
        screen: ScreenUnderstandingResult?,
        treeSnapshot: ScreenTreeSnapshot? = screen?.treeSnapshot,
        isDeviceLocked: Boolean = false,
        recentStepSignatures: List<String> = emptyList(),
        alreadyApprovedThisAction: Boolean = false
    ): ActionValidationResult {
        if (action.action == AgentActionType.DONE || action.action == AgentActionType.ERROR) {
            return ActionValidationResult(allowed = true)
        }

        if (isDeviceLocked) {
            return ActionValidationResult(
                allowed = false,
                hardBlockReason = "Device is locked. Autonomous UI actions require an unlocked device."
            )
        }

        val combinedScreenText = buildString {
            append(screen?.extractedText.orEmpty())
            append(' ')
            append(screen?.uiSummary.orEmpty())
        }
        val restrictedScreenReason = DeviceSecurityGuard.containsRestrictedAuthOrChallenge(combinedScreenText)
        if (restrictedScreenReason != null &&
            action.action in setOf(
                AgentActionType.CLICK_ELEMENT,
                AgentActionType.TYPE_TEXT,
                AgentActionType.TAP_COORDINATES
            )
        ) {
            return ActionValidationResult(
                allowed = false,
                hardBlockReason = "Blocked automation on restricted authentication, OTP, or CAPTCHA screen ('$restrictedScreenReason')."
            )
        }

        val instructionProbe = listOfNotNull(
            action.targetLabel,
            action.textPayload,
            action.reasoningSummary
        ).joinToString(" ")
        FinancialSafetyGuard.detectProhibitedTradingAction(instructionProbe)?.let { blocked ->
            return ActionValidationResult(allowed = false, hardBlockReason = blocked)
        }
        if (!action.targetLabel.isNullOrBlank() && FinancialSafetyGuard.isProhibitedUiTargetLabel(action.targetLabel)) {
            return ActionValidationResult(
                allowed = false,
                hardBlockReason = "Blocked prohibited financial/brokerage UI target '${action.targetLabel}'."
            )
        }

        // Reject stale UI action proposals when screenStateVersion drifted
        val isScreenMutatingUiAction = action.action in setOf(
            AgentActionType.CLICK_ELEMENT,
            AgentActionType.TYPE_TEXT,
            AgentActionType.TAP_COORDINATES,
            AgentActionType.SWIPE
        )
        val currentVersion = screen?.screenStateVersion ?: treeSnapshot?.screenStateVersion ?: 0L
        if (isScreenMutatingUiAction && currentVersion > 0L && action.screenStateVersion != 0L &&
            action.screenStateVersion != currentVersion
        ) {
            return ActionValidationResult(
                allowed = false,
                hardBlockReason = "Stale screenStateVersion (${action.screenStateVersion} != current $currentVersion). Re-scan before acting."
            )
        }

        val expectedPkg = action.constraints.expectedPackage
        val actualPkg = screen?.foregroundPackage ?: treeSnapshot?.packageName
        if (isScreenMutatingUiAction && !expectedPkg.isNullOrBlank() && !actualPkg.isNullOrBlank() &&
            !expectedPkg.equals(actualPkg, ignoreCase = true)
        ) {
            return ActionValidationResult(
                allowed = false,
                hardBlockReason = "Foreground package '$actualPkg' does not match expected package '$expectedPkg'."
            )
        }

        // Loop prevention: disallow repeating the exact same action signature > 2 times on unchanged screen digest
        val digest = screen?.structuralDigest?.ifBlank { treeSnapshot?.digestHash.orEmpty() }
            ?: treeSnapshot?.digestHash.orEmpty()
        if (digest.isNotBlank() && isScreenMutatingUiAction) {
            val sig = action.actionSignature(digest)
            val repeats = recentStepSignatures.count { it == sig }
            if (repeats >= 2) {
                return ActionValidationResult(
                    allowed = false,
                    hardBlockReason = "Loop guard triggered: action '${action.action}' repeated $repeats times on identical screen state."
                )
            }
        }

        val widthPx = (screen?.screenWidthPx ?: treeSnapshot?.screenWidthPx ?: 0)
        val heightPx = (screen?.screenHeightPx ?: treeSnapshot?.screenHeightPx ?: 0)
        var resolvedNode: UiNodeSnapshot? = null
        var resolvedBounds: UiNodeBounds? = null

        when (action.action) {
            AgentActionType.CLICK_ELEMENT -> {
                if (action.targetElementId.isNullOrBlank() &&
                    action.targetNodeIndex == null &&
                    action.targetLabel.isNullOrBlank()
                ) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "CLICK_ELEMENT requires targetElementId, targetNodeIndex, or targetLabel."
                    )
                }
                val tree = treeSnapshot ?: return ActionValidationResult(
                    allowed = false,
                    hardBlockReason = "CLICK_ELEMENT requires an active ScreenTreeSnapshot to verify element identity."
                )
                val node = tree.findNodeByTarget(
                    elementId = action.targetElementId,
                    label = action.targetLabel,
                    nodeIndex = action.targetNodeIndex
                ) ?: return ActionValidationResult(
                    allowed = false,
                    hardBlockReason = "Target UI element not found in live Accessibility tree (rejected fabricated or stale target)."
                )
                if (!node.enabled) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "Target element '${node.displayLabel()}' is currently disabled."
                    )
                }
                if (node.isPasswordMasked) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "Interaction with masked password field is blocked."
                    )
                }
                if (FinancialSafetyGuard.isProhibitedUiTargetLabel(node.displayLabel())) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "Blocked prohibited financial/brokerage UI button '${node.displayLabel()}'."
                    )
                }
                resolvedNode = node
                resolvedBounds = node.bounds
            }

            AgentActionType.TYPE_TEXT -> {
                val payload = action.textPayload
                if (payload.isNullOrBlank()) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "TYPE_TEXT requires a non-blank textPayload."
                    )
                }
                val secretReason = AssistantPersistenceRepository.detectDisallowedSecretReason(payload)
                if (secretReason != null) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "Refused typing sensitive credential payload ($secretReason)."
                    )
                }
                val tree = treeSnapshot
                if (tree != null) {
                    val hasSpecificTarget = !action.targetElementId.isNullOrBlank() ||
                        action.targetNodeIndex != null ||
                        !action.targetLabel.isNullOrBlank()
                    val candidate = if (hasSpecificTarget) {
                        tree.findNodeByTarget(action.targetElementId, action.targetLabel, action.targetNodeIndex)
                            ?: return ActionValidationResult(
                                allowed = false,
                                hardBlockReason = "Target input field not found in live Accessibility tree."
                            )
                    } else {
                        tree.nodes.firstOrNull { it.focused && it.editable }
                            ?: tree.nodes.firstOrNull { it.editable && it.enabled }
                    }
                    if (candidate != null) {
                        if (candidate.isPasswordMasked) {
                            return ActionValidationResult(
                                allowed = false,
                                hardBlockReason = "Refused typing into masked password/secret input field."
                            )
                        }
                        if (!candidate.enabled) {
                            return ActionValidationResult(
                                allowed = false,
                                hardBlockReason = "Target input field '${candidate.displayLabel()}' is disabled."
                            )
                        }
                        resolvedNode = candidate
                        resolvedBounds = candidate.bounds
                    } else if (tree.containsSensitiveFields) {
                        return ActionValidationResult(
                            allowed = false,
                            hardBlockReason = "Screen contains masked sensitive fields and no verified editable target was matched."
                        )
                    }
                } else if (screen?.uiSummary?.contains("Password", ignoreCase = true) == true) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "Refused typing on screen containing password fields."
                    )
                }
            }

            AgentActionType.TAP_COORDINATES -> {
                val tx = action.x
                val ty = action.y
                if (tx == null || ty == null || !tx.isFinite() || !ty.isFinite() || tx < 0f || ty < 0f) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "TAP_COORDINATES requires finite non-negative x and y coordinates."
                    )
                }
                if ((widthPx > 0 && tx > widthPx.toFloat()) || (heightPx > 0 && ty > heightPx.toFloat())) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "Tap coordinates ($tx, $ty) are outside screen bounds (${widthPx}x${heightPx})."
                    )
                }
                resolvedBounds = UiNodeBounds(
                    left = (tx - 24).toInt().coerceAtLeast(0),
                    top = (ty - 24).toInt().coerceAtLeast(0),
                    right = (tx + 24).toInt(),
                    bottom = (ty + 24).toInt()
                )
            }

            AgentActionType.SWIPE -> {
                val hasCoords = action.x != null && action.y != null && action.x2 != null && action.y2 != null
                if (hasCoords) {
                    val coords = listOf(action.x!!, action.y!!, action.x2!!, action.y2!!)
                    if (coords.any { !it.isFinite() || it < 0f }) {
                        return ActionValidationResult(
                            allowed = false,
                            hardBlockReason = "SWIPE coordinates must be finite and non-negative."
                        )
                    }
                    if ((widthPx > 0 && (action.x > widthPx || action.x2 > widthPx)) ||
                        (heightPx > 0 && (action.y > heightPx || action.y2 > heightPx))
                    ) {
                        return ActionValidationResult(
                            allowed = false,
                            hardBlockReason = "SWIPE coordinates exceed viewport (${widthPx}x${heightPx})."
                        )
                    }
                } else {
                    val dir = action.swipeDirection?.trim()?.lowercase()
                    if (dir !in setOf("up", "down", "left", "right")) {
                        return ActionValidationResult(
                            allowed = false,
                            hardBlockReason = "SWIPE requires valid viewport coordinates (x,y,x2,y2) or swipeDirection (up/down/left/right)."
                        )
                    }
                }
            }

            AgentActionType.OPEN_APP -> {
                if (action.packageNameOrApp.isNullOrBlank()) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "OPEN_APP requires packageNameOrApp."
                    )
                }
            }

            AgentActionType.WAIT -> {
                val wait = action.waitMs ?: action.constraints.maxWaitMs
                if (wait < 0L || wait > 20_000L) {
                    return ActionValidationResult(
                        allowed = false,
                        hardBlockReason = "WAIT duration must be between 0 and 20000 ms."
                    )
                }
            }

            AgentActionType.GLOBAL_BACK,
            AgentActionType.GLOBAL_HOME,
            AgentActionType.ASK_CONFIRMATION,
            AgentActionType.DONE,
            AgentActionType.ERROR -> Unit
        }

        // Independent confirmation policy — model output requiresConfirmation = false CANNOT suppress this
        val targetSummary = listOfNotNull(
            resolvedNode?.displayLabel(),
            resolvedNode?.shortResourceId(),
            action.targetLabel,
            action.targetElementId,
            action.confirmationReason,
            action.reasoningSummary
        ).joinToString(" ")

        val sensitiveCheck = evaluateConfirmationNeed(
            action = action,
            targetSummary = targetSummary,
            foregroundPackage = actualPkg.orEmpty()
        )

        val needsConfirm = !alreadyApprovedThisAction && (
            action.action == AgentActionType.ASK_CONFIRMATION ||
                action.requiresConfirmation ||
                sensitiveCheck.first
            )

        return ActionValidationResult(
            allowed = true,
            requiresConfirmation = needsConfirm,
            confirmationReason = if (needsConfirm) {
                action.confirmationReason ?: sensitiveCheck.second ?: "Confirm ${action.action.name} before JARVIS executes it."
            } else {
                null
            },
            resolvedTargetNode = resolvedNode,
            resolvedBounds = resolvedBounds,
            targetSensitiveCategory = sensitiveCheck.third
        )
    }

    private fun evaluateConfirmationNeed(
        action: UnifiedAgentAction,
        targetSummary: String,
        foregroundPackage: String
    ): Triple<Boolean, String?, SensitiveCategory> {
        if (action.action !in setOf(
                AgentActionType.CLICK_ELEMENT,
                AgentActionType.TAP_COORDINATES,
                AgentActionType.TYPE_TEXT,
                AgentActionType.ASK_CONFIRMATION
            )
        ) {
            return Triple(false, null, SensitiveCategory.EXTERNAL_ACTION)
        }

        val targetFocusText = listOfNotNull(
            action.targetLabel,
            action.targetElementId,
            action.confirmationReason
        ).joinToString(" ")

        return when {
            purchaseActionRegex.containsMatchIn(targetFocusText) ||
                (action.action == AgentActionType.CLICK_ELEMENT && purchaseActionRegex.containsMatchIn(targetSummary)) ->
                Triple(
                    true,
                    "Purchase, checkout, or payment control requires explicit user confirmation.",
                    SensitiveCategory.PURCHASE
                )

            deleteActionRegex.containsMatchIn(targetFocusText) ||
                (action.action == AgentActionType.CLICK_ELEMENT && deleteActionRegex.containsMatchIn(targetSummary)) ->
                Triple(
                    true,
                    "Destructive deletion or uninstall action requires explicit user confirmation.",
                    SensitiveCategory.DELETE_DATA
                )

            sendActionRegex.containsMatchIn(targetFocusText) ||
                (action.action == AgentActionType.CLICK_ELEMENT && sendActionRegex.containsMatchIn(targetSummary)) ->
                Triple(
                    true,
                    "Sending, posting, submitting, or sharing content externally requires explicit user confirmation.",
                    SensitiveCategory.SEND_MESSAGE
                )

            foregroundPackage.contains("settings", ignoreCase = true) &&
                settingsActionRegex.containsMatchIn(targetFocusText) ->
                Triple(
                    true,
                    "Changing system or permission settings requires explicit user confirmation.",
                    SensitiveCategory.SETTINGS_CHANGE
                )

            else -> Triple(false, null, SensitiveCategory.EXTERNAL_ACTION)
        }
    }
}
