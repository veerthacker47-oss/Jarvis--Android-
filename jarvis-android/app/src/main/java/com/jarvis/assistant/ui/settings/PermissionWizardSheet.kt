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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.automation.ContinuousAwarenessPolicy
import com.jarvis.assistant.automation.NotificationAccessPolicy
import com.jarvis.assistant.automation.PermissionCatalog
import com.jarvis.assistant.automation.PermissionItemId
import com.jarvis.assistant.automation.PermissionItemState
import com.jarvis.assistant.domain.model.WhatsAppWatchRule
import com.jarvis.assistant.ui.state.JarvisMainViewModel
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.state.PermissionStatusChecker
import com.jarvis.assistant.ui.theme.JarvisColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PermissionWizardSheet(
    uiState: JarvisUiState,
    viewModel: JarvisMainViewModel,
    onRequestMicPermission: () -> Unit,
    onRequestCameraPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestScreenCaptureConsent: () -> Unit,
    onClose: () -> Unit,
    listState: LazyListState = rememberLazyListState()
) {
    val context = LocalContext.current
    val snapshot = uiState.permissions
    var editingWhatsAppRule by remember { mutableStateOf<WhatsAppWatchRule?>(null) }
    var showWhatsAppRuleDialog by remember { mutableStateOf(false) }
    val items = PermissionItemId.entries
    val resolvedCount = items.count {
        PermissionCatalog.evaluateState(it, snapshot) != PermissionItemState.NOT_GRANTED
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(JarvisColors.Obsidian)
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose, modifier = Modifier.size(40.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = JarvisColors.PureWhite)
            }
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("GUIDED PERMISSION WIZARD", style = MaterialTheme.typography.labelMedium, color = JarvisColors.AccentIce)
                Text("Device Capabilities & Privacy", style = MaterialTheme.typography.headlineSmall, color = JarvisColors.TextPrimary)
            }
            TextButton(onClick = viewModel::refreshPermissions) {
                Text("Refresh", color = JarvisColors.AccentSilver)
            }
        }

        Text(
            text = "J.A.R.V.I.S. requests Android 16 permissions only when needed. Declining any optional permission never breaks chat, online AI routing, notes, or reminders.",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.TextSecondary
        )

        Spacer(modifier = Modifier.height(8.dp))

        LinearProgressIndicator(
            progress = { resolvedCount.toFloat() / items.size.toFloat() },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp)),
            color = JarvisColors.PureWhite,
            trackColor = JarvisColors.Hairline
        )
        Text(
            text = "$resolvedCount of ${items.size} configured or reviewed",
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.TextMuted,
            modifier = Modifier.padding(top = 4.dp)
        )

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 10.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            itemsIndexed(items, key = { _, item -> item.name }) { index, item ->
                val state = PermissionCatalog.evaluateState(item, snapshot)
                val statusColor = when (state) {
                    PermissionItemState.GRANTED -> JarvisColors.StatusPositive
                    PermissionItemState.DECLINED_OPTIONAL -> JarvisColors.AccentIce
                    PermissionItemState.NOT_GRANTED -> JarvisColors.StatusWarning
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${index + 1}. ${item.title}",
                            style = MaterialTheme.typography.titleMedium,
                            color = JarvisColors.TextPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = state.label,
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor
                        )
                    }

                    Text(
                        text = item.rationale,
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextSecondary
                    )
                    Text(
                        text = "If declined: ${item.declinedImpact}",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.TextMuted
                    )

                    if (item == PermissionItemId.OVERLAY && snapshot.overlayGranted) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Show floating HUD overlay during active tasks",
                                style = MaterialTheme.typography.bodySmall,
                                color = JarvisColors.TextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = snapshot.overlayFeatureEnabled,
                                onCheckedChange = { viewModel.setOverlayEnabled(it) }
                            )
                        }
                    }

                    if (item == PermissionItemId.NOTIFICATION_LISTENER && snapshot.notificationAccessEnabled) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Enable Notification Reader (OTPs redacted)",
                                style = MaterialTheme.typography.bodySmall,
                                color = JarvisColors.TextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = snapshot.notificationPolicyEnabled,
                                onCheckedChange = { viewModel.setNotificationReaderEnabled(it) }
                            )
                        }
                        Text(
                            text = "Allowed apps (tap to toggle):",
                            style = MaterialTheme.typography.labelSmall,
                            color = JarvisColors.TextMuted
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            NotificationAccessPolicy.DEFAULT_ALLOWED_PACKAGES.forEach { pkg ->
                                val active = pkg in snapshot.notificationAllowedPackages
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceElevated)
                                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                        .clickable { viewModel.setNotificationPackageAllowed(pkg, !active) }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = pkg.substringAfterLast("."),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary
                                    )
                                }
                            }
                        }
                    }

                    if (item == PermissionItemId.SCREEN_CAPTURE && snapshot.screenCaptureNeedsReauth) {
                        Text(
                            text = "Note: Android invalidates single-use screen capture consent after capture/restart; re-authorize cleanly when prompted.",
                            style = MaterialTheme.typography.labelSmall,
                            color = JarvisColors.StatusWarning
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (state != PermissionItemState.GRANTED) {
                            Button(
                                onClick = {
                                    viewModel.clearDeclinedOptionalPermission(item)
                                    when (item) {
                                        PermissionItemId.MICROPHONE -> onRequestMicPermission()
                                        PermissionItemId.CAMERA -> onRequestCameraPermission()
                                        PermissionItemId.NOTIFICATIONS -> onRequestNotificationPermission()
                                        PermissionItemId.ACCESSIBILITY -> PermissionStatusChecker.openAccessibilitySettings(context)
                                        PermissionItemId.OVERLAY -> PermissionStatusChecker.openOverlaySettings(context)
                                        PermissionItemId.SCREEN_CAPTURE -> onRequestScreenCaptureConsent()
                                        PermissionItemId.NOTIFICATION_LISTENER -> PermissionStatusChecker.openNotificationListenerSettings(context)
                                        PermissionItemId.EXACT_ALARMS -> PermissionStatusChecker.openExactAlarmSettings(context)
                                        PermissionItemId.BATTERY_BACKGROUND -> PermissionStatusChecker.openBatteryOptimizationSettings(context)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = JarvisColors.PureWhite,
                                    contentColor = JarvisColors.Obsidian
                                )
                            ) {
                                Text(
                                    text = when (item) {
                                        PermissionItemId.MICROPHONE,
                                        PermissionItemId.CAMERA,
                                        PermissionItemId.NOTIFICATIONS -> "Grant Permission"
                                        PermissionItemId.SCREEN_CAPTURE -> "Authorize Session"
                                        else -> "Open System Settings"
                                    }
                                )
                            }

                            if (item.optional && state != PermissionItemState.DECLINED_OPTIONAL) {
                                OutlinedButton(onClick = { viewModel.declineOptionalPermission(item) }) {
                                    Text("Decline / Skip", color = JarvisColors.TextSecondary)
                                }
                            }
                        } else if (item == PermissionItemId.SCREEN_CAPTURE) {
                            OutlinedButton(onClick = viewModel::revokeScreenCaptureConsent) {
                                Text("Revoke Screen Capture", color = JarvisColors.StatusDanger)
                            }
                        }
                    }
                }
            }

            item(key = "continuous-awareness-controls") {
                ContinuousAwarenessControlsCard(
                    uiState = uiState,
                    onToggleAwareness = viewModel::setContinuousAwarenessEnabled,
                    onPauseAwareness = { viewModel.pauseContinuousAwareness() },
                    onResumeAwareness = viewModel::resumeContinuousAwareness,
                    onToggleAuthorizedPackage = viewModel::setAwarenessPackageAuthorized,
                    onUpdateReelLimits = viewModel::updateReelLimits,
                    onToggleRuleEnabled = viewModel::toggleWhatsAppRuleEnabled,
                    onToggleRuleAutoSend = viewModel::toggleWhatsAppRuleAutoSend,
                    onEditRule = { rule ->
                        editingWhatsAppRule = rule
                        showWhatsAppRuleDialog = true
                    },
                    onAddRule = {
                        editingWhatsAppRule = null
                        showWhatsAppRuleDialog = true
                    },
                    onDeleteRule = viewModel::deleteWhatsAppWatchRule
                )
            }
        }
    }

    if (showWhatsAppRuleDialog) {
        WhatsAppRuleEditorDialog(
            initial = editingWhatsAppRule,
            onDismiss = { showWhatsAppRuleDialog = false },
            onSave = { name, contactFilter, keywordsRaw, replyTemplate, autoSendApproved, captureNotes ->
                viewModel.saveWhatsAppWatchRule(
                    existingId = editingWhatsAppRule?.id,
                    name = name,
                    contactOrGroupFilter = contactFilter,
                    keywordsRaw = keywordsRaw,
                    replyTemplate = replyTemplate,
                    autoSendApproved = autoSendApproved,
                    captureNotesAutomatically = captureNotes
                )
                showWhatsAppRuleDialog = false
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContinuousAwarenessControlsCard(
    uiState: JarvisUiState,
    onToggleAwareness: (Boolean) -> Unit,
    onPauseAwareness: () -> Unit,
    onResumeAwareness: () -> Unit,
    onToggleAuthorizedPackage: (String, Boolean) -> Unit,
    onUpdateReelLimits: (Int, Int) -> Unit,
    onToggleRuleEnabled: (String) -> Unit,
    onToggleRuleAutoSend: (String) -> Unit,
    onEditRule: (WhatsAppWatchRule) -> Unit,
    onAddRule: () -> Unit,
    onDeleteRule: (String) -> Unit
) {
    val snapshot = uiState.permissions
    val isPaused = snapshot.awarenessPausedUntilMs > System.currentTimeMillis()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "CONTINUOUS AWARENESS & AUTOMATION RULES",
            style = MaterialTheme.typography.labelMedium,
            color = JarvisColors.AccentIce
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Continuous Screen & Cross-App Awareness",
                    style = MaterialTheme.typography.titleMedium,
                    color = JarvisColors.TextPrimary
                )
                Text(
                    text = "Observes ONLY explicitly authorized foreground apps (including Samsung One UI Home, Chrome, WhatsApp, Instagram — never passwords, OTPs, or banking screens).",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextSecondary
                )
            }
            Switch(
                checked = snapshot.continuousAwarenessEnabled,
                onCheckedChange = onToggleAwareness
            )
        }
        if (snapshot.continuousAwarenessEnabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isPaused) {
                    val minsLeft = ((snapshot.awarenessPausedUntilMs - System.currentTimeMillis()) / 60_000L).coerceAtLeast(1L)
                    Text(
                        text = "Paused (${minsLeft}m left)",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.StatusWarning,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = onResumeAwareness) {
                        Text("Resume", color = JarvisColors.PureWhite)
                    }
                } else {
                    Text(
                        text = "Active for authorized apps",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.StatusPositive,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = onPauseAwareness) {
                        Text("Pause 1h", color = JarvisColors.AccentSilver)
                    }
                }
            }
        }

        Text(
            text = "Authorized foreground apps (tap to toggle):",
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.TextMuted
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ContinuousAwarenessPolicy.KNOWN_AWARENESS_PACKAGES.forEach { (pkg, label) ->
                val active = pkg in snapshot.authorizedAwarenessPackages
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceElevated)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                        .clickable { onToggleAuthorizedPackage(pkg, !active) }
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary
                    )
                }
            }
        }

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 4.dp))

        Text(
            text = "Instagram Reels Research Bounds",
            style = MaterialTheme.typography.titleMedium,
            color = JarvisColors.TextPrimary
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Max Reels / session: ${uiState.maxReelsPerSession}",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { onUpdateReelLimits(uiState.maxReelsPerSession - 1, uiState.maxReelDurationMinutes) },
                    enabled = uiState.maxReelsPerSession > 1
                ) { Text("-", color = JarvisColors.PureWhite) }
                OutlinedButton(
                    onClick = { onUpdateReelLimits(uiState.maxReelsPerSession + 1, uiState.maxReelDurationMinutes) },
                    enabled = uiState.maxReelsPerSession < 20
                ) { Text("+", color = JarvisColors.PureWhite) }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Max session duration: ${uiState.maxReelDurationMinutes} min",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { onUpdateReelLimits(uiState.maxReelsPerSession, uiState.maxReelDurationMinutes - 1) },
                    enabled = uiState.maxReelDurationMinutes > 1
                ) { Text("-", color = JarvisColors.PureWhite) }
                OutlinedButton(
                    onClick = { onUpdateReelLimits(uiState.maxReelsPerSession, uiState.maxReelDurationMinutes + 1) },
                    enabled = uiState.maxReelDurationMinutes < 15
                ) { Text("+", color = JarvisColors.PureWhite) }
            }
        }

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 4.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "WhatsApp Watch Rules (${uiState.whatsAppWatchRules.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = JarvisColors.TextPrimary
                )
                Text(
                    text = "Important messages (e.g., tuition, homework) always capture notes cleanly. Direct auto-reply runs ONLY if explicitly approved below.",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.TextMuted
                )
            }
            OutlinedButton(onClick = onAddRule) {
                Icon(Icons.Outlined.Add, contentDescription = null, tint = JarvisColors.PureWhite, modifier = Modifier.size(16.dp))
                Text(" Rule", color = JarvisColors.PureWhite)
            }
        }

        uiState.whatsAppWatchRules.forEach { rule ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(JarvisColors.SurfaceElevated)
                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(rule.name, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                        val filterDesc = buildString {
                            if (rule.contactOrGroupFilter.isNotBlank()) append("From: ${rule.contactOrGroupFilter}")
                            if (rule.topicKeywords.isNotEmpty()) {
                                if (isNotEmpty()) append(" • ")
                                append("Keywords: ${rule.topicKeywords.joinToString(", ")}")
                            }
                        }.ifBlank { "Matches all incoming WhatsApp notifications" }
                        Text(filterDesc, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                    }
                    IconButton(onClick = { onEditRule(rule) }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Outlined.Edit, contentDescription = "Edit Rule", tint = JarvisColors.TextSecondary)
                    }
                    IconButton(onClick = { onDeleteRule(rule.id) }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Rule", tint = JarvisColors.StatusDanger)
                    }
                    Switch(checked = rule.enabled, onCheckedChange = { onToggleRuleEnabled(rule.id) })
                }
                Text(
                    text = "Template: ${rule.replyTemplate.ifBlank { "(Draft notification summary only)" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextSecondary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (rule.autoSendApproved) "Auto-send via Android Direct Reply ARMED" else "Draft-only (safe default)",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (rule.autoSendApproved) JarvisColors.StatusWarning else JarvisColors.TextMuted,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = rule.autoSendApproved, onCheckedChange = { onToggleRuleAutoSend(rule.id) })
                }
            }
        }
    }
}

