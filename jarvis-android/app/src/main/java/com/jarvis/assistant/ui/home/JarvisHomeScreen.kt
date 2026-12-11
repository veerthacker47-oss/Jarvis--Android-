package com.jarvis.assistant.ui.home

import android.content.Intent
import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.EventNote
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.AttachmentKind
import com.jarvis.assistant.domain.model.ChatAttachment
import com.jarvis.assistant.domain.model.ChatMessage
import com.jarvis.assistant.domain.model.GeneratedImageArtifact
import com.jarvis.assistant.domain.model.MessageSender
import com.jarvis.assistant.domain.model.ResearchActivitySummary
import com.jarvis.assistant.domain.model.SourceCitation
import com.jarvis.assistant.domain.model.TimerEntry
import com.jarvis.assistant.ui.agents.AgentActivityDashboard
import com.jarvis.assistant.ui.face.ParticleFaceGlyph
import com.jarvis.assistant.ui.face.ParticleHumanFace
import com.jarvis.assistant.ui.state.ActiveModal
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.theme.JarvisColors
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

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
    onPickImages: () -> Unit,
    onPickVideo: () -> Unit,
    onCaptureCameraPhoto: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onRetryImageGeneration: (String) -> Unit,
    onCancelTimer: (String) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier
) {
    val activeMessages = uiState.activeConversation?.messages.orEmpty()
    val activeTimers = remember(uiState.timers) {
        uiState.timers.filter { !it.completed && !it.cancelled }
    }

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

        // Active Countdown Timers Strip
        if (activeTimers.isNotEmpty()) {
            ActiveTimersStrip(
                timers = activeTimers,
                nowEpochMs = uiState.timerTickerEpochMs,
                onCancelTimer = onCancelTimer,
                onOpenTimersPanel = { onOpenModal(ActiveModal.MEMORY_NOTES_REMINDERS) }
            )
        }

        // Autonomous Schedule & Return Report quick bar (when tasks exist)
        if (uiState.scheduledTasks.isNotEmpty()) {
            val report = uiState.returnReport
            val doneCount = report?.completedTasks?.size ?: 0
            val runningCount = uiState.runningScheduledTasksCount
            val waitingNetCount = uiState.waitingNetworkTasksCount
            val pausedOrStoppedCount = uiState.interruptedOrPausedTasksCount
            val failedCount = uiState.failedScheduledTasksCount
            val queuedCount = uiState.queuedOrScheduledTasksCount
            val unread = uiState.unreadTaskCompletionsCount
            val statusSummary = buildList {
                if (unread > 0) add("$unread completed ready")
                if (runningCount > 0) add("$runningCount running")
                if (waitingNetCount > 0) add("$waitingNetCount waiting network")
                if (pausedOrStoppedCount > 0) add("$pausedOrStoppedCount paused/stopped")
                if (failedCount > 0) add("$failedCount failed")
                if (queuedCount > 0) add("$queuedCount queued")
                if (isEmpty()) add("$doneCount completed")
            }.joinToString(" • ")

            val borderColor = when {
                unread > 0 -> JarvisColors.StatusPositive
                failedCount > 0 || pausedOrStoppedCount > 0 || waitingNetCount > 0 -> JarvisColors.StatusWarning
                else -> JarvisColors.Hairline
            }
            val textColor = when {
                unread > 0 -> JarvisColors.StatusPositive
                failedCount > 0 || pausedOrStoppedCount > 0 || waitingNetCount > 0 -> JarvisColors.StatusWarning
                else -> JarvisColors.AccentIce
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(JarvisColors.SurfaceDark)
                    .border(
                        width = 1.dp,
                        color = borderColor,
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
                    text = "Tasks (IST): $statusSummary",
                    style = MaterialTheme.typography.labelSmall,
                    color = textColor,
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

        // Live Web / Deep Research Progress Card
        uiState.activeResearchSummary?.let { activeResearch ->
            ResearchActivityCard(
                summary = activeResearch,
                expandedByDefault = true,
                modifier = Modifier.padding(vertical = 4.dp)
            )
        }

        // Custom Obsidian Animated Image Generation Card (no fake percentages)
        uiState.activeImageGenPrompt?.let { prompt ->
            ImageGenerationProgressCard(
                prompt = prompt,
                onInterrupt = onInterruptTurn,
                modifier = Modifier.padding(vertical = 4.dp)
            )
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
                TranscriptItem(
                    message = msg,
                    onRetryImageGeneration = onRetryImageGeneration
                )
            }
        }

        // Unified Text + Media + Live Camera + Voice Composer
        UnifiedComposerBar(
            value = uiState.composerText,
            pendingAttachments = uiState.pendingAttachments,
            hasVisionCapability = uiState.hasVisionCapability,
            phase = uiState.phase,
            onValueChange = onComposerChange,
            onSend = onSubmitMessage,
            onVoicePress = onVoicePress,
            onPickImages = onPickImages,
            onPickVideo = onPickVideo,
            onCaptureCameraPhoto = onCaptureCameraPhoto,
            onRemoveAttachment = onRemoveAttachment,
            onOpenLiveCameraVoice = { onOpenModal(ActiveModal.LIVE_VISION_VOICE) },
            modifier = Modifier.padding(top = 6.dp, bottom = 10.dp)
        )
    }
}

@Composable
private fun ActiveTimersStrip(
    timers: List<TimerEntry>,
    nowEpochMs: Long,
    onCancelTimer: (String) -> Unit,
    onOpenTimersPanel: () -> Unit
) {
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(timers, key = { it.id }) { timer ->
            val remainingSec = ((timer.targetEpochMs - nowEpochMs) / 1000L).coerceAtLeast(0L)
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(JarvisColors.SurfaceElevated)
                    .border(1.dp, JarvisColors.AccentSilver.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
                    .clickable(onClick = onOpenTimersPanel)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Timer,
                    contentDescription = "Active Timer",
                    tint = JarvisColors.AccentIce,
                    modifier = Modifier.size(16.dp)
                )
                Column {
                    Text(
                        text = timer.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = formatCountdownClock(remainingSec),
                        style = MaterialTheme.typography.labelMedium,
                        color = JarvisColors.PureWhite
                    )
                }
                IconButton(
                    onClick = { onCancelTimer(timer.id) },
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Cancel Timer",
                        tint = JarvisColors.TextMuted,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageGenerationProgressCard(
    prompt: String,
    onInterrupt: () -> Unit,
    modifier: Modifier = Modifier
) {
    var elapsedSec by remember(prompt) { mutableIntStateOf(0) }
    LaunchedEffect(prompt) {
        elapsedSec = 0
        while (true) {
            delay(1_000L)
            elapsedSec += 1
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "imgGenTransition")
    val rotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbitalRotation"
    )
    val wavePhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wavePhase"
    )

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(JarvisColors.SurfaceElevated)
            .border(1.dp, JarvisColors.AccentSilver.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Canvas(modifier = Modifier.size(34.dp)) {
            val strokeWidth = 2.4.dp.toPx()
            drawCircle(
                color = JarvisColors.Hairline,
                style = Stroke(width = strokeWidth)
            )
            drawArc(
                color = JarvisColors.PureWhite,
                startAngle = rotation,
                sweepAngle = 110f,
                useCenter = false,
                topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f),
                size = Size(size.width - strokeWidth, size.height - strokeWidth),
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
            )
            drawArc(
                color = JarvisColors.AccentIce,
                startAngle = rotation + 180f,
                sweepAngle = 70f,
                useCenter = false,
                topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f),
                size = Size(size.width - strokeWidth, size.height - strokeWidth),
                style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
            )
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "GENERATING IMAGE",
                    style = MaterialTheme.typography.labelMedium,
                    color = JarvisColors.PureWhite
                )
                Text(
                    text = "${elapsedSec}s elapsed",
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisColors.AccentIce
                )
            }
            Text(
                text = prompt,
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
            ) {
                val path = Path()
                val midY = size.height / 2f
                val amp = size.height * 0.34f
                val stepPx = 4f
                var x = 0f
                while (x <= size.width) {
                    val norm = x / size.width.coerceAtLeast(1f)
                    val y = midY + sin((norm * 4f * PI).toFloat() + wavePhase) * amp
                    if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                    x += stepPx
                }
                drawPath(
                    path = path,
                    color = JarvisColors.AccentSilver,
                    style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(JarvisColors.SurfaceDark)
                .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
                .clickable(onClick = onInterrupt)
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Text("CANCEL", style = MaterialTheme.typography.labelSmall, color = JarvisColors.TextSecondary)
        }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TranscriptItem(
    message: ChatMessage,
    onRetryImageGeneration: (String) -> Unit
) {
    val isUser = message.sender == MessageSender.USER
    val isSystem = message.sender == MessageSender.SYSTEM
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(if (isSystem) 1f else 0.92f)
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
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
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

            // Attached media chips on user messages
            if (message.attachments.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    message.attachments.forEach { att ->
                        AttachmentSummaryChip(attachment = att)
                    }
                }
            }

            // Collapsible Research Activity Summary
            message.researchActivity?.let { summary ->
                ResearchActivityCard(summary = summary, expandedByDefault = false)
            }

            // Rich Markdown Content with Headings, Code Blocks & Bordered Scrollable Tables
            if (message.content.isNotBlank()) {
                MarkdownMessageContent(
                    markdown = message.content,
                    isSystem = isSystem
                )
            }

            // Generated Image Gallery Cards
            message.generatedImages.forEach { artifact ->
                GeneratedImageCard(
                    artifact = artifact,
                    onShare = {
                        runCatching {
                            val file = File(artifact.localFilePath)
                            if (file.exists()) {
                                val contentUri = FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    file
                                )
                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "image/png"
                                    putExtra(Intent.EXTRA_STREAM, contentUri)
                                    putExtra(Intent.EXTRA_TEXT, artifact.prompt)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    Intent.createChooser(shareIntent, "Share Generated Image")
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    },
                    onRetry = { onRetryImageGeneration(artifact.prompt) }
                )
            }

            // Clickable Source Citations
            if (message.citations.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "SOURCES (${message.citations.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.AccentIce
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        message.citations.forEach { citation ->
                            CitationChip(
                                citation = citation,
                                onClick = { runCatching { uriHandler.openUri(citation.url) } }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentSummaryChip(attachment: ChatAttachment) {
    val label = if (attachment.kind == AttachmentKind.VIDEO.name) {
        "${attachment.displayName} (${attachment.sampledFrameCount} frames)"
    } else {
        attachment.displayName
    }
    val thumbBitmap = remember(attachment.localCachePaths) {
        val path = attachment.localCachePaths.firstOrNull()
        if (!path.isNullOrBlank()) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
            }.getOrNull()
        } else {
            null
        }
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(JarvisColors.SurfaceCard)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (thumbBitmap != null) {
            Image(
                bitmap = thumbBitmap,
                contentDescription = label,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(4.dp))
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.AccentSilver,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ResearchActivityCard(
    summary: ResearchActivitySummary,
    expandedByDefault: Boolean,
    modifier: Modifier = Modifier
) {
    var expanded by remember(summary.mode, summary.finished) { mutableStateOf(expandedByDefault) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(JarvisColors.SurfaceCard)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
            .clickable { expanded = !expanded }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = if (summary.finished) {
                    "${summary.mode} • ${summary.sourcesCount} sources reviewed"
                } else {
                    "${summary.mode} running • ${summary.sourcesCount} sources"
                },
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.AccentIce,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(
                imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                contentDescription = "Toggle Research Steps",
                tint = JarvisColors.TextMuted,
                modifier = Modifier.size(16.dp)
            )
        }
        AnimatedVisibility(visible = expanded && summary.steps.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                summary.steps.forEach { step ->
                    Text(
                        text = "• $step",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun CitationChip(
    citation: SourceCitation,
    onClick: () -> Unit
) {
    val meta = buildString {
        if (citation.publisher.isNotBlank()) append(citation.publisher)
        if (citation.publishedDate.isNotBlank()) {
            if (isNotEmpty()) append(" • ")
            append(citation.publishedDate)
        }
    }
    Column(
        modifier = Modifier
            .widthIn(max = 260.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(JarvisColors.SurfaceElevated)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.Link,
                contentDescription = null,
                tint = JarvisColors.AccentIce,
                modifier = Modifier.size(12.dp)
            )
            Text(
                text = citation.title.ifBlank { citation.url },
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.TextPrimary,
                textDecoration = TextDecoration.Underline,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (meta.isNotBlank()) {
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall,
                color = JarvisColors.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun GeneratedImageCard(
    artifact: GeneratedImageArtifact,
    onShare: () -> Unit,
    onRetry: () -> Unit
) {
    val bitmap = remember(artifact.localFilePath) {
        runCatching {
            val file = File(artifact.localFilePath)
            if (file.exists()) BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() else null
        }.getOrNull()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(JarvisColors.SurfaceCard)
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(10.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = artifact.prompt,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(JarvisColors.Obsidian)
            )
        } else {
            Text(
                text = "Image file unavailable on local storage (${artifact.localFilePath}).",
                style = MaterialTheme.typography.bodySmall,
                color = JarvisColors.StatusWarning
            )
        }
        Text(
            text = "${artifact.providerName} • ${artifact.modelId}",
            style = MaterialTheme.typography.labelSmall,
            color = JarvisColors.AccentIce
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onShare,
                enabled = bitmap != null,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Outlined.Share, contentDescription = null, tint = JarvisColors.PureWhite, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Share / Save", style = MaterialTheme.typography.labelSmall, color = JarvisColors.PureWhite)
            }
            OutlinedButton(
                onClick = onRetry,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, tint = JarvisColors.AccentSilver, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Retry", style = MaterialTheme.typography.labelSmall, color = JarvisColors.AccentSilver)
            }
        }
    }
}

private sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class BulletItem(val marker: String, val text: String) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
}

@Composable
private fun MarkdownMessageContent(
    markdown: String,
    isSystem: Boolean
) {
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val baseColor = if (isSystem) JarvisColors.TextSecondary else JarvisColors.TextPrimary

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (block in blocks) {
            when (block) {
                is MarkdownBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        text = buildInlineMarkdown(block.text),
                        style = style,
                        color = if (block.level <= 2) JarvisColors.PureWhite else JarvisColors.AccentIce
                    )
                }

                is MarkdownBlock.Paragraph -> {
                    Text(
                        text = buildInlineMarkdown(block.text),
                        style = MaterialTheme.typography.bodyMedium,
                        color = baseColor
                    )
                }

                is MarkdownBlock.BulletItem -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = block.marker,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = JarvisColors.AccentIce
                        )
                        Text(
                            text = buildInlineMarkdown(block.text),
                            style = MaterialTheme.typography.bodyMedium,
                            color = baseColor,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                is MarkdownBlock.CodeBlock -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(JarvisColors.Obsidian)
                            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                            .padding(8.dp)
                    ) {
                        if (block.language.isNotBlank()) {
                            Text(
                                text = block.language.uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = JarvisColors.TextMuted
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        Box(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                            Text(
                                text = block.code,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = JarvisColors.AccentSilver
                            )
                        }
                    }
                }

                is MarkdownBlock.Table -> {
                    MarkdownBorderedTable(headers = block.headers, rows = block.rows)
                }
            }
        }
    }
}

@Composable
private fun MarkdownBorderedTable(
    headers: List<String>,
    rows: List<List<String>>
) {
    val columnCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0)
    if (columnCount <= 0) return

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
            .horizontalScroll(rememberScrollState())
    ) {
        Column {
            // Header Row
            Row(
                modifier = Modifier
                    .height(IntrinsicSize.Min)
                    .background(JarvisColors.SurfaceCard)
            ) {
                for (colIdx in 0 until columnCount) {
                    val cell = headers.getOrNull(colIdx).orEmpty()
                    Box(
                        modifier = Modifier
                            .widthIn(min = 96.dp, max = 220.dp)
                            .fillMaxHeight()
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = buildInlineMarkdown(cell),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = JarvisColors.PureWhite
                        )
                    }
                    if (colIdx < columnCount - 1) {
                        VerticalDivider(color = JarvisColors.Hairline, modifier = Modifier.fillMaxHeight())
                    }
                }
            }
            HorizontalDivider(color = JarvisColors.Hairline)

            // Body Rows
            rows.forEachIndexed { rowIndex, rowCells ->
                Row(
                    modifier = Modifier
                        .height(IntrinsicSize.Min)
                        .background(
                            if (rowIndex % 2 == 0) JarvisColors.Obsidian else JarvisColors.SurfaceDark
                        )
                ) {
                    for (colIdx in 0 until columnCount) {
                        val cell = rowCells.getOrNull(colIdx).orEmpty()
                        Box(
                            modifier = Modifier
                                .widthIn(min = 96.dp, max = 220.dp)
                                .fillMaxHeight()
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = buildInlineMarkdown(cell),
                                style = MaterialTheme.typography.bodySmall,
                                color = JarvisColors.TextPrimary
                            )
                        }
                        if (colIdx < columnCount - 1) {
                            VerticalDivider(color = JarvisColors.Hairline, modifier = Modifier.fillMaxHeight())
                        }
                    }
                }
                if (rowIndex < rows.lastIndex) {
                    HorizontalDivider(color = JarvisColors.Hairline)
                }
            }
        }
    }
}

private fun parseMarkdownBlocks(raw: String): List<MarkdownBlock> {
    val lines = raw.replace("\r\n", "\n").split("\n")
    val blocks = mutableListOf<MarkdownBlock>()
    val paragraphBuffer = mutableListOf<String>()
    var i = 0

    fun flushParagraph() {
        if (paragraphBuffer.isNotEmpty()) {
            blocks.add(MarkdownBlock.Paragraph(paragraphBuffer.joinToString("\n")))
            paragraphBuffer.clear()
        }
    }

    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()

        // Fenced code block
        if (trimmed.startsWith("```")) {
            flushParagraph()
            val lang = trimmed.removePrefix("```").trim()
            val codeLines = mutableListOf<String>()
            i += 1
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                codeLines.add(lines[i])
                i += 1
            }
            blocks.add(MarkdownBlock.CodeBlock(lang, codeLines.joinToString("\n")))
            i += 1
            continue
        }

        // Markdown table detection: header line with '|' followed by separator line with '---'
        if (trimmed.contains("|") && i + 1 < lines.size && isMarkdownTableSeparator(lines[i + 1])) {
            flushParagraph()
            val headers = splitMarkdownTableRow(trimmed)
            i += 2
            val tableRows = mutableListOf<List<String>>()
            while (i < lines.size) {
                val rowTrim = lines[i].trim()
                if (!rowTrim.contains("|") || rowTrim.isEmpty()) break
                tableRows.add(splitMarkdownTableRow(rowTrim))
                i += 1
            }
            blocks.add(MarkdownBlock.Table(headers, tableRows))
            continue
        }

        if (trimmed.isEmpty()) {
            flushParagraph()
            i += 1
            continue
        }

        // Headings
        val headingMatch = Regex("^(#{1,3})\\s+(.+)$").find(trimmed)
        if (headingMatch != null) {
            flushParagraph()
            blocks.add(
                MarkdownBlock.Heading(
                    level = headingMatch.groupValues[1].length,
                    text = headingMatch.groupValues[2].trim()
                )
            )
            i += 1
            continue
        }

        // Bullet or numbered list
        val bulletMatch = Regex("^([-*•])\\s+(.+)$").find(trimmed)
        val numberedMatch = Regex("^(\\d+\\.)\\s+(.+)$").find(trimmed)
        if (bulletMatch != null) {
            flushParagraph()
            blocks.add(MarkdownBlock.BulletItem("•", bulletMatch.groupValues[2].trim()))
            i += 1
            continue
        }
        if (numberedMatch != null) {
            flushParagraph()
            blocks.add(MarkdownBlock.BulletItem(numberedMatch.groupValues[1], numberedMatch.groupValues[2].trim()))
            i += 1
            continue
        }

        paragraphBuffer.add(line)
        i += 1
    }

    flushParagraph()
    return blocks
}

private fun isMarkdownTableSeparator(line: String): Boolean {
    val clean = line.trim().removePrefix("|").removeSuffix("|")
    if (!clean.contains("-")) return false
    val parts = clean.split("|")
    return parts.isNotEmpty() && parts.all { part ->
        val p = part.trim()
        p.isNotEmpty() && p.all { it == '-' || it == ':' }
    }
}

private fun splitMarkdownTableRow(line: String): List<String> {
    var s = line.trim()
    if (s.startsWith("|")) s = s.drop(1)
    if (s.endsWith("|")) s = s.dropLast(1)
    return s.split("|").map { it.trim() }
}

private fun buildInlineMarkdown(text: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        if (text.startsWith("**", i)) {
            val end = text.indexOf("**", i + 2)
            if (end != -1) {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(text.substring(i + 2, end))
                }
                i = end + 2
                continue
            }
        }
        if (text[i] == '`') {
            val end = text.indexOf('`', i + 1)
            if (end != -1) {
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = JarvisColors.SurfaceCard,
                        color = JarvisColors.AccentSilver
                    )
                ) {
                    append(text.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        if (text[i] == '*' && !text.startsWith("**", i)) {
            val end = text.indexOf('*', i + 1)
            if (end != -1 && end > i + 1) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(text.substring(i + 1, end))
                }
                i = end + 1
                continue
            }
        }
        append(text[i])
        i += 1
    }
}

@Composable
private fun UnifiedComposerBar(
    value: String,
    pendingAttachments: List<ChatAttachment>,
    hasVisionCapability: Boolean,
    phase: AssistantPhase,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    onVoicePress: () -> Unit,
    onPickImages: () -> Unit,
    onPickVideo: () -> Unit,
    onCaptureCameraPhoto: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onOpenLiveCameraVoice: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isVoiceActive = phase != AssistantPhase.IDLE
    var showMediaMenu by remember { mutableStateOf(false) }
    val canSend = value.isNotBlank() || pendingAttachments.isNotEmpty()

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (pendingAttachments.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(pendingAttachments, key = { it.id }) { att ->
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(JarvisColors.SurfaceElevated)
                            .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(8.dp))
                            .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val label = if (att.kind == AttachmentKind.VIDEO.name) {
                            "${att.displayName} (${att.sampledFrameCount}f)"
                        } else {
                            att.displayName
                        }
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            color = JarvisColors.AccentIce,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 150.dp)
                        )
                        IconButton(
                            onClick = { onRemoveAttachment(att.id) },
                            modifier = Modifier.size(22.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Remove Attachment",
                                tint = JarvisColors.TextMuted,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box {
                IconButton(
                    onClick = { showMediaMenu = true },
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(JarvisColors.SurfaceDark)
                        .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AddPhotoAlternate,
                        contentDescription = "Attach Photos or Video",
                        tint = if (pendingAttachments.isNotEmpty()) JarvisColors.PureWhite else JarvisColors.TextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                DropdownMenu(
                    expanded = showMediaMenu,
                    onDismissRequest = { showMediaMenu = false },
                    modifier = Modifier.background(JarvisColors.SurfaceElevated)
                ) {
                    DropdownMenuItem(
                        text = { Text("Pick Photos (up to 4)", color = JarvisColors.TextPrimary) },
                        leadingIcon = { Icon(Icons.Outlined.PhotoLibrary, contentDescription = null, tint = JarvisColors.AccentIce) },
                        onClick = {
                            showMediaMenu = false
                            onPickImages()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Take Camera Photo", color = JarvisColors.TextPrimary) },
                        leadingIcon = { Icon(Icons.Outlined.CameraAlt, contentDescription = null, tint = JarvisColors.AccentIce) },
                        onClick = {
                            showMediaMenu = false
                            onCaptureCameraPhoto()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Pick Video (Sample Frames)", color = JarvisColors.TextPrimary) },
                        leadingIcon = { Icon(Icons.Outlined.VideoLibrary, contentDescription = null, tint = JarvisColors.AccentIce) },
                        onClick = {
                            showMediaMenu = false
                            onPickVideo()
                        }
                    )
                }
            }

            IconButton(
                onClick = onOpenLiveCameraVoice,
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(JarvisColors.SurfaceDark)
                    .border(
                        width = 1.dp,
                        color = if (hasVisionCapability) JarvisColors.AccentSilver.copy(alpha = 0.45f) else JarvisColors.Hairline,
                        shape = RoundedCornerShape(12.dp)
                    )
            ) {
                Icon(
                    imageVector = Icons.Outlined.Videocam,
                    contentDescription = "Live Camera & Voice",
                    tint = if (hasVisionCapability) JarvisColors.AccentIce else JarvisColors.TextMuted,
                    modifier = Modifier.size(20.dp)
                )
            }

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
                keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() })
            )

            IconButton(
                onClick = onVoicePress,
                modifier = Modifier
                    .size(44.dp)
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
                enabled = canSend,
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (canSend) JarvisColors.PureWhite else JarvisColors.SurfaceDark
                    )
                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(12.dp))
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.Send,
                    contentDescription = "Send Command",
                    tint = if (canSend) JarvisColors.Obsidian else JarvisColors.TextMuted
                )
            }
        }
    }
}

private fun formatCountdownClock(totalSeconds: Long): String {
    val h = totalSeconds / 3600L
    val m = (totalSeconds % 3600L) / 60L
    val s = totalSeconds % 60L
    return if (h > 0L) {
        String.format("%d:%02d:%02d", h, m, s)
    } else {
        String.format("%02d:%02d", m, s)
    }
}
