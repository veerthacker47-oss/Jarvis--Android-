package com.jarvis.assistant.ui.face

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class FacialRegion {
    CRANIUM,
    BROW,
    EYE_SOCKET,
    IRIS,
    NOSE,
    CHEEK,
    UPPER_LIP,
    LOWER_LIP,
    JAW_CHIN,
    NECK
}

data class FaceParticle(
    val x: Float,
    val y: Float,
    val z: Float,
    val weight: Float,
    val phaseSeed: Float,
    val region: FacialRegion
)

/**
 * Generates an anatomically proportioned 3D human head and facial surface point cloud.
 * Coordinates are normalized around the head center in [-1f, 1f].
 * Positive Y points downward (screen coordinates), positive Z points toward the viewer.
 */
object HumanFacePointCloud {

    fun generate(): List<FaceParticle> {
        val particles = ArrayList<FaceParticle>(2100)

        // 1. Structured anatomical facial surface grid (front hemisphere + temple/jaw wrap)
        val rows = 44
        val cols = 38
        for (r in 0 until rows) {
            val v = r / (rows - 1f) // 0 = crown (-0.98), 1 = chin (+0.82)
            val y = -0.96f + v * 1.78f

            // Anatomical head half-width profile from cranium down through cheekbones to chin
            val widthFactor = when {
                y < -0.55f -> {
                    val t = ((y + 0.96f) / 0.41f).coerceIn(0f, 1f)
                    0.30f + 0.36f * sin(t * (PI / 2f)).toFloat()
                }
                y < 0.12f -> {
                    val t = ((y + 0.55f) / 0.67f).coerceIn(0f, 1f)
                    0.66f - 0.04f * t + 0.03f * sin(t * PI).toFloat()
                }
                else -> {
                    val t = ((y - 0.12f) / 0.70f).coerceIn(0f, 1f)
                    0.62f * (1f - 0.74f * t.pow(1.45f))
                }
            }

            for (c in 0 until cols) {
                val u = (c / (cols - 1f)) * 2f - 1f // -1..1
                // Slightly denser sampling near the facial midline and features
                val curvedU = if (u >= 0f) u.pow(1.12f) else -abs(u).pow(1.12f)
                val x = curvedU * widthFactor

                // Ellipsoidal cranial depth
                val normY = (y + 0.08f) / 0.92f
                val normX = x / (widthFactor.coerceAtLeast(0.18f))
                val radialSq = normX * normX * 0.88f + normY * normY * 0.72f
                if (radialSq > 1.08f) continue

                var z = sqrt((1.08f - radialSq).coerceAtLeast(0f)) * 0.72f

                // Sculpt facial anatomy onto Z surface:
                // Supraorbital brow ridge
                val browRidge = gaussian(y, -0.27f, 0.055f) * gaussian(abs(x), 0.21f, 0.16f) * 0.11f
                // Eye sockets (recessed orbital cavities)
                val leftSocket = gaussian2D(x + 0.23f, y + 0.15f, 0.11f, 0.065f)
                val rightSocket = gaussian2D(x - 0.23f, y + 0.15f, 0.11f, 0.065f)
                val socketDepth = (leftSocket + rightSocket) * 0.13f

                // Nose bridge & tip projection
                val noseBridge = gaussian(x, 0f, 0.075f) *
                    smoothStep(-0.30f, -0.10f, y) *
                    (1f - smoothStep(0.16f, 0.28f, y)) * 0.20f
                val noseTip = gaussian2D(x, y - 0.13f, 0.075f, 0.065f) * 0.16f
                val leftWing = gaussian2D(x + 0.095f, y - 0.16f, 0.048f, 0.038f) * 0.06f
                val rightWing = gaussian2D(x - 0.095f, y - 0.16f, 0.048f, 0.038f) * 0.06f

                // Zygomatic cheekbones
                val leftCheek = gaussian2D(x + 0.34f, y - 0.03f, 0.14f, 0.11f) * 0.09f
                val rightCheek = gaussian2D(x - 0.34f, y - 0.03f, 0.14f, 0.11f) * 0.09f

                // Philtrum / lips / chin
                val mouthMound = gaussian2D(x, y - 0.38f, 0.19f, 0.09f) * 0.08f
                val mentolabialFold = gaussian2D(x, y - 0.50f, 0.13f, 0.045f) * 0.05f
                val chinProminence = gaussian2D(x, y - 0.67f, 0.13f, 0.09f) * 0.10f

                z = z + browRidge - socketDepth + noseBridge + noseTip + leftWing + rightWing +
                    leftCheek + rightCheek + mouthMound - mentolabialFold + chinProminence

                // Classify region for subtle animation and feature clarity
                val region = when {
                    y < -0.38f -> FacialRegion.CRANIUM
                    y in -0.38f..-0.22f && abs(x) < 0.44f -> FacialRegion.BROW
                    (leftSocket > 0.35f || rightSocket > 0.35f) -> FacialRegion.EYE_SOCKET
                    abs(x) < 0.13f && y in -0.22f..0.22f -> FacialRegion.NOSE
                    y in 0.27f..0.38f && abs(x) < 0.24f -> FacialRegion.UPPER_LIP
                    y in 0.38f..0.49f && abs(x) < 0.23f -> FacialRegion.LOWER_LIP
                    y > 0.49f -> FacialRegion.JAW_CHIN
                    else -> FacialRegion.CHEEK
                }

                // Micro-deterministic organic jitter so dots look like a high-density scan rather than rigid tiles
                val hash = pseudoHash(r, c)
                val jx = ((hash and 0xFF) / 255f - 0.5f) * 0.015f
                val jy = (((hash ushr 8) and 0xFF) / 255f - 0.5f) * 0.015f
                val weight = when (region) {
                    FacialRegion.NOSE, FacialRegion.BROW, FacialRegion.UPPER_LIP, FacialRegion.LOWER_LIP -> 1.15f
                    FacialRegion.EYE_SOCKET -> 0.72f
                    else -> 0.88f + (((hash ushr 16) and 0xFF) / 255f) * 0.24f
                }

                particles.add(
                    FaceParticle(
                        x = x + jx,
                        y = y + jy,
                        z = z,
                        weight = weight,
                        phaseSeed = ((hash ushr 20) and 0xFFF) / 4095f * (2f * PI.toFloat()),
                        region = region
                    )
                )
            }
        }

        // 2. High-definition facial landmarks (eyebrows, eyelids, irises, nasal contour, lips, jawline, neck)
        addBrowArc(particles, side = -1f)
        addBrowArc(particles, side = 1f)
        addEyeFeature(particles, centerX = -0.225f, centerY = -0.145f)
        addEyeFeature(particles, centerX = 0.225f, centerY = -0.145f)
        addNoseContour(particles)
        addLipContours(particles)
        addJawlineAndNeck(particles)

        return particles
    }

