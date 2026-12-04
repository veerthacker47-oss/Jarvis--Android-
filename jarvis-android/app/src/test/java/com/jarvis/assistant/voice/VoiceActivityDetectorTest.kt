package com.jarvis.assistant.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceActivityDetectorTest {

    @Test
    fun detectsSpeechOnsetAfterDebounceAndHangoverEnd() {
        val vad = VoiceActivityDetector(
            baseThreshold = 0.04f,
            onsetMs = 150L,
            hangoverMs = 300L
        )

        // Quiet background does not trigger speech
        val quiet = vad.processNormalizedLevel(0.01f, 100L, duringAssistantSpeech = false)
        assertEquals(VadSignal.SILENCE, quiet.signal)
        assertFalse(quiet.isSpeechActive)

        // Single short spike below onsetMs does not trigger speech
        val spike = vad.processNormalizedLevel(0.10f, 100L, duringAssistantSpeech = false)
        assertEquals(VadSignal.SILENCE, spike.signal)

        // Sustained voice crosses onsetMs -> SPEECH_STARTED
        val onset = vad.processNormalizedLevel(0.12f, 100L, duringAssistantSpeech = false)
        assertEquals(VadSignal.SPEECH_STARTED, onset.signal)
        assertTrue(onset.isSpeechActive)

        // Brief dip inside hangover remains SPEECH_CONTINUING
        val dip = vad.processNormalizedLevel(0.01f, 150L, duringAssistantSpeech = false)
        assertEquals(VadSignal.SPEECH_CONTINUING, dip.signal)

        // Reaching hangover completes speech segment
        val end = vad.processNormalizedLevel(0.01f, 200L, duringAssistantSpeech = false)
        assertEquals(VadSignal.SPEECH_ENDED, end.signal)
        assertFalse(end.isSpeechActive)
    }

    @Test
    fun bargeInRequiresHigherSpeechLevelDuringAssistantPlayback() {
        val vad = VoiceActivityDetector(
            baseThreshold = 0.03f,
            bargeInThreshold = 0.08f,
            onsetMs = 100L,
            bargeInOnsetMs = 150L
        )

        // Mild bleed below bargeInThreshold must NOT falsely interrupt JARVIS
        val bleed1 = vad.processNormalizedLevel(0.05f, 100L, duringAssistantSpeech = true)
        val bleed2 = vad.processNormalizedLevel(0.05f, 100L, duringAssistantSpeech = true)
        assertEquals(VadSignal.SILENCE, bleed1.signal)
        assertEquals(VadSignal.SILENCE, bleed2.signal)

        // Intentional user voice over bargeInThreshold triggers interruption
        vad.processNormalizedLevel(0.18f, 100L, duringAssistantSpeech = true)
        val interrupted = vad.processNormalizedLevel(0.18f, 100L, duringAssistantSpeech = true)
        assertEquals(VadSignal.SPEECH_STARTED, interrupted.signal)
    }

    @Test
    fun wakePhraseMatcherExtractsTrailingCommandCleanly() {
        val direct = WakePhraseMatcher.match("Hey JARVIS send my sister a message")
        assertTrue(direct.matched)
        assertEquals("send my sister a message", direct.extractedCommand)

        val wakeOnly = WakePhraseMatcher.match("Hey J.A.R.V.I.S.")
        assertTrue(wakeOnly.matched)
        assertEquals("", wakeOnly.extractedCommand)

        val unrelated = WakePhraseMatcher.match("The weather looks sunny today")
        assertFalse(unrelated.matched)
    }
}
