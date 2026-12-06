package com.jarvis.assistant.ui.tasks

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.agents.AgentRegistry
import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.AutonomousTaskStatus
import com.jarvis.assistant.domain.model.ScheduledTask
import com.jarvis.assistant.domain.model.TaskCategory
import com.jarvis.assistant.domain.model.TaskSubtaskStatus
import com.jarvis.assistant.time.IstTime
import com.jarvis.assistant.ui.state.ActiveModal
import com.jarvis.assistant.ui.state.JarvisMainViewModel
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.theme.JarvisColors
import java.time.Instant

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaskPlannerSheet(
    uiState: JarvisUiState,
    viewModel: JarvisMainViewModel,
    listState: LazyListState = rememberLazyListState(),
    commandDraft: String,
    onCommandDraftChange: (String) -> Unit,
    onBack: () -> Unit
) {
    var editingTask by remember { mutableStateOf<ScheduledTask?>(null) }
    var showTaskDialog by remember { mutableStateOf(false) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(JarvisColors.Obsidian)
            .padding(16.dp)
    ) {
        // Header Bar with top-left Back arrow (<-) and contextual actions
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
                    text = "AUTONOMOUS SCHEDULE",
                    style = MaterialTheme.typography.labelMedium,
                    color = JarvisColors.AccentIce
                )
                Text(
                    text = "Task Planner & Timeline",
                    style = MaterialTheme.typography.headlineSmall,
                    color = JarvisColors.TextPrimary
                )
            }
            OutlinedButton(onClick = { viewModel.openModal(ActiveModal.TASK_REPORTS) }) {
                Icon(Icons.Outlined.Assessment, contentDescription = null, tint = JarvisColors.PureWhite, modifier = Modifier.size(16.dp))
                Text(" Report", color = JarvisColors.PureWhite)
            }
        }

        // Canonical IST timezone & connectivity indicator
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Time Zone: ${uiState.activeTimeZoneLabel}",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.AccentIce
            )
            Text(
                text = if (uiState.isOnline) "Network: Online" else "Network: Offline (Queued)",
                style = MaterialTheme.typography.labelSmall,
                color = if (uiState.isOnline) JarvisColors.StatusPositive else JarvisColors.StatusWarning
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Natural-Language Multi-Task Composer
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(JarvisColors.SurfaceDark)
                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Schedule one or multiple timed tasks in natural language (IST). Tasks continue past their estimated slot until completed.",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary
            )
            OutlinedTextField(
                value = commandDraft,
                onValueChange = onCommandDraftChange,
                label = { Text("e.g. Tomorrow at 9:00 AM research market... at 9:15 AM observe TradingView...") },
                minLines = 2,
                maxLines = 4,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        viewModel.scheduleNaturalTaskPlanFromUi(commandDraft)
                        onCommandDraftChange("")
                    },
                    enabled = commandDraft.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.PureWhite,
                        contentColor = JarvisColors.Obsidian
                    )
                ) {
                    Text("Plan & Schedule")
                }
                OutlinedButton(onClick = { viewModel.loadEditableSamplePlan() }) {
                    Text("Load Editable Sample", color = JarvisColors.AccentSilver)
                }
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = {
                    editingTask = null
                    showTaskDialog = true
                }) {
                    Icon(Icons.Outlined.Add, contentDescription = "Add Custom Task", tint = JarvisColors.PureWhite)
                }
            }
        }

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 10.dp))

        if (uiState.scheduledTasks.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(JarvisColors.SurfaceDark)
                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
                    .padding(16.dp)
            ) {
                Text(
                    text = "No autonomous tasks scheduled yet. Enter a multi-task plan above, speak it in chat, or tap 'Load Editable Sample' for an editable 9:00–11:00 AM IST workflow.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextSecondary
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(uiState.scheduledTasks, key = { it.id }) { task ->
                    ScheduledTaskCard(
                        task = task,
                        onRunNow = { viewModel.runScheduledTaskNow(task.id) },
                        onPauseOrResume = { viewModel.pauseOrResumeScheduledTask(task.id) },
                        onEdit = {
                            editingTask = task
                            showTaskDialog = true
                        },
                        onDelete = { viewModel.deleteScheduledTask(task.id) }
                    )
                }
            }
        }
    }

    if (showTaskDialog) {
        ScheduledTaskEditorDialog(
            existing = editingTask,
            agents = uiState.agents,
            onDismiss = { showTaskDialog = false },
            onSave = { title, desc, goal, startMs, durationMin, agentId, urls ->
                viewModel.saveOrEditScheduledTask(
                    existingId = editingTask?.id,
                    title = title,
                    description = desc,
                    goalPrompt = goal,
                    scheduledStartMs = startMs,
                    expectedDurationMinutes = durationMin,
                    agentId = agentId,
                    targetUrls = urls
                )
                showTaskDialog = false
            }
        )
    }
}

