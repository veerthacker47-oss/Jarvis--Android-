package com.jarvis.assistant.ui.face

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jarvis.assistant.domain.model.AssistantPhase
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure white point-cloud 3D human face renderer.
 * Strictly avoids cartoon features, robot icons, emojis, neon outlines, and heavy glow halos.
 */
@Composable
fun ParticleHumanFace(
    phase: AssistantPhase,
    audioLevel: Float,
    modifier: Modifier = Modifier
) {
    val baseParticles = remember { HumanFacePointCloud.generate() }
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        val startNs = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                elapsedSec = ((now - startNs) / 1_000_000_000f)
            }
        }
    }

    val listeningStrength by animateFloatAsState(
        targetValue = if (phase == AssistantPhase.LISTENING) 1f else 0f,
        animationSpec = tween(durationMillis = 360),
        label = "listening"
    )
    val thinkingStrength by animateFloatAsState(
        targetValue = if (phase == AssistantPhase.THINKING) 1f else 0f,
        animationSpec = tween(durationMillis = 360),
        label = "thinking"
    )
    val speakingStrength by animateFloatAsState(
        targetValue = if (phase == AssistantPhase.SPEAKING) 1f else 0f,
        animationSpec = tween(durationMillis = 220),
        label = "speaking"
    )

    // Pre-allocated projection buffer sorted back-to-front per frame
    val projected = remember(baseParticles.size) {
        Array(baseParticles.size) { ProjectedDot() }
    }

    Box(modifier = modifier) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width * 0.5f
            val cy = size.height * 0.51f
            val scale = size.minDimension * 0.43f

            // Subtle natural head pose (yaw/pitch/breathing)
            val baseYaw = sin(elapsedSec * 0.42f) * 0.14f +
                thinkingStrength * sin(elapsedSec * 1.15f) * 0.08f
            val basePitch = sin(elapsedSec * 0.31f) * 0.055f -
                listeningStrength * 0.045f +
                thinkingStrength * 0.04f
            val breatheY = sin(elapsedSec * 1.25f) * 0.008f

            val cosY = cos(baseYaw)
            val sinY = sin(baseYaw)
            val cosP = cos(basePitch)
            val sinP = sin(basePitch)

            // Speech jaw/lip articulation driven by real audio level (or gentle natural cadence when speaking)
            val effectiveSpeech = if (speakingStrength > 0.01f) {
                val cadence = (0.35f + 0.65f * abs(sin(elapsedSec * 9.5f) * cos(elapsedSec * 5.2f)))
                val amp = if (audioLevel > 0.02f) audioLevel else cadence * 0.55f
                speakingStrength * amp.coerceIn(0f, 1f)
            } else {
                0f
            }

            val listenRippleAmp = listeningStrength * (0.012f + audioLevel.coerceIn(0f, 1f) * 0.028f)
            val neuralWavePos = ((elapsedSec * 1.35f) % 2.4f) - 1.2f

            var count = 0
            for (i in baseParticles.indices) {
                val p = baseParticles[i]
                var px = p.x
                var py = p.y + breatheY
                var pz = p.z

                // Realistic speaking articulation: lower lip & chin drop slightly, upper lip lifts slightly
                if (effectiveSpeech > 0.005f) {
                    when (p.region) {
                        FacialRegion.LOWER_LIP -> {
                            py += effectiveSpeech * 0.072f
                            pz += effectiveSpeech * 0.024f
                        }
                        FacialRegion.UPPER_LIP -> {
                            py -= effectiveSpeech * 0.018f
                            pz += effectiveSpeech * 0.012f
                        }
                        FacialRegion.JAW_CHIN -> {
                            val jawWeight = ((p.y - 0.45f) / 0.35f).coerceIn(0f, 1f)
                            py += effectiveSpeech * 0.060f * jawWeight
                            pz -= effectiveSpeech * 0.015f * jawWeight
                        }
                        FacialRegion.CHEEK -> {
                            val cheekLift = ((0.35f - abs(p.y - 0.10f)) / 0.35f).coerceIn(0f, 1f)
                            pz += effectiveSpeech * 0.014f * cheekLift
                        }
                        else -> Unit
                    }
                }

                // Attentive acoustic ripple while listening
                if (listenRippleAmp > 0.001f) {
                    val radialWave = sin(elapsedSec * 6.5f - (p.x * p.x + p.y * p.y) * 5.0f + p.phaseSeed * 0.15f)
                    pz += radialWave * listenRippleAmp
                }

                // Subtle 3D rotation (Yaw around Y, Pitch around X)
                val rx = px * cosY + pz * sinY
                val rz1 = -px * sinY + pz * cosY
                val ry = py * cosP - rz1 * sinP
                val rz = py * sinP + rz1 * cosP

                // Cull far rear hemisphere so the face stays sharp and readable
                if (rz < -0.35f) continue

                val perspective = 2.75f / (2.75f - rz)
                val sx = cx + rx * scale * perspective
                val sy = cy + ry * scale * perspective

                val depthNorm = ((rz + 0.35f) / 1.25f).coerceIn(0f, 1f)
                var alpha = (0.14f + depthNorm * 0.78f) * p.weight.coerceIn(0.65f, 1.3f)

                // Coherent thinking scan wave across cranium and brow
                if (thinkingStrength > 0.01f) {
                    val dist = abs(p.y - neuralWavePos)
                    val band = (1f - (dist / 0.28f)).coerceIn(0f, 1f)
                    alpha += thinkingStrength * band * 0.26f
                }

                // Subtle blink attenuation on upper eyelid/iris every ~4.5s
                val blinkCycle = elapsedSec % 4.6f
                if (p.region == FacialRegion.IRIS && blinkCycle > 4.44f) {
                    alpha *= 0.25f
                }

                val dotRadius = (size.minDimension * 0.0031f) * (0.62f + depthNorm * 0.72f) *
                    (if (p.region == FacialRegion.IRIS || p.region == FacialRegion.NOSE) 1.15f else 1.0f)

                val slot = projected[count++]
                slot.x = sx
                slot.y = sy
                slot.z = rz
                slot.radius = dotRadius.coerceIn(0.9f, 3.6f)
                slot.alpha = alpha.coerceIn(0.08f, 0.96f)
            }

            // Sort back-to-front for accurate depth perception
            projected.sort(0, count)

            for (i in 0 until count) {
                val d = projected[i]
                drawCircle(
                    color = Color.White.copy(alpha = d.alpha),
                    radius = d.radius,
                    center = Offset(d.x, d.y)
                )
            }
        }
    }
}

