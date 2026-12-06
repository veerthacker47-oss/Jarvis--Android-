package com.jarvis.assistant.ui.agents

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
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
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
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.AgentDefinition
import com.jarvis.assistant.domain.model.ModelCapability
import com.jarvis.assistant.domain.model.ToolId
import com.jarvis.assistant.ui.theme.JarvisColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentsManagerSheet(
    agents: List<AgentDefinition>,
    onToggleEnabled: (String) -> Unit,
    onSaveAgent: (
        existingId: String?,
        name: String,
        description: String,
        instructions: String,
        allowedTools: Set<ToolId>,
        requiredCapabilities: Set<ModelCapability>,
        requireApproval: Boolean
    ) -> Unit,
    onDeleteAgent: (String) -> Unit,
    onDispatchTask: (agentId: String, goal: String) -> Unit,
    onClose: () -> Unit,
    listState: LazyListState = rememberLazyListState()
) {
    var editingAgent by remember { mutableStateOf<AgentDefinition?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var dispatchTargetAgent by remember { mutableStateOf<AgentDefinition?>(null) }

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
                Text("INDEPENDENT AGENTS", style = MaterialTheme.typography.labelMedium, color = JarvisColors.AccentIce)
                Text("Agent Ecosystem & Permissions", style = MaterialTheme.typography.headlineSmall, color = JarvisColors.TextPrimary)
            }
            IconButton(onClick = {
                editingAgent = null
                showCreateDialog = true
            }) {
                Icon(Icons.Outlined.Add, contentDescription = "Create Custom Agent", tint = JarvisColors.PureWhite)
            }
        }

        Text(
            text = "Each agent operates independently with its own instructions, permitted tools, and approval rules.",
            style = MaterialTheme.typography.bodySmall,
            color = JarvisColors.TextSecondary
        )

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 10.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(agents, key = { it.id }) { agent ->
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
                            Text(agent.name, style = MaterialTheme.typography.titleMedium, color = JarvisColors.TextPrimary)
                            Text(
                                text = if (agent.isBuiltIn) "Built-in Agent" else "Custom Agent",
                                style = MaterialTheme.typography.labelSmall,
                                color = JarvisColors.TextMuted
                            )
                        }
                        IconButton(onClick = {
                            editingAgent = agent
                            showCreateDialog = true
                        }) {
                            Icon(Icons.Outlined.Edit, contentDescription = "Edit Agent", tint = JarvisColors.TextSecondary)
                        }
                        if (!agent.isBuiltIn) {
                            IconButton(onClick = { onDeleteAgent(agent.id) }) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete Agent", tint = JarvisColors.StatusDanger)
                            }
                        }
                        Switch(
                            checked = agent.enabled,
                            onCheckedChange = { onToggleEnabled(agent.id) }
                        )
                    }

                    Text(agent.description, style = MaterialTheme.typography.bodySmall, color = JarvisColors.TextSecondary)
                    Text(
                        text = "Instructions: ${agent.systemInstructions}",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextMuted
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        agent.allowedTools.forEach { tool ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(JarvisColors.SurfaceElevated)
                                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            ) {
                                Text(tool.label, style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentIce)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (agent.requireSensitiveApproval) {
                                "Approval required before sensitive actions"
                            } else {
                                "Standard tool permissions active"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (agent.requireSensitiveApproval) JarvisColors.StatusWarning else JarvisColors.TextMuted,
                            modifier = Modifier.weight(1f)
                        )
                        if (agent.enabled) {
                            TextButton(onClick = { dispatchTargetAgent = agent }) {
                                Text("Run Task", color = JarvisColors.AccentSilver)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        AgentEditorDialog(
            initial = editingAgent,
            onDismiss = { showCreateDialog = false },
            onSave = { name, desc, instructions, tools, caps, approval ->
                onSaveAgent(editingAgent?.id, name, desc, instructions, tools, caps, approval)
                showCreateDialog = false
            }
        )
    }

    dispatchTargetAgent?.let { target ->
        DispatchAgentTaskDialog(
            agent = target,
            onDismiss = { dispatchTargetAgent = null },
            onDispatch = { goal ->
                onDispatchTask(target.id, goal)
                dispatchTargetAgent = null
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentEditorDialog(
    initial: AgentDefinition?,
    onDismiss: () -> Unit,
    onSave: (String, String, String, Set<ToolId>, Set<ModelCapability>, Boolean) -> Unit
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember(initial) { mutableStateOf(initial?.description.orEmpty()) }
    var instructions by remember(initial) { mutableStateOf(initial?.systemInstructions.orEmpty()) }
    var selectedTools by remember(initial) { mutableStateOf(initial?.allowedTools ?: setOf(ToolId.WEB_RESEARCH)) }
    var selectedCapabilities by remember(initial) {
        mutableStateOf(initial?.requiredCapabilities ?: setOf(ModelCapability.CHAT, ModelCapability.TOOL_CALLING))
    }
    var requireApproval by remember(initial) { mutableStateOf(initial?.requireSensitiveApproval ?: true) }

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
                    text = if (initial == null) "Create Independent Agent" else "Edit ${initial.name}",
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
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Agent Name") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Responsibilities") },
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = instructions,
                    onValueChange = { instructions = it },
                    label = { Text("Agent Instructions") },
                    minLines = 2,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Permitted Tools", style = MaterialTheme.typography.labelMedium, color = JarvisColors.TextSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ToolId.entries.forEach { tool ->
                        val active = tool in selectedTools
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable {
                                    selectedTools = if (active) selectedTools - tool else selectedTools + tool
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = tool.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary
                            )
                        }
                    }
                }
                Text("Required AI Capabilities", style = MaterialTheme.typography.labelMedium, color = JarvisColors.TextSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ModelCapability.entries.forEach { cap ->
                        val active = cap in selectedCapabilities
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) JarvisColors.PureWhite else JarvisColors.SurfaceDark)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                                .clickable {
                                    selectedCapabilities = if (active && selectedCapabilities.size > 1) {
                                        selectedCapabilities - cap
                                    } else {
                                        selectedCapabilities + cap
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = cap.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) JarvisColors.Obsidian else JarvisColors.TextSecondary
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Require confirmation for sensitive actions",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = requireApproval, onCheckedChange = { requireApproval = it })
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) {
                    Text("Cancel", color = JarvisColors.TextSecondary)
                }
                Button(
                    onClick = { onSave(name, description, instructions, selectedTools, selectedCapabilities, requireApproval) },
                    enabled = name.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.PureWhite,
                        contentColor = JarvisColors.Obsidian
                    )
                ) {
                    Text("Save Agent")
                }
            }
        }
    )
}

@Composable
private fun DispatchAgentTaskDialog(
    agent: AgentDefinition,
    onDismiss: () -> Unit,
    onDispatch: (String) -> Unit
) {
    var goal by remember { mutableStateOf("") }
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
                    text = "Assign Task to ${agent.name}",
                    color = JarvisColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = JarvisColors.TextSecondary)
                }
            }
        },
        text = {
            OutlinedTextField(
                value = goal,
                onValueChange = { goal = it },
                label = { Text("Task Goal or Question") },
                minLines = 2,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDismiss) {
                    Text("Cancel", color = JarvisColors.TextSecondary)
                }
                Button(
                    onClick = { onDispatch(goal) },
                    enabled = goal.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JarvisColors.PureWhite,
                        contentColor = JarvisColors.Obsidian
                    )
                ) {
                    Text("Start Agent")
                }
            }
        }
    )
}
