package com.jarvis.assistant.voice.provider

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.PlaybackParams
import androidx.core.content.ContextCompat
import com.jarvis.assistant.voice.VadSignal
import com.jarvis.assistant.voice.VoiceActivityDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sin

object WavCodec {

    fun encodePcm16MonoToWav(
        samples: ShortArray,
        sampleCount: Int,
        sampleRateHz: Int = 16_000
    ): ByteArray {
        val count = sampleCount.coerceIn(0, samples.size)
        val pcmBytes = ByteArray(count * 2)
        val buffer = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            buffer.putShort(samples[i])
        }
        return wrapPcm16BytesInWav(pcmBytes, sampleRateHz = sampleRateHz, channels = 1)
    }

    fun wrapPcm16BytesInWav(
        pcmBytes: ByteArray,
        sampleRateHz: Int = 24_000,
        channels: Int = 1
    ): ByteArray {
        val byteRate = sampleRateHz * channels * 2
        val blockAlign = (channels * 2).toShort()
        val dataSize = pcmBytes.size
        val chunkSize = 36 + dataSize

        val out = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(chunkSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM subchunk size
        header.putShort(1) // PCM format = 1
        header.putShort(channels.toShort())
        header.putInt(sampleRateHz)
        header.putInt(byteRate)
        header.putShort(blockAlign)
        header.putShort(16) // bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        out.write(header.array())
        out.write(pcmBytes)
        return out.toByteArray()
    }

    fun detectMimeType(bytes: ByteArray): String {
        if (bytes.size >= 12) {
            val head = String(bytes.copyOfRange(0, 4), Charsets.US_ASCII)
            val wave = String(bytes.copyOfRange(8, 12), Charsets.US_ASCII)
            if (head == "RIFF" && wave == "WAVE") return "audio/wav"
            if (head == "OggS") return "audio/ogg"
            if (head == "fLaC") return "audio/flac"
        }
        if (bytes.size >= 3) {
            val id3 = String(bytes.copyOfRange(0, 3), Charsets.US_ASCII)
            if (id3 == "ID3") return "audio/mpeg"
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return "audio/mpeg"
        }
        return "application/octet-stream"
    }

    fun parseSampleRateFromMime(mimeType: String, defaultRateHz: Int = 24_000): Int {
        val match = Regex("""rate=(\d{4,6})""", RegexOption.IGNORE_CASE).find(mimeType)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(8_000, 48_000) ?: defaultRateHz
    }
}

sealed class AudioCaptureOutcome {
    data class Captured(val wavBytes: ByteArray, val durationMs: Long) : AudioCaptureOutcome()
    data class NoSpeech(val reason: String) : AudioCaptureOutcome()
    data class Failed(val reason: String) : AudioCaptureOutcome()
}

interface VoiceAudioRecorder {
    suspend fun recordUtteranceWav(
        maxDurationMs: Long = 16_000L,
        waitForSpeechTimeoutMs: Long = 6_000L,
        onAudioLevel: (Float) -> Unit = {}
    ): AudioCaptureOutcome

    fun cancelCapture()
}

