package com.jarvis.assistant.ui.agents

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.AgentRun
import com.jarvis.assistant.domain.model.AgentRunStatus
import com.jarvis.assistant.ui.theme.JarvisColors

@Composable
fun AgentActivityDashboard(
    runs: List<AgentRun>,
    agents: List<AgentDefinition>,
    expandedRunId: String?,
    onToggleRunExpanded: (String) -> Unit,
    onPauseOrResume: (String) -> Unit,
    onCancel: (String) -> Unit,
    onOpenAgentsManager: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(14.dp))
            .padding(12.dp)
            .animateContentSize()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "AGENT ACTIVITY",
                    style = MaterialTheme.typography.labelMedium,
                    color = JarvisColors.TextSecondary
                )
                val enabledCount = agents.count { it.enabled }
                val activeCount = runs.count { !it.status.isTerminal }
                Text(
                    text = "$activeCount active / $enabledCount agents enabled",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextMuted
                )
            }
            TextButton(onClick = onOpenAgentsManager) {
                Text("Configure Agents", color = JarvisColors.AccentSilver)
            }
        }

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 8.dp))

        if (runs.isEmpty()) {
            Text(
                text = "No tasks are currently running. When J.A.R.V.I.S. delegates work to an agent, live progress, tools used, outputs, errors, and pause/cancel controls appear here without leaving the home screen.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary,
                modifier = Modifier.padding(vertical = 6.dp)
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(runs, key = { it.id }) { run ->
                    AgentRunCard(
                        run = run,
                        expanded = expandedRunId == run.id,
                        onToggleExpand = { onToggleRunExpanded(run.id) },
                        onPauseOrResume = { onPauseOrResume(run.id) },
                        onCancel = { onCancel(run.id) }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentRunCard(
    run: AgentRun,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onPauseOrResume: () -> Unit,
    onCancel: () -> Unit
) {
    val statusColor = when (run.status) {
        AgentRunStatus.QUEUED -> JarvisColors.AccentIce
        AgentRunStatus.RUNNING, AgentRunStatus.PLANNING -> JarvisColors.AccentSilver
        AgentRunStatus.WAITING_APPROVAL, AgentRunStatus.PAUSED, AgentRunStatus.INTERRUPTED -> JarvisColors.StatusWarning
        AgentRunStatus.COMPLETED -> JarvisColors.StatusPositive
        AgentRunStatus.FAILED, AgentRunStatus.CANCELLED -> JarvisColors.StatusDanger
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(JarvisColors.SurfaceElevated)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
            .clickable(onClick = onToggleExpand)
            .padding(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = run.agentName,
                        style = MaterialTheme.typography.titleMedium,
                        color = JarvisColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = run.status.label.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        fontWeight = FontWeight.Medium
                    )
                }
                Text(
                    text = run.taskTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextSecondary,
                    maxLines = if (expanded) 4 else 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!run.status.isTerminal) {
                IconButton(onClick = onPauseOrResume, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = if (run.status == AgentRunStatus.PAUSED || run.status == AgentRunStatus.INTERRUPTED) {
                            Icons.Outlined.PlayArrow
                        } else {
                            Icons.Outlined.Pause
                        },
                        contentDescription = if (run.status == AgentRunStatus.PAUSED || run.status == AgentRunStatus.INTERRUPTED) "Resume" else "Pause",
                        tint = JarvisColors.TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(onClick = onCancel, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Cancel",
                        tint = JarvisColors.StatusDanger,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Icon(
                imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = JarvisColors.TextMuted,
                modifier = Modifier.size(20.dp)
            )
        }

        Spacer(modifier = Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { run.progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp)),
            color = statusColor,
            trackColor = JarvisColors.Hairline
        )

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Step ${run.currentStep}/${run.totalSteps}: ${run.taskDescription}",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextSecondary
                )

                if (run.toolsUsed.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        run.toolsUsed.forEach { tool ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(JarvisColors.SurfaceCard)
                                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = tool.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisColors.AccentIce
                                )
                            }
                        }
                    }
                }

                run.outputSummary?.let { output ->
                    Text(
                        text = "Output: $output",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextPrimary
                    )
                }

                run.errorMessage?.let { err ->
                    Text(
                        text = "Error: $err",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.StatusDanger
                    )
                }

                if (run.stepLog.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(JarvisColors.Obsidian)
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        run.stepLog.takeLast(6).forEach { entry ->
                            Text(
                                text = entry,
                                style = MaterialTheme.typography.labelSmall,
                                color = JarvisColors.TextSecondary
                            )
                        }
                    }
                }
            }
        }
    }
}
