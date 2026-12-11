package com.jarvis.assistant.ui.assistant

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.CapturedKnowledgeItem
import com.jarvis.assistant.domain.model.MemoryCategory
import com.jarvis.assistant.domain.model.MemoryEntry
import com.jarvis.assistant.domain.model.NoteEntry
import com.jarvis.assistant.domain.model.RecurrenceRule
import com.jarvis.assistant.domain.model.ReminderEntry
import com.jarvis.assistant.scheduling.NaturalLanguageReminderParser
import com.jarvis.assistant.scheduling.ReminderParseOutcome
import com.jarvis.assistant.time.IstTime
import com.jarvis.assistant.ui.state.JarvisMainViewModel
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.theme.JarvisColors

private enum class AssistantPanelTab(val label: String) {
    MEMORY("Memory"),
    NOTES("Notes"),
    REMINDERS("Reminders"),
    CAPTURED("Knowledge"),
    HISTORY("Task Log")
}

private enum class ReminderFilter(val label: String) {
    ALL("All"),
    UPCOMING("Upcoming"),
    MISSED("Missed"),
    COMPLETED("Done")
}

@Composable
fun MemoryNotesRemindersSheet(
    uiState: JarvisUiState,
    viewModel: JarvisMainViewModel,
    onClose: () -> Unit,
    memoryListState: LazyListState = rememberLazyListState(),
    notesListState: LazyListState = rememberLazyListState(),
    remindersListState: LazyListState = rememberLazyListState(),
    historyListState: LazyListState = rememberLazyListState(),
    capturedListState: LazyListState = rememberLazyListState()
) {
    var tab by remember { mutableStateOf(AssistantPanelTab.MEMORY) }
    var searchQuery by remember { mutableStateOf("") }
    var reminderFilter by remember { mutableStateOf(ReminderFilter.ALL) }
    var nlpInput by remember { mutableStateOf("") }
    val uriHandler = LocalUriHandler.current

    var editingMemory by remember { mutableStateOf<MemoryEntry?>(null) }
    var showMemoryDialog by remember { mutableStateOf(false) }

    var editingNote by remember { mutableStateOf<NoteEntry?>(null) }
    var showNoteDialog by remember { mutableStateOf(false) }

    var editingReminder by remember { mutableStateOf<ReminderEntry?>(null) }
    var showReminderDialog by remember { mutableStateOf(false) }
    var showTimerDialog by remember { mutableStateOf(false) }

    var editingKnowledge by remember { mutableStateOf<CapturedKnowledgeItem?>(null) }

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
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose, modifier = Modifier.size(40.dp)) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = JarvisColors.PureWhite)
            }
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text("PERSONAL ASSISTANT DATA", style = MaterialTheme.typography.labelMedium, color = JarvisColors.AccentIce)
                Text("Memory, Notes, Reminders & History", style = MaterialTheme.typography.headlineSmall, color = JarvisColors.TextPrimary)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            AssistantPanelTab.entries.forEach { item ->
                val selected = item == tab
                val labelText = when {
                    item == AssistantPanelTab.REMINDERS && uiState.missedRemindersCount > 0 ->
                        "${item.label} (${uiState.missedRemindersCount})"
                    item == AssistantPanelTab.CAPTURED && uiState.capturedKnowledge.isNotEmpty() ->
                        "${item.label} (${uiState.capturedKnowledge.size})"
                    else -> item.label
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                        .clickable {
                            tab = item
                            searchQuery = ""
                        }
                        .padding(horizontal = 2.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = labelText,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            label = { Text("Search ${tab.label.lowercase()}") },
            singleLine = true,
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth()
        )

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 10.dp))

        val queryLower = searchQuery.trim().lowercase()

        when (tab) {
            AssistantPanelTab.MEMORY -> {
                val activeCatFilter = uiState.memoryCategoryFilter
                val visibleMemories = remember(uiState.memories, queryLower, activeCatFilter) {
                    uiState.memories.filter { mem ->
                        val catMatches = activeCatFilter == null || mem.canonicalCategory == activeCatFilter
                        val queryMatches = queryLower.isEmpty() ||
                            mem.category.lowercase().contains(queryLower) ||
                            mem.canonicalCategory.label.lowercase().contains(queryLower) ||
                            mem.content.lowercase().contains(queryLower)
                        catMatches && queryMatches
                    }
                }
                Text(
                    text = "5-Category Persistent Memory. Relevant entries are prioritized across conversations; secrets, passwords, and API keys are automatically rejected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextMuted,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item(key = "cat-all") {
                        val selected = activeCatFilter == null
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable { viewModel.setMemoryCategoryFilter(null) }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = "All (${uiState.memories.size})",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary
                            )
                        }
                    }
                    items(MemoryCategory.entries, key = { it.name }) { cat ->
                        val selected = activeCatFilter == cat
                        val count = uiState.memories.count { it.canonicalCategory == cat }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable { viewModel.setMemoryCategoryFilter(cat) }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = "${cat.label} ($count)",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { viewModel.clearAllMemories() }, enabled = uiState.memories.isNotEmpty()) {
                        Text("Clear All", color = JarvisColors.StatusDanger)
                    }
                    OutlinedButton(onClick = {
                        editingMemory = null
                        showMemoryDialog = true
                    }) {
                        Icon(Icons.Outlined.Add, contentDescription = null, tint = JarvisColors.PureWhite)
                        Text(" Add Memory", color = JarvisColors.PureWhite)
                    }
                }
                LazyColumn(
                    state = memoryListState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(visibleMemories, key = { it.id }) { mem ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(JarvisColors.SurfaceDark)
                                .border(
                                    1.dp,
                                    if (mem.pinned) JarvisColors.AccentSilver.copy(alpha = 0.5f) else JarvisColors.Hairline,
                                    RoundedCornerShape(10.dp)
                                )
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val badge = buildString {
                                    append(mem.canonicalCategory.label.uppercase())
                                    append(" • ")
                                    append(mem.source.uppercase())
                                    if (mem.pinned) append(" • PINNED")
                                }
                                Text(badge, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                                Text(mem.content, style = MaterialTheme.typography.bodyMedium, color = JarvisColors.TextPrimary)
                            }
                            IconButton(onClick = {
                                editingMemory = mem
                                showMemoryDialog = true
                            }) {
                                Icon(Icons.Outlined.Edit, contentDescription = "Edit", tint = JarvisColors.TextSecondary)
                            }
                            IconButton(onClick = { viewModel.deleteMemory(mem.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete", tint = JarvisColors.StatusDanger)
                            }
                        }
                    }
                }
            }

            AssistantPanelTab.NOTES -> {
                val visibleNotes = remember(uiState.notes, queryLower) {
                    if (queryLower.isEmpty()) uiState.notes
                    else uiState.notes.filter {
                        it.title.lowercase().contains(queryLower) ||
                            it.body.lowercase().contains(queryLower)
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = {
                        editingNote = null
                        showNoteDialog = true
                    }) {
                        Icon(Icons.Outlined.Add, contentDescription = null, tint = JarvisColors.PureWhite)
                        Text(" New Note", color = JarvisColors.PureWhite)
                    }
                }
                LazyColumn(
                    state = notesListState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(visibleNotes, key = { it.id }) { note ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(note.title, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                                Text(note.body, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                            }
                            IconButton(onClick = {
                                editingNote = note
                                showNoteDialog = true
                            }) {
                                Icon(Icons.Outlined.Edit, contentDescription = "Edit", tint = JarvisColors.TextSecondary)
                            }
                            IconButton(onClick = { viewModel.deleteNote(note.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete", tint = JarvisColors.StatusDanger)
                            }
                        }
                    }
                }
            }

            AssistantPanelTab.REMINDERS -> {
                val liveParse = remember(nlpInput) {
                    if (nlpInput.isBlank()) null else NaturalLanguageReminderParser.parse(nlpInput)
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(JarvisColors.SurfaceDark)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = "Natural-Language Scheduler (${IstTime.DISPLAY_LABEL})",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.AccentIce
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = nlpInput,
                            onValueChange = { nlpInput = it },
                            label = { Text("e.g. Remind me every Monday at 6 PM") },
                            singleLine = true,
                            colors = fieldColors,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                viewModel.scheduleNaturalReminderFromUi(nlpInput)
                                nlpInput = ""
                            },
                            enabled = nlpInput.isNotBlank(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = JarvisColors.PureWhite,
                                contentColor = JarvisColors.Obsidian
                            )
                        ) {
                            Text("Set")
                        }
                    }

                    when (liveParse) {
                        is ReminderParseOutcome.Parsed -> {
                            val s = liveParse.schedule
                            Text(
                                text = "Interpreted: ${s.title} • ${s.formattedDateTime} (${s.recurrenceRule.label})",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (s.isAmbiguous) JarvisColors.AccentIce else JarvisColors.TextPrimary,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                            if (s.isAmbiguous && !s.ambiguityReason.isNullOrBlank()) {
                                Text(
                                    text = "Needs confirmation: ${s.ambiguityReason}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisColors.StatusDanger
                                )
                            }
                        }
                        is ReminderParseOutcome.Failed -> {
                            Text(
                                text = liveParse.reason,
                                style = MaterialTheme.typography.labelSmall,
                                color = JarvisColors.TextMuted,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                        null -> Unit
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ReminderFilter.entries.forEach { f ->
                            val selected = f == reminderFilter
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (selected) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                    .clickable { reminderFilter = f }
                                    .padding(horizontal = 8.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = f.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) JarvisColors.Obsidian else JarvisColors.TextSecondary
                                )
                            }
                        }
                    }
                    OutlinedButton(onClick = {
                        editingReminder = null
                        showReminderDialog = true
                    }) {
                        Icon(Icons.Outlined.Add, contentDescription = null, tint = JarvisColors.PureWhite)
                        Text(" Custom", color = JarvisColors.PureWhite)
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                val visibleTimers = remember(uiState.timers, queryLower) {
                    if (queryLower.isEmpty()) uiState.timers
                    else uiState.timers.filter { it.label.lowercase().contains(queryLower) }
                }

                val visibleReminders = remember(uiState.reminders, queryLower, reminderFilter) {
                    uiState.reminders.filter { r ->
                        val matchesQuery = queryLower.isEmpty() ||
                            r.title.lowercase().contains(queryLower) ||
                            r.description.lowercase().contains(queryLower) ||
                            r.statusNote.lowercase().contains(queryLower)
                        val matchesFilter = when (reminderFilter) {
                            ReminderFilter.ALL -> true
                            ReminderFilter.UPCOMING -> !r.completed && !r.cancelled && !r.missed
                            ReminderFilter.MISSED -> r.missed && !r.completed && !r.cancelled
                            ReminderFilter.COMPLETED -> r.completed || r.cancelled
                        }
                        matchesQuery && matchesFilter
                    }
                }

                LazyColumn(
                    state = remindersListState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item(key = "countdown-timers-header") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "COUNTDOWN TIMERS (${uiState.activeTimersCount} active)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = JarvisColors.AccentIce
                                )
                                OutlinedButton(onClick = { showTimerDialog = true }) {
                                    Icon(Icons.Outlined.Add, contentDescription = null, tint = JarvisColors.PureWhite, modifier = Modifier.size(16.dp))
                                    Text(" Timer", color = JarvisColors.PureWhite)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(1L to "1m", 5L to "5m", 10L to "10m", 15L to "15m").forEach { (mins, label) ->
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(JarvisColors.SurfaceElevated)
                                            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                            .clickable { viewModel.startTimerFromUi("$label Timer", mins * 60L) }
                                            .padding(horizontal = 10.dp, vertical = 5.dp)
                                    ) {
                                        Text("+$label", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentSilver)
                                    }
                                }
                            }
                        }
                    }

                    items(visibleTimers, key = { "timer-${it.id}" }) { timer ->
                        val running = !timer.completed && !timer.cancelled
                        val remSec = ((timer.targetEpochMs - uiState.timerTickerEpochMs) / 1000L).coerceAtLeast(0L)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(JarvisColors.SurfaceElevated)
                                .border(
                                    1.dp,
                                    if (running) JarvisColors.AccentSilver.copy(alpha = 0.45f) else JarvisColors.Hairline,
                                    RoundedCornerShape(10.dp)
                                )
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(timer.label, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                                Text(
                                    text = if (running) {
                                        "Remaining: ${formatTimerMmSs(remSec)} • ${timer.statusNote}"
                                    } else {
                                        timer.statusNote
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (running) JarvisColors.StatusPositive else JarvisColors.TextMuted
                                )
                            }
                            if (running) {
                                TextButton(onClick = { viewModel.cancelTimer(timer.id) }) {
                                    Text("Stop", color = JarvisColors.AccentSilver)
                                }
                            }
                            IconButton(onClick = { viewModel.deleteTimer(timer.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Timer", tint = JarvisColors.StatusDanger)
                            }
                        }
                    }

                    items(visibleReminders, key = { it.id }) { rem ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(JarvisColors.SurfaceDark)
                                .border(
                                    1.dp,
                                    if (rem.missed && !rem.completed && !rem.cancelled) JarvisColors.StatusDanger else JarvisColors.Hairline,
                                    RoundedCornerShape(10.dp)
                                )
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = rem.completed,
                                onCheckedChange = { viewModel.toggleReminderCompleted(rem.id) }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rem.title, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                                if (rem.description.isNotBlank()) {
                                    Text(rem.description, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                                }
                                Text(
                                    text = "${NaturalLanguageReminderParser.formatForDisplay(rem.scheduledEpochMs, rem.timezoneId)} • ${rem.recurrenceRule.label}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisColors.AccentIce
                                )
                                Text(
                                    text = rem.statusNote,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (rem.missed && !rem.completed && !rem.cancelled) JarvisColors.StatusDanger else JarvisColors.TextMuted
                                )
                                if (!rem.completed && !rem.cancelled) {
                                    TextButton(onClick = { viewModel.cancelReminder(rem.id) }) {
                                        Text("Cancel Alarm", color = JarvisColors.TextSecondary)
                                    }
                                }
                            }
                            IconButton(onClick = {
                                editingReminder = rem
                                showReminderDialog = true
                            }) {
                                Icon(Icons.Outlined.Edit, contentDescription = "Edit Reminder", tint = JarvisColors.TextSecondary)
                            }
                            IconButton(onClick = { viewModel.deleteReminder(rem.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete", tint = JarvisColors.StatusDanger)
                            }
                        }
                    }
                }
            }

            AssistantPanelTab.CAPTURED -> {
                val visibleKnowledge = remember(uiState.capturedKnowledge, queryLower) {
                    if (queryLower.isEmpty()) uiState.capturedKnowledge
                    else uiState.capturedKnowledge.filter { item ->
                        item.title.lowercase().contains(queryLower) ||
                            item.summary.lowercase().contains(queryLower) ||
                            item.topic.lowercase().contains(queryLower) ||
                            item.sourceApp.lowercase().contains(queryLower) ||
                            item.sourceUrl.lowercase().contains(queryLower) ||
                            item.evidenceClassification.lowercase().contains(queryLower)
                    }
                }
                val visibleGroups = remember(uiState.crossAppGroups, queryLower) {
                    if (queryLower.isEmpty()) uiState.crossAppGroups
                    else uiState.crossAppGroups.filter { grp ->
                        grp.topic.lowercase().contains(queryLower) ||
                            grp.combinedSummary.lowercase().contains(queryLower) ||
                            grp.distinctApps.any { it.lowercase().contains(queryLower) }
                    }
                }
                val visibleWhatsAppLogs = remember(uiState.whatsAppActionLogs, queryLower) {
                    if (queryLower.isEmpty()) uiState.whatsAppActionLogs
                    else uiState.whatsAppActionLogs.filter { log ->
                        log.senderOrGroup.lowercase().contains(queryLower) ||
                            log.messagePreview.lowercase().contains(queryLower) ||
                            log.outcomeNote.lowercase().contains(queryLower)
                    }
                }

                Text(
                    text = "Automatic research & screen findings are deduplicated by URL and SHA-256 hash, tagged with app source & IST time, and linked across apps.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextMuted,
                    modifier = Modifier.padding(bottom = 6.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { viewModel.rebuildCrossAppKnowledgeLinks() },
                        enabled = uiState.capturedKnowledge.size >= 2
                    ) {
                        Text("Refresh Cross-App Links", color = JarvisColors.PureWhite)
                    }
                    TextButton(
                        onClick = { viewModel.clearAllCapturedKnowledge() },
                        enabled = uiState.capturedKnowledge.isNotEmpty()
                    ) {
                        Text("Clear All", color = JarvisColors.StatusDanger)
                    }
                }

                LazyColumn(
                    state = capturedListState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (visibleKnowledge.isEmpty() && visibleGroups.isEmpty() && visibleWhatsAppLogs.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(JarvisColors.SurfaceDark)
                                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                    .padding(14.dp)
                            ) {
                                Text(
                                    text = "No captured knowledge items yet. Enable Continuous Phone Awareness in Permissions or run research/Instagram/market tasks.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = JarvisColors.TextSecondary
                                )
                            }
                        }
                    }

                    if (visibleGroups.isNotEmpty()) {
                        item {
                            Text(
                                text = "CROSS-APP RESEARCH LINKS (${visibleGroups.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = JarvisColors.AccentIce,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                        items(visibleGroups, key = { "grp-${it.groupId}" }) { group ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(JarvisColors.SurfaceElevated)
                                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "${group.topic} (${group.items.size} findings)",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = JarvisColors.TextPrimary
                                )
                                Text(
                                    text = "Apps: ${group.distinctApps.joinToString(" • ")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisColors.AccentIce
                                )
                                Text(
                                    text = group.combinedSummary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = JarvisColors.TextSecondary
                                )
                                Text(
                                    text = "Updated ${IstTime.formatShort(group.updatedAtMs)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisColors.TextMuted
                                )
                            }
                        }
                    }

                    if (visibleKnowledge.isNotEmpty()) {
                        item {
                            Text(
                                text = "CAPTURED KNOWLEDGE (${visibleKnowledge.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = JarvisColors.AccentIce,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                        items(visibleKnowledge, key = { it.id }) { item ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(JarvisColors.SurfaceDark)
                                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${item.topic.uppercase()} • ${item.sourceType.label} • ${(item.confidenceScore * 100).toInt()}%",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = JarvisColors.AccentIce
                                        )
                                        Text(
                                            text = item.title,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = JarvisColors.TextPrimary
                                        )
                                    }
                                    IconButton(onClick = { editingKnowledge = item }) {
                                        Icon(Icons.Outlined.Edit, contentDescription = "Edit Knowledge", tint = JarvisColors.TextSecondary)
                                    }
                                    IconButton(onClick = { viewModel.deleteCapturedKnowledgeItem(item.id) }) {
                                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Knowledge", tint = JarvisColors.StatusDanger)
                                    }
                                }
                                Text(
                                    text = item.summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = JarvisColors.TextSecondary
                                )
                                if (item.evidenceClassification.isNotBlank()) {
                                    Text(
                                        text = "Classification: ${item.evidenceClassification}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = JarvisColors.AccentSilver
                                    )
                                }
                                Text(
                                    text = "${item.sourceApp} • ${item.verificationStatus.label} • ${IstTime.formatShort(item.observedAtMs)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisColors.TextMuted
                                )
                                if (!item.linkedTaskTitle.isNullOrBlank()) {
                                    Text(
                                        text = "Task: ${item.linkedTaskTitle}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = JarvisColors.TextMuted
                                    )
                                }
                                if (item.sourceUrl.isNotBlank()) {
                                    Text(
                                        text = item.sourceUrl,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = JarvisColors.AccentSilver,
                                        textDecoration = TextDecoration.Underline,
                                        modifier = Modifier.clickable { runCatching { uriHandler.openUri(item.sourceUrl) } }
                                    )
                                }
                            }
                        }
                    }

                    if (visibleWhatsAppLogs.isNotEmpty()) {
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "WHATSAPP AWARENESS LOG (${visibleWhatsAppLogs.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = JarvisColors.AccentIce
                                )
                                TextButton(onClick = { viewModel.clearWhatsAppActionLogs() }) {
                                    Text("Clear Logs", color = JarvisColors.StatusDanger)
                                }
                            }
                        }
                        items(visibleWhatsAppLogs, key = { "wa-${it.id}" }) { log ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(JarvisColors.SurfaceDark)
                                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(log.senderOrGroup, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                                    Text(log.outcomeStatus.label, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                                }
                                Text(log.messagePreview, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                                if (log.draftedReply.isNotBlank()) {
                                    Text("Reply: ${log.draftedReply}", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentSilver)
                                }
                                Text(
                                    text = "${log.outcomeNote} • ${IstTime.formatShort(log.observedAtMs)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisColors.TextMuted
                                )
                            }
                        }
                    }
                }
            }

            AssistantPanelTab.HISTORY -> {
                val visibleHistory = remember(uiState.executionHistory, queryLower) {
                    if (queryLower.isEmpty()) uiState.executionHistory
                    else uiState.executionHistory.filter {
                        it.agentName.lowercase().contains(queryLower) ||
                            it.summary.lowercase().contains(queryLower) ||
                            it.status.lowercase().contains(queryLower) ||
                            it.resultDetails.lowercase().contains(queryLower)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = { viewModel.clearExecutionHistory() },
                        enabled = uiState.executionHistory.isNotEmpty()
                    ) {
                        Text("Clear History", color = JarvisColors.StatusDanger)
                    }
                }
                LazyColumn(
                    state = historyListState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(visibleHistory, key = { it.id }) { item ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
                                .padding(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(item.agentName, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                                Text(item.status, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                            }
                            Text(item.summary, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                            if (item.resultDetails.isNotBlank()) {
                                Text(item.resultDetails, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextMuted)
                            }
                            Text(IstTime.formatShort(item.timestampMs), style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextMuted)
                        }
                    }
                }
            }
        }
    }

    if (showMemoryDialog) {
        val current = editingMemory
        MemoryEditorDialog(
            initial = current,
            onDismiss = { showMemoryDialog = false },
            onConfirm = { category, fact, pinned ->
                viewModel.saveMemory(current?.id, category.label, fact, pinned)
                showMemoryDialog = false
            }
        )
    }

    if (showTimerDialog) {
        TimerEditorDialog(
            onDismiss = { showTimerDialog = false },
            onConfirm = { label, seconds ->
                viewModel.startTimerFromUi(label, seconds)
                showTimerDialog = false
            }
        )
    }

    if (showNoteDialog) {
        val current = editingNote
        TwoFieldDialog(
            title = if (current == null) "Create Note" else "Edit Note",
            firstLabel = "Title",
            secondLabel = "Note content",
            initialFirst = current?.title.orEmpty(),
            initialSecond = current?.body.orEmpty(),
            onDismiss = { showNoteDialog = false },
            onConfirm = { title, body ->
                viewModel.saveNote(current?.id, title, body)
                showNoteDialog = false
            }
        )
    }

    if (showReminderDialog) {
        val current = editingReminder
        ReminderEditorDialog(
            existing = current,
            onDismiss = { showReminderDialog = false },
            onConfirm = { title, desc, scheduleCommandOrMinutes ->
                val minutes = scheduleCommandOrMinutes.trim().toLongOrNull()
                if (minutes != null && minutes > 0L) {
                    val targetMs = System.currentTimeMillis() + minutes * 60_000L
                    viewModel.saveReminder(
                        existingId = current?.id,
                        title = title,
                        description = desc,
                        scheduledEpochMs = targetMs,
                        recurrenceRule = current?.recurrenceRule ?: RecurrenceRule.NONE,
                        recurrenceDayOfWeek = current?.recurrenceDayOfWeek
                    )
                } else if (scheduleCommandOrMinutes.isNotBlank()) {
                    when (val parsed = NaturalLanguageReminderParser.parse(scheduleCommandOrMinutes, explicitTitleOverride = title)) {
                        is ReminderParseOutcome.Parsed -> {
                            val s = parsed.schedule
                            if (current == null && s.isAmbiguous) {
                                viewModel.scheduleNaturalReminderFromUi(scheduleCommandOrMinutes, explicitTitle = title)
                            } else {
                                viewModel.saveReminder(
                                    existingId = current?.id,
                                    title = title.ifBlank { s.title },
                                    description = desc.ifBlank { s.description },
                                    scheduledEpochMs = s.scheduledEpochMs,
                                    recurrenceRule = s.recurrenceRule,
                                    recurrenceDayOfWeek = s.recurrenceDayOfWeek
                                )
                            }
                        }
                        is ReminderParseOutcome.Failed -> {
                            val fallbackMs = current?.scheduledEpochMs ?: (System.currentTimeMillis() + 60 * 60_000L)
                            viewModel.saveReminder(current?.id, title, desc, fallbackMs)
                        }
                    }
                } else {
                    val targetMs = current?.scheduledEpochMs ?: (System.currentTimeMillis() + 60 * 60_000L)
                    viewModel.saveReminder(current?.id, title, desc, targetMs)
                }
                showReminderDialog = false
            }
        )
    }

    editingKnowledge?.let { current ->
        KnowledgeEditorDialog(
            item = current,
            onDismiss = { editingKnowledge = null },
            onSave = { title, topic, summary ->
                viewModel.updateCapturedKnowledgeItem(current.id, title, summary, topic)
                editingKnowledge = null
            }
        )
    }
}

