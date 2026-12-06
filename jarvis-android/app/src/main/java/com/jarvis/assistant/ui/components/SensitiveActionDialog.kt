package com.jarvis.assistant.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.SensitiveActionRequest
import com.jarvis.assistant.ui.theme.JarvisColors

@Composable
fun SensitiveActionDialog(
    request: SensitiveActionRequest,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
    onCancelTask: () -> Unit = onDeny
) {
    AlertDialog(
        onDismissRequest = onDeny,
        containerColor = JarvisColors.SurfaceElevated,
        titleContentColor = JarvisColors.TextPrimary,
        textContentColor = JarvisColors.TextSecondary,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "CONFIRMATION REQUIRED",
                        style = MaterialTheme.typography.labelMedium,
                        color = JarvisColors.StatusWarning
                    )
                    Text(
                        text = request.category.label,
                        style = MaterialTheme.typography.headlineSmall,
                        color = JarvisColors.TextPrimary
                    )
                }
                IconButton(onClick = onDeny, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Agent: ${request.agentName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.AccentIce
                )
                Text(
                    text = request.summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = JarvisColors.TextPrimary
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(JarvisColors.SurfaceDark)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Target: ${request.targetAppOrResource}",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextSecondary
                    )
                    if (request.requiredPermissions.isNotEmpty()) {
                        Text(
                            text = "Permissions: ${request.requiredPermissions.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = JarvisColors.TextMuted
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "No restricted external action executes without your explicit approval.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextMuted
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onCancelTask) {
                    Text("Cancel Task", color = JarvisColors.StatusDanger)
                }
                OutlinedButton(onClick = onDeny) {
                    Text("Reject", color = JarvisColors.TextSecondary)
                }
                Button(
                    onClick = onApprove,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.PureWhite,
                        contentColor = JarvisColors.Obsidian
                    )
                ) {
                    Text("Approve")
                }
            }
        }
    )
}