    private fun addBrowArc(out: MutableList<FaceParticle>, side: Float) {
        val count = 24
        for (i in 0 until count) {
            val t = i / (count - 1f)
            val x = side * (0.09f + t * 0.29f)
            val arch = sin(t * PI).toFloat() * 0.048f
            val y = -0.255f - arch + t * 0.028f
            val z = 0.64f - (t * t) * 0.14f
            out.add(FaceParticle(x, y, z, 1.32f, t * 4.2f, FacialRegion.BROW))
            out.add(FaceParticle(x, y + 0.016f, z - 0.008f, 1.10f, t * 5.1f, FacialRegion.BROW))
        }
    }

    private fun addEyeFeature(out: MutableList<FaceParticle>, centerX: Float, centerY: Float) {
        val lidSteps = 22
        for (i in 0 until lidSteps) {
            val t = i / (lidSteps - 1f)
            val lx = centerX + (t - 0.5f) * 0.20f
            val arc = sin(t * PI).toFloat()
            val upperY = centerY - arc * 0.042f
            val lowerY = centerY + arc * 0.028f
            val z = 0.555f - abs(t - 0.5f) * 0.07f
            out.add(FaceParticle(lx, upperY, z + 0.015f, 1.30f, t * 3.1f, FacialRegion.EYE_SOCKET))
            out.add(FaceParticle(lx, lowerY, z + 0.010f, 1.05f, t * 2.7f, FacialRegion.EYE_SOCKET))
        }
        // Subtle iris perimeter + pupil anchor
        val irisSteps = 14
        for (i in 0 until irisSteps) {
            val angle = (i.toFloat() / irisSteps) * (2f * PI.toFloat())
            val ix = centerX + cos(angle) * 0.032f
            val iy = centerY - 0.004f + sin(angle) * 0.030f
            out.add(FaceParticle(ix, iy, 0.558f, 1.25f, angle, FacialRegion.IRIS))
        }
        out.add(FaceParticle(centerX, centerY - 0.004f, 0.562f, 1.35f, 0f, FacialRegion.IRIS))
    }

