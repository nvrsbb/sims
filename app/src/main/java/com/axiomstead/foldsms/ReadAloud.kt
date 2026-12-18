package com.axiomstead.foldsms

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

private val urlPattern = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
private val whitespacePattern = Regex("\\s+")
private val wordPattern = Regex("[A-Za-z]+")
private const val MAX_UTTERANCE_CHARS = 3_000

/** User preference for which voice Read aloud uses. Defaults to automatic Filipino/English detection. */
internal enum class ReadAloudVoiceChoice(val id: String, val label: String) {
    AUTO("auto", "Auto (Filipino / English)"),
    FILIPINO("fil", "Filipino"),
    ENGLISH("en", "English"),
    SYSTEM("system", "Phone default");

    companion object {
        fun fromId(id: String?): ReadAloudVoiceChoice = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

/** Resolved language target for one Read aloud playback. */
internal enum class SpokenLanguage { FILIPINO, ENGLISH, SYSTEM }

/** Stored Read aloud voice preference; defaults to Auto. */
internal object ReadAloudPrefs {
    private const val FILE = "read_aloud_prefs"
    private const val KEY = "voice_choice"
    fun voice(context: Context): ReadAloudVoiceChoice =
        ReadAloudVoiceChoice.fromId(context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null))
    fun setVoice(context: Context, choice: ReadAloudVoiceChoice) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, choice.id).apply()
    }
}

/** Pure description of an installed TTS voice, used so voice-selection rules are unit-testable on the JVM. */
internal data class TtsVoiceInfo(
    val name: String,
    val language: String,
    val country: String,
    val quality: Int,
    val networkRequired: Boolean,
    val installed: Boolean
)

/** Unambiguous Tagalog/Taglish words that do not collide with ordinary English words: one match signals Filipino. */
private val strongTagalogWords = setOf(
    "ako", "ikaw", "siya", "kami", "kayo", "sila", "namin", "natin", "niyo", "ninyo", "nila", "niya",
    "ito", "iyan", "iyon", "dito", "diyan", "doon", "nandito", "nandoon", "andito", "andoon", "nasa",
    "ng", "mga", "lang", "lng", "naman", "nmn", "kasi", "ksi", "pero", "pala", "yata", "daw", "raw",
    "po", "opo", "hindi", "hinde", "wala", "meron", "mayroon", "kaya", "kahit", "kapag", "kung",
    "habang", "bago", "tapos", "tsaka", "saka", "pati", "muna", "ulit", "uli", "agad", "tuloy",
    "talaga", "sobra", "grabe", "medyo", "salamat", "maraming", "pasensya", "sige", "cge", "tara",
    "bukas", "mamaya", "ngayon", "kanina", "kahapon", "bahay", "pasok", "labas", "uwi", "alis",
    "punta", "tawag", "kuya", "nanay", "tatay", "tito", "tita", "anak", "kumusta", "kamusta",
    "ingat", "pwede", "puede", "paki", "pakisabi", "pakibigay", "pakidala", "magkano", "saan",
    "kailan", "kelan", "bakit", "bkt", "ano", "anu", "sino", "paano", "pano", "ayaw", "gusto",
    "alam", "tingin", "hintay", "antay", "tulog", "kain", "ligo", "bili", "bayad", "padala",
    "tanggap", "kuha", "bigay", "dala", "tanong", "sagot", "hanap", "ayos", "galing", "bilis",
    "malapit", "malayo", "konti", "dami", "marami", "lahat", "kanto", "palengke"
)

/** Common short Tagalog words that can occasionally appear in English (e.g. "ate"); two matches signal Filipino. */
private val softTagalogWords = setOf(
    "na", "sa", "ko", "mo", "ka", "ba", "di", "din", "rin", "oo", "pag", "san", "ate", "para",
    "baba", "taas", "daan", "sabi", "kita", "iba", "isa", "dalawa", "tatlo"
)

/** Local heuristic for whether a message is Tagalog or Taglish, so Auto can pick a Filipino TTS voice. */
internal fun looksTagalog(text: String): Boolean {
    var soft = 0
    for (match in wordPattern.findAll(text)) {
        val word = match.value.lowercase(Locale.ROOT)
        if (word in strongTagalogWords) return true
        if (word in softTagalogWords) {
            soft++
            if (soft >= 2) return true
        }
    }
    return false
}

/** Resolves which spoken language to request for the chosen preference and message text. */
internal fun targetLanguage(choice: ReadAloudVoiceChoice, sampleText: String): SpokenLanguage = when (choice) {
    ReadAloudVoiceChoice.FILIPINO -> SpokenLanguage.FILIPINO
    ReadAloudVoiceChoice.ENGLISH -> SpokenLanguage.ENGLISH
    ReadAloudVoiceChoice.SYSTEM -> SpokenLanguage.SYSTEM
    ReadAloudVoiceChoice.AUTO -> if (looksTagalog(sampleText)) SpokenLanguage.FILIPINO else SpokenLanguage.ENGLISH
}

