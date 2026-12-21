package com.axiomstead.foldsms

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import java.util.Locale

/** Combined draft text and cursor position after inserting spoken words between [prefix] and [suffix]. */
internal data class MergedSpeech(val text: String, val cursor: Int)

/** Recognition path used for one dictation attempt. */
internal enum class VoiceRoute { ON_DEVICE, CLOUD }

/** One recognizer configuration to try during a dictation session. */
internal data class VoiceAttempt(val route: VoiceRoute, val language: String?)

/** Stored voice-input preference; defaults to offline-first so dictation works even without internet. */
internal object VoiceInputPrefs {
    private const val FILE = "voice_input_prefs"
    private const val KEY_PREFER_OFFLINE = "prefer_offline"
    fun preferOffline(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_PREFER_OFFLINE, true)
    fun setPreferOffline(context: Context, preferOffline: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_PREFER_OFFLINE, preferOffline).apply()
    }
}

/** Intent to open Android's Voice input settings where the user can choose Google Speech Services and manage offline packs. */
internal fun voiceInputSettingsIntent(): Intent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)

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

/**
 * Builds the ordered fallback chain for a dictation session. When [preferOffline] is on, tries Android's on-device
 * recognizer first (device locale, then `en-US` in case only the standard US offline pack is downloaded), then falls back
 * to cloud recognition. When off, tries cloud first and falls back to on-device if the network fails.
 */
internal fun buildVoiceAttempts(
    preferOffline: Boolean,
    onDeviceAvailable: Boolean,
    cloudAvailable: Boolean,
    defaultLocaleTag: String
): List<VoiceAttempt> {
    val normalized = defaultLocaleTag.trim().takeIf { it.isNotEmpty() && !it.equals("und", ignoreCase = true) }
    val onDevice = if (!onDeviceAvailable) emptyList() else buildList {
        if (normalized != null) add(VoiceAttempt(VoiceRoute.ON_DEVICE, normalized))
        if (normalized == null || !normalized.equals("en-US", ignoreCase = true)) {
            add(VoiceAttempt(VoiceRoute.ON_DEVICE, "en-US"))
        }
    }
    val cloud = if (cloudAvailable) listOf(VoiceAttempt(VoiceRoute.CLOUD, null)) else emptyList()
    return if (preferOffline) onDevice + cloud else cloud + onDevice
}

// Android 12 (API 31) SpeechRecognizer error codes; kept as plain ints so minSdk 29 builds stay warning-free.
private const val ERROR_SERVER_DISCONNECTED_CODE = 11
private const val ERROR_LANGUAGE_NOT_SUPPORTED_CODE = 12
private const val ERROR_LANGUAGE_UNAVAILABLE_CODE = 13

/** True when [errorCode] on [route] should silently fall back to the next configured recognition attempt. */
internal fun shouldFallbackVoiceError(route: VoiceRoute, errorCode: Int, hasPartialSpeech: Boolean): Boolean {
    if (hasPartialSpeech) return false
    return when (route) {
        VoiceRoute.ON_DEVICE -> errorCode in setOf(
            ERROR_LANGUAGE_UNAVAILABLE_CODE,
            ERROR_LANGUAGE_NOT_SUPPORTED_CODE,
            SpeechRecognizer.ERROR_CLIENT,
            SpeechRecognizer.ERROR_SERVER,
            ERROR_SERVER_DISCONNECTED_CODE,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT
        )
        VoiceRoute.CLOUD -> errorCode in setOf(
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER,
            ERROR_SERVER_DISCONNECTED_CODE,
            SpeechRecognizer.ERROR_CLIENT
        )
    }
}

/** Plain-English explanation for an Android SpeechRecognizer error code. Never logs private text. */
internal fun voiceErrorMessage(errorCode: Int, triedOfflineAndCloud: Boolean = false): String = when (errorCode) {
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch anything. Tap the mic to try again."
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access to dictate messages."
    SpeechRecognizer.ERROR_AUDIO -> "Could not read the microphone."
    ERROR_LANGUAGE_UNAVAILABLE_CODE, ERROR_LANGUAGE_NOT_SUPPORTED_CODE ->
        "No offline speech pack for this language. Download one in Settings → Voice input."
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
        if (triedOfflineAndCloud) "Offline and no speech pack is downloaded. Download one in Settings → Voice input when you have Wi-Fi."
        else "Voice input needs a connection or an offline speech pack."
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
    /** Reports installed on-device speech packs (e.g. `["en-US"]`), or null if unsupported/unknown on this Android version. */
    fun checkOfflinePacks(onResult: (List<String>?) -> Unit) {}
    /** Asks Android's system speech service to download an offline language pack (requires no network permission in FoldSMS). */
    fun downloadOfflinePack(languageTag: String): Boolean = false
}

/**
 * Inline speech-to-text backed by Android's [SpeechRecognizer]. Supports offline-first on-device recognition on
 * Android 12+ with automatic fallback between on-device and cloud recognition, creating a fresh recognizer per attempt
 * and destroying it on finish or cancel so the microphone is never left open in the background.
 */
internal class AndroidVoicePlatform(private val context: Context) : VoicePlatform {
    private val main = Handler(Looper.getMainLooper())