@Composable
private fun ScheduledTaskCard(
    task: ScheduledTask,
    onRunNow: () -> Unit,
    onPauseOrResume: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val statusColor = when (task.status) {
        AutonomousTaskStatus.COMPLETED -> JarvisColors.StatusPositive
        AutonomousTaskStatus.RUNNING -> JarvisColors.AccentSilver
        AutonomousTaskStatus.WAITING_NETWORK,
        AutonomousTaskStatus.WAITING_RESOURCE,
        AutonomousTaskStatus.WAITING_DEPENDENCY,
        AutonomousTaskStatus.PAUSED -> JarvisColors.StatusWarning
        AutonomousTaskStatus.FAILED,
        AutonomousTaskStatus.INTERRUPTED,
        AutonomousTaskStatus.CANCELLED -> JarvisColors.StatusDanger
        AutonomousTaskStatus.SCHEDULED,
        AutonomousTaskStatus.PENDING -> JarvisColors.AccentIce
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.titleMedium,
                        color = JarvisColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = task.status.label.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        fontWeight = FontWeight.Medium
                    )
                }
                Text(
                    text = "${IstTime.formatShort(task.scheduledStartMs)} • Est. ${task.expectedDurationMinutes}m (continues until done) • ${task.assignedAgentName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.AccentIce
                )
            }
            if (!task.status.isTerminal && task.status != AutonomousTaskStatus.RUNNING) {
                IconButton(onClick = onRunNow, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = "Run Now", tint = JarvisColors.PureWhite, modifier = Modifier.size(18.dp))
                }
            }
            if (!task.status.isTerminal) {
                IconButton(onClick = onPauseOrResume, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = if (task.status == AutonomousTaskStatus.PAUSED) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                        contentDescription = if (task.status == AutonomousTaskStatus.PAUSED) "Resume" else "Pause",
                        tint = JarvisColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            IconButton(onClick = onEdit, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.Edit, contentDescription = "Edit Task", tint = JarvisColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Task", tint = JarvisColors.StatusDanger, modifier = Modifier.size(18.dp))
            }
        }

        if (task.description.isNotBlank()) {
            Text(
                text = task.description,
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary
            )
        }

        when (task.category) {
            TaskCategory.CHART_OBSERVATION,
            TaskCategory.MARKET_RESEARCH -> Text(
                text = "Educational research & observation only — zero trade execution or brokerage orders.",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.StatusWarning
            )
            TaskCategory.INSTAGRAM_REELS_RESEARCH -> Text(
                text = "Bounded Instagram Reels research session (authorized package + reel/duration limits).",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.AccentIce
            )
            TaskCategory.CROSS_APP_RESEARCH -> Text(
                text = "Links findings cleanly across Chrome, Reels, WhatsApp, and public sources into Knowledge & Notes.",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.AccentIce
            )
            TaskCategory.WHATSAPP_WATCH -> Text(
                text = "WhatsApp notification watch: captures follow-ups cleanly; auto-reply runs only when pre-approved.",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.StatusWarning
            )
            else -> Unit
        }

        if (task.subtasks.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(JarvisColors.SurfaceElevated)
                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                task.subtasks.forEachIndexed { idx, sub ->
                    val prefix = when (sub.status) {
                        TaskSubtaskStatus.COMPLETED -> "[Done]"
                        TaskSubtaskStatus.RUNNING -> "[Active]"
                        TaskSubtaskStatus.FAILED -> "[Failed]"
                        TaskSubtaskStatus.INTERRUPTED -> "[Paused]"
                        TaskSubtaskStatus.PENDING -> "[Queued]"
                    }
                    Text(
                        text = "${idx + 1}. $prefix ${sub.title}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (sub.status == TaskSubtaskStatus.COMPLETED) JarvisColors.StatusPositive else JarvisColors.TextSecondary
                    )
                }
            }
        }

        task.interruptionReason?.let { reason ->
            Text(
                text = reason,
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.StatusWarning
            )
        }

        task.errorMessage?.let { err ->
            Text(
                text = "Issue: $err",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.StatusDanger
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduledTaskEditorDialog(
    existing: ScheduledTask?,
    agents: List<AgentDefinition>,
    onDismiss: () -> Unit,
    onSave: (
        title: String,
        desc: String,
        goal: String,
        startMs: Long,
        durationMin: Int,
        agentId: String,
        urls: List<String>
    ) -> Unit
) {
    val baseIst = remember(existing) {
        val epoch = existing?.scheduledStartMs ?: (IstTime.nowMs() + 15 * 60_000L)
        Instant.ofEpochMilli(epoch).atZone(IstTime.ZONE_ID)
    }
    var title by remember(existing) { mutableStateOf(existing?.title.orEmpty()) }
    var desc by remember(existing) { mutableStateOf(existing?.description.orEmpty()) }
    var goal by remember(existing) { mutableStateOf(existing?.goalPrompt.orEmpty()) }
    var hourText by remember(existing) { mutableStateOf(baseIst.hour.toString().padStart(2, '0')) }
    var minuteText by remember(existing) { mutableStateOf(baseIst.minute.toString().padStart(2, '0')) }
    var durationText by remember(existing) { mutableStateOf((existing?.expectedDurationMinutes ?: 15).toString()) }
    var urlInput by remember(existing) { mutableStateOf(existing?.targetUrls?.joinToString(", ").orEmpty()) }
    var selectedAgentId by remember(existing) {
        mutableStateOf(existing?.assignedAgentId ?: AgentRegistry.ID_RESEARCH)
    }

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
                    text = if (existing == null) "Schedule Autonomous Task (IST)" else "Edit Task (IST)",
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
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Task Title") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = goal,
                    onValueChange = { goal = it },
                    label = { Text("Detailed Instructions / Prompt") },
                    minLines = 2,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = desc,
                    onValueChange = { desc = it },
                    label = { Text("Notes / Context (optional)") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = hourText,
                        onValueChange = { hourText = it.filter(Char::isDigit).take(2) },
                        label = { Text("IST Hour (0-23)") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = minuteText,
                        onValueChange = { minuteText = it.filter(Char::isDigit).take(2) },
                        label = { Text("Min (0-59)") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = durationText,
                        onValueChange = { durationText = it.filter(Char::isDigit).take(3) },
                        label = { Text("Est. Mins") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    label = { Text("Target URLs (comma-separated, optional)") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Assign Specialist Agent", style = MaterialTheme.typography.labelMedium, color = JarvisColors.TextSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    agents.filter { it.enabled }.forEach { agent ->
                        val active = agent.id == selectedAgentId
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable { selectedAgentId = agent.id }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = agent.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel", color = JarvisColors.TextSecondary)
                }
                Button(
                    onClick = {
                        val h = hourText.toIntOrNull()?.coerceIn(0, 23) ?: baseIst.hour
                        val m = minuteText.toIntOrNull()?.coerceIn(0, 59) ?: baseIst.minute
                        var zdt = IstTime.atIstDateAndTime(baseIst.toLocalDate(), h, m)
                        if (existing == null && !zdt.isAfter(IstTime.nowZoned())) {
                            zdt = zdt.plusDays(1)
                        }
                        val dur = durationText.toIntOrNull()?.coerceIn(5, 240) ?: 15
                        val urls = urlInput.split(',').map { it.trim() }.filter { it.startsWith("http://") || it.startsWith("https://") }
                        onSave(
                            title,
                            desc,
                            goal.ifBlank { title },
                            zdt.toInstant().toEpochMilli(),
                            dur,
                            selectedAgentId,
                            urls
                        )
                    },
                    enabled = title.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.PureWhite,
                        contentColor = JarvisColors.Obsidian
                    )
                ) {
                    Text("Save Task")
                }
            }
        }
    )
}