@Composable
private fun WhatsAppRuleEditorDialog(
    initial: WhatsAppWatchRule?,
    onDismiss: () -> Unit,
    onSave: (
        name: String,
        contactFilter: String,
        keywordsRaw: String,
        replyTemplate: String,
        autoSendApproved: Boolean,
        captureNotesAutomatically: Boolean
    ) -> Unit
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var contactFilter by remember(initial) { mutableStateOf(initial?.contactOrGroupFilter.orEmpty()) }
    var keywordsRaw by remember(initial) { mutableStateOf(initial?.topicKeywords?.joinToString(", ").orEmpty()) }
    var replyTemplate by remember(initial) { mutableStateOf(initial?.replyTemplate.orEmpty()) }
    var autoSendApproved by remember(initial) { mutableStateOf(initial?.autoSendApproved ?: false) }
    var captureNotes by remember(initial) { mutableStateOf(initial?.captureNotesAutomatically ?: true) }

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
                    text = if (initial == null) "Add WhatsApp Watch Rule" else "Edit WhatsApp Rule",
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
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Rule Name (e.g. Tuition Updates)") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = contactFilter,
                    onValueChange = { contactFilter = it },
                    label = { Text("Sender / Group contains (optional)") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = keywordsRaw,
                    onValueChange = { keywordsRaw = it },
                    label = { Text("Keywords (comma-separated)") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = replyTemplate,
                    onValueChange = { replyTemplate = it },
                    label = { Text("Reply Template (optional)") },
                    minLines = 2,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Save matching messages as Notes", style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary, modifier = Modifier.weight(1f))
                    Switch(checked = captureNotes, onCheckedChange = { captureNotes = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Pre-approve automatic Direct Reply (OTPs always blocked)", style = MaterialTheme.typography.bodySmall, color = JarvisColors.StatusWarning, modifier = Modifier.weight(1f))
                    Switch(checked = autoSendApproved, onCheckedChange = { autoSendApproved = it })
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onSave(name, contactFilter, keywordsRaw, replyTemplate, autoSendApproved, captureNotes) },
                    enabled = name.isNotBlank() || keywordsRaw.isNotBlank() || contactFilter.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Save Rule")
                }
            }
        }
    )
}
