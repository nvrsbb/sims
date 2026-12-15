package com.axiomstead.foldsms

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat

/** Combined draft text and cursor position after inserting spoken words between [prefix] and [suffix]. */
internal data class MergedSpeech(val text: String, val cursor: Int)

private const val NO_SPACE_AFTER = "([{\"'“‘—-/"
private const val NO_SPACE_BEFORE = ",.!?;:)]}\"'”’"

/**
 * Inserts [spoken] between [prefix] and [suffix], adding a single space on either side only when needed so words
 * never stick together or double-space. Returns the combined text and the cursor right after the inserted words.
 */
internal fun mergeSpokenText(prefix: String, suffix: String, spoken: String): MergedSpeech {
    val clean = spoken.trim()
    if (clean.isEmpty()) return MergedSpeech(prefix + suffix, prefix.length)
    val spaceBefore = if (prefix.isNotEmpty() && !prefix.last().isWhitespace() && prefix.last() !in NO_SPACE_AFTER && clean.first() !in NO_SPACE_BEFORE) " " else ""
    val spaceAfter = if (suffix.isNotEmpty() && !suffix.first().isWhitespace() && suffix.first() !in NO_SPACE_BEFORE && !clean.last().isWhitespace()) " " else ""
    val text = prefix + spaceBefore + clean + spaceAfter + suffix
    return MergedSpeech(text, prefix.length + spaceBefore.length + clean.length)
}

/** Plain-English explanation for an Android SpeechRecognizer error code. Never logs private text. */
internal fun voiceErrorMessage(errorCode: Int): String = when (errorCode) {
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch anything. Tap the mic to try again."
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access to dictate messages."
    SpeechRecognizer.ERROR_AUDIO -> "Could not read the microphone."
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice input needs a connection or an offline speech pack."
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice input is busy. Try again in a moment."
    else -> "Voice input stopped. Tap the mic to try again."
}

internal interface VoiceListener {
    fun onPartial(text: String)
    fun onFinal(text: String)
    fun onError(message: String, noSpeech: Boolean)
}

internal interface VoiceSession {
    /** Ask the recognizer to finish with what was spoken so far and deliver a final result. */
    fun stop()
    /** Cancel and release the recognizer immediately. */
    fun cancel()
}

internal interface VoicePlatform {
    fun isAvailable(): Boolean
    fun hasPermission(): Boolean
    fun start(listener: VoiceListener): VoiceSession?
}

/**
 * Inline speech-to-text backed by Android's [SpeechRecognizer]. Each dictation creates a fresh recognizer and destroys it
 * when finished or cancelled, avoiding stuck recognizer states and never leaving the microphone open in the background.
 */
internal class AndroidVoicePlatform(private val context: Context) : VoicePlatform {
    private val main = Handler(Looper.getMainLooper())

    override fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    override fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun start(listener: VoiceListener): VoiceSession? {
        if (!isAvailable() || !hasPermission()) return null
        val recognizer = try { SpeechRecognizer.createSpeechRecognizer(context) } catch (_: Exception) { return null }
        var closed = false
        var stopTimeout: Runnable? = null

        fun release() {
            if (closed) return
            closed = true
            stopTimeout?.let { main.removeCallbacks(it) }
            stopTimeout = null
            try { recognizer.destroy() } catch (_: Exception) {}
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (closed) return
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isNotBlank()) listener.onPartial(text)
            }

            override fun onResults(results: Bundle?) {
                if (closed) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                release()
                listener.onFinal(text)
            }

            override fun onError(error: Int) {
                if (closed) return
                val noSpeech = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                release()
                listener.onError(voiceErrorMessage(error), noSpeech)
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            recognizer.startListening(intent)
        } catch (_: Exception) {
            release()
            return null
        }

        return object : VoiceSession {
            override fun stop() {
                main.post {
                    if (closed) return@post
                    if (stopTimeout != null) { cancel(); return@post }
                    try { recognizer.stopListening() } catch (_: Exception) { cancel(); return@post }
                    // Guard against recognizers that stall after stopListening() instead of calling onResults/onError.
                    val fallback = Runnable {
                        if (!closed) {
                            release()
                            listener.onFinal("")
                        }
                    }
                    stopTimeout = fallback
                    main.postDelayed(fallback, 1_500L)
                }
            }

            override fun cancel() {
                main.post {
                    if (closed) return@post
                    try { recognizer.cancel() } catch (_: Exception) {}
                    release()
                }
            }
        }
    }
}