/** True when at least one local, installed Filipino/Tagalog voice is available on the active TTS engine. */
internal fun hasFilipinoVoice(voices: List<TtsVoiceInfo>): Boolean =
    pickBestVoice(voices, SpokenLanguage.FILIPINO) != null

/**
 * Picks the highest-quality local, installed voice for [target], or null when none matches (or SYSTEM is requested).
 * Only local installed voices are picked so offline playback never stalls waiting on a network voice.
 */
internal fun pickBestVoice(voices: List<TtsVoiceInfo>, target: SpokenLanguage): String? {
    if (target == SpokenLanguage.SYSTEM) return null
    val local = voices.filter { !it.networkRequired && it.installed }
    return when (target) {
        SpokenLanguage.FILIPINO -> local
            .filter { it.language.lowercase(Locale.ROOT) in setOf("fil", "tl") }
            .sortedWith(
                compareByDescending<TtsVoiceInfo> { it.country.equals("PH", ignoreCase = true) }
                    .thenByDescending { it.language.equals("fil", ignoreCase = true) }
                    .thenByDescending { it.quality }
                    .thenBy { it.name }
            )
            .firstOrNull()?.name
        SpokenLanguage.ENGLISH -> local
            .filter { it.language.equals("en", ignoreCase = true) }
            .sortedWith(
                compareByDescending<TtsVoiceInfo> {
                    when (it.country.uppercase(Locale.ROOT)) {
                        "PH" -> 3
                        "US" -> 2
                        "GB" -> 1
                        else -> 0
                    }
                }.thenByDescending { it.quality }.thenBy { it.name }
            )
            .firstOrNull()?.name
        SpokenLanguage.SYSTEM -> null
    }
}

/** Intent to open Android's Text-to-speech settings so the user can choose Google TTS and install Filipino voices. */
internal fun ttsSettingsIntent(): Intent = Intent("com.android.settings.TTS_SETTINGS")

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
 * Picks the latest speakable message in a conversation. Reading only the latest avoids reciting old alerts in
 * one-sided business, carrier, or delivery threads while keeping personal chats crisp and predictable.
 */
internal fun messagesToRead(messages: List<DeviceMessage>): List<DeviceMessage> =
    messages.lastOrNull { speakableBody(it).isNotEmpty() }?.let(::listOf) ?: emptyList()

/** Clean text of the latest speakable message in a conversation, for display in Voice mode. */
internal fun latestSpeakableText(conversation: DeviceConversation): String =
    messagesToRead(conversation.messages).firstOrNull()?.let(::speakableBody).orEmpty()

/** Builds the ordered list of spoken utterances for a conversation's latest message, or empty when nothing is readable. */
internal fun spokenUtterances(conversation: DeviceConversation): List<String> {
    val latest = messagesToRead(conversation.messages).firstOrNull() ?: return emptyList()
    val intro = when {
        latest.outgoing -> "You said."
        !conversation.contactName.isNullOrBlank() -> "From ${conversation.contactName.trim()}."
        conversation.address.any { it.isLetter() } -> "From ${conversation.address.trim()}."
        else -> ""
    }
    return buildList {
        if (intro.isNotEmpty()) add(intro)
        addAll(splitForSpeech(speakableBody(latest)))
    }
}

/** Resolves the spoken language for a conversation from its latest message text (ignoring contact names). */
internal fun conversationLanguage(choice: ReadAloudVoiceChoice, conversation: DeviceConversation): SpokenLanguage =
    targetLanguage(choice, latestSpeakableText(conversation))

/**
 * Conversations to read in Inbox Voice mode: keeps readable threads in their inbox order, preferring unread threads
 * whenever any exist and falling back to the top [maxFallback] threads otherwise.
 */
internal fun voiceModeQueue(conversations: List<DeviceConversation>, maxFallback: Int = 10): List<DeviceConversation> {
    val readable = conversations.filter { spokenUtterances(it).isNotEmpty() }
    val unread = readable.filter { it.unreadCount > 0 }
    return if (unread.isNotEmpty()) unread else readable.take(maxFallback)
}

internal interface ReadAloudListener {
    fun onDone()
    fun onError(message: String)
}

internal interface ReadAloudPlatform {
    fun speak(utterances: List<String>, listener: ReadAloudListener, language: SpokenLanguage = SpokenLanguage.SYSTEM)
    fun stop()
    fun shutdown()
    /** Reports whether the active TTS engine has an installed local Filipino voice, or null if unknown. */
    fun checkFilipinoVoice(onResult: (Boolean) -> Unit) {}
    /** Rebinds the TTS engine on the next use (for example after the user changes TTS engine in Android settings). */
    fun resetEngine() { shutdown() }
}

