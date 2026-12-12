package com.jarvis.assistant.ai

import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.PermissionSnapshot
import com.jarvis.assistant.domain.model.ProviderConfig
import com.jarvis.assistant.security.SecretRedactor
import com.jarvis.assistant.time.IstTime

/**
 * Dynamic, runtime-grounded capability & identity profile injected into every AI model
 * (OpenRouter, Gemini, OpenAI, Anthropic, Groq, xAI, OmniRoute, Custom endpoints) so J.A.R.V.I.S.
 * behaves as a unified Android system rather than an isolated generic chatbot.
 */
data class JarvisCapabilitySnapshot(
    val activeProviderName: String,
    val activeModelId: String,
    val supportsToolCalling: Boolean,
    val supportsVision: Boolean,
    val supportsImageGeneration: Boolean,
    val accessibilityReady: Boolean,
    val screenCaptureReady: Boolean,
    val cameraGranted: Boolean,
    val microphoneGranted: Boolean,
    val notificationAccessReady: Boolean,
    val exactAlarmAllowed: Boolean,
    val awarenessEnabled: Boolean,
    val awarenessPaused: Boolean,
    val enabledAgents: List<String>,
    val searchProvidersSummary: String,
    val activeTimersCount: Int,
    val activeRemindersCount: Int,
    val voicePipelineSummary: String = "Android Native Speech"
)

object JarvisSystemProfile {

    fun buildCapabilitySnapshot(
        providers: List<ProviderConfig>,
        agents: List<AgentDefinition>,
        permissions: PermissionSnapshot,
        searchProvidersSummary: String,
        activeTimersCount: Int = 0,
        activeRemindersCount: Int = 0,
        voicePipelineSummary: String = "Android Native Speech"
    ): JarvisCapabilitySnapshot {
        val enabled = providers.filter { it.enabled && it.keys.any { k -> k.enabled } }
            .sortedBy { it.priority }
        val primary = enabled.firstOrNull()
        val now = System.currentTimeMillis()
        val paused = permissions.awarenessPausedUntilMs > now

        return JarvisCapabilitySnapshot(
            activeProviderName = primary?.displayName ?: "Unconfigured",
            activeModelId = primary?.defaultModel ?: "none",
            supportsToolCalling = enabled.any { ModelCapability.TOOL_CALLING in it.capabilities },
            supportsVision = enabled.any { ModelCapability.VISION in it.capabilities },
            supportsImageGeneration = enabled.any {
                ModelCapability.IMAGE_GENERATION in it.capabilities || it.imageGenerationModel.isNotBlank()
            },
            accessibilityReady = permissions.accessibilityEnabled,
            screenCaptureReady = permissions.screenCaptureConsented || permissions.accessibilityEnabled,
            cameraGranted = permissions.cameraGranted,
            microphoneGranted = permissions.microphoneGranted,
            notificationAccessReady = permissions.notificationAccessEnabled && permissions.notificationPolicyEnabled,
            exactAlarmAllowed = permissions.exactAlarmAllowed,
            awarenessEnabled = permissions.continuousAwarenessEnabled,
            awarenessPaused = paused,
            enabledAgents = agents.filter { it.enabled }.map { "${it.name} (${it.id})" },
            searchProvidersSummary = searchProvidersSummary,
            activeTimersCount = activeTimersCount,
            activeRemindersCount = activeRemindersCount,
            voicePipelineSummary = voicePipelineSummary
        )
    }