/**
 * Miniature monochrome dot-cloud human head mark for HUD headers (replaces robot/emoji icons).
 */
@Composable
fun ParticleFaceGlyph(
    size: Dp = 22.dp,
    tint: Color = Color.White,
    modifier: Modifier = Modifier
) {
    val dots = remember {
        listOf(
            Offset(0.50f, 0.16f) to 1.0f,
            Offset(0.36f, 0.22f) to 0.85f,
            Offset(0.64f, 0.22f) to 0.85f,
            Offset(0.28f, 0.36f) to 0.8f,
            Offset(0.72f, 0.36f) to 0.8f,
            Offset(0.39f, 0.42f) to 1.0f,
            Offset(0.61f, 0.42f) to 1.0f,
            Offset(0.50f, 0.50f) to 1.0f,
            Offset(0.32f, 0.56f) to 0.8f,
            Offset(0.68f, 0.56f) to 0.8f,
            Offset(0.41f, 0.66f) to 0.9f,
            Offset(0.50f, 0.68f) to 1.0f,
            Offset(0.59f, 0.66f) to 0.9f,
            Offset(0.50f, 0.82f) to 0.95f
        )
    }

    Canvas(modifier = modifier.size(size)) {
        val baseR = this.size.minDimension * 0.055f
        for ((pt, alpha) in dots) {
            drawCircle(
                color = tint.copy(alpha = alpha),
                radius = baseR,
                center = Offset(pt.x * this.size.width, pt.y * this.size.height)
            )
        }
    }
}

private class ProjectedDot(
    var x: Float = 0f,
    var y: Float = 0f,
    var z: Float = 0f,
    var radius: Float = 1f,
    var alpha: Float = 1f
) : Comparable<ProjectedDot> {
    override fun compareTo(other: ProjectedDot): Int = z.compareTo(other.z)
}
