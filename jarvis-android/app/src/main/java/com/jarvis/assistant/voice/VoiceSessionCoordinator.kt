package com.jarvis.assistant.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import androidx.core.content.ContextCompat
import com.jarvis.assistant.domain.model.AssistantPhase
import com.jarvis.assistant.domain.model.VoiceSettingsUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates end-to-end voice interactions:
 * - Single-turn SpeechRecognizer capture
 * - Low-power VAD wake-phrase monitoring ("Hey JARVIS") via JarvisVoiceService
 * - Natural TTS spoken responses
 * - Real-time barge-in interruption while JARVIS is speaking
 * - Auto-listen follow-up turns without tapping the microphone every time
 */
class VoiceSessionCoordinator(
    context: Context,
    private val onUserUtterance: (String) -> Unit,
    private val onStatusNotice: (String?) -> Unit,
    private val onBargeInRequested: () -> Unit,
    private val onServiceStoppedExternally: () -> Unit
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val ttsPlayer = JarvisTtsPlayer(appContext)
    private val sttTranscriber = AndroidSttTranscriber(appContext)
    private val vad = VoiceActivityDetector()

    private val _phase = MutableStateFlow(AssistantPhase.IDLE)
    val phase: StateFlow<AssistantPhase> = _phase.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private var settings = VoiceSettingsUi()
    private var monitorJob: Job? = null
    private var ttsPulseCollectJob: Job? = null

    init {
        ttsPulseCollectJob = scope.launch {
            ttsPlayer.speakingLevel.collect { level ->
                if (_phase.value == AssistantPhase.SPEAKING) {
                    _audioLevel.value = level
                }
            }
        }
        scope.launch {
            JarvisVoiceServiceBus.events.collect { event ->
                when (event) {
                    JarvisVoiceServiceBus.ServiceEvent.INTERRUPT_OR_TALK_PRESSED -> {
                        onVoiceButtonPressed()
                    }
                    JarvisVoiceServiceBus.ServiceEvent.STOP_HANDS_FREE_PRESSED,
                    JarvisVoiceServiceBus.ServiceEvent.SERVICE_TERMINATED -> {
                        stopMonitorOnly()
                        settings = settings.copy(handsFreeEnabled = false)
                        onServiceStoppedExternally()
                    }
                }
            }
        }
    }

    fun updateSettings(newSettings: VoiceSettingsUi) {
        val prevHandsFree = settings.handsFreeEnabled
        settings = newSettings
        if (newSettings.handsFreeEnabled && !prevHandsFree) {
            enableHandsFreeMode()
        } else if (!newSettings.handsFreeEnabled && prevHandsFree) {
            disableHandsFreeMode()
        }
    }

    fun onVoiceButtonPressed() {
        if (!hasMicrophonePermission()) {
            onStatusNotice("Microphone permission is required for voice commands. Grant it in Settings -> Permissions.")
            return
        }

        when (_phase.value) {
            AssistantPhase.SPEAKING,
            AssistantPhase.THINKING -> {
                // Manual tap acts cleanly as immediate barge-in
                triggerBargeInNow()
            }
            AssistantPhase.LISTENING -> {
                sttTranscriber.cancel()
                setPhase(AssistantPhase.IDLE)
                _partialTranscript.value = ""
                if (settings.handsFreeEnabled) {
                    startWakeWordMonitor()
                }
            }
            AssistantPhase.IDLE -> {
                stopMonitorOnly()
                scope.launch {
                    delay(60L)
                    beginCommandListening(expectWakePhrase = false)
                }
            }
        }
    }

    fun interruptCurrentTurn() {
        ttsPlayer.interruptAndClear()
        sttTranscriber.cancel()
        stopMonitorOnly()
        _partialTranscript.value = ""
        _audioLevel.value = 0f
        setPhase(AssistantPhase.IDLE)
        onBargeInRequested()
        if (settings.handsFreeEnabled && hasMicrophonePermission()) {
            startWakeWordMonitor()
        }
    }

    fun markThinking() {
        stopMonitorOnly()
        sttTranscriber.cancel()
        _partialTranscript.value = ""
        _audioLevel.value = 0f
        setPhase(AssistantPhase.THINKING)
    }

    fun speakReply(text: String, wasVoiceTurn: Boolean) {
        val shouldSpeak = (wasVoiceTurn || settings.handsFreeEnabled) && !settings.quietMode
        if (!shouldSpeak) {
            setPhase(AssistantPhase.IDLE)
            if (settings.handsFreeEnabled && hasMicrophonePermission()) {
                startWakeWordMonitor()
            }
            return
        }

        setPhase(AssistantPhase.SPEAKING)

        if (settings.bargeInEnabled && hasMicrophonePermission()) {
            startBargeInMonitor()
        }

        ttsPlayer.speak(text, settings.speechRate) { completedNormally ->
            stopMonitorOnly()
            _audioLevel.value = 0f
            if (!completedNormally) {
                // Interrupted by user barge-in or focus loss
                return@speak
            }
            if ((wasVoiceTurn && settings.autoListenAfterReply) || settings.handsFreeEnabled) {
                scope.launch {
                    delay(120L)
                    if (hasMicrophonePermission()) {
                        if (wasVoiceTurn && settings.autoListenAfterReply) {
                            beginCommandListening(expectWakePhrase = false)
                        } else if (settings.handsFreeEnabled) {
                            setPhase(AssistantPhase.IDLE)
                            startWakeWordMonitor()
                        }
                    } else {
                        setPhase(AssistantPhase.IDLE)
                    }
                }
            } else {
                setPhase(AssistantPhase.IDLE)
            }
        }
    }

    fun onTurnFailed(wasVoiceTurn: Boolean) {
        stopMonitorOnly()
        _audioLevel.value = 0f
        setPhase(AssistantPhase.IDLE)
        if (settings.handsFreeEnabled && hasMicrophonePermission()) {
            startWakeWordMonitor()
        }
    }

    fun release() {
        stopMonitorOnly()
        ttsPulseCollectJob?.cancel()
        sttTranscriber.cancel()
        ttsPlayer.release()
        JarvisVoiceService.stop(appContext)
        scope.cancel()
    }

    private fun enableHandsFreeMode() {
        if (!hasMicrophonePermission()) {
            settings = settings.copy(handsFreeEnabled = false)
            onStatusNotice("Grant Microphone permission first before enabling Hands-Free mode.")
            onServiceStoppedExternally()
            return
        }
        val startResult = JarvisVoiceService.start(appContext, "Listening for \"${settings.wakePhrase}\"")
        if (startResult.isFailure) {
            settings = settings.copy(handsFreeEnabled = false)
            onStatusNotice("Android prevented background microphone service start from the current state. Open app to activate hands-free.")
            onServiceStoppedExternally()
            return
        }
        if (_phase.value == AssistantPhase.IDLE) {
            startWakeWordMonitor()
        }
    }

    private fun disableHandsFreeMode() {
        stopMonitorOnly()
        JarvisVoiceService.stop(appContext)
        if (_phase.value == AssistantPhase.IDLE) {
            _audioLevel.value = 0f
        }
    }

    private fun triggerBargeInNow() {
        stopMonitorOnly()
        ttsPlayer.interruptAndClear()
        onBargeInRequested()
        _partialTranscript.value = ""
        _audioLevel.value = 0f
        scope.launch {
            // Brief release window so AudioRecord frees the hardware mic before SpeechRecognizer opens
            delay(80L)
            if (hasMicrophonePermission()) {
                beginCommandListening(expectWakePhrase = false)
            } else {
                setPhase(AssistantPhase.IDLE)
            }
        }
    }

    private fun beginCommandListening(expectWakePhrase: Boolean) {
        if (!hasMicrophonePermission()) {
            setPhase(AssistantPhase.IDLE)
            onStatusNotice("Microphone permission is not granted.")
            return
        }

        stopMonitorOnly()
        setPhase(AssistantPhase.LISTENING)
        _partialTranscript.value = ""

        sttTranscriber.startListening(
            SttCallbacks(
                onRmsChanged = { level ->
                    if (_phase.value == AssistantPhase.LISTENING) {
                        _audioLevel.value = level
                    }
                },
                onPartialText = { partial ->
                    _partialTranscript.value = partial
                },
                onFinalText = { spokenText ->
                    _partialTranscript.value = ""
                    _audioLevel.value = 0f
                    if (expectWakePhrase) {
                        val match = WakePhraseMatcher.match(spokenText, settings.wakePhrase)
                        if (match.matched) {
                            if (match.extractedCommand.isNotBlank()) {
                                onUserUtterance(match.extractedCommand)
                            } else {
                                // Wake phrase heard alone -> open direct command listening turn
                                scope.launch {
                                    delay(70L)
                                    beginCommandListening(expectWakePhrase = false)
                                }
                            }
                        } else {
                            setPhase(AssistantPhase.IDLE)
                            if (settings.handsFreeEnabled) {
                                startWakeWordMonitor()
                            }
                        }
                    } else {
                        onUserUtterance(spokenText)
                    }
                },
                onError = { message, recoverableSilence ->
                    _partialTranscript.value = ""
                    _audioLevel.value = 0f
                    setPhase(AssistantPhase.IDLE)
                    if (!recoverableSilence) {
                        onStatusNotice(message)
                    } else if (!expectWakePhrase && !settings.handsFreeEnabled) {
                        onStatusNotice(message)
                    }
                    if (settings.handsFreeEnabled && hasMicrophonePermission()) {
                        startWakeWordMonitor()
                    }
                }
            )
        )
    }

    /**
     * Low-power VAD loop waiting for user speech while hands-free standby is active.
     * Hands off to SpeechRecognizer only when VAD detects real vocal onset.
     */
    private fun startWakeWordMonitor() {
        startVadLoop(duringAssistantSpeech = false) {
            scope.launch {
                stopMonitorOnly()
                delay(70L)
                beginCommandListening(expectWakePhrase = true)
            }
        }
    }

    /**
     * Active barge-in monitor running during TTS playback so the user can interrupt
     * J.A.R.V.I.S. mid-sentence simply by speaking.
     */
    private fun startBargeInMonitor() {
        startVadLoop(duringAssistantSpeech = true) {
            scope.launch {
                triggerBargeInNow()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startVadLoop(
        duringAssistantSpeech: Boolean,
        onSpeechOnset: () -> Unit
    ) {
        stopMonitorOnly()
        if (!hasMicrophonePermission()) return

        vad.reset()
        monitorJob = scope.launch(Dispatchers.IO) {
            val sampleRate = 16_000
            val frameSamples = 1_600 // 100ms frame
            val minBufBytes = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(frameSamples * 2 * 2)

            val audioSource = if (duringAssistantSpeech) {
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
            } else {
                MediaRecorder.AudioSource.MIC
            }

            val recorder = runCatching {
                AudioRecord(
                    audioSource,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufBytes
                )
            }.getOrNull() ?: return@launch

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                return@launch
            }

            val aec = if (AcousticEchoCanceler.isAvailable()) {
                runCatching {
                    AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            } else {
                null
            }

            val buffer = ShortArray(frameSamples)
            try {
                recorder.startRecording()
                while (isActive) {
                    val read = recorder.read(buffer, 0, frameSamples)
                    if (read > 0) {
                        val frameDurationMs = ((read * 1000L) / sampleRate).coerceAtLeast(20L)
                        val result = vad.processPcm16Frame(
                            samples = buffer,
                            sampleCount = read,
                            frameDurationMs = frameDurationMs,
                            duringAssistantSpeech = duringAssistantSpeech
                        )
                        if (!duringAssistantSpeech && _phase.value == AssistantPhase.IDLE) {
                            _audioLevel.value = (result.rmsNormalized * 1.4f).coerceIn(0f, 0.35f)
                        }
                        if (result.signal == VadSignal.SPEECH_STARTED) {
                            onSpeechOnset()
                            break
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            } finally {
                runCatching { recorder.stop() }
                runCatching { aec?.release() }
                runCatching { recorder.release() }
            }
        }
    }

    private fun stopMonitorOnly() {
        monitorJob?.cancel()
        monitorJob = null
    }

    private fun setPhase(next: AssistantPhase) {
        _phase.value = next
        if (settings.handsFreeEnabled) {
            val statusLabel = when (next) {
                AssistantPhase.IDLE -> "Listening for \"${settings.wakePhrase}\""
                AssistantPhase.LISTENING -> "Listening to your command..."
                AssistantPhase.THINKING -> "Thinking..."
                AssistantPhase.SPEAKING -> "Speaking (speak anytime to interrupt)"
            }
            JarvisVoiceService.updateStatus(appContext, statusLabel)
        }
    }

    private fun hasMicrophonePermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
}