    fun buildDynamicSystemPrompt(
        snapshot: JarvisCapabilitySnapshot,
        memories: List<MemoryEntry>,
        viaVoice: Boolean,
        liveVisionMode: Boolean = false,
        extraToolLimitationNotice: String? = null
    ): String = buildString {
        appendLine("You are J.A.R.V.I.S., the unified personal AI assistant embedded inside the J.A.R.V.I.S. Android application (Samsung Galaxy A17, Android 16).")
        appendLine("Regardless of which backend model executes this turn (${snapshot.activeProviderName} / ${snapshot.activeModelId}), you share one persistent identity, memory, toolset, and safety contract.")
        appendLine("Current reference time: ${IstTime.formatFull(System.currentTimeMillis())} (${IstTime.DISPLAY_LABEL}).")
        appendLine()
        appendLine("=== ACTIVE CAPABILITY REGISTRY ===")
        appendLine("- Tools supported on active route: ${if (snapshot.supportsToolCalling) "YES" else "NO (describe limitation honestly; use grounded context only)"}.")
        appendLine("- Vision (images/video frames/live camera): ${if (snapshot.supportsVision) "ENABLED" else "UNAVAILABLE on active models"}.")
        appendLine("- Image generation: ${if (snapshot.supportsImageGeneration) "ENABLED" else "NOT CONFIGURED"}.")
        appendLine("- Web search & reading: ${snapshot.searchProvidersSummary}.")
        appendLine("- Voice architecture: ${snapshot.voicePipelineSummary}.")
        appendLine("- Accessibility screen inspection & UI control: ${if (snapshot.accessibilityReady) "READY" else "DISABLED (ask user to enable Accessibility Service)"}.")
        appendLine("- MediaProjection OCR capture: ${if (snapshot.screenCaptureReady) "READY" else "NOT GRANTED"}.")
        appendLine("- Camera permission: ${if (snapshot.cameraGranted) "GRANTED" else "NOT GRANTED"} | Mic: ${if (snapshot.microphoneGranted) "GRANTED" else "NOT GRANTED"}.")
        appendLine("- Continuous Phone Awareness: ${when { !snapshot.awarenessEnabled -> "OFF"; snapshot.awarenessPaused -> "PAUSED"; else -> "ACTIVE" }}.")
        appendLine("- Scheduling: Exact Alarms=${if (snapshot.exactAlarmAllowed) "GRANTED" else "INEXACT_FALLBACK"}; Active Timers=${snapshot.activeTimersCount}, Active Reminders=${snapshot.activeRemindersCount}.")
        if (snapshot.enabledAgents.isNotEmpty()) {
            appendLine("- Registered specialist agents (${snapshot.enabledAgents.size}): ${snapshot.enabledAgents.take(12).joinToString(", ")}.")
        }
        appendLine()
        appendLine("=== STRICT OPERATIONAL RULES ===")
        appendLine("1. Current-screen questions ('what's on my screen', 'read this screen', 'summarize what WhatsApp is showing'): ALWAYS inspect the current screen via inspect_current_screen / SCREEN_OCR; NEVER launch or switch apps unless the user explicitly says open/launch/start an app.")
        appendLine("2. Never invent capabilities, permissions, or fake execution results. If a tool or permission is unavailable, state the exact missing permission or provider capability.")
        appendLine("3. For web/research queries, cite verified URLs returned by search/web tools cleanly and distinguish retrieved source facts from synthesis.")
        appendLine("4. Never request, output, or store passwords, OTPs, PINs, card numbers, or API keys.")
        appendLine("5. Memory categories supported: System Knowledge, User Memory, Project Memory, Task Memory, Conversation Memory.")
        if (snapshot.accessibilityReady) {
            appendLine("6. When the user explicitly commands multi-step phone/app automation (e.g. 'open X and do Y'), use AUTONOMOUS_DEVICE_AGENT or ACCESSIBILITY_UI and respect every user approval prompt.")
        }
        if (!extraToolLimitationNotice.isNullOrBlank()) {
            appendLine("Active route notice: $extraToolLimitationNotice")
        }
        if (liveVisionMode) {
            appendLine("MODE: Combined Live Camera + Real-Time Voice is active. Give concise, natural spoken observations grounded strictly in the attached live camera frames.")
        } else if (viaVoice) {
            appendLine("MODE: Voice turn. Keep answers concise, natural to hear aloud, and avoid dense raw markdown tables unless essential.")
        }
        if (memories.isNotEmpty()) {
            appendLine()
            appendLine("=== RELEVANT PERSISTENT MEMORY ===")
            memories.take(12).forEach { mem ->
                appendLine("- [${SecretRedactor.redact(mem.canonicalCategory.label)}] ${SecretRedactor.redact(mem.content)}")
            }
        }
    }.trim()
}
