package com.jarvis.assistant.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.BackgroundVoiceServiceState
import com.jarvis.assistant.domain.model.ProviderHealthStatus
import com.jarvis.assistant.domain.model.VoiceAudioQuality
import com.jarvis.assistant.domain.model.VoiceCapability
import com.jarvis.assistant.domain.model.VoiceProviderConfig
import com.jarvis.assistant.domain.model.VoiceProviderKind
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import com.jarvis.assistant.domain.model.WakeWordEngineState
import com.jarvis.assistant.time.IstTime
import com.jarvis.assistant.ui.state.JarvisMainViewModel
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.theme.JarvisColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceSettingsPanel(
    uiState: JarvisUiState,
    viewModel: JarvisMainViewModel,
    modifier: Modifier = Modifier
) {
    val vs = uiState.voiceSettings
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )

    var showEditorDialog by remember { mutableStateOf(false) }
    var editingProvider by remember { mutableStateOf<VoiceProviderConfig?>(null) }
    var updateKeyTarget by remember { mutableStateOf<VoiceProviderConfig?>(null) }

    val sttCandidates = viewModel.availableVoiceProvidersFor(VoiceCapability.STT)
    val ttsCandidates = viewModel.availableVoiceProvidersFor(VoiceCapability.TTS)
    val realtimeCandidates = viewModel.availableVoiceProvidersFor(VoiceCapability.REALTIME_VOICE)

    val activeStt = uiState.selectedSttProvider
    val activeTts = uiState.selectedTtsProvider
    val activeRealtime = uiState.selectedRealtimeProvider

    val sttSupport = activeStt?.let { viewModel.voiceFeatureSupportFor(it) }
    val ttsSupport = activeTts?.let { viewModel.voiceFeatureSupportFor(it) }
    val realtimeSupport = activeRealtime?.let { viewModel.voiceFeatureSupportFor(it) }

    val voiceSourceProvider = activeRealtime ?: activeTts
    val voiceFeatureSource = realtimeSupport ?: ttsSupport
    val languageFeatureSource = sttSupport ?: realtimeSupport

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Active pipeline overview card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(JarvisColors.SurfaceDark)
                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "UNIVERSAL VOICE PIPELINE",
                style = MaterialTheme.typography.labelMedium,
                color = JarvisColors.AccentIce
            )
            Text(
                text = uiState.voicePipelineLabel,
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextPrimary
            )
            Text(
                text = "STT, TTS, and Real-Time Voice can use separate providers independently. Only options actually supported by each selected provider appear below.",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.TextSecondary
            )
        }

        // Independent STT Provider Selector
        VoiceSectionCard(title = "SPEECH-TO-TEXT (STT) PROVIDER") {
            if (sttCandidates.isEmpty()) {
                Text(
                    text = "No enabled STT provider available. Add OpenAI Audio, Gemini Voice, ElevenLabs, Groq Whisper, or enable Android Native Speech below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.StatusWarning
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    sttCandidates.forEach { provider ->
                        SelectableHudChip(
                            label = provider.displayName,
                            selected = provider.id == vs.selectedSttProviderId,
                            onClick = { viewModel.updateVoiceSettings(selectedSttProviderId = provider.id) }
                        )
                    }
                }
            }
        }

        // Independent TTS Provider Selector
        VoiceSectionCard(title = "TEXT-TO-SPEECH (TTS) PROVIDER") {
            if (ttsCandidates.isEmpty()) {
                Text(
                    text = "No enabled TTS provider available. Add OpenAI Audio, Gemini Voice, ElevenLabs, Custom TTS, or enable Android Native Speech below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.StatusWarning
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ttsCandidates.forEach { provider ->
                        SelectableHudChip(
                            label = provider.displayName,
                            selected = provider.id == vs.selectedTtsProviderId,
                            onClick = { viewModel.updateVoiceSettings(selectedTtsProviderId = provider.id) }
                        )
                    }
                }
            }
        }

        // Independent Real-Time Voice Provider Selector
        VoiceSectionCard(title = "REAL-TIME VOICE CONVERSATION") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SelectableHudChip(
                    label = "Turn-Based (STT + AI + TTS)",
                    selected = vs.selectedRealtimeProviderId.isBlank() || activeRealtime == null,
                    onClick = { viewModel.updateVoiceSettings(selectedRealtimeProviderId = "") }
                )
                realtimeCandidates.forEach { provider ->
                    val suffix = if (provider.supportsVisionWithRealtime) " (+Cam)" else ""
                    SelectableHudChip(
                        label = "${provider.displayName}$suffix",
                        selected = provider.id == vs.selectedRealtimeProviderId,
                        onClick = { viewModel.updateVoiceSettings(selectedRealtimeProviderId = provider.id) }
                    )
                }
            }
            if (realtimeCandidates.isEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Add & configure OpenAI Audio or Google Gemini Voice with a verified key to unlock duplex Real-Time Voice streaming.",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.TextMuted
                )
            }
        }

        // Capability-filtered Voice Selection
        if (voiceSourceProvider != null && voiceFeatureSource?.supportsVoiceSelection == true && voiceFeatureSource.defaultVoices.isNotEmpty()) {
            VoiceSectionCard(title = "VOICE (${voiceSourceProvider.displayName.uppercase()})") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Showing verified voices for ${voiceSourceProvider.displayName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.TextSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { viewModel.refreshVoicesForProvider(voiceSourceProvider.id) }) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, tint = JarvisColors.AccentIce, modifier = Modifier.size(16.dp))
                        Text(" Refresh", color = JarvisColors.AccentIce)
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val voices = voiceFeatureSource.defaultVoices
                    voices.forEach { voice ->
                        val effectiveSelected = if (vs.selectedVoiceId.isBlank()) {
                            voices.first().id == voice.id
                        } else {
                            vs.selectedVoiceId == voice.id
                        }
                        SelectableHudChip(
                            label = if (voice.description.isNotBlank()) "${voice.name} (${voice.description})" else voice.name,
                            selected = effectiveSelected,
                            onClick = { viewModel.updateVoiceSettings(selectedVoiceId = voice.id) }
                        )
                    }
                }
            }
        }

        // Capability-filtered Language / Locale
        if (languageFeatureSource?.supportsLanguageSelection == true && languageFeatureSource.supportedLanguages.isNotEmpty()) {
            VoiceSectionCard(title = "LANGUAGE & LOCALE") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    languageFeatureSource.supportedLanguages.forEach { lang ->
                        SelectableHudChip(
                            label = "${lang.displayName} [${lang.tag}]",
                            selected = vs.languageTag == lang.tag,
                            onClick = { viewModel.updateVoiceSettings(languageTag = lang.tag) }
                        )
                    }
                }
            }
        }

        // Capability-filtered Speaking Speed
        if (ttsSupport?.supportsSpeakingSpeed == true) {
            VoiceSectionCard(title = "SPEAKING SPEED (${activeTts?.displayName?.uppercase() ?: "TTS"})") {
                val clampedSpeed = vs.speechRate.coerceIn(ttsSupport.minSpeed, ttsSupport.maxSpeed)
                Text(
                    text = "Rate: ${"%.2f".format(clampedSpeed)}x (range ${"%.1f".format(ttsSupport.minSpeed)}x–${"%.1f".format(ttsSupport.maxSpeed)}x)",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextPrimary
                )
                Slider(
                    value = clampedSpeed,
                    onValueChange = { viewModel.updateVoiceSettings(speechRate = it) },
                    valueRange = ttsSupport.minSpeed..ttsSupport.maxSpeed
                )
            }
        }

        // Capability-filtered Audio Quality
        if (ttsSupport?.supportsAudioQuality == true && ttsSupport.supportedQualities.isNotEmpty()) {
            VoiceSectionCard(title = "AUDIO QUALITY (${activeTts?.displayName?.uppercase() ?: "TTS"})") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ttsSupport.supportedQualities.forEach { q ->
                        SelectableHudChip(
                            label = "${q.label} (${q.detail})",
                            selected = vs.audioQuality == q,
                            onClick = { viewModel.updateVoiceSettings(audioQuality = q) }
                        )
                    }
                }
            }
        }

        // Background Voice Assistant & On-Device Wake Word
        val diag = uiState.voiceDiagnostics
        VoiceSectionCard(title = "BACKGROUND VOICE ASSISTANT & WAKE WORD") {
            VoiceOptionToggleRow(
                title = "Persistent Background Voice Assistant",
                subtitle = "Runs a persistent Android 16 microphone foreground service so J.A.R.V.I.S. keeps working across apps or while UI is closed until you pause or stop it.",
                checked = vs.backgroundAssistantEnabled,
                onCheckedChange = { enabled ->
                    if (enabled) {
                        viewModel.startOrResumeBackgroundVoiceService()
                    } else {
                        viewModel.stopBackgroundVoiceService()
                    }
                }
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val svcColor = when (diag.serviceState) {
                    BackgroundVoiceServiceState.RUNNING -> JarvisColors.StatusPositive
                    BackgroundVoiceServiceState.PAUSED -> JarvisColors.StatusWarning
                    BackgroundVoiceServiceState.BLOCKED -> JarvisColors.StatusDanger
                    BackgroundVoiceServiceState.STOPPED -> JarvisColors.TextMuted
                }
                Text(
                    text = "Service: ${diag.serviceState.label}",
                    style = MaterialTheme.typography.labelMedium,
                    color = svcColor
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    when (diag.serviceState) {
                        BackgroundVoiceServiceState.RUNNING -> {
                            SelectableHudChip(
                                label = "Pause",
                                selected = false,
                                onClick = { viewModel.pauseBackgroundVoiceService() }
                            )
                            SelectableHudChip(
                                label = "Stop",
                                selected = false,
                                onClick = { viewModel.stopBackgroundVoiceService() }
                            )
                        }
                        BackgroundVoiceServiceState.PAUSED -> {
                            SelectableHudChip(
                                label = "Resume",
                                selected = true,
                                onClick = { viewModel.startOrResumeBackgroundVoiceService() }
                            )
                            SelectableHudChip(
                                label = "Stop",
                                selected = false,
                                onClick = { viewModel.stopBackgroundVoiceService() }
                            )
                        }
                        BackgroundVoiceServiceState.STOPPED,
                        BackgroundVoiceServiceState.BLOCKED -> {
                            SelectableHudChip(
                                label = "Start Service",
                                selected = false,
                                onClick = { viewModel.startOrResumeBackgroundVoiceService() }
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            VoiceOptionToggleRow(
                title = "On-Device Wake-Word Detection",
                subtitle = "Stage 1 local RAM circular buffer + VAD; Stage 2 on-device SpeechRecognizer verifier. Never streams continuous audio to cloud AI.",
                checked = vs.wakeWordEnabled,
                onCheckedChange = { viewModel.updateVoiceSettings(wakeWordEnabled = it) }
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = vs.wakePhrase,
                onValueChange = { viewModel.updateVoiceSettings(wakePhrase = it) },
                label = { Text("Wake Phrase") },
                singleLine = true,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Phone-Unlock Greeting (USER_PRESENT)
        VoiceSectionCard(title = "PHONE-UNLOCK GREETING") {
            VoiceOptionToggleRow(
                title = "Speak Greeting After Phone Unlock",
                subtitle = "Responds strictly after unlock (USER_PRESENT) without opening UI. Automatically suppresses during Silent, Vibrate, DND, calls, or media playback, and never reads notifications or secrets.",
                checked = vs.unlockGreetingEnabled,
                onCheckedChange = { viewModel.updateVoiceSettings(unlockGreetingEnabled = it) }
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = vs.unlockGreetingText,
                onValueChange = { viewModel.updateVoiceSettings(unlockGreetingText = it) },
                label = { Text("Custom Unlock Greeting") },
                placeholder = { Text(VoiceSettingsUi.DEFAULT_UNLOCK_GREETING) },
                singleLine = true,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Greeting Cooldown",
                style = MaterialTheme.typography.labelMedium,
                color = JarvisColors.TextSecondary
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val cooldownOptions = listOf(
                    0 to "Off (Every Unlock)",
                    5 to "5 min",
                    15 to "15 min",
                    30 to "30 min",
                    60 to "1 hour"
                )
                cooldownOptions.forEach { (minutes, label) ->
                    SelectableHudChip(
                        label = label,
                        selected = vs.unlockGreetingCooldownMinutes == minutes,
                        onClick = { viewModel.updateVoiceSettings(unlockGreetingCooldownMinutes = minutes) }
                    )
                }
            }
        }

        // Reliability, Fallbacks & Interaction Toggles
        VoiceSectionCard(title = "RELIABILITY, FALLBACK & VOICE INTERACTION") {
            VoiceOptionToggleRow(
                title = "Automatic Provider Fallback",
                subtitle = "On API error, quota limit, or timeout, automatically fail over to the next configured compatible provider.",
                checked = vs.autoFallbackEnabled,
                onCheckedChange = { viewModel.updateVoiceSettings(autoFallbackEnabled = it) }
            )
            Spacer(Modifier.height(6.dp))
            VoiceOptionToggleRow(
                title = "Allow Android Native Speech Fallback",
                subtitle = "Use device SpeechRecognizer & TextToSpeech when cloud Voice APIs fail or are unavailable.",
                checked = vs.androidNativeFallbackEnabled,
                onCheckedChange = { viewModel.updateVoiceSettings(androidNativeFallbackEnabled = it) }
            )
            Spacer(Modifier.height(6.dp))
            VoiceOptionToggleRow(
                title = "Barge-In Interruption",
                subtitle = "Immediately stop J.A.R.V.I.S. speech and listen when you start speaking.",
                checked = vs.bargeInEnabled,
                onCheckedChange = { viewModel.updateVoiceSettings(bargeIn = it) }
            )
            Spacer(Modifier.height(6.dp))
            VoiceOptionToggleRow(
                title = "Auto-Listen After Reply",
                subtitle = "Continue listening automatically for follow-up turns after spoken replies.",
                checked = vs.autoListenAfterReply,
                onCheckedChange = { viewModel.updateVoiceSettings(autoListen = it) }
            )
            Spacer(Modifier.height(6.dp))
            VoiceOptionToggleRow(
                title = "Quiet Mode (Text Responses Only)",
                subtitle = "Keep replies silent on screen without speaking aloud.",
                checked = vs.quietMode,
                onCheckedChange = { viewModel.updateVoiceSettings(quietMode = it) }
            )
        }

        // Live Voice & System Diagnostics
        VoiceSectionCard(title = "VOICE & SYSTEM DIAGNOSTICS") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Real runtime & Galaxy A17 / Android 16 hardware state",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.TextSecondary,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { viewModel.refreshVoiceDiagnostics() }) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, tint = JarvisColors.AccentIce, modifier = Modifier.size(16.dp))
                    Text(" Refresh", color = JarvisColors.AccentIce)
                }
            }

            DiagnosticRow(
                label = "Microphone Permission",
                value = if (diag.micPermissionGranted) "Granted" else "Missing — grant RECORD_AUDIO in Permissions",
                valueColor = if (diag.micPermissionGranted) JarvisColors.StatusPositive else JarvisColors.StatusDanger
            )
            DiagnosticRow(
                label = "Foreground Service",
                value = "${diag.serviceState.label}${if (diag.pausedByUser) " (User paused — mic released)" else ""}",
                valueColor = when (diag.serviceState) {
                    BackgroundVoiceServiceState.RUNNING -> JarvisColors.StatusPositive
                    BackgroundVoiceServiceState.PAUSED -> JarvisColors.StatusWarning
                    BackgroundVoiceServiceState.BLOCKED -> JarvisColors.StatusDanger
                    BackgroundVoiceServiceState.STOPPED -> JarvisColors.TextSecondary
                }
            )
            DiagnosticRow(
                label = "Wake-Word Engine",
                value = "${diag.wakeEngineState.label}: ${diag.wakeEngineDetail}",
                valueColor = when (diag.wakeEngineState) {
                    WakeWordEngineState.ACTIVE_OFFLINE_VERIFIER,
                    WakeWordEngineState.ACTIVE_LOCAL_VAD_FALLBACK -> JarvisColors.StatusPositive
                    WakeWordEngineState.PAUSED_BY_USER,
                    WakeWordEngineState.PAUSED_MIC_CONTENTION,
                    WakeWordEngineState.SCREEN_OFF_RESTRICTED -> JarvisColors.StatusWarning
                    WakeWordEngineState.UNAVAILABLE -> JarvisColors.StatusDanger
                    WakeWordEngineState.INACTIVE -> JarvisColors.TextSecondary
                }
            )
            DiagnosticRow(
                label = "Offline Speech Recognition",
                value = if (diag.offlineSpeechAvailable) {
                    "On-device recognizer available"
                } else {
                    "Strict on-device pack unavailable — using local SpeechRecognizer fallback"
                },
                valueColor = if (diag.offlineSpeechAvailable) JarvisColors.StatusPositive else JarvisColors.StatusWarning
            )
            DiagnosticRow(
                label = "Battery Optimisation",
                value = if (diag.ignoringBatteryOptimizations) {
                    "Unrestricted (Exempted)"
                } else {
                    "Restricted — Android/One UI may throttle background voice"
                },
                valueColor = if (diag.ignoringBatteryOptimizations) JarvisColors.StatusPositive else JarvisColors.StatusWarning
            )
            if (!diag.ignoringBatteryOptimizations) {
                OutlinedButton(onClick = { viewModel.openBatteryOptimizationSettings() }) {
                    Text("Configure Battery Settings", color = JarvisColors.AccentIce)
                }
            }
            DiagnosticRow(
                label = "Screen-Off / One UI Note",
                value = diag.screenOffListeningNote,
                valueColor = JarvisColors.TextSecondary
            )
            DiagnosticRow(
                label = "Last Listening Session",
                value = "${diag.lastListeningSessionMs?.let { IstTime.formatShort(it) } ?: "Never"} — ${diag.lastListeningOutcome}",
                valueColor = JarvisColors.TextSecondary
            )
            DiagnosticRow(
                label = "Last Unlock Greeting",
                value = "${diag.lastUnlockGreetingMs?.let { IstTime.formatShort(it) } ?: "Never"} — ${diag.lastUnlockGreetingStatus}",
                valueColor = JarvisColors.TextSecondary
            )
            DiagnosticRow(
                label = "Last Event",
                value = diag.lastDiagnosticEvent,
                valueColor = JarvisColors.AccentIce
            )

            diag.rebootRecoveryNotice?.let { notice ->
                Spacer(Modifier.height(4.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(JarvisColors.SurfaceElevated)
                        .border(1.dp, JarvisColors.StatusWarning, RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = notice,
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.StatusWarning
                    )
                    SelectableHudChip(
                        label = "Resume Background Voice Now",
                        selected = true,
                        onClick = { viewModel.startOrResumeBackgroundVoiceService() }
                    )
                }
            }
        }

        // Voice Providers Manager
        HorizontalDivider(color = JarvisColors.Hairline)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "VOICE API PROVIDERS (${uiState.voiceProviders.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = JarvisColors.AccentIce
                )
                Text(
                    text = "Keys stored encrypted in Android Keystore AES-256-GCM. Connectivity is verified on save.",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.TextSecondary
                )
            }
            OutlinedButton(
                onClick = {
                    editingProvider = null
                    showEditorDialog = true
                }
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, tint = JarvisColors.PureWhite)
                Text(" Add Voice API", color = JarvisColors.PureWhite)
            }
        }

        uiState.voiceProviders.forEach { provider ->
            VoiceProviderCard(
                provider = provider,
                isTesting = uiState.testingVoiceProviderId == provider.id,
                onMoveUp = { viewModel.moveVoiceProviderPriority(provider.id, -1) },
                onMoveDown = { viewModel.moveVoiceProviderPriority(provider.id, 1) },
                onEdit = {
                    editingProvider = provider
                    showEditorDialog = true
                },
                onDelete = { viewModel.deleteVoiceProvider(provider.id) },
                onToggleEnabled = { viewModel.toggleVoiceProviderEnabled(provider.id) },
                onTest = { viewModel.testVoiceProviderConnection(provider.id) },
                onUpdateKey = { updateKeyTarget = provider },
                onRemoveKey = { viewModel.removeVoiceProviderKey(provider.id) }
            )
        }
    }

    if (showEditorDialog) {
        VoiceProviderEditorDialog(
            initial = editingProvider,
            nextPriority = uiState.voiceProviders.count { !it.isBuiltInNative } + 1,
            onDismiss = { showEditorDialog = false },
            onSaveAndVerify = { kind, name, endpoint, sttModel, ttsModel, realtimeModel, caps, rawKey, priority ->
                viewModel.saveAndVerifyVoiceProvider(
                    existingId = editingProvider?.id,
                    kind = kind,
                    displayName = name,
                    endpointUrl = endpoint,
                    sttModel = sttModel,
                    ttsModel = ttsModel,
                    realtimeModel = realtimeModel,
                    enabledCapabilities = caps,
                    rawApiKey = rawKey,
                    priority = priority
                )
                showEditorDialog = false
            }
        )
    }

    updateKeyTarget?.let { target ->
        VoiceApiKeyDialog(
            providerName = target.displayName,
            hasExistingKey = target.maskedKeyPreview.isNotBlank(),
            onDismiss = { updateKeyTarget = null },
            onSaveAndVerify = { newKey ->
                viewModel.updateVoiceProviderKey(target.id, newKey)
                updateKeyTarget = null
            }
        )
    }
}

