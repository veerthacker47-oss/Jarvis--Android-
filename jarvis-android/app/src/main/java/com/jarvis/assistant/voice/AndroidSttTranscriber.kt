package com.jarvis.assistant.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

data class SttCallbacks(
    val onReady: () -> Unit = {},
    val onSpeechDetected: () -> Unit = {},
    val onRmsChanged: (Float) -> Unit = {},
    val onPartialText: (String) -> Unit = {},
    val onFinalText: (String) -> Unit = {},
    val onError: (message: String, recoverableSilence: Boolean) -> Unit = { _, _ -> }
)

/**
 * Main-thread safe Android SpeechRecognizer wrapper.
 */
class AndroidSttTranscriber(
    context: Context
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var listeningActive = false

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

    fun startListening(callbacks: SttCallbacks, languageTag: String = Locale.getDefault().toLanguageTag()) {
        mainHandler.post {
            if (!isAvailable()) {
                callbacks.onError(
                    "No Android speech recognition service is enabled on this device.",
                    false
                )
                return@post
            }

            destroyInternal()

            val instance = runCatching {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            }.getOrElse { err ->
                callbacks.onError(
                    "Unable to start speech recognizer: ${err.message ?: "unknown error"}",
                    false
                )
                return@post
            }

            recognizer = instance
            listeningActive = true

            instance.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    callbacks.onReady()
                }

                override fun onBeginningOfSpeech() {
                    callbacks.onSpeechDetected()
                }

                override fun onRmsChanged(rmsdB: Float) {
                    // Typical SpeechRecognizer rmsdB spans roughly -2f .. 10f
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    callbacks.onRmsChanged(normalized)
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    callbacks.onRmsChanged(0f)
                }

                override fun onError(error: Int) {
                    listeningActive = false
                    callbacks.onRmsChanged(0f)
                    val (msg, silence) = mapSpeechError(error)
                    callbacks.onError(msg, silence)
                }

                override fun onResults(results: Bundle?) {
                    listeningActive = false
                    callbacks.onRmsChanged(0f)
                    val best = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (best.isBlank()) {
                        callbacks.onError("No speech detected.", true)
                    } else {
                        callbacks.onFinalText(best)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotBlank()) {
                        callbacks.onPartialText(partial)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag.ifBlank { Locale.getDefault().toLanguageTag() })
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            }

            runCatching {
                instance.startListening(intent)
            }.onFailure { err ->
                listeningActive = false
                callbacks.onError(
                    "Microphone recognition failed to start: ${err.message ?: "unknown error"}",
                    false
                )
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            if (listeningActive) {
                listeningActive = false
                runCatching { recognizer?.stopListening() }
            }
        }
    }

    fun cancel() {
        mainHandler.post {
            listeningActive = false
            destroyInternal()
        }
    }

    private fun destroyInternal() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun mapSpeechError(code: Int): Pair<String, Boolean> = when (code) {
        SpeechRecognizer.ERROR_NO_MATCH ->
            "Did not catch any clear words." to true
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
            "Listening timed out waiting for speech." to true
        SpeechRecognizer.ERROR_AUDIO ->
            "Microphone audio capture failed." to false
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission is required for speech input." to false
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Speech recognition requires an internet connection." to false
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
            "Speech recognizer is busy; try again in a moment." to true
        SpeechRecognizer.ERROR_SERVER ->
            "Speech recognition service returned an error." to false
        SpeechRecognizer.ERROR_CLIENT ->
            "Speech recognition cancelled." to true
        else ->
            "Speech recognition error ($code)." to false
    }
}