private fun Voice.toInfo(): TtsVoiceInfo = TtsVoiceInfo(
    name = name,
    language = locale?.language.orEmpty(),
    country = locale?.country.orEmpty(),
    quality = quality,
    networkRequired = isNetworkConnectionRequired,
    installed = features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
)

/**
 * Local on-device Text-to-Speech backed by Android's [TextToSpeech]. Lazily initializes on first use (zero cost when
 * unused, no extra permissions), picks the best local Filipino or English voice when installed, falls back gracefully
 * to the phone default if a language pack is missing, and never logs spoken message text.
 */
internal class AndroidReadAloudPlatform(private val context: Context) : ReadAloudPlatform {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var ready = false
    private var failed = false
    private var sessionId = 0
    private var pending: Triple<List<String>, SpokenLanguage, ReadAloudListener>? = null
    private var pendingChecks = mutableListOf<(Boolean) -> Unit>()
    private var activeLastId: String? = null
    private var activeListener: ReadAloudListener? = null

    private fun ensureEngine() {
        if (engine != null || failed) return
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
                        val hasFil = hasFilipinoVoice(installedVoices(current))
                        val checks = pendingChecks.toList(); pendingChecks.clear()
                        checks.forEach { it(hasFil) }
                        val waiting = pending
                        pending = null
                        if (waiting != null) enqueue(waiting.first, waiting.second, waiting.third, sessionId)
                    } else {
                        failed = true
                        val checks = pendingChecks.toList(); pendingChecks.clear()
                        checks.forEach { it(false) }
                        val waiting = pending
                        pending = null
                        waiting?.third?.onError("Read aloud is not available on this device.")
                    }
                }
            }
        } catch (_: Exception) {
            failed = true
            val checks = pendingChecks.toList(); pendingChecks.clear()
            checks.forEach { it(false) }
            val waiting = pending
            pending = null
            waiting?.third?.onError("Read aloud is not available on this device.")
            return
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

    private fun installedVoices(tts: TextToSpeech): List<TtsVoiceInfo> =
        try { tts.voices?.map { it.toInfo() }.orEmpty() } catch (_: Exception) { emptyList() }

    private fun applyLanguage(tts: TextToSpeech, language: SpokenLanguage) {
        if (language == SpokenLanguage.SYSTEM) {
            try { tts.defaultVoice?.let { tts.voice = it } ?: tts.setLanguage(Locale.getDefault()) } catch (_: Exception) {}
            return
        }
        val voices = try { tts.voices.orEmpty() } catch (_: Exception) { emptySet() }
        val chosenName = pickBestVoice(voices.map { it.toInfo() }, language)
        val chosenVoice = chosenName?.let { name -> voices.firstOrNull { it.name == name } }
        if (chosenVoice != null) {
            try { tts.voice = chosenVoice; return } catch (_: Exception) {}
        }
        val locales = when (language) {
            SpokenLanguage.FILIPINO -> listOf(Locale("fil", "PH"), Locale("tl", "PH"))
            SpokenLanguage.ENGLISH -> listOf(Locale("en", "PH"), Locale.US, Locale.ENGLISH)
            SpokenLanguage.SYSTEM -> emptyList()
        }
        for (locale in locales) {
            val res = try { tts.setLanguage(locale) } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
            if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) return
        }
        // Requested pack is not installed on this engine: fall back cleanly to the phone's default voice.
        try { tts.defaultVoice?.let { tts.voice = it } ?: tts.setLanguage(Locale.getDefault()) } catch (_: Exception) {}
    }

    override fun speak(utterances: List<String>, listener: ReadAloudListener, language: SpokenLanguage) {
        main.post {
            val clean = utterances.map { it.trim() }.filter { it.isNotEmpty() }
            if (clean.isEmpty()) { listener.onDone(); return@post }
            if (failed) { listener.onError("Read aloud is not available on this device."); return@post }
            sessionId++
            activeLastId = null
            activeListener = null
            if (ready && engine != null) {
                enqueue(clean, language, listener, sessionId)
                return@post
            }
            pending = Triple(clean, language, listener)
            ensureEngine()
        }
    }

    override fun checkFilipinoVoice(onResult: (Boolean) -> Unit) {
        main.post {
            if (failed) { onResult(false); return@post }
            val current = engine
            if (ready && current != null) {
                onResult(hasFilipinoVoice(installedVoices(current)))
                return@post
            }
            pendingChecks += onResult
            ensureEngine()
        }
    }

    private fun enqueue(utterances: List<String>, language: SpokenLanguage, listener: ReadAloudListener, id: Int) {
        val tts = engine ?: return
        applyLanguage(tts, language)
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
            pendingChecks.clear()
            activeLastId = null
            activeListener = null
            ready = false
            failed = false
            try { engine?.stop(); engine?.shutdown() } catch (_: Exception) {}
            engine = null
        }
    }
}
