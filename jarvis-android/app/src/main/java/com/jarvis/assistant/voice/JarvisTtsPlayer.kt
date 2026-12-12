package com.jarvis.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sin

class JarvisTtsPlayer(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var ttsEngine: TextToSpeech? = null
    private var engineReady = false
    private var activeId: String? = null
    private var onFinished: ((Boolean) -> Unit)? = null
    private var pulseJob: Job? = null
    private var activeFocusRequest: AudioFocusRequest? = null

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _speakingLevel = MutableStateFlow(0f)
    val speakingLevel: StateFlow<Float> = _speakingLevel.asStateFlow()

    init {
        ttsEngine = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsEngine?.let { engine ->
                    configureEngine(engine)
                    engineReady = true
                }
            } else {
                engineReady = false
            }
        }
    }

    private fun configureEngine(engine: TextToSpeech) {
        val defaultLang = engine.setLanguage(Locale.getDefault())
        if (defaultLang == TextToSpeech.LANG_MISSING_DATA || defaultLang == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.setLanguage(Locale.US)
        }
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        engine.setAudioAttributes(audioAttrs)

        val preferred = runCatching {
            engine.voices
                ?.filter { !it.isNetworkConnectionRequired && it.locale.language == Locale.getDefault().language }
                ?.maxByOrNull { it.quality }
        }.getOrNull()
        if (preferred != null) {
            runCatching { engine.voice = preferred }
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId?.startsWith(activeId ?: "__none__") != true) return
                scope.launch {
                    _isSpeaking.value = true
                    beginSpeakingPulse()
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != activeId) return
                notifyDone(true)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != activeId) return
                notifyDone(false)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId != activeId) return
                notifyDone(false)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId != activeId) return
                notifyDone(false)
            }
        })
    }

    fun speak(
        text: String,
        speechRate: Float = 1.0f,
        languageTag: String = "",
        onComplete: (completedNormally: Boolean) -> Unit
    ) {
        val cleaned = cleanMarkdownForVoice(text)
        val engine = ttsEngine
        if (cleaned.isBlank() || !engineReady || engine == null) {
            onComplete(false)
            return
        }

        stopInternal(triggerCallback = false)
        acquireAudioFocus()

        val id = UUID.randomUUID().toString()
        activeId = id
        onFinished = onComplete

        if (languageTag.isNotBlank()) {
            val requestedLocale = Locale.forLanguageTag(languageTag)
            val langResult = runCatching { engine.setLanguage(requestedLocale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                runCatching { engine.setLanguage(Locale.US) }
            }
        }
        engine.setSpeechRate(speechRate.coerceIn(0.6f, 2.0f))
        engine.setPitch(0.98f)
        _isSpeaking.value = true
        beginSpeakingPulse()

        val segments = breakIntoSpeechSegments(cleaned)
        segments.forEachIndexed { idx, segment ->
            val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val segId = if (idx == segments.lastIndex) id else "${id}_part_$idx"
            engine.speak(segment, mode, null, segId)
        }
    }

    fun interruptAndClear() {
        stopInternal(triggerCallback = true)
    }

    fun release() {
        stopInternal(triggerCallback = false)
        runCatching { ttsEngine?.shutdown() }
        ttsEngine = null
        engineReady = false
    }

    private fun stopInternal(triggerCallback: Boolean) {
        val pendingCb = onFinished
        activeId = null
        onFinished = null
        pulseJob?.cancel()
        pulseJob = null
        _isSpeaking.value = false
        _speakingLevel.value = 0f
        runCatching { ttsEngine?.stop() }
        releaseAudioFocus()
        if (triggerCallback) {
            pendingCb?.invoke(false)
        }
    }

    private fun notifyDone(success: Boolean) {
        scope.launch {
            val cb = onFinished
            activeId = null
            onFinished = null
            pulseJob?.cancel()
            pulseJob = null
            _isSpeaking.value = false
            _speakingLevel.value = 0f
            releaseAudioFocus()
            cb?.invoke(success)
        }
    }

    private fun beginSpeakingPulse() {
        pulseJob?.cancel()
        pulseJob = scope.launch {
            var angle = 0.0
            while (isActive && _isSpeaking.value) {
                val level = 0.42f + 0.43f * abs(sin(angle)).toFloat() + 0.12f * sin(angle * 2.1).toFloat()
                _speakingLevel.value = level.coerceIn(0.12f, 1.0f)
                angle += 0.38
                delay(50L)
            }
            _speakingLevel.value = 0f
        }
    }

    private fun acquireAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    interruptAndClear()
                }
            }
            .build()
        activeFocusRequest = request
        runCatching { audioManager.requestAudioFocus(request) }
    }

    private fun releaseAudioFocus() {
        activeFocusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
        }
        activeFocusRequest = null
    }

    private fun cleanMarkdownForVoice(input: String): String {
        return input
            .replace(Regex("""```[\s\S]*?```"""), " Code block omitted. ")
            .replace(Regex("""`([^`]+)`"""), "$1")
            .replace(Regex("""[*_#>~]+"""), " ")
            .replace(Regex("""https?://\S+"""), "web link")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun breakIntoSpeechSegments(text: String): List<String> {
        val limit = 360
        if (text.length <= limit) return listOf(text)
        val parts = text.split(Regex("""(?<=[.!?])\s+"""))
        val output = mutableListOf<String>()
        val builder = StringBuilder()
        for (part in parts) {
            if (builder.length + part.length + 1 > limit && builder.isNotEmpty()) {
                output.add(builder.toString().trim())
                builder.clear()
            }
            builder.append(part).append(' ')
        }
        if (builder.isNotBlank()) output.add(builder.toString().trim())
        return output.ifEmpty { listOf(text.take(limit)) }
    }
}