@Composable
private fun VoiceSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(title, style = MaterialTheme.typography.labelMedium, color = JarvisColors.AccentIce)
        content()
    }
}

@Composable
private fun SelectableHudChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceElevated)
            .border(1.dp, if (selected) JarvisColors.PureWhite else JarvisColors.Hairline, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) JarvisColors.Obsidian else JarvisColors.TextPrimary
        )
    }
}

@Composable
private fun DiagnosticRow(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(JarvisColors.SurfaceElevated)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextMuted)
        Text(value, style = MaterialTheme.typography.labelMedium, color = valueColor)
    }
}

@Composable
private fun VoiceOptionToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(JarvisColors.SurfaceElevated)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = JarvisColors.TextPrimary)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextSecondary)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceProviderCard(
    provider: VoiceProviderConfig,
    isTesting: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggleEnabled: () -> Unit,
    onTest: () -> Unit,
    onUpdateKey: () -> Unit,
    onRemoveKey: () -> Unit
) {
    val healthColor = when (provider.healthStatus) {
        ProviderHealthStatus.HEALTHY -> JarvisColors.StatusPositive
        ProviderHealthStatus.RATE_LIMITED,
        ProviderHealthStatus.QUOTA_EXHAUSTED,
        ProviderHealthStatus.UNCONFIGURED -> JarvisColors.StatusWarning
        ProviderHealthStatus.ERROR -> JarvisColors.StatusDanger
        ProviderHealthStatus.READY -> JarvisColors.AccentIce
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (provider.isBuiltInNative) provider.displayName else "#${provider.priority} ${provider.displayName}",
                    style = MaterialTheme.typography.titleMedium,
                    color = JarvisColors.TextPrimary
                )
                val latencyPart = provider.lastLatencyMs?.let { " • ${it}ms" }.orEmpty()
                Text(
                    text = "${provider.kind.displayTitle} • ${provider.healthStatus.label}$latencyPart",
                    style = MaterialTheme.typography.labelSmall,
                    color = healthColor
                )
            }
            if (!provider.isBuiltInNative) {
                IconButton(onClick = onMoveUp) {
                    Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move Priority Up", tint = JarvisColors.TextSecondary)
                }
                IconButton(onClick = onMoveDown) {
                    Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move Priority Down", tint = JarvisColors.TextSecondary)
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Outlined.Edit, contentDescription = "Edit Voice Provider", tint = JarvisColors.TextSecondary)
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Voice Provider", tint = JarvisColors.StatusDanger)
                }
            }
            Switch(checked = provider.enabled, onCheckedChange = { onToggleEnabled() })
        }

        Text(
            text = "Endpoint: ${provider.endpointUrl}",
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.TextSecondary
        )

        provider.lastStatusMessage?.let { msg ->
            Text(text = msg, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            provider.supportedCapabilities.forEach { cap ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(JarvisColors.SurfaceElevated)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(cap.label, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                }
            }
            if (provider.supportsVisionWithRealtime) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(JarvisColors.SurfaceElevated)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text("Camera + Live Voice", style = MaterialTheme.typography.labelSmall, color = JarvisColors.StatusPositive)
                }
            }
        }

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 2.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val keySummary = when {
                !provider.kind.requiresApiKey -> "No API key required (On-device)"
                provider.maskedKeyPreview.isNotBlank() -> "Encrypted key: ${provider.maskedKeyPreview}"
                else -> "No key saved"
            }
            Text(
                text = keySummary,
                style = MaterialTheme.typography.labelSmall,
                color = if (!provider.kind.requiresApiKey || provider.maskedKeyPreview.isNotBlank()) JarvisColors.TextSecondary else JarvisColors.StatusWarning,
                modifier = Modifier.weight(1f)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onTest,
                    enabled = !isTesting && (!provider.kind.requiresApiKey || provider.maskedKeyPreview.isNotBlank())
                ) {
                    Text(if (isTesting) "Testing..." else "Test Connection", color = JarvisColors.AccentIce)
                }
                if (!provider.isBuiltInNative) {
                    TextButton(onClick = onUpdateKey) {
                        Icon(Icons.Outlined.Key, contentDescription = null, tint = JarvisColors.AccentSilver, modifier = Modifier.size(16.dp))
                        Text(if (provider.maskedKeyPreview.isNotBlank()) " Update Key" else " Add Key", color = JarvisColors.AccentSilver)
                    }
                    if (provider.maskedKeyPreview.isNotBlank()) {
                        TextButton(onClick = onRemoveKey) {
                            Text("Remove", color = JarvisColors.StatusDanger)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceProviderEditorDialog(
    initial: VoiceProviderConfig?,
    nextPriority: Int,
    onDismiss: () -> Unit,
    onSaveAndVerify: (
        kind: VoiceProviderKind,
        name: String,
        endpoint: String,
        sttModel: String,
        ttsModel: String,
        realtimeModel: String,
        capabilities: Set<VoiceCapability>,
        rawApiKey: String?,
        priority: Int
    ) -> Unit
) {
    val editableKinds = remember { VoiceProviderKind.entries.filterNot { it == VoiceProviderKind.ANDROID_NATIVE } }
    var kind by remember(initial) { mutableStateOf(initial?.kind ?: VoiceProviderKind.OPENAI_AUDIO) }
    var name by remember(initial, kind) { mutableStateOf(initial?.displayName ?: kind.displayTitle) }
    var endpoint by remember(initial, kind) { mutableStateOf(initial?.endpointUrl ?: kind.defaultEndpoint) }
    var sttModel by remember(initial, kind) { mutableStateOf(initial?.sttModel ?: kind.defaultSttModel) }
    var ttsModel by remember(initial, kind) { mutableStateOf(initial?.ttsModel ?: kind.defaultTtsModel) }
    var realtimeModel by remember(initial, kind) { mutableStateOf(initial?.realtimeModel ?: kind.defaultRealtimeModel) }
    var caps by remember(initial, kind) { mutableStateOf(initial?.supportedCapabilities ?: kind.maxSupportedCapabilities) }
    var apiKey by remember { mutableStateOf("") }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.SurfaceElevated,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (initial == null) "Add Voice API Provider" else "Edit ${initial.displayName}",
                    color = JarvisColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (initial == null) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        editableKinds.forEach { item ->
                            SelectableHudChip(
                                label = item.displayTitle,
                                selected = item == kind,
                                onClick = { kind = item }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Provider Name") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it },
                    label = { Text("Base Endpoint URL") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("Supported Capabilities", style = MaterialTheme.typography.labelMedium, color = JarvisColors.TextSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    kind.maxSupportedCapabilities.forEach { cap ->
                        val active = cap in caps
                        SelectableHudChip(
                            label = cap.label,
                            selected = active,
                            onClick = {
                                val next = if (active) caps - cap else caps + cap
                                if (next.isNotEmpty()) caps = next
                            }
                        )
                    }
                }

                if (VoiceCapability.STT in caps) {
                    OutlinedTextField(
                        value = sttModel,
                        onValueChange = { sttModel = it },
                        label = { Text("STT Model ID") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (VoiceCapability.TTS in caps) {
                    OutlinedTextField(
                        value = ttsModel,
                        onValueChange = { ttsModel = it },
                        label = { Text("TTS Model ID") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (VoiceCapability.REALTIME_VOICE in caps) {
                    OutlinedTextField(
                        value = realtimeModel,
                        onValueChange = { realtimeModel = it },
                        label = { Text("Real-Time Voice Model ID") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text(if (initial == null || initial.maskedKeyPreview.isBlank()) "API Key (encrypted)" else "Replace API Key (optional)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) {
                    Text("Cancel", color = JarvisColors.TextSecondary)
                }
                val hasKey = apiKey.isNotBlank() || !initial?.maskedKeyPreview.isNullOrBlank() || !kind.requiresApiKey
                Button(
                    onClick = {
                        onSaveAndVerify(
                            kind,
                            name,
                            endpoint,
                            sttModel,
                            ttsModel,
                            realtimeModel,
                            caps,
                            apiKey.takeIf { it.isNotBlank() },
                            initial?.priority ?: nextPriority
                        )
                    },
                    enabled = endpoint.isNotBlank() && hasKey,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.PureWhite,
                        contentColor = JarvisColors.Obsidian
                    )
                ) {
                    Text("Save & Test")
                }
            }
        }
    )
}

@Composable
private fun VoiceApiKeyDialog(
    providerName: String,
    hasExistingKey: Boolean,
    onDismiss: () -> Unit,
    onSaveAndVerify: (newRawKey: String) -> Unit
) {
    var rawKey by remember { mutableStateOf("") }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.SurfaceElevated,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (hasExistingKey) "Update $providerName Key" else "Add $providerName Key",
                    color = JarvisColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Stored inside EncryptedKeyVault (AES-256-GCM) and tested before marking Connected.",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.TextSecondary
                )
                OutlinedTextField(
                    value = rawKey,
                    onValueChange = { rawKey = it },
                    label = { Text("$providerName API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) {
                    Text("Cancel", color = JarvisColors.TextSecondary)
                }
                Button(
                    onClick = { onSaveAndVerify(rawKey) },
                    enabled = rawKey.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.PureWhite,
                        contentColor = JarvisColors.Obsidian
                    )
                ) {
                    Text("Save & Test")
                }
            }
        }
    )
}