class AndroidVoiceAudioRecorder(
    context: Context
) : VoiceAudioRecorder {

    private val appContext = context.applicationContext
    private val cancelled = AtomicBoolean(false)

    @SuppressLint("MissingPermission")
    override suspend fun recordUtteranceWav(
        maxDurationMs: Long,
        waitForSpeechTimeoutMs: Long,
        onAudioLevel: (Float) -> Unit
    ): AudioCaptureOutcome = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return@withContext AudioCaptureOutcome.Failed("Microphone permission is required for voice capture.")
        }

        cancelled.set(false)
        val sampleRate = 16_000
        val frameSamples = 1_600 // 100ms
        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSamples * 2 * 2)

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBufBytes
            )
        }.getOrNull() ?: return@withContext AudioCaptureOutcome.Failed("Unable to initialize microphone recorder.")

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return@withContext AudioCaptureOutcome.Failed("Microphone hardware is currently busy or unavailable.")
        }

        val vad = VoiceActivityDetector(
            baseThreshold = 0.025f,
            onsetMs = 120L,
            hangoverMs = 950L
        )
        val pcmBuffer = ByteArrayOutputStream()
        val preRollFrames = ArrayDeque<ByteArray>(5)
        val readBuf = ShortArray(frameSamples)
        var speechStarted = false
        var elapsedMs = 0L

        try {
            recorder.startRecording()
            while (isActive && !cancelled.get() && elapsedMs < maxDurationMs) {
                val read = recorder.read(readBuf, 0, frameSamples)
                if (read > 0) {
                    val frameMs = ((read * 1000L) / sampleRate).coerceAtLeast(20L)
                    elapsedMs += frameMs
                    val vadResult = vad.processPcm16Frame(readBuf, read, frameMs, duringAssistantSpeech = false)
                    onAudioLevel((vadResult.rmsNormalized * 1.8f).coerceIn(0f, 1f))

                    val frameBytes = ByteArray(read * 2)
                    ByteBuffer.wrap(frameBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(readBuf, 0, read)

                    if (!speechStarted) {
                        if (preRollFrames.size >= 4) preRollFrames.removeFirst()
                        preRollFrames.addLast(frameBytes)
                        if (vadResult.signal == VadSignal.SPEECH_STARTED) {
                            speechStarted = true
                            preRollFrames.forEach { pcmBuffer.write(it) }
                            preRollFrames.clear()
                        } else if (elapsedMs >= waitForSpeechTimeoutMs) {
                            return@withContext AudioCaptureOutcome.NoSpeech("No speech detected before timeout.")
                        }
                    } else {
                        pcmBuffer.write(frameBytes)
                        if (vadResult.signal == VadSignal.SPEECH_ENDED) {
                            break
                        }
                    }
                } else if (read < 0) {
                    return@withContext AudioCaptureOutcome.Failed("Microphone capture error ($read).")
                }
            }
        } catch (e: Exception) {
            return@withContext AudioCaptureOutcome.Failed(e.message ?: "Microphone recording failed.")
        } finally {
            onAudioLevel(0f)
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }

        if (cancelled.get()) {
            return@withContext AudioCaptureOutcome.NoSpeech("Voice capture cancelled.")
        }
        val rawPcm = pcmBuffer.toByteArray()
        if (!speechStarted || rawPcm.size < sampleRate / 4) {
            return@withContext AudioCaptureOutcome.NoSpeech("Did not catch any clear speech.")
        }
        val wav = WavCodec.wrapPcm16BytesInWav(rawPcm, sampleRateHz = sampleRate, channels = 1)
        AudioCaptureOutcome.Captured(wavBytes = wav, durationMs = elapsedMs)
    }

    override fun cancelCapture() {
        cancelled.set(true)
    }
}

interface VoiceAudioPlayer {
    val isPlaying: StateFlow<Boolean>
    val playbackLevel: StateFlow<Float>

    fun playAudioBytes(
        audioBytes: ByteArray,
        mimeType: String,
        speed: Float = 1.0f,
        onComplete: (completedNormally: Boolean, errorMessage: String?) -> Unit
    )

    fun startStreamingPcm(sampleRateHz: Int = 24_000)
    fun pushStreamingPcmChunk(pcmBytes: ByteArray)
    fun finishStreamingPcm()
    fun interruptAndStop()
    fun release()
}