    private fun isOnDeviceAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    override fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context) || isOnDeviceAvailable()

    override fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun checkOfflinePacks(onResult: (List<String>?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !isOnDeviceAvailable()) {
            onResult(null)
            return
        }
        val recognizer = try { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) } catch (_: Exception) {
            onResult(null); return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        }
        try {
            recognizer.checkRecognitionSupport(intent, ContextCompat.getMainExecutor(context), object : RecognitionSupportCallback {
                override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                    try { recognizer.destroy() } catch (_: Exception) {}
                    onResult(recognitionSupport.installedOnDeviceLanguages.sorted())
                }
                override fun onError(error: Int) {
                    try { recognizer.destroy() } catch (_: Exception) {}
                    onResult(null)
                }
            })
        } catch (_: Exception) {
            try { recognizer.destroy() } catch (_: Exception) {}
            onResult(null)
        }
    }

    override fun downloadOfflinePack(languageTag: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !isOnDeviceAvailable()) return false
        val recognizer = try { SpeechRecognizer.createOnDeviceSpeechRecognizer(context) } catch (_: Exception) { return false }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                recognizer.triggerModelDownload(intent, ContextCompat.getMainExecutor(context), object : ModelDownloadListener {
                    override fun onProgress(completedPercent: Int) {}
                    override fun onSuccess() { try { recognizer.destroy() } catch (_: Exception) {} }
                    override fun onScheduled() { try { recognizer.destroy() } catch (_: Exception) {} }
                    override fun onError(error: Int) { try { recognizer.destroy() } catch (_: Exception) {} }
                })
            } else {
                recognizer.triggerModelDownload(intent)
                main.postDelayed({ try { recognizer.destroy() } catch (_: Exception) {} }, 5_000L)
            }
            true
        } catch (_: Exception) {
            try { recognizer.destroy() } catch (_: Exception) {}
            false
        }
    }

    override fun start(listener: VoiceListener): VoiceSession? {
        if (!isAvailable() || !hasPermission()) return null
        val attempts = buildVoiceAttempts(
            preferOffline = VoiceInputPrefs.preferOffline(context),
            onDeviceAvailable = isOnDeviceAvailable(),
            cloudAvailable = SpeechRecognizer.isRecognitionAvailable(context),
            defaultLocaleTag = Locale.getDefault().toLanguageTag()
        )
        if (attempts.isEmpty()) return null

        var activeRecognizer: SpeechRecognizer? = null
        var closed = false
        var sawPartial = false
        var triedOnDevice = false
        var triedCloud = false
        var stopTimeout: Runnable? = null

        fun destroyActive() {
            val current = activeRecognizer
            activeRecognizer = null
            if (current != null) try { current.destroy() } catch (_: Exception) {}
        }

        fun release() {
            if (closed) return
            closed = true
            stopTimeout?.let { main.removeCallbacks(it) }
            stopTimeout = null
            destroyActive()
        }

        fun createRecognizer(route: VoiceRoute): SpeechRecognizer? = try {
            when (route) {
                VoiceRoute.ON_DEVICE ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    else null
                VoiceRoute.CLOUD -> SpeechRecognizer.createSpeechRecognizer(context)
            }
        } catch (_: Exception) { null }

        fun startAttempt(startIdx: Int): Boolean {
            for (idx in startIdx until attempts.size) {
                if (closed) return false
                val attempt = attempts[idx]
                destroyActive()
                val recognizer = createRecognizer(attempt.route) ?: continue
                if (attempt.route == VoiceRoute.ON_DEVICE) triedOnDevice = true else triedCloud = true
                activeRecognizer = recognizer

                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (closed || recognizer !== activeRecognizer) return
                        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        if (text.isNotBlank()) {
                            sawPartial = true
                            listener.onPartial(text)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        if (closed || recognizer !== activeRecognizer) return
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        release()
                        listener.onFinal(text)
                    }

                    override fun onError(error: Int) {
                        if (closed || recognizer !== activeRecognizer) return
                        if (idx + 1 < attempts.size && shouldFallbackVoiceError(attempt.route, error, sawPartial)) {
                            if (startAttempt(idx + 1)) return
                        }
                        val noSpeech = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        release()
                        listener.onError(voiceErrorMessage(error, triedOfflineAndCloud = triedOnDevice && triedCloud), noSpeech)
                    }
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    if (attempt.language != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, attempt.language)
                    if (attempt.route == VoiceRoute.ON_DEVICE) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
                try {
                    recognizer.startListening(intent)
                    return true
                } catch (_: Exception) {
                    destroyActive()
                }
            }
            return false
        }

        if (!startAttempt(0)) {
            release()
            return null
        }

        return object : VoiceSession {
            override fun stop() {
                main.post {
                    if (closed) return@post
                    if (stopTimeout != null) { cancel(); return@post }
                    val current = activeRecognizer
                    if (current == null) { cancel(); return@post }
                    try { current.stopListening() } catch (_: Exception) { cancel(); return@post }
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
                    val current = activeRecognizer
                    if (current != null) try { current.cancel() } catch (_: Exception) {}
                    release()
                }
            }
        }
    }
}
