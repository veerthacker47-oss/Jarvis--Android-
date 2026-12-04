package com.jarvis.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.agents.ApprovalDecision
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.scheduling.ParsedReminderSchedule
import com.jarvis.assistant.ui.agents.AgentsManagerSheet
import com.jarvis.assistant.ui.assistant.MemoryNotesRemindersSheet
import com.jarvis.assistant.ui.components.SensitiveActionDialog
import com.jarvis.assistant.ui.home.ConversationsSheet
import com.jarvis.assistant.ui.home.JarvisHomeScreen
import com.jarvis.assistant.ui.onboarding.ApiOnboardingScreen
import com.jarvis.assistant.ui.settings.PermissionWizardSheet
import com.jarvis.assistant.ui.settings.SettingsAndApiSheet
import com.jarvis.assistant.ui.state.ActiveModal
import com.jarvis.assistant.ui.state.JarvisMainViewModel
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.theme.JarvisColors
import java.time.Instant
import java.time.ZoneId

@Composable
fun JarvisRootScreen(
    uiState: JarvisUiState,
    viewModel: JarvisMainViewModel,
    onRequestMicrophonePermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestScreenCaptureConsent: () -> Unit
) {
    if (uiState.showOnboarding) {
        ApiOnboardingScreen(
            onSaveProvider = { kind, name, endpoint, model, key ->
                viewModel.saveProviderFromOnboardingOrSettings(
                    existingId = null,
                    kind = kind,
                    displayName = name,
                    endpointUrl = endpoint,
                    defaultModel = model,
                    voiceModel = model,
                    visionModel = model,
                    reasoningModel = model,
                    capabilities = setOf(
                        ModelCapability.CHAT,
                        ModelCapability.STREAMING,
                        ModelCapability.TOOL_CALLING
                    ),
                    priority = 1,
                    apiKeyInput = key
                )
            },
            onSkip = viewModel::dismissOnboarding
        )
        return
    }

    Box(modifier = Modifier.fillMaxSize()) {
        when (uiState.activeModal) {
            ActiveModal.NONE -> JarvisHomeScreen(
                uiState = uiState,
                onToggleAgentDashboard = viewModel::toggleAgentDashboard,
                onToggleRunExpanded = viewModel::toggleExpandedRun,
                onPauseOrResumeRun = viewModel::pauseOrResumeRun,
                onCancelRun = viewModel::cancelRun,
                onOpenModal = viewModel::openModal,
                onComposerChange = viewModel::updateComposerText,
                onSubmitMessage = viewModel::submitComposerMessage,
                onVoicePress = viewModel::onVoiceButtonPressed,
                onInterruptTurn = viewModel::interruptCurrentTurn,
                onDismissNotice = viewModel::clearStatusNotice
            )

            ActiveModal.HISTORY -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .navigationBarsPadding()
            ) {
                ConversationsSheet(
                    conversations = uiState.conversations,
                    activeConversationId = uiState.activeConversationId,
                    onSelect = viewModel::selectConversation,
                    onDelete = viewModel::deleteConversation,
                    onNewConversation = viewModel::startNewConversation,
                    onClose = viewModel::closeModal
                )
            }

            ActiveModal.AGENTS_MANAGER -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .navigationBarsPadding()
            ) {
                AgentsManagerSheet(
                    agents = uiState.agents,
                    onToggleEnabled = viewModel::toggleAgentEnabled,
                    onSaveAgent = viewModel::saveAgent,
                    onDeleteAgent = viewModel::deleteAgent,
                    onDispatchTask = viewModel::dispatchAgentTaskFromUi,
                    onClose = viewModel::closeModal
                )
            }

            ActiveModal.MEMORY_NOTES_REMINDERS -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .navigationBarsPadding()
            ) {
                MemoryNotesRemindersSheet(
                    uiState = uiState,
                    viewModel = viewModel,
                    onClose = viewModel::closeModal
                )
            }

            ActiveModal.SETTINGS_API -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .navigationBarsPadding()
            ) {
                SettingsAndApiSheet(
                    uiState = uiState,
                    viewModel = viewModel,
                    onRequestMicPermission = onRequestMicrophonePermission,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onRequestScreenCaptureConsent = onRequestScreenCaptureConsent,
                    onClose = viewModel::closeModal
                )
            }

            ActiveModal.PERMISSION_WIZARD -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .navigationBarsPadding()
            ) {
                PermissionWizardSheet(
                    uiState = uiState,
                    viewModel = viewModel,
                    onRequestMicPermission = onRequestMicrophonePermission,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onRequestScreenCaptureConsent = onRequestScreenCaptureConsent,
                    onClose = viewModel::closeModal
                )
            }
        }

        uiState.pendingApproval?.let { pending ->
            SensitiveActionDialog(
                request = pending,
                onApprove = { viewModel.resolvePendingApproval(ApprovalDecision.APPROVED) },
                onDeny = { viewModel.resolvePendingApproval(ApprovalDecision.REJECTED) },
                onCancelTask = { viewModel.resolvePendingApproval(ApprovalDecision.CANCELLED) }
            )
        }

        uiState.pendingReminderConfirmation?.let { schedule ->
            AmbiguousReminderConfirmationDialog(
                schedule = schedule,
                onConfirm = { title, hour24, minute ->
                    viewModel.confirmPendingReminder(
                        overrideTitle = title,
                        overrideHour24 = hour24,
                        overrideMinute = minute
                    )
                },
                onDismiss = viewModel::dismissPendingReminder
            )
        }
    }
}

@Composable
private fun AmbiguousReminderConfirmationDialog(
    schedule: ParsedReminderSchedule,
    onConfirm: (title: String, hour24: Int, minute: Int) -> Unit,
    onDismiss: () -> Unit
) {
    val initialZdt = remember(schedule) {
        val zone = runCatching { ZoneId.of(schedule.timezoneId) }.getOrDefault(ZoneId.systemDefault())
        Instant.ofEpochMilli(schedule.scheduledEpochMs).atZone(zone)
    }
    var title by remember(schedule) { mutableStateOf(schedule.title) }
    var hourText by remember(schedule) { mutableStateOf(initialZdt.hour.toString()) }
    var minuteText by remember(schedule) { mutableStateOf(initialZdt.minute.toString().padStart(2, '0')) }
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
        title = { Text("Confirm Reminder Time", color = JarvisColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Interpreted: ${schedule.formattedDateTime} (${schedule.recurrenceRule.label})",
                    style = MaterialTheme.typography.bodyMedium,
                    color = JarvisColors.AccentIce
                )
                if (!schedule.ambiguityReason.isNullOrBlank()) {
                    Text(
                        text = schedule.ambiguityReason,
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextSecondary
                    )
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Reminder Title") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = hourText,
                        onValueChange = { hourText = it.filter(Char::isDigit).take(2) },
                        label = { Text("Hour (0–23)") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = minuteText,
                        onValueChange = { minuteText = it.filter(Char::isDigit).take(2) },
                        label = { Text("Minute (0–59)") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) {
                    Text("Cancel", color = JarvisColors.TextSecondary)
                }
                Button(
                    onClick = {
                        val h = hourText.toIntOrNull()?.coerceIn(0, 23) ?: initialZdt.hour
                        val m = minuteText.toIntOrNull()?.coerceIn(0, 59) ?: initialZdt.minute
                        onConfirm(title, h, m)
                    },
                    enabled = title.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.PureWhite,
                        contentColor = JarvisColors.Obsidian
                    )
                ) {
                    Text("Confirm & Schedule")
                }
            }
        }
    )
}
