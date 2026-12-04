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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.automation.NotificationAccessPolicy
import com.jarvis.assistant.automation.PermissionCatalog
import com.jarvis.assistant.automation.PermissionItemId
import com.jarvis.assistant.automation.PermissionItemState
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
    onRequestNotificationPermission: () -> Unit,
    onRequestScreenCaptureConsent: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val snapshot = uiState.permissions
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
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("GUIDED PERMISSION WIZARD", style = MaterialTheme.typography.labelMedium, color = JarvisColors.AccentIce)
                Text("Device Capabilities & Privacy", style = MaterialTheme.typography.headlineSmall, color = JarvisColors.TextPrimary)
            }
            TextButton(onClick = viewModel::refreshPermissions) {
                Text("Refresh", color = JarvisColors.AccentSilver)
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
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
                                        PermissionItemId.MICROPHONE, PermissionItemId.NOTIFICATIONS -> "Grant Permission"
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
        }
    }
}
