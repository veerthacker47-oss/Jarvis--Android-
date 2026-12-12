package com.jarvis.assistant.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.jarvis.assistant.domain.model.WakeWordEngineState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Fixed-capacity local circular PCM-16 ring buffer kept purely in RAM for wake-word
 * onset gating. Never transmits continuous audio to any network/cloud endpoint.
 */
class LocalPcmRingBuffer(
    val capacitySamples: Int = 40_000 // ~2.5s @ 16kHz
) {
    private val buffer = ShortArray(capacitySamples.coerceAtLeast(1))
    private var writeIndex = 0
    private var totalWritten = 0

    @Synchronized
    fun write(samples: ShortArray, count: Int) {
        val safeCount = count.coerceIn(0, samples.size)
        for (i in 0 until safeCount) {
            buffer[writeIndex] = samples[i]
            writeIndex = (writeIndex + 1) % buffer.size
            if (totalWritten < buffer.size) {
                totalWritten++
            }
        }
    }

    @Synchronized
    fun snapshotRecentSamples(): ShortArray {
        if (totalWritten == 0) return ShortArray(0)
        val out = ShortArray(totalWritten)
        val start = if (totalWritten < buffer.size) 0 else writeIndex
        for (i in 0 until totalWritten) {
            out[i] = buffer[(start + i) % buffer.size]
        }
        return out
    }

    @Synchronized
    fun clear() {
        writeIndex = 0
        totalWritten = 0
        buffer.fill(0)
    }

    @Synchronized
    fun size(): Int = totalWritten
}

data class WakeContentionSnapshot(
    val micPermissionGranted: Boolean,
    val audioMode: Int,
    val externalRecordingCount: Int,
    val isInteractive: Boolean
) {
    val isBusyWithCallOrOtherApp: Boolean
        get() = audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE ||
            externalRecordingCount > 0
}

/**
 * Pure-Kotlin helper deciding if wake listening can safely acquire the microphone.
 */
object WakeContentionEvaluator {
    fun evaluateContentionReason(snapshot: WakeContentionSnapshot): String? {
        if (!snapshot.micPermissionGranted) {
            return "Microphone permission not granted."
        }
        return when {
            snapshot.audioMode == AudioManager.MODE_IN_CALL ||
                snapshot.audioMode == AudioManager.MODE_IN_COMMUNICATION ->
                "Paused: active voice call in progress."
            snapshot.audioMode == AudioManager.MODE_RINGTONE ->
                "Paused: incoming ringtone active."
            snapshot.externalRecordingCount > 0 ->
                "Paused: another app is actively using the microphone."
            else -> null
        }
    }
}

/**
 * Two-stage, battery-aware, on-device wake-word detector:
 * Stage 1: Local low-duty-cycle AudioRecord + VoiceActivityDetector + RAM circular PCM ring buffer.
 *          ZERO continuous audio upload to external cloud providers.
 * Stage 2: On VAD speech onset, verifies configurable wake phrase locally via Android's
 *          on-device SpeechRecognizer (`createOnDeviceSpeechRecognizer` on API 31+ when available,
 *          or `EXTRA_PREFER_OFFLINE = true` fallback) before triggering full command execution.
 */