@Composable
private fun KnowledgeEditorDialog(
    item: CapturedKnowledgeItem,
    onDismiss: () -> Unit,
    onSave: (title: String, topic: String, summary: String) -> Unit
) {
    var title by remember(item) { mutableStateOf(item.title) }
    var topic by remember(item) { mutableStateOf(item.topic) }
    var summary by remember(item) { mutableStateOf(item.summary) }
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
                Text("Edit Captured Knowledge", color = JarvisColors.TextPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = topic,
                    onValueChange = { topic = it },
                    label = { Text("Topic / Concept") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = summary,
                    onValueChange = { summary = it },
                    label = { Text("Summary") },
                    minLines = 3,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onSave(title, topic, summary) },
                    enabled = title.isNotBlank() && summary.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Save")
                }
            }
        }
    )
}

@Composable
private fun ReminderEditorDialog(
    existing: ReminderEntry?,
    onDismiss: () -> Unit,
    onConfirm: (title: String, desc: String, scheduleInput: String) -> Unit
) {
    var title by remember(existing) { mutableStateOf(existing?.title.orEmpty()) }
    var desc by remember(existing) { mutableStateOf(existing?.description.orEmpty()) }
    var scheduleInput by remember(existing) { mutableStateOf(if (existing == null) "in 60 minutes" else "") }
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
                    if (existing == null) "Create Reminder" else "Edit Reminder",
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
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Reminder title") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = desc,
                    onValueChange = { desc = it },
                    label = { Text("Details (optional)") },
                    minLines = 2,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = scheduleInput,
                    onValueChange = { scheduleInput = it },
                    label = { Text(if (existing == null) "When (e.g. tomorrow at 7 AM or minutes)" else "New time (optional, e.g. in 30 minutes)") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onConfirm(title, desc, scheduleInput) },
                    enabled = title.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Save")
                }
            }
        }
    )
}