class AndroidVoiceAudioPlayer(
    context: Context
) : VoiceAudioPlayer {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaPlayer: MediaPlayer? = null
    private var activeTempFile: File? = null
    private var streamingTrack: AudioTrack? = null
    private var pulseJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null
    private var currentCompletion: ((Boolean, String?) -> Unit)? = null
    private val lock = Any()

    private val _isPlaying = MutableStateFlow(false)
    override val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _playbackLevel = MutableStateFlow(0f)
    override val playbackLevel: StateFlow<Float> = _playbackLevel.asStateFlow()

    override fun playAudioBytes(
        audioBytes: ByteArray,
        mimeType: String,
        speed: Float,
        onComplete: (completedNormally: Boolean, errorMessage: String?) -> Unit
    ) {
        if (audioBytes.isEmpty()) {
            onComplete(false, "Provider returned empty audio payload.")
            return
        }

        interruptAndStopInternal(notifyCancelled = false)

        val effectiveBytes = if (mimeType.lowercase().contains("l16") || mimeType.lowercase().contains("pcm")) {
            val rate = WavCodec.parseSampleRateFromMime(mimeType, 24_000)
            WavCodec.wrapPcm16BytesInWav(audioBytes, sampleRateHz = rate, channels = 1)
        } else {
            audioBytes
        }

        val detected = WavCodec.detectMimeType(effectiveBytes)
        val ext = when {
            detected == "audio/wav" || mimeType.contains("wav", ignoreCase = true) -> "wav"
            detected == "audio/ogg" || mimeType.contains("ogg", ignoreCase = true) -> "ogg"
            detected == "audio/flac" || mimeType.contains("flac", ignoreCase = true) -> "flac"
            else -> "mp3"
        }

        val tempFile = runCatching {
            File(appContext.cacheDir, "jarvis_tts_${UUID.randomUUID()}.$ext").apply {
                writeBytes(effectiveBytes)
            }
        }.getOrElse { err ->
            onComplete(false, "Unable to buffer synthesized speech: ${err.message}")
            return
        }

        synchronized(lock) {
            activeTempFile = tempFile
            currentCompletion = onComplete
        }

        acquireAudioFocus()
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        runCatching {
            val player = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(tempFile.absolutePath)
                setOnPreparedListener { mp ->
                    runCatching {
                        val clamped = speed.coerceIn(0.6f, 2.0f)
                        if (abs(clamped - 1.0f) > 0.02f) {
                            mp.playbackParams = PlaybackParams().setSpeed(clamped)
                        }
                    }
                    _isPlaying.value = true
                    beginPulse()
                    mp.start()
                }
                setOnCompletionListener {
                    finishActivePlayback(completedNormally = true, errorMessage = null)
                }
                setOnErrorListener { _, what, extra ->
                    finishActivePlayback(
                        completedNormally = false,
                        errorMessage = "Audio playback failed (code=$what/$extra)."
                    )
                    true
                }
                prepareAsync()
            }
            synchronized(lock) {
                mediaPlayer = player
            }
        }.onFailure { err ->
            finishActivePlayback(
                completedNormally = false,
                errorMessage = err.message ?: "Unable to start synthesized audio playback."
            )
        }
    }

    override fun startStreamingPcm(sampleRateHz: Int) {
        interruptAndStopInternal(notifyCancelled = false)
        acquireAudioFocus()
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(sampleRateHz / 2)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRateHz)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        runCatching {
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
            track.play()
            synchronized(lock) {
                streamingTrack = track
            }
            _isPlaying.value = true
            beginPulse()
        }
    }

    override fun pushStreamingPcmChunk(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        val track = synchronized(lock) { streamingTrack } ?: return
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.write(pcmBytes, 0, pcmBytes.size)
            }
        }
    }

    override fun finishStreamingPcm() {
        pulseJob?.cancel()
        pulseJob = null
        _isPlaying.value = false
        _playbackLevel.value = 0f
    }

    override fun interruptAndStop() {
        interruptAndStopInternal(notifyCancelled = true)
    }

    override fun release() {
        interruptAndStopInternal(notifyCancelled = false)
    }

    private fun finishActivePlayback(completedNormally: Boolean, errorMessage: String?) {
        scope.launch {
            val cb: ((Boolean, String?) -> Unit)?
            synchronized(lock) {
                cb = currentCompletion
                currentCompletion = null
                cleanupResourcesLocked()
            }
            cb?.invoke(completedNormally, errorMessage)
        }
    }

    private fun interruptAndStopInternal(notifyCancelled: Boolean) {
        val cb: ((Boolean, String?) -> Unit)?
        synchronized(lock) {
            cb = currentCompletion
            currentCompletion = null
            cleanupResourcesLocked()
        }
        if (notifyCancelled) {
            cb?.invoke(false, null)
        }
    }

    private fun cleanupResourcesLocked() {
        pulseJob?.cancel()
        pulseJob = null
        _isPlaying.value = false
        _playbackLevel.value = 0f

        mediaPlayer?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        mediaPlayer = null

        streamingTrack?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
        streamingTrack = null

        activeTempFile?.let { file ->
            runCatching { if (file.exists()) file.delete() }
        }
        activeTempFile = null
        releaseAudioFocus()
    }

    private fun beginPulse() {
        pulseJob?.cancel()
        pulseJob = scope.launch {
            var angle = 0.0
            while (isActive && _isPlaying.value) {
                val level = 0.40f + 0.45f * abs(sin(angle)).toFloat() + 0.12f * sin(angle * 2.2).toFloat()
                _playbackLevel.value = level.coerceIn(0.12f, 1.0f)
                angle += 0.36
                delay(50L)
            }
            _playbackLevel.value = 0f
        }
    }

    private fun acquireAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    interruptAndStop()
                }
            }
            .build()
        focusRequest = req
        runCatching { audioManager.requestAudioFocus(req) }
    }

    private fun releaseAudioFocus() {
        focusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
    }
}
