package com.jarvis.assistant.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.EventNote
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.ui.agents.AgentActivityDashboard
import com.jarvis.assistant.ui.face.ParticleFaceGlyph
import com.jarvis.assistant.ui.face.ParticleHumanFace
import com.jarvis.assistant.ui.state.ActiveModal
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.theme.JarvisColors

@Composable
fun JarvisHomeScreen(
    uiState: JarvisUiState,
    onToggleAgentDashboard: () -> Unit,
    onToggleRunExpanded: (String) -> Unit,
    onPauseOrResumeRun: (String) -> Unit,
    onCancelRun: (String) -> Unit,
    onOpenModal: (ActiveModal) -> Unit,
    onComposerChange: (String) -> Unit,
    onSubmitMessage: () -> Unit,
    onVoicePress: () -> Unit,
    onInterruptTurn: () -> Unit,
    onDismissNotice: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier
) {
    val activeMessages = uiState.activeConversation?.messages.orEmpty()

    LaunchedEffect(activeMessages.size) {
        if (activeMessages.isNotEmpty()) {
            listState.animateScrollToItem(activeMessages.lastIndex)
        }
    }

    val faceHeight by animateDpAsState(
        targetValue = if (uiState.agentDashboardExpanded) 136.dp else 200.dp,
        animationSpec = tween(durationMillis = 280),
        label = "faceHeight"
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(JarvisColors.Obsidian)
            .windowInsetsPadding(WindowInsets.statusBars)
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 14.dp)
    ) {
        // Top HUD Header
        TopHudBar(
            workingRunsCount = uiState.workingRunsCount,
            scheduledActiveCount = uiState.activeScheduledTasksCount,
            unreadReportsCount = uiState.unreadTaskCompletionsCount,
            hasProvider = uiState.hasConfiguredProvider,
            isOnline = uiState.isOnline,
            handsFreeEnabled = uiState.voiceSettings.handsFreeEnabled,
            dashboardExpanded = uiState.agentDashboardExpanded,
            onToggleDashboard = onToggleAgentDashboard,
            onOpenModal = onOpenModal
        )

        // Central Realistic White-Particle Human Face
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(faceHeight),
            contentAlignment = Alignment.Center
        ) {
            ParticleHumanFace(
                phase = uiState.phase,
                audioLevel = uiState.audioLevel,
                modifier = Modifier.fillMaxSize()
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (uiState.liveVoicePartial.isNotBlank()) {
                    Text(
                        text = "\"${uiState.liveVoicePartial}\"",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.AccentIce,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = uiState.phase.label.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.TextMuted
                    )
                    if (uiState.phase == AssistantPhase.SPEAKING || uiState.phase == AssistantPhase.THINKING) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(JarvisColors.SurfaceElevated)
                                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(4.dp))
                                .clickable(onClick = onInterruptTurn)
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "STOP",
                                style = MaterialTheme.typography.labelSmall,
                                color = JarvisColors.PureWhite
                            )
                        }
                    }
                }
            }
        }

        // Expandable Live Agent Activity Dashboard (on the Home Screen, no tab switch required)
        AnimatedVisibility(visible = uiState.agentDashboardExpanded) {
            AgentActivityDashboard(
                runs = uiState.agentRuns,
                agents = uiState.agents,
                expandedRunId = uiState.expandedRunId,
                onToggleRunExpanded = onToggleRunExpanded,
                onPauseOrResume = onPauseOrResumeRun,
                onCancel = onCancelRun,
                onOpenAgentsManager = { onOpenModal(ActiveModal.AGENTS_MANAGER) },
                modifier = Modifier.padding(top = 6.dp, bottom = 6.dp)
            )
        }

        // Autonomous Schedule & Return Report quick bar (when tasks exist)
        if (uiState.scheduledTasks.isNotEmpty()) {
            val report = uiState.returnReport
            val doneCount = report?.completedTasks?.size ?: 0
            val activeCount = uiState.activeScheduledTasksCount
            val unread = uiState.unreadTaskCompletionsCount
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(JarvisColors.SurfaceDark)
                    .border(
                        width = 1.dp,
                        color = if (unread > 0) JarvisColors.StatusPositive else JarvisColors.Hairline,
                        shape = RoundedCornerShape(8.dp)
                    )
                    .clickable {
                        onOpenModal(if (unread > 0) ActiveModal.TASK_REPORTS else ActiveModal.TASK_PLANNER)
                    }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (unread > 0) {
                        "$unread completed task(s) ready to review • $activeCount active/pending (IST)"
                    } else {
                        "Schedule (IST): $activeCount active/pending • $doneCount completed"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (unread > 0) JarvisColors.StatusPositive else JarvisColors.AccentIce,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (unread > 0) "OPEN REPORT" else "PLANNER",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.PureWhite
                )
            }
        }

        // Honest status notice banner (if triggered)
        uiState.statusNotice?.let { notice ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(JarvisColors.SurfaceElevated)
                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                    .clickable(onClick = onDismissNotice)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.AccentIce,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "DISMISS",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.TextMuted
                )
            }
        }

        HorizontalDivider(color = JarvisColors.Hairline, modifier = Modifier.padding(vertical = 4.dp))

        // Live Conversation Transcript
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(activeMessages, key = { it.id }) { msg ->
                TranscriptItem(message = msg)
            }
        }

        // Unified Text + Voice Composer
        UnifiedComposerBar(
            value = uiState.composerText,
            phase = uiState.phase,
            onValueChange = onComposerChange,
            onSend = onSubmitMessage,
            onVoicePress = onVoicePress,
            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp)
        )
    }
}