@Composable
private fun TwoFieldDialog(
    title: String,
    firstLabel: String,
    secondLabel: String,
    initialFirst: String = "",
    initialSecond: String = "",
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    var first by remember(initialFirst) { mutableStateOf(initialFirst) }
    var second by remember(initialSecond) { mutableStateOf(initialSecond) }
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
                Text(title, color = JarvisColors.TextPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = first, onValueChange = { first = it }, label = { Text(firstLabel) }, singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = second, onValueChange = { second = it }, label = { Text(secondLabel) }, minLines = 2, colors = fieldColors, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onConfirm(first, second) },
                    enabled = first.isNotBlank() || second.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Save")
                }
            }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryEditorDialog(
    initial: MemoryEntry?,
    onDismiss: () -> Unit,
    onConfirm: (category: MemoryCategory, content: String, pinned: Boolean) -> Unit
) {
    var selectedCategory by remember(initial) {
        mutableStateOf(initial?.canonicalCategory ?: MemoryCategory.USER_MEMORY)
    }
    var content by remember(initial) { mutableStateOf(initial?.content.orEmpty()) }
    var pinned by remember(initial) { mutableStateOf(initial?.pinned ?: false) }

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
                    if (initial == null) "Add Memory" else "Edit Memory",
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
                Text("Category", style = MaterialTheme.typography.labelMedium, color = JarvisColors.TextSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MemoryCategory.entries.forEach { cat ->
                        val active = cat == selectedCategory
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable { selectedCategory = cat }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = cat.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("Fact or preference to remember") },
                    minLines = 2,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Pin memory (high retrieval priority)", style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                    Checkbox(checked = pinned, onCheckedChange = { pinned = it })
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onConfirm(selectedCategory, content, pinned) },
                    enabled = content.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Save")
                }
            }
        }
    )
}