    private fun addNoseContour(out: MutableList<FaceParticle>) {
        // Nasal dorsum spine
        for (i in 0..14) {
            val t = i / 14f
            val y = -0.22f + t * 0.35f
            val z = 0.68f + t * 0.14f
            out.add(FaceParticle(0f, y, z, 1.35f, t * 2f, FacialRegion.NOSE))
            out.add(FaceParticle(-0.022f, y + 0.01f, z - 0.02f, 1.10f, t * 2.4f, FacialRegion.NOSE))
            out.add(FaceParticle(0.022f, y + 0.01f, z - 0.02f, 1.10f, t * 2.8f, FacialRegion.NOSE))
        }
        // Nasal tip and nostril curve
        for (i in -10..10) {
            val u = i / 10f
            val x = u * 0.105f
            val y = 0.14f + abs(u) * 0.025f
            val z = 0.81f - abs(u) * 0.10f
            out.add(FaceParticle(x, y, z, 1.30f, abs(u) * 3f, FacialRegion.NOSE))
        }
    }

    private fun addLipContours(out: MutableList<FaceParticle>) {
        val steps = 32
        for (i in 0 until steps) {
            val t = (i / (steps - 1f)) * 2f - 1f // -1..1
            val x = t * 0.185f
            val edgeTaper = (1f - abs(t).pow(1.4f)).coerceAtLeast(0f)
            // Cupid's bow on upper lip
            val cupidsBow = (1f - gaussian(t, 0f, 0.22f)) * 0.018f + gaussian(abs(t), 0.22f, 0.14f) * 0.012f
            val upperY = 0.345f - edgeTaper * 0.032f - cupidsBow
            val centerPartY = 0.358f + edgeTaper * 0.005f
            val lowerY = 0.375f + edgeTaper * 0.055f
            val z = 0.685f - abs(t) * 0.09f

            out.add(FaceParticle(x, upperY, z + 0.018f, 1.34f, t * 2.2f, FacialRegion.UPPER_LIP))
            out.add(FaceParticle(x, centerPartY, z + 0.008f, 1.12f, t * 3.1f, FacialRegion.UPPER_LIP))
            out.add(FaceParticle(x, lowerY, z + 0.016f, 1.30f, t * 2.6f, FacialRegion.LOWER_LIP))
        }
    }

    private fun addJawlineAndNeck(out: MutableList<FaceParticle>) {
        // Mandibular contour
        val jawSteps = 46
        for (i in 0 until jawSteps) {
            val t = (i / (jawSteps - 1f)) * 2f - 1f
            val x = t * 0.56f
            val y = 0.77f - abs(t).pow(1.65f) * 0.58f
            val z = 0.55f - abs(t).pow(1.5f) * 0.36f
            out.add(FaceParticle(x, y, z, 1.25f, abs(t) * 5f, FacialRegion.JAW_CHIN))
        }

        // Subtle neck cylinder below chin
        val neckRows = 7
        val neckCols = 20
        for (r in 0 until neckRows) {
            val v = r / (neckRows - 1f)
            val y = 0.72f + v * 0.32f
            val radiusX = 0.26f + v * 0.07f
            for (c in 0 until neckCols) {
                val angle = ((c / (neckCols - 1f)) - 0.5f) * PI.toFloat() * 0.92f
                val x = sin(angle) * radiusX
                val z = cos(angle) * 0.26f + 0.08f
                out.add(FaceParticle(x, y, z, 0.78f - v * 0.22f, angle, FacialRegion.NECK))
            }
        }
    }

    private fun gaussian(x: Float, center: Float, sigma: Float): Float {
        val d = (x - center) / sigma
        return exp(-0.5f * d * d)
    }

    private fun gaussian2D(x: Float, y: Float, sx: Float, sy: Float): Float {
        val dx = x / sx
        val dy = y / sy
        return exp(-0.5f * (dx * dx + dy * dy))
    }

    private fun smoothStep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun pseudoHash(a: Int, b: Int): Int {
        var h = a * 374761393 + b * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        return h xor (h ushr 16)
    }
}
