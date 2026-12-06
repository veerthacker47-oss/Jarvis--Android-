package com.jarvis.assistant.ui.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.BookmarkAdded
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.EventNote
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.BrowserResearchHistoryEntry
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.time.IstTime
import com.jarvis.assistant.ui.state.ActiveModal
import com.jarvis.assistant.ui.state.JarvisMainViewModel
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.theme.JarvisColors

private enum class ReportViewMode(val label: String) {
    OUTCOMES("Outcomes"),
    KNOWLEDGE("Knowledge"),
    BROWSER_LOG("Sources")
}

@Composable
fun ExecutionReportSheet(
    uiState: JarvisUiState,
    viewModel: JarvisMainViewModel,
    listState: LazyListState = rememberLazyListState(),
    onBack: () -> Unit
) {
    val report = uiState.returnReport
    val uriHandler = LocalUriHandler.current
    var viewMode by remember { mutableStateOf(ReportViewMode.OUTCOMES) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(JarvisColors.Obsidian)
            .padding(16.dp)
    ) {
        // Header with top-left Back arrow (<-)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(40.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back",
                    tint = JarvisColors.PureWhite
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "RETURN REPORT",
                    style = MaterialTheme.typography.labelMedium,
                    color = JarvisColors.AccentIce
                )
                Text(
                    text = "Task Outcomes & Sources",
                    style = MaterialTheme.typography.headlineSmall,
                    color = JarvisColors.TextPrimary
                )
            }
            OutlinedButton(onClick = { viewModel.openModal(ActiveModal.TASK_PLANNER) }) {
                Icon(Icons.Outlined.EventNote, contentDescription = null, tint = JarvisColors.PureWhite, modifier = Modifier.size(16.dp))
                Text(" Planner", color = JarvisColors.PureWhite)
            }
        }

        // Report metadata & IST stamp
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Zone: ${uiState.activeTimeZoneLabel}",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.AccentIce
            )
            if (report != null) {
                Text(
                    text = "Updated ${IstTime.formatClock(report.generatedAtMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.TextMuted
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Summary counts strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ReportCountTile(
                label = "Completed",
                count = report?.completedTasks?.size ?: 0,
                color = JarvisColors.StatusPositive,
                modifier = Modifier.weight(1f)
            )
            ReportCountTile(
                label = "Running",
                count = report?.inProgressTasks?.size ?: 0,
                color = JarvisColors.AccentSilver,
                modifier = Modifier.weight(1f)
            )
            ReportCountTile(
                label = "Pending",
                count = report?.pendingTasks?.size ?: 0,
                color = JarvisColors.AccentIce,
                modifier = Modifier.weight(1f)
            )
            ReportCountTile(
                label = "Blocked",
                count = report?.interruptedOrFailedTasks?.size ?: 0,
                color = JarvisColors.StatusDanger,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Awareness & Knowledge summary strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ReportCountTile(
                label = "Knowledge",
                count = uiState.capturedKnowledge.size,
                color = JarvisColors.AccentIce,
                modifier = Modifier.weight(1f)
            )
            ReportCountTile(
                label = "Cross-App",
                count = uiState.crossAppGroups.size,
                color = JarvisColors.AccentSilver,
                modifier = Modifier.weight(1f)
            )
            ReportCountTile(
                label = "WhatsApp",
                count = uiState.whatsAppActionLogs.size,
                color = JarvisColors.PureWhite,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Action bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { viewModel.markReturnReportReviewed() },
                enabled = (report?.unreadCompletionCount ?: 0) > 0,
                colors = ButtonDefaults.buttonColors(
                    containerColor = JarvisColors.PureWhite,
                    contentColor = JarvisColors.Obsidian
                )
            ) {
                Icon(Icons.Outlined.DoneAll, contentDescription = null, modifier = Modifier.size(16.dp))
                Text(" Mark Reviewed")
            }
            OutlinedButton(
                onClick = { viewModel.exportReportToNotes() },
                enabled = uiState.scheduledTasks.isNotEmpty()
            ) {
                Icon(Icons.Outlined.BookmarkAdded, contentDescription = null, tint = JarvisColors.PureWhite, modifier = Modifier.size(16.dp))
                Text(" Save Note", color = JarvisColors.PureWhite)
            }
            Spacer(modifier = Modifier.weight(1f))
            TextButton(onClick = { viewModel.openModal(ActiveModal.MEMORY_NOTES_REMINDERS) }) {
                Text("Open Notes", color = JarvisColors.AccentSilver)
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ReportViewMode.entries.forEach { mode ->
                val selected = mode == viewMode
                val text = when (mode) {
                    ReportViewMode.OUTCOMES -> mode.label
                    ReportViewMode.KNOWLEDGE -> "${mode.label} (${uiState.capturedKnowledge.size})"
                    ReportViewMode.BROWSER_LOG -> "${mode.label} (${uiState.browserResearchHistory.size})"
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                        .clickable { viewMode = mode }
                        .padding(vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary
                    )
                }
            }
        }

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 8.dp))

        when (viewMode) {
            ReportViewMode.BROWSER_LOG -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (uiState.browserResearchHistory.isEmpty()) {
                        item {
                            EmptyReportNotice("No web/browser research visits recorded yet.")
                        }
                    } else {
                        items(uiState.browserResearchHistory, key = { it.id }) { entry ->
                            BrowserHistoryCard(
                                entry = entry,
                                onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } }
                            )
                        }
                    }
                }
            }

            ReportViewMode.KNOWLEDGE -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (uiState.capturedKnowledge.isEmpty() && uiState.crossAppGroups.isEmpty() && uiState.whatsAppActionLogs.isEmpty()) {
                        item {
                            EmptyReportNotice("No automatic knowledge findings, cross-app links, or WhatsApp awareness logs recorded yet.")
                        }
                    } else {
                        if (uiState.crossAppGroups.isNotEmpty()) {
                            item { SectionHeading("CROSS-APP RESEARCH SYNTHESES (${uiState.crossAppGroups.size})", JarvisColors.AccentIce) }
                            items(uiState.crossAppGroups, key = { "rep-grp-${it.groupId}" }) { group ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(JarvisColors.SurfaceElevated)
                                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text("${group.topic} • ${group.distinctApps.joinToString(", ")}", style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                                    Text(group.combinedSummary, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                                }
                            }
                        }

                        if (uiState.capturedKnowledge.isNotEmpty()) {
                            item { SectionHeading("CAPTURED FINDINGS (${uiState.capturedKnowledge.size})", JarvisColors.StatusPositive) }
                            items(uiState.capturedKnowledge, key = { "rep-know-${it.id}" }) { item ->
                                CapturedKnowledgeReportCard(
                                    item = item,
                                    onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } }
                                )
                            }
                        }

                        if (uiState.whatsAppActionLogs.isNotEmpty()) {
                            item { SectionHeading("WHATSAPP AWARENESS (${uiState.whatsAppActionLogs.size})", JarvisColors.AccentSilver) }
                            items(uiState.whatsAppActionLogs.take(25), key = { "rep-wa-${it.id}" }) { log ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(JarvisColors.SurfaceDark)
                                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                        .padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text("${log.senderOrGroup} • ${log.outcomeStatus.label}", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                                    Text(log.messagePreview, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                                    if (log.draftedReply.isNotBlank()) {
                                        Text("Draft: ${log.draftedReply}", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentSilver)
                                    }
                                    Text("${log.outcomeNote} • ${IstTime.formatShort(log.observedAtMs)}", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextMuted)
                                }
                            }
                        }
                    }
                }
            }

            ReportViewMode.OUTCOMES -> {
                LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val r = report
                if (r == null || (r.completedTasks.isEmpty() && r.inProgressTasks.isEmpty() && r.pendingTasks.isEmpty() && r.interruptedOrFailedTasks.isEmpty())) {
                    item {
                        EmptyReportNotice("No autonomous task execution results recorded yet. Schedule tasks in the Planner to review outcomes when you return.")
                    }
                } else {
                    if (r.completedTasks.isNotEmpty()) {
                        item { SectionHeading("COMPLETED (${r.completedTasks.size})", JarvisColors.StatusPositive) }
                        items(r.completedTasks, key = { "done-${it.id}" }) { task ->
                            ReportTaskDetailCard(
                                task = task,
                                accentColor = JarvisColors.StatusPositive,
                                onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                                onRetryOrResume = null
                            )
                        }
                    }

                    if (r.inProgressTasks.isNotEmpty()) {
                        item { SectionHeading("IN PROGRESS (${r.inProgressTasks.size})", JarvisColors.AccentSilver) }
                        items(r.inProgressTasks, key = { "run-${it.id}" }) { task ->
                            ReportTaskDetailCard(
                                task = task,
                                accentColor = JarvisColors.AccentSilver,
                                onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                                onRetryOrResume = null
                            )
                        }
                    }

                    if (r.pendingTasks.isNotEmpty()) {
                        item { SectionHeading("PENDING / WAITING (${r.pendingTasks.size})", JarvisColors.AccentIce) }
                        items(r.pendingTasks, key = { "pend-${it.id}" }) { task ->
                            ReportTaskDetailCard(
                                task = task,
                                accentColor = JarvisColors.AccentIce,
                                onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                                onRetryOrResume = { viewModel.runScheduledTaskNow(task.id) }
                            )
                        }
                    }

                    if (r.interruptedOrFailedTasks.isNotEmpty()) {
                        item { SectionHeading("INTERRUPTED / FAILED (${r.interruptedOrFailedTasks.size})", JarvisColors.StatusDanger) }
                        items(r.interruptedOrFailedTasks, key = { "fail-${it.id}" }) { task ->
                            ReportTaskDetailCard(
                                task = task,
                                accentColor = JarvisColors.StatusDanger,
                                onOpenUrl = { url -> runCatching { uriHandler.openUri(url) } },
                                onRetryOrResume = { viewModel.runScheduledTaskNow(task.id) }
                            )
                        }
                    }

                    if (r.completedTasks.isNotEmpty()) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = { viewModel.clearCompletedScheduledTasks() }) {
                                    Text("Clear Completed History", color = JarvisColors.StatusDanger)
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun ReportCountTile(
    label: String,
    count: Int,
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = count.toString(), style = MaterialTheme.typography.titleMedium, color = color)
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextMuted)
    }
}