@Composable
private fun TopHudBar(
    workingRunsCount: Int,
    scheduledActiveCount: Int,
    unreadReportsCount: Int,
    hasProvider: Boolean,
    isOnline: Boolean,
    handsFreeEnabled: Boolean,
    dashboardExpanded: Boolean,
    onToggleDashboard: () -> Unit,
    onOpenModal: (ActiveModal) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ParticleFaceGlyph(size = 20.dp, tint = JarvisColors.PureWhite)
        Spacer(modifier = Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "J.A.R.V.I.S.",
                style = MaterialTheme.typography.titleMedium,
                color = JarvisColors.TextPrimary
            )
            val statusSubtitle = when {
                !hasProvider -> "API Setup Needed"
                !isOnline -> "Offline (Queued) • IST"
                handsFreeEnabled -> "Online • IST • Hands-Free"
                else -> "AI Online • IST"
            }
            Text(
                text = statusSubtitle,
                style = MaterialTheme.typography.labelSmall,
                color = when {
                    !hasProvider -> JarvisColors.StatusWarning
                    !isOnline -> JarvisColors.StatusWarning
                    else -> JarvisColors.StatusPositive
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // Visible Agent Activity Indicator (tappable to inspect on Home screen)
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(
                    if (dashboardExpanded) JarvisColors.SurfaceCard else JarvisColors.SurfaceDark
                )
                .border(
                    width = 1.dp,
                    color = if (workingRunsCount > 0) JarvisColors.AccentSilver else JarvisColors.Hairline,
                    shape = RoundedCornerShape(8.dp)
                )
                .clickable(onClick = onToggleDashboard)
                .padding(horizontal = 8.dp, vertical = 5.dp)
        ) {
            Text(
                text = if (workingRunsCount > 0) "AGT $workingRunsCount" else "AGENTS",
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.TextPrimary
            )
        }

        IconButton(onClick = { onOpenModal(ActiveModal.TASK_PLANNER) }, modifier = Modifier.size(32.dp)) {
            Icon(
                Icons.Outlined.EventNote,
                contentDescription = "Task Schedule Planner",
                tint = if (scheduledActiveCount > 0) JarvisColors.AccentSilver else JarvisColors.TextSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
        IconButton(onClick = { onOpenModal(ActiveModal.TASK_REPORTS) }, modifier = Modifier.size(32.dp)) {
            Icon(
                Icons.Outlined.Assessment,
                contentDescription = "Task Return Report",
                tint = if (unreadReportsCount > 0) JarvisColors.StatusPositive else JarvisColors.TextSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
        IconButton(onClick = { onOpenModal(ActiveModal.HISTORY) }, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Outlined.Forum, contentDescription = "Conversations", tint = JarvisColors.TextSecondary, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = { onOpenModal(ActiveModal.AGENTS_MANAGER) }, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Outlined.Hub, contentDescription = "Manage Agents", tint = JarvisColors.TextSecondary, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = { onOpenModal(ActiveModal.MEMORY_NOTES_REMINDERS) }, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Outlined.BookmarkBorder, contentDescription = "Memory, Notes & Reminders", tint = JarvisColors.TextSecondary, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = { onOpenModal(ActiveModal.SETTINGS_API) }, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Outlined.Settings, contentDescription = "Settings & APIs", tint = JarvisColors.TextSecondary, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun TranscriptItem(message: ChatMessage) {
    val isUser = message.sender == MessageSender.USER
    val isSystem = message.sender == MessageSender.SYSTEM

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(if (isSystem) 1f else 0.88f)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    when (message.sender) {
                        MessageSender.USER -> JarvisColors.SurfaceElevated
                        MessageSender.ASSISTANT -> JarvisColors.SurfaceDark
                        MessageSender.SYSTEM -> JarvisColors.Obsidian
                    }
                )
                .border(
                    width = 1.dp,
                    color = if (isUser) JarvisColors.AccentSilver.copy(alpha = 0.25f) else JarvisColors.Hairline,
                    shape = RoundedCornerShape(10.dp)
                )
                .padding(horizontal = 12.dp, vertical = 9.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = when (message.sender) {
                        MessageSender.USER -> if (message.viaVoice) "YOU (VOICE)" else "YOU"
                        MessageSender.ASSISTANT -> "J.A.R.V.I.S."
                        MessageSender.SYSTEM -> "SYSTEM"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = when (message.sender) {
                        MessageSender.USER -> JarvisColors.AccentSilver
                        MessageSender.ASSISTANT -> JarvisColors.PureWhite
                        MessageSender.SYSTEM -> JarvisColors.TextMuted
                    }
                )
                message.providerUsed?.let { provider ->
                    Text(
                        text = listOfNotNull(provider, message.modelUsed).joinToString(" / "),
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = message.content,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isSystem) JarvisColors.TextSecondary else JarvisColors.TextPrimary
            )
        }
    }
}

@Composable
private fun UnifiedComposerBar(
    value: String,
    phase: AssistantPhase,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    onVoicePress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isVoiceActive = phase != AssistantPhase.IDLE
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(
                    text = "Command or ask J.A.R.V.I.S...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = JarvisColors.TextMuted
                )
            },
            singleLine = false,
            maxLines = 4,
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = JarvisColors.SurfaceDark,
                unfocusedContainerColor = JarvisColors.SurfaceDark,
                focusedBorderColor = JarvisColors.AccentSilver,
                unfocusedBorderColor = JarvisColors.Hairline,
                focusedTextColor = JarvisColors.TextPrimary,
                unfocusedTextColor = JarvisColors.TextPrimary
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { onSend() })
        )

        IconButton(
            onClick = onVoicePress,
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (isVoiceActive) JarvisColors.PureWhite else JarvisColors.SurfaceElevated)
                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
        ) {
            Icon(
                imageVector = if (phase == AssistantPhase.SPEAKING || phase == AssistantPhase.THINKING) {
                    Icons.Outlined.Stop
                } else {
                    Icons.Outlined.Mic
                },
                contentDescription = if (isVoiceActive) "Stop or Interrupt Voice" else "Voice Input",
                tint = if (isVoiceActive) JarvisColors.Obsidian else JarvisColors.PureWhite
            )
        }

        IconButton(
            onClick = onSend,
            enabled = value.isNotBlank(),
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(
                    if (value.isNotBlank()) JarvisColors.PureWhite else JarvisColors.SurfaceDark
                )
                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.Send,
                contentDescription = "Send Command",
                tint = if (value.isNotBlank()) JarvisColors.Obsidian else JarvisColors.TextMuted
            )
        }
    }
}
