package com.axiomstead.foldsms

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener

private val urlPattern = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
private val whitespacePattern = Regex("\\s+")
private const val MAX_UTTERANCE_CHARS = 3_000

/** Replaces raw web URLs with "a link" and collapses excess whitespace so speech sounds natural. */
internal fun cleanForSpeech(raw: String): String {
    val withoutUrls = urlPattern.replace(raw) { match ->
        val trail = match.value.takeLastWhile { it in ".,!?;:)]" }
        "a link$trail"
    }
    return whitespacePattern.replace(withoutUrls, " ").trim()
}

/** Splits a very long message into chunks under Android's TTS length limit without cutting mid-word where avoidable. */
internal fun splitForSpeech(text: String, maxChars: Int = MAX_UTTERANCE_CHARS): List<String> {
    val clean = text.trim()
    if (clean.isEmpty()) return emptyList()
    if (clean.length <= maxChars) return listOf(clean)
    val parts = mutableListOf<String>()
    var at = 0
    while (at < clean.length) {
        val remaining = clean.length - at
        if (remaining <= maxChars) { parts += clean.substring(at).trim(); break }
        val slice = clean.substring(at, at + maxChars)
        val breakAt = slice.lastIndexOf(' ').takeIf { it > maxChars / 2 } ?: maxChars
        parts += clean.substring(at, at + breakAt).trim()
        at += breakAt
        while (at < clean.length && clean[at].isWhitespace()) at++
    }
    return parts.filter { it.isNotEmpty() }
}

private fun speakableBody(message: DeviceMessage): String {
    val subject = cleanForSpeech(message.subject)
    val body = cleanForSpeech(message.text)
    val attachmentFallback = when {
        body.isNotEmpty() -> ""
        message.mmsParts.any { it.image } -> "Picture message"
        message.mmsParts.any { it.attachment } -> "Attachment"
        else -> ""
    }
    return listOf(subject, body, attachmentFallback).filter { it.isNotEmpty() }.joinToString(". ")
}

/**
 * Picks which messages in a conversation to read aloud: if the conversation ends with incoming messages, reads the
 * consecutive incoming burst (oldest first, up to [maxBurst]); if it ends with your own reply, reads that reply.
 */
internal fun messagesToRead(messages: List<DeviceMessage>, maxBurst: Int = 5): List<DeviceMessage> {
    val speakable = messages.filter { speakableBody(it).isNotEmpty() }
    val latest = speakable.lastOrNull() ?: return emptyList()
    if (latest.outgoing) return listOf(latest)
    val burst = mutableListOf<DeviceMessage>()
    for (i in speakable.lastIndex downTo 0) {
        val msg = speakable[i]
        if (msg.outgoing || burst.size >= maxBurst) break
        burst += msg
    }
    return burst.reversed()
}

/** Builds the ordered list of spoken utterances for a conversation, or empty when there is nothing readable. */
internal fun spokenUtterances(conversation: DeviceConversation, maxBurst: Int = 5): List<String> {
    val chosen = messagesToRead(conversation.messages, maxBurst)
    if (chosen.isEmpty()) return emptyList()
    val first = chosen.first()
    val intro = when {
        first.outgoing -> "You said."
        !conversation.contactName.isNullOrBlank() -> "From ${conversation.contactName.trim()}."
        conversation.address.any { it.isLetter() } -> "From ${conversation.address.trim()}."
        else -> ""
    }
    return buildList {
        if (intro.isNotEmpty()) add(intro)
        chosen.forEach { msg -> addAll(splitForSpeech(speakableBody(msg))) }
    }
}

internal interface ReadAloudListener {
    fun onDone()
    fun onError(message: String)
}

internal interface ReadAloudPlatform {
    fun speak(utterances: List<String>, listener: ReadAloudListener)
    fun stop()
    fun shutdown()
}

/**
 * Local on-device Text-to-Speech backed by Android's [TextToSpeech]. Lazily initializes on first use (zero cost when
 * unused, no extra permissions), uses the normal media audio stream, and never logs spoken message text.
 */
internal class AndroidReadAloudPlatform(private val context: Context) : ReadAloudPlatform {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var failed = false
    private var sessionId = 0
    private var pending: Pair<List<String>, ReadAloudListener>? = null
    private var activeLastId: String? = null
    private var activeListener: ReadAloudListener? = null

    override fun speak(utterances: List<String>, listener: ReadAloudListener) {
        main.post {
            val clean = utterances.map { it.trim() }.filter { it.isNotEmpty() }
            if (clean.isEmpty()) { listener.onDone(); return@post }
            if (failed) { listener.onError("Read aloud is not available on this device."); return@post }
            sessionId++
            activeLastId = null
            activeListener = null
            if (ready && engine != null) {
                enqueue(clean, listener, sessionId)
                return@post
            }
            pending = clean to listener
            if (engine != null) return@post
            val created = try {
                TextToSpeech(context.applicationContext) { status ->
                    main.post {
                        val current = engine ?: return@post
                        if (status == TextToSpeech.SUCCESS) {
                            ready = true
                            current.setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                            val waiting = pending
                            pending = null
                            if (waiting != null) enqueue(waiting.first, waiting.second, sessionId)
                        } else {
                            failed = true
                            val waiting = pending
                            pending = null
                            waiting?.second?.onError("Read aloud is not available on this device.")
                        }
                    }
                }
            } catch (_: Exception) {
                failed = true
                pending = null
                listener.onError("Read aloud is not available on this device.")
                return@post
            }
            created.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    main.post {
                        if (utteranceId != null && utteranceId == activeLastId) {
                            val cb = activeListener
                            activeLastId = null
                            activeListener = null
                            cb?.onDone()
                        }
                    }
                }

                @Deprecated("Required override for older Android SDK compatibility")
                override fun onError(utteranceId: String?) = handleError(utteranceId)
                override fun onError(utteranceId: String?, errorCode: Int) = handleError(utteranceId)

                private fun handleError(utteranceId: String?) {
                    main.post {
                        val expectedPrefix = "s$sessionId-"
                        if (utteranceId != null && utteranceId.startsWith(expectedPrefix)) {
                            val cb = activeListener
                            activeLastId = null
                            activeListener = null
                            cb?.onError("Could not read this message aloud.")
                        }
                    }
                }
            })
            engine = created
        }
    }

    private fun enqueue(utterances: List<String>, listener: ReadAloudListener, id: Int) {
        val tts = engine ?: return
        val lastId = "s$id-${utterances.lastIndex}"
        activeLastId = lastId
        activeListener = listener
        var ok = true
        utterances.forEachIndexed { index, chunk ->
            val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val res = try { tts.speak(chunk, mode, null, "s$id-$index") } catch (_: Exception) { TextToSpeech.ERROR }
            if (res == TextToSpeech.ERROR) ok = false
        }
        if (!ok) {
            try { tts.stop() } catch (_: Exception) {}
            activeLastId = null
            activeListener = null
            listener.onError("Could not read this message aloud.")
        }
    }

    override fun stop() {
        main.post {
            sessionId++
            pending = null
            activeLastId = null
            activeListener = null
            try { engine?.stop() } catch (_: Exception) {}
        }
    }

    override fun shutdown() {
        main.post {
            sessionId++
            pending = null
            activeLastId = null
            activeListener = null
            ready = false
            try { engine?.stop(); engine?.shutdown() } catch (_: Exception) {}
            engine = null
        }
    }
}