@Composable
private fun TimerEditorDialog(
    onDismiss: () -> Unit,
    onConfirm: (label: String, durationSeconds: Long) -> Unit
) {
    var label by remember { mutableStateOf("Focus Timer") }
    var minutesText by remember { mutableStateOf("5") }
    var secondsText by remember { mutableStateOf("0") }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = JarvisColors.SurfaceDark,
        unfocusedContainerColor = JarvisColors.SurfaceDark,
        focusedBorderColor = JarvisColors.AccentSilver,
        unfocusedBorderColor = JarvisColors.Hairline,
        focusedTextColor = JarvisColors.TextPrimary,
        unfocusedTextColor = JarvisColors.TextPrimary
    )
    val totalSec = ((minutesText.toLongOrNull() ?: 0L) * 60L) + (secondsText.toLongOrNull() ?: 0L)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = JarvisColors.SurfaceElevated,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Start Countdown Timer", color = JarvisColors.TextPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Timer Label") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = minutesText,
                        onValueChange = { minutesText = it.filter(Char::isDigit).take(4) },
                        label = { Text("Minutes") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = fieldColors,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = secondsText,
                        onValueChange = { secondsText = it.filter(Char::isDigit).take(2) },
                        label = { Text("Seconds") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        colors = fieldColors,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) { Text("Cancel", color = JarvisColors.TextSecondary) }
                Button(
                    onClick = { onConfirm(label, totalSec) },
                    enabled = totalSec > 0L,
                    colors = ButtonDefaults.buttonColors(containerColor = JarvisColors.PureWhite, contentColor = JarvisColors.Obsidian)
                ) {
                    Text("Start Timer")
                }
            }
        }
    )
}

private fun formatTimerMmSs(totalSeconds: Long): String {
    val h = totalSeconds / 3600L
    val m = (totalSeconds % 3600L) / 60L
    val s = totalSeconds % 60L
    return if (h > 0L) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
}
