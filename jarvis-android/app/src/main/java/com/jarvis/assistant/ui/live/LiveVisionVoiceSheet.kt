package com.jarvis.assistant.ui.live

import android.graphics.Bitmap
import android.util.Base64
import android.view.ViewGroup
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.ui.face.ParticleHumanFace
import com.jarvis.assistant.ui.state.JarvisUiState
import com.jarvis.assistant.ui.theme.JarvisColors
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Authorized Live Camera + Real-Time Voice multimodal session screen.
 * Streams bounded compressed JPEG camera frames only while explicitly open and unpaused,
 * pairs with VoiceSessionCoordinator for two-way voice + barge-in, and fails clearly if
 * Camera permission, Mic permission, or Vision model capability is missing.
 */
@Composable
fun LiveVisionVoiceSheet(
    uiState: JarvisUiState,
    onRequestCameraPermission: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onUpdateLatestFrame: (String?) -> Unit,
    onTalkOrBargeIn: () -> Unit,
    onDescribeCurrentFrame: () -> Unit,
    onInterrupt: () -> Unit,
    onStartRealtimeSession: (liveCameraActive: Boolean) -> Unit,
    onStopRealtimeSession: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var cameraPaused by remember { mutableStateOf(false) }
    var useFrontCamera by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var framesCaptured by remember { mutableIntStateOf(0) }
    val lastSampledMs = remember { mutableLongStateOf(0L) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose {
            onUpdateLatestFrame(null)
            onStopRealtimeSession()
            analysisExecutor.shutdown()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(JarvisColors.Obsidian)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Top header bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = {
                    onUpdateLatestFrame(null)
                    onStopRealtimeSession()
                    onClose()
                }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "Back",
                        tint = JarvisColors.PureWhite
                    )
                }
                Column {
                    Text(
                        text = "Live Vision + Voice",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = JarvisColors.PureWhite
                    )
                    Text(
                        text = "${uiState.phase.label} • ${if (cameraPaused) "Camera Paused" else "Camera Live ($framesCaptured frames)"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.TextSecondary
                    )
                    Text(
                        text = uiState.voicePipelineLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisColors.AccentIce
                    )
                }
            }
            ParticleHumanFace(
                phase = uiState.phase,
                audioLevel = uiState.audioLevel,
                modifier = Modifier.size(48.dp)
            )
        }

        Spacer(Modifier.height(8.dp))

        if (uiState.hasRealtimeVoiceConfigured) {
            val rtName = uiState.selectedRealtimeProvider?.displayName ?: "Realtime Voice"
            val visionSupported = uiState.selectedRealtimeProvider?.supportsVisionWithRealtime == true
            Surface(
                color = JarvisColors.SurfaceDark,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(
                    1.dp,
                    if (uiState.realtimeVoiceActive) JarvisColors.AccentIce else JarvisColors.Hairline
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (uiState.realtimeVoiceActive) {
                                "Real-Time Duplex Live ($rtName)"
                            } else {
                                "Real-Time Mode Ready ($rtName)"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (uiState.realtimeVoiceActive) JarvisColors.AccentIce else JarvisColors.PureWhite
                        )
                        Text(
                            text = if (visionSupported) {
                                "Streams camera frames + voice natively when active."
                            } else {
                                "Provider supports voice only; use Snapshot Analyze for camera frames."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = JarvisColors.TextSecondary
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            if (uiState.realtimeVoiceActive) {
                                onStopRealtimeSession()
                            } else if (!uiState.permissions.microphoneGranted) {
                                onRequestMicPermission()
                            } else {
                                onStartRealtimeSession(uiState.permissions.cameraGranted && !cameraPaused)
                            }
                        },
                        border = BorderStroke(
                            1.dp,
                            if (uiState.realtimeVoiceActive) JarvisColors.StatusDanger else JarvisColors.AccentIce
                        )
                    ) {
                        Text(
                            text = if (uiState.realtimeVoiceActive) "End Live" else "Go Live",
                            color = if (uiState.realtimeVoiceActive) JarvisColors.StatusDanger else JarvisColors.AccentIce
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        if (!uiState.hasVisionCapability && !(uiState.realtimeVoiceActive && uiState.realtimeVoiceSupportsVision)) {
            Surface(
                color = JarvisColors.SurfaceElevated,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, JarvisColors.StatusDanger.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "Vision Model Not Configured",
                        style = MaterialTheme.typography.titleSmall,
                        color = JarvisColors.StatusDanger
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Enable 'Vision' on an enabled AI provider (e.g., gemini-2.5-flash, gpt-4o-mini, or an OpenRouter vision model) inside Settings -> AI & Routing before analyzing live camera frames.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextSecondary
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        if (!uiState.permissions.cameraGranted) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(JarvisColors.SurfaceDark)
                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.VideocamOff,
                        contentDescription = null,
                        tint = JarvisColors.TextSecondary,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Camera Permission Required",
                        style = MaterialTheme.typography.titleMedium,
                        color = JarvisColors.PureWhite
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Grant Camera access to let J.A.R.V.I.S. see through your Galaxy A17 camera while speaking with you.",
                        style = MaterialTheme.typography.bodySmall,
                        color = JarvisColors.TextSecondary
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = onRequestCameraPermission,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = JarvisColors.PureWhite,
                            contentColor = JarvisColors.Obsidian
                        )
                    ) {
                        Text("Grant Camera Permission")
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(JarvisColors.SurfaceDark)
                    .border(1.dp, JarvisColors.Hairline, RoundedCornerShape(18.dp))
            ) {
                if (!cameraPaused) {
                    AndroidView(
                        factory = { ctx ->
                            PreviewView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                scaleType = PreviewView.ScaleType.FILL_CENTER
                            }
                        },
                        update = { previewView ->
                            val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
                            cameraProviderFuture.addListener(
                                {
                                    runCatching {
                                        val provider = cameraProviderFuture.get()
                                        val preview = Preview.Builder().build().also {
                                            it.surfaceProvider = previewView.surfaceProvider
                                        }
                                        val selector = if (useFrontCamera) {
                                            CameraSelector.DEFAULT_FRONT_CAMERA
                                        } else {
                                            CameraSelector.DEFAULT_BACK_CAMERA
                                        }
                                        val analysis = ImageAnalysis.Builder()
                                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                            .build()
                                            .also { imageAnalysis ->
                                                imageAnalysis.setAnalyzer(analysisExecutor) { proxy ->
                                                    try {
                                                        val now = System.currentTimeMillis()
                                                        if (now - lastSampledMs.longValue >= 1_200L) {
                                                            lastSampledMs.longValue = now
                                                            val bmp = proxy.toBitmap()
                                                            val scaled = scaleLiveFrame(bmp, 768)
                                                            if (scaled !== bmp) bmp.recycle()
                                                            val out = ByteArrayOutputStream()
                                                            scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
                                                            scaled.recycle()
                                                            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                                            onUpdateLatestFrame(b64)
                                                            framesCaptured += 1
                                                        }
                                                    } catch (_: Exception) {
                                                    } finally {
                                                        proxy.close()
                                                    }
                                                }
                                            }
                                        provider.unbindAll()
                                        provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                                        cameraError = null
                                    }.onFailure { err ->
                                        cameraError = err.message ?: "Unable to start CameraX preview."
                                    }
                                },
                                ContextCompat.getMainExecutor(context)
                            )
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Outlined.VideocamOff,
                                contentDescription = null,
                                tint = JarvisColors.TextSecondary,
                                modifier = Modifier.size(40.dp)
                            )
                            Spacer(Modifier.height(6.dp))
                            Text("Camera Stream Paused", color = JarvisColors.TextSecondary)
                        }
                    }
                }

                // Floating live status badge
                Surface(
                    color = JarvisColors.Obsidian.copy(alpha = 0.78f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, JarvisColors.Hairline),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                ) {
                    Text(
                        text = cameraError ?: if (cameraPaused) "PAUSED" else "LIVE VISION",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (cameraError != null) JarvisColors.StatusDanger else JarvisColors.AccentIce,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                if (uiState.liveVoicePartial.isNotBlank()) {
                    Surface(
                        color = JarvisColors.Obsidian.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, JarvisColors.AccentSilver),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(12.dp)
                    ) {
                        Text(
                            text = uiState.liveVoicePartial,
                            style = MaterialTheme.typography.bodyMedium,
                            color = JarvisColors.PureWhite,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        val lastReply = uiState.activeConversation?.messages?.lastOrNull()?.content.orEmpty()
        if (lastReply.isNotBlank()) {
            Surface(
                color = JarvisColors.SurfaceElevated,
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, JarvisColors.Hairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = lastReply.take(260),
                    style = MaterialTheme.typography.bodySmall,
                    color = JarvisColors.TextSecondary,
                    maxLines = 4,
                    modifier = Modifier.padding(10.dp)
                )
            }
            Spacer(Modifier.height(10.dp))
        }

        // Control deck: Camera toggle, Switch lens, Primary Voice/Barge-In, Snapshot Ask, Interrupt
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = {
                    cameraPaused = !cameraPaused
                    if (cameraPaused) onUpdateLatestFrame(null)
                },
                border = BorderStroke(1.dp, JarvisColors.Hairline)
            ) {
                Icon(
                    imageVector = if (cameraPaused) Icons.Outlined.Videocam else Icons.Outlined.VideocamOff,
                    contentDescription = null,
                    tint = JarvisColors.PureWhite,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text(if (cameraPaused) "Resume" else "Pause", color = JarvisColors.PureWhite)
            }

            IconButton(
                onClick = { useFrontCamera = !useFrontCamera },
                modifier = Modifier
                    .clip(CircleShape)
                    .background(JarvisColors.SurfaceElevated)
            ) {
                Icon(Icons.Outlined.Cameraswitch, contentDescription = "Switch camera", tint = JarvisColors.PureWhite)
            }

            Button(
                onClick = {
                    if (!uiState.permissions.microphoneGranted) {
                        onRequestMicPermission()
                    } else {
                        onTalkOrBargeIn()
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (uiState.phase == AssistantPhase.LISTENING) JarvisColors.AccentIce else JarvisColors.PureWhite,
                    contentColor = JarvisColors.Obsidian
                )
            ) {
                Icon(
                    imageVector = if (uiState.permissions.microphoneGranted) Icons.Outlined.Mic else Icons.Outlined.MicOff,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        !uiState.permissions.microphoneGranted -> "Allow Mic"
                        uiState.phase == AssistantPhase.SPEAKING -> "Barge In"
                        uiState.phase == AssistantPhase.LISTENING -> "Stop Mic"
                        else -> "Speak Now"
                    }
                )
            }

            IconButton(
                onClick = onDescribeCurrentFrame,
                enabled = uiState.permissions.cameraGranted && !cameraPaused && uiState.hasVisionCapability,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(JarvisColors.SurfaceElevated)
            ) {
                Icon(Icons.Outlined.PhotoCamera, contentDescription = "Analyze Frame", tint = JarvisColors.PureWhite)
            }

            IconButton(
                onClick = onInterrupt,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(JarvisColors.SurfaceElevated)
            ) {
                Icon(Icons.Outlined.Stop, contentDescription = "Stop", tint = JarvisColors.StatusDanger)
            }
        }
    }
}

private fun scaleLiveFrame(src: Bitmap, maxDim: Int): Bitmap {
    val maxSide = maxOf(src.width, src.height)
    if (maxSide <= maxDim || maxSide <= 0) return src
    val ratio = maxDim.toFloat() / maxSide.toFloat()
    val w = (src.width * ratio).toInt().coerceAtLeast(1)
    val h = (src.height * ratio).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(src, w, h, true)
}