@Composable
private fun SectionHeading(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun ReportTaskDetailCard(
    task: ScheduledTask,
    accentColor: androidx.compose.ui.graphics.Color,
    onOpenUrl: (String) -> Unit,
    onRetryOrResume: (() -> Unit)?
) {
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
            Column(modifier = Modifier.weight(1f)) {
                Text(task.title, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                val timeInfo = buildString {
                    append("Scheduled: ${IstTime.formatShort(task.scheduledStartMs)}")
                    task.actualStartMs?.let { append(" • Started: ${IstTime.formatClock(it)}") }
                    task.actualEndMs?.let { append(" • Finished: ${IstTime.formatClock(it)}") }
                }
                Text(timeInfo, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
            }
            if (onRetryOrResume != null) {
                OutlinedButton(onClick = onRetryOrResume) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, tint = JarvisColors.PureWhite, modifier = Modifier.size(16.dp))
                    Text(" Run / Resume", color = JarvisColors.PureWhite)
                }
            }
        }

        Text(
            text = "Agent: ${task.assignedAgentName} • Status: ${task.status.label}",
            style = MaterialTheme.typography.labelSmall,
            color = accentColor
        )

        if (task.resultDetails.isNotBlank()) {
            Text(
                text = task.resultDetails,
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextPrimary
            )
        } else if (task.resultSummary.isNotBlank()) {
            Text(
                text = task.resultSummary,
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextPrimary
            )
        }

        task.interruptionReason?.let { reason ->
            Text(text = reason, style = MaterialTheme.typography.labelSmall, color = JarvisColors.StatusWarning)
        }
        task.errorMessage?.let { err ->
            Text(text = "Error: $err", style = MaterialTheme.typography.labelSmall, color = JarvisColors.StatusDanger)
        }

        if (task.sourceReferences.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(JarvisColors.SurfaceElevated)
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("VERIFIED SOURCES", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                task.sourceReferences.forEach { ref ->
                    Text(
                        text = "${ref.title}: ${ref.url}",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.AccentSilver,
                        textDecoration = TextDecoration.Underline,
                        modifier = Modifier.clickable { onOpenUrl(ref.url) }
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowserHistoryCard(
    entry: BrowserResearchHistoryEntry,
    onOpenUrl: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(entry.pageTitle.ifBlank { entry.url }, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
        Text(
            text = entry.url,
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.AccentSilver,
            textDecoration = TextDecoration.Underline,
            modifier = Modifier.clickable { onOpenUrl(entry.url) }
        )
        Text(
            text = "${entry.agentName} • ${IstTime.formatShort(entry.observedAtMs)}",
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.TextMuted
        )
        if (entry.extractedFacts.isNotBlank()) {
            Text(
                text = entry.extractedFacts.take(360),
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary
            )
        }
    }
}

@Composable
private fun CapturedKnowledgeReportCard(
    item: CapturedKnowledgeItem,
    onOpenUrl: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text("${item.topic.uppercase()} • ${item.sourceType.label} • ${(item.confidenceScore * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
        Text(item.title, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
        Text(item.summary, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
        if (item.evidenceClassification.isNotBlank()) {
            Text("Classification: ${item.evidenceClassification}", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentSilver)
        }
        Text("${item.sourceApp} • ${item.verificationStatus.label} • ${IstTime.formatShort(item.observedAtMs)}", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextMuted)
        if (item.sourceUrl.isNotBlank()) {
            Text(
                text = item.sourceUrl,
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.AccentSilver,
                textDecoration = TextDecoration.Underline,
                modifier = Modifier.clickable { onOpenUrl(item.sourceUrl) }
            )
        }
    }
}

@Composable
private fun EmptyReportNotice(message: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(JarvisColors.SurfaceDark)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
            .padding(16.dp)
    ) {
        Text(text = message, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
    }
}
