package com.jarvis.assistant.voice

import kotlin.math.max
import kotlin.math.sqrt

enum class VadSignal {
    SILENCE,
    SPEECH_STARTED,
    SPEECH_CONTINUING,
    SPEECH_ENDED
}

data class VadResult(
    val signal: VadSignal,
    val rmsNormalized: Float,
    val isSpeechActive: Boolean,
    val noiseFloor: Float
)

/**
 * Pure Kotlin Voice Activity Detector (VAD) and wake-phrase parser.
 * Uses adaptive noise floor tracking, onset debouncing, and hangover timing
 * so it is deterministic and testable on JVM without Android framework mocks.
 */
class VoiceActivityDetector(
    private val baseThreshold: Float = 0.032f,
    private val bargeInThreshold: Float = 0.068f,
    private val speechToNoiseRatio: Float = 2.6f,
    private val onsetMs: Long = 140L,
    private val bargeInOnsetMs: Long = 180L,
    private val hangoverMs: Long = 650L
) {
    private var noiseFloor = 0.01f
    private var speechActive = false
    private var candidateSpeechMs = 0L
    private var silenceElapsedMs = 0L

    fun reset() {
        noiseFloor = 0.01f
        speechActive = false
        candidateSpeechMs = 0L
        silenceElapsedMs = 0L
    }

    fun processPcm16Frame(
        samples: ShortArray,
        sampleCount: Int,
        frameDurationMs: Long,
        duringAssistantSpeech: Boolean = false
    ): VadResult {
        val rms = computeNormalizedRms(samples, sampleCount)
        return processNormalizedLevel(rms, frameDurationMs, duringAssistantSpeech)
    }

    fun processNormalizedLevel(
        normalizedLevel: Float,
        frameDurationMs: Long,
        duringAssistantSpeech: Boolean = false
    ): VadResult {
        val level = normalizedLevel.coerceIn(0f, 1f)
        val requiredThreshold = if (duringAssistantSpeech) {
            max(bargeInThreshold, noiseFloor * (speechToNoiseRatio + 0.8f))
        } else {
            max(baseThreshold, noiseFloor * speechToNoiseRatio)
        }
        val requiredOnset = if (duringAssistantSpeech) bargeInOnsetMs else onsetMs

        if (!speechActive) {
            if (level >= requiredThreshold) {
                candidateSpeechMs += frameDurationMs
                if (candidateSpeechMs >= requiredOnset) {
                    speechActive = true
                    silenceElapsedMs = 0L
                    candidateSpeechMs = 0L
                    return VadResult(VadSignal.SPEECH_STARTED, level, true, noiseFloor)
                }
            } else {
                candidateSpeechMs = 0L
                // Slowly adapt noise floor when ambient sound stays below threshold
                noiseFloor = (noiseFloor * 0.90f + level * 0.10f).coerceIn(0.004f, 0.20f)
            }
            return VadResult(VadSignal.SILENCE, level, false, noiseFloor)
        } else {
            if (level >= requiredThreshold * 0.72f) {
                silenceElapsedMs = 0L
                return VadResult(VadSignal.SPEECH_CONTINUING, level, true, noiseFloor)
            } else {
                silenceElapsedMs += frameDurationMs
                if (silenceElapsedMs >= hangoverMs) {
                    speechActive = false
                    silenceElapsedMs = 0L
                    return VadResult(VadSignal.SPEECH_ENDED, level, false, noiseFloor)
                }
                return VadResult(VadSignal.SPEECH_CONTINUING, level, true, noiseFloor)
            }
        }
    }

    companion object {
        fun computeNormalizedRms(samples: ShortArray, count: Int = samples.size): Float {
            if (count <= 0 || samples.isEmpty()) return 0f
            val limit = count.coerceAtMost(samples.size)
            var sumSq = 0.0
            for (i in 0 until limit) {
                val normalized = samples[i] / 32768.0
                sumSq += normalized * normalized
            }
            return sqrt(sumSq / limit).toFloat().coerceIn(0f, 1f)
        }
    }
}

data class WakeMatchResult(
    val matched: Boolean,
    val extractedCommand: String
)

object WakePhraseMatcher {

    fun match(transcript: String, configuredWakePhrase: String = "Hey JARVIS"): WakeMatchResult {
        val cleanTranscript = transcript.trim()
        if (cleanTranscript.isEmpty()) return WakeMatchResult(false, "")

        val normalizedInput = normalizeForMatch(cleanTranscript)
        val configuredNorm = normalizeForMatch(configuredWakePhrase)

        val acceptedPrefixes = linkedSetOf(
            configuredNorm,
            "hey jarvis",
            "hi jarvis",
            "okay jarvis",
            "ok jarvis",
            "jarvis"
        ).filter { it.isNotBlank() }

        for (prefix in acceptedPrefixes) {
            if (normalizedInput == prefix) {
                return WakeMatchResult(matched = true, extractedCommand = "")
            }
            val idx = normalizedInput.indexOf(prefix)
            if (idx >= 0 && idx <= 12) {
                val afterPrefix = normalizedInput.substring(idx + prefix.length).trim()
                return WakeMatchResult(matched = true, extractedCommand = afterPrefix)
            }
        }
        return WakeMatchResult(matched = false, extractedCommand = "")
    }

    private fun normalizeForMatch(raw: String): String {
        return raw.lowercase()
            .replace("j.a.r.v.i.s.", "jarvis")
            .replace("j.a.r.v.i.s", "jarvis")
            .replace(Regex("""[^\p{L}\p{N}\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }
}