class OnDeviceWakeWordDetector(
    context: Context,
    private val diagnosticsStore: VoiceRuntimeDiagnosticsStore,
    private val wakePhraseProvider: () -> String,
    private val languageTagProvider: () -> String,
    private val isAssistantSpeaking: () -> Boolean,
    private val onWakeDetected: (extractedCommand: String) -> Unit,
    private val onAudioLevel: (Float) -> Unit = {},
    private val onEngineStatusChanged: (WakeWordEngineState, String) -> Unit = { _, _ -> }
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val vad = VoiceActivityDetector(
        baseThreshold = 0.030f,
        bargeInThreshold = 0.070f,
        onsetMs = 140L,
        hangoverMs = 550L
    )
    private val ringBuffer = LocalPcmRingBuffer()

    private val activeRequested = AtomicBoolean(false)
    private val pausedByUser = AtomicBoolean(false)
    private val pausedForTtsOrTurn = AtomicBoolean(false)
    private val verifierInFlight = AtomicBoolean(false)

    @Volatile
    private var externalRecordingActive = false
    @Volatile
    private var audioRecordSessionId: Int = -1
    private var monitorJob: Job? = null
    private var callbackRegistered = false
    private var activeVerifierRecognizer: SpeechRecognizer? = null

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>?) {
            val activeOurs = audioRecordSessionId
            val others = configs.orEmpty().count { cfg ->
                cfg.clientAudioSessionId != activeOurs
            }
            val nowBusy = others > 0
            if (nowBusy != externalRecordingActive) {
                externalRecordingActive = nowBusy
                if (nowBusy && activeRequested.get()) {
                    emitState(
                        WakeWordEngineState.PAUSED_MIC_CONTENTION,
                        "Paused: another app acquired the microphone."
                    )
                }
            }
        }
    }

    fun start() {
        activeRequested.set(true)
        pausedByUser.set(false)
        pausedForTtsOrTurn.set(false)
        registerRecordingCallbackIfNeeded()
        diagnosticsStore.refreshEnvironment(offlineSpeechAvailable = isOfflineRecognitionAvailable())
        ensureLoopRunning()
    }

    fun pauseByUser() {
        pausedByUser.set(true)
        stopLoopOnly()
        ringBuffer.clear()
        onAudioLevel(0f)
        emitState(WakeWordEngineState.PAUSED_BY_USER, "Listening paused by user — microphone released.")
    }

    fun resumeFromUserPause() {
        pausedByUser.set(false)
        if (!activeRequested.get()) {
            activeRequested.set(true)
        }
        registerRecordingCallbackIfNeeded()
        ensureLoopRunning()
    }

    fun setTemporarilyPausedForTurnOrTts(paused: Boolean) {
        pausedForTtsOrTurn.set(paused)
        if (paused) {
            stopLoopOnly()
            onAudioLevel(0f)
        } else if (activeRequested.get() && !pausedByUser.get()) {
            ensureLoopRunning()
        }
    }

    fun stop() {
        activeRequested.set(false)
        pausedByUser.set(false)
        pausedForTtsOrTurn.set(false)
        stopLoopOnly()
        unregisterRecordingCallback()
        ringBuffer.clear()
        onAudioLevel(0f)
        emitState(WakeWordEngineState.INACTIVE, "Wake-word detector stopped.")
    }

    fun release() {
        stop()
        scope.cancel()
    }

    fun isOfflineRecognitionAvailable(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) }.getOrDefault(false)
        } else {
            false
        }
    }

    fun isGeneralRecognitionAvailable(): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(appContext) }.getOrDefault(false)

    private fun registerRecordingCallbackIfNeeded() {
        if (callbackRegistered) return
        runCatching {
            audioManager?.registerAudioRecordingCallback(recordingCallback, mainHandler)
            callbackRegistered = true
        }
    }

    private fun unregisterRecordingCallback() {
        if (!callbackRegistered) return
        runCatching {
            audioManager?.unregisterAudioRecordingCallback(recordingCallback)
        }
        callbackRegistered = false
    }

    private fun ensureLoopRunning() {
        if (!activeRequested.get() || pausedByUser.get() || pausedForTtsOrTurn.get()) return
        if (monitorJob?.isActive == true) return
        startMonitorLoop()
    }

    private fun stopLoopOnly() {
        monitorJob?.cancel()
        monitorJob = null
        cancelVerifierRecognizer()
        verifierInFlight.set(false)
        audioRecordSessionId = -1
    }

    @SuppressLint("MissingPermission")
    private fun startMonitorLoop() {
        stopLoopOnly()
        monitorJob = scope.launch {
            while (isActive && activeRequested.get() && !pausedByUser.get() && !pausedForTtsOrTurn.get()) {
                val snap = buildContentionSnapshot()
                val contentionReason = WakeContentionEvaluator.evaluateContentionReason(snap)
                if (contentionReason != null) {
                    val state = if (!snap.micPermissionGranted) {
                        WakeWordEngineState.UNAVAILABLE
                    } else {
                        WakeWordEngineState.PAUSED_MIC_CONTENTION
                    }
                    emitState(state, contentionReason)
                    onAudioLevel(0f)
                    if (!snap.micPermissionGranted) {
                        break
                    }
                    delay(900L)
                    continue
                }

                val offlineAvail = isOfflineRecognitionAvailable()
                val generalAvail = isGeneralRecognitionAvailable()
                if (!offlineAvail && !generalAvail) {
                    emitState(
                        WakeWordEngineState.UNAVAILABLE,
                        "No on-device or system SpeechRecognizer service is available on this device. Use notification Talk Now."
                    )
                    delay(5_000L)
                    continue
                }

                val activeState = if (offlineAvail) {
                    WakeWordEngineState.ACTIVE_OFFLINE_VERIFIER
                } else {
                    WakeWordEngineState.ACTIVE_LOCAL_VAD_FALLBACK
                }
                val phrase = wakePhraseProvider().ifBlank { "Hey JARVIS" }
                val activeDetail = if (offlineAvail) {
                    "Listening on-device for \"$phrase\" (RAM ring buffer, offline verifier)."
                } else {
                    "Listening on-device via VAD for \"$phrase\" (offline speech pack missing; uses local SpeechRecognizer fallback on speech)."
                }
                emitState(activeState, activeDetail, offlineAvail)

                val triggeredSpeech = captureUntilSpeechOnsetOrContention()
                if (!isActive || !activeRequested.get() || pausedByUser.get() || pausedForTtsOrTurn.get()) {
                    break
                }
                if (triggeredSpeech == OnsetOutcome.MIC_BUSY) {
                    delay(750L)
                    continue
                }
                if (triggeredSpeech == OnsetOutcome.SCREEN_OFF_RESTRICTED) {
                    emitState(
                        WakeWordEngineState.SCREEN_OFF_RESTRICTED,
                        "Android/One UI suspended background mic audio while display is off. Waiting for resume/unlock."
                    )
                    delay(4_000L)
                    continue
                }
                if (triggeredSpeech == OnsetOutcome.SPEECH_DETECTED) {
                    verifierInFlight.set(true)
                    val recognized = verifyWakePhraseLocally(languageTagProvider(), offlineAvail)
                    verifierInFlight.set(false)
                    if (!recognized.isNullOrBlank()) {
                        val match = WakePhraseMatcher.match(recognized, phrase)
                        if (match.matched) {
                            diagnosticsStore.recordListeningSession(
                                "Wake phrase \"$phrase\" matched${if (match.extractedCommand.isNotBlank()) " with command" else ""}."
                            )
                            onAudioLevel(0f)
                            onWakeDetected(match.extractedCommand)
                            // Pause loop until coordinator completes command & resumes us
                            pausedForTtsOrTurn.set(true)
                            break
                        } else {
                            diagnosticsStore.recordListeningSession("Ignored ambient speech (did not match wake phrase).")
                        }
                    }
                    delay(180L)
                }
            }
        }
    }

    private enum class OnsetOutcome {
        SPEECH_DETECTED,
        MIC_BUSY,
        SCREEN_OFF_RESTRICTED,
        STOPPED
    }

    @SuppressLint("MissingPermission")
    private suspend fun captureUntilSpeechOnsetOrContention(): OnsetOutcome {
        val sampleRate = 16_000
        val frameSamples = 1_600 // 100ms frames -> low CPU/battery wakeups
        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSamples * 4)

        val preferredSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
        val recorder = runCatching {
            AudioRecord(
                preferredSource,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufBytes
            )
        }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            ?: runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufBytes
                )
            }.getOrNull()
            ?: return OnsetOutcome.MIC_BUSY

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return OnsetOutcome.MIC_BUSY
        }

        audioRecordSessionId = recorder.audioSessionId
        val aec = if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        } else null

        vad.reset()
        ringBuffer.clear()
        val buffer = ShortArray(frameSamples)
        var consecutiveZeroOrSilentScreenOffMs = 0L

        return try {
            recorder.startRecording()
            while (coroutineContextActive() && activeRequested.get() && !pausedByUser.get() && !pausedForTtsOrTurn.get()) {
                val snap = buildContentionSnapshot()
                if (snap.isBusyWithCallOrOtherApp) {
                    return OnsetOutcome.MIC_BUSY
                }

                val read = recorder.read(buffer, 0, frameSamples)
                if (read > 0) {
                    ringBuffer.write(buffer, read)
                    val frameMs = ((read * 1000L) / sampleRate).coerceAtLeast(20L)
                    val vadResult = vad.processPcm16Frame(
                        samples = buffer,
                        sampleCount = read,
                        frameDurationMs = frameMs,
                        duringAssistantSpeech = isAssistantSpeaking()
                    )
                    onAudioLevel((vadResult.rmsNormalized * 1.4f).coerceIn(0f, 0.35f))

                    // Detect Android/Samsung One UI zero-filling mic audio while screen is off
                    val allZero = buffer.take(read).all { it.toInt() == 0 }
                    if (allZero && !(powerManager?.isInteractive ?: true)) {
                        consecutiveZeroOrSilentScreenOffMs += frameMs
                        if (consecutiveZeroOrSilentScreenOffMs >= 5_000L) {
                            return OnsetOutcome.SCREEN_OFF_RESTRICTED
                        }
                    } else {
                        consecutiveZeroOrSilentScreenOffMs = 0L
                    }

                    if (vadResult.signal == VadSignal.SPEECH_STARTED) {
                        return OnsetOutcome.SPEECH_DETECTED
                    }
                } else if (read < 0) {
                    return if (!(powerManager?.isInteractive ?: true)) {
                        OnsetOutcome.SCREEN_OFF_RESTRICTED
                    } else {
                        OnsetOutcome.MIC_BUSY
                    }
                }
            }
            OnsetOutcome.STOPPED
        } catch (_: Throwable) {
            OnsetOutcome.MIC_BUSY
        } finally {
            audioRecordSessionId = -1
            onAudioLevel(0f)
            runCatching { recorder.stop() }
            runCatching { aec?.release() }
            runCatching { recorder.release() }
        }
    }

    private suspend fun verifyWakePhraseLocally(
        languageTag: String,
        preferStrictOnDevice: Boolean
    ): String? {
        return withTimeoutOrNull(3_600L) {
            suspendCancellableCoroutine { cont ->
                mainHandler.post {
                    if (!activeRequested.get() || pausedByUser.get() || pausedForTtsOrTurn.get()) {
                        if (cont.isActive) cont.resume(null)
                        return@post
                    }

                    cancelVerifierRecognizerInternal()
                    val recognizer = createLocalVerifierRecognizer(preferStrictOnDevice)
                    if (recognizer == null) {
                        if (cont.isActive) cont.resume(null)
                        return@post
                    }
                    activeVerifierRecognizer = recognizer

                    fun finish(text: String?) {
                        cancelVerifierRecognizerInternal()
                        if (cont.isActive) cont.resume(text)
                    }

                    recognizer.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) = Unit
                        override fun onBeginningOfSpeech() = Unit
                        override fun onRmsChanged(rmsdB: Float) {
                            val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                            onAudioLevel(norm)
                        }
                        override fun onBufferReceived(buffer: ByteArray?) = Unit
                        override fun onEndOfSpeech() = Unit
                        override fun onError(error: Int) = finish(null)
                        override fun onResults(results: Bundle?) {
                            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                                ?.trim()
                            finish(text)
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull()
                                ?.trim()
                            if (!partial.isNullOrBlank()) {
                                val quickMatch = WakePhraseMatcher.match(
                                    partial,
                                    wakePhraseProvider().ifBlank { "Hey JARVIS" }
                                )
                                // Finish fast if wake phrase detected with a trailing pause/words, else wait briefly for final text
                                if (quickMatch.matched && quickMatch.extractedCommand.length >= 6) {
                                    finish(partial)
                                }
                            }
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    })

                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag.ifBlank { Locale.getDefault().toLanguageTag() })
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 750L)
                    }

                    runCatching {
                        recognizer.startListening(intent)
                    }.onFailure {
                        finish(null)
                    }

                    cont.invokeOnCancellation {
                        cancelVerifierRecognizer()
                    }
                }
            }
        } ?: run {
            cancelVerifierRecognizer()
            null
        }
    }

    private fun createLocalVerifierRecognizer(preferStrictOnDevice: Boolean): SpeechRecognizer? {
        if (preferStrictOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val onDevice = runCatching {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
            }.getOrNull()
            if (onDevice != null) return onDevice
        }
        return if (SpeechRecognizer.isRecognitionAvailable(appContext)) {
            runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }.getOrNull()
        } else {
            null
        }
    }

    private fun cancelVerifierRecognizer() {
        mainHandler.post { cancelVerifierRecognizerInternal() }
    }

    private fun cancelVerifierRecognizerInternal() {
        runCatching { activeVerifierRecognizer?.cancel() }
        runCatching { activeVerifierRecognizer?.destroy() }
        activeVerifierRecognizer = null
    }

    private fun buildContentionSnapshot(): WakeContentionSnapshot {
        val micGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        val activeConfigs = runCatching {
            val ours = audioRecordSessionId
            audioManager?.activeRecordingConfigurations.orEmpty()
                .count { it.clientAudioSessionId != ours }
        }.getOrDefault(if (externalRecordingActive) 1 else 0)
        val interactive = powerManager?.isInteractive ?: true
        return WakeContentionSnapshot(
            micPermissionGranted = micGranted,
            audioMode = mode,
            externalRecordingCount = activeConfigs,
            isInteractive = interactive
        )
    }

    private fun emitState(
        state: WakeWordEngineState,
        detail: String,
        offlineSpeechAvailable: Boolean? = null
    ) {
        diagnosticsStore.updateWakeEngineState(state, detail, offlineSpeechAvailable)
        onEngineStatusChanged(state, detail)
    }

    private fun coroutineContextActive(): Boolean = monitorJob?.isActive == true
}
