package com.axiomstead.foldsms

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Thumb-friendly Inbox Voice Mode rendered directly inside the Activity's edge-to-edge Scaffold bounds (avoiding Android 15
 * Dialog bottom-inset clipping). Walks through unread (or latest) conversations reading only the newest message aloud one
 * after another automatically, with big bottom controls to Repeat, Stop/Listen, Next, or Reply by voice.
 * Dictated replies are never auto-sent: you can Read back, edit, and confirm Send using the same draft and journal rules.
 */
@Composable
internal fun VoiceModeSheet(
    queue: List<DeviceConversation>,
    state: DeviceMessagesState,
    metadata: Map<String, DeviceConversationMetadata>,
    readAloud: ReadAloudPlatform,
    canManage: Boolean,
    onMarkRead: (DeviceConversation) -> Unit,
    onOpenConversation: (String) -> Unit,
    onDismiss: () -> Unit,
    now: () -> Instant = { Instant.now() },
    zone: ZoneId = ZoneId.systemDefault(),
    autoAdvanceDelayMs: Long = 1_200L
) {
    if (queue.isEmpty()) { LaunchedEffect(Unit) { onDismiss() }; return }
    val context = LocalContext.current
    val services = state.services
    val scope = rememberCoroutineScope()
    val voice = services.voice ?: remember(context) { AndroidVoicePlatform(context.applicationContext) }

    var index by rememberSaveable { mutableIntStateOf(0) }
    var autoAdvance by rememberSaveable { mutableStateOf(true) }
    val safeIndex = index.coerceIn(0, queue.lastIndex)
    val queued = queue[safeIndex]
    val current = state.conversations.firstOrNull { it.key == queued.key } ?: queued
    val hasNext = safeIndex < queue.lastIndex

    var reading by remember { mutableStateOf(false) }
    var readingBack by remember { mutableStateOf(false) }
    var waitingNext by remember { mutableStateOf(false) }
    var advanceJob by remember { mutableStateOf<Job?>(null) }
    var readGen by remember { mutableIntStateOf(0) }
    var replying by remember(current.key) { mutableStateOf(false) }
    var statusNote by remember(current.key) { mutableStateOf<String?>(null) }
    var error by remember(current.key) { mutableStateOf<String?>(null) }
    val markedKeys = remember { mutableStateListOf<String>() }

    val draft by remember(services) { services.drafts.changes }.collectAsState(initial = services.drafts.read())
    val attempts by remember(services) { services.journal.observeRecent() }.collectAsState(initial = emptyList())
    var field by remember(current.address) {
        mutableStateOf(composerText(current.address, draft).let { TextFieldValue(it, TextRange(it.length)) })
    }
    var ownRevision by remember(current.address) { mutableLongStateOf(draft.revision) }
    LaunchedEffect(draft.revision) {
        if (draft.revision > ownRevision) {
            ownRevision = draft.revision
            val shown = composerText(current.address, draft)
            if (shown != field.text) field = TextFieldValue(shown, TextRange(shown.length))
        }
    }
    var busy by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<SmsConfirmation?>(null) }

    var voiceSession by remember(current.key) { mutableStateOf<VoiceSession?>(null) }
    var voiceGen by remember(current.key) { mutableIntStateOf(0) }
    var voicePrefix by remember(current.key) { mutableStateOf("") }
    var voiceSuffix by remember(current.key) { mutableStateOf("") }
    var voiceLastPartial by remember(current.key) { mutableStateOf("") }
    var voiceStopping by remember(current.key) { mutableStateOf(false) }
    val listening = voiceSession != null

    val replyStatus = replyState(current.address, draft, state.access.canSend, state.subscriptions)
    val sim = preferredSubscription(current, draft, state.subscriptions)
    val currentAttempt = attempts.firstOrNull { it.attempt.draftRevision == draft.revision && it.attempt.stage != "REJECTED" }

    fun markCurrentReadIfNeeded() {
        if (canManage && current.unreadCount > 0 && current.key !in markedKeys) {
            markedKeys += current.key
            onMarkRead(current)
        }
    }

    fun cancelAutoAdvance() {
        advanceJob?.cancel()
        advanceJob = null
        waitingNext = false
    }

    fun stopReading() {
        cancelAutoAdvance()
        readGen++
        reading = false
        readingBack = false
        readAloud.stop()
    }

    fun cancelVoice() {
        voiceGen++
        voiceSession?.cancel()
        voiceSession = null
        voiceStopping = false
    }

    fun readCurrentMessage() {
        cancelAutoAdvance()
        cancelVoice()
        val utterances = spokenUtterances(current)
        if (utterances.isEmpty()) return
        val language = conversationLanguage(ReadAloudPrefs.voice(context), current)
        error = null
        statusNote = null
        val gen = ++readGen
        reading = true
        readingBack = false
        var finished = false
        readAloud.speak(utterances, object : ReadAloudListener {
            override fun onDone() {
                if (gen != readGen) return
                finished = true
                reading = false
                markCurrentReadIfNeeded()
                if (autoAdvance && hasNext && !replying) {
                    waitingNext = true
                    advanceJob?.cancel()
                    advanceJob = scope.launch {
                        if (autoAdvanceDelayMs > 0L) delay(autoAdvanceDelayMs)
                        waitingNext = false
                        advanceJob = null
                        if (autoAdvance && !replying && !reading && voiceSession == null && safeIndex < queue.lastIndex) {
                            index = safeIndex + 1
                        }
                    }
                } else if (!hasNext) {
                    statusNote = "All done · read ${queue.size} ${if (queue.size == 1) "message" else "messages"}."
                }
            }
            override fun onError(message: String) {
                if (gen != readGen) return
                finished = true
                reading = false
                error = message
            }
        }, language = language)
        if (finished && gen == readGen) reading = false
    }

    fun readBackReply() {
        cancelAutoAdvance()
        cancelVoice()
        val body = cleanForSpeech(field.text)
        if (body.isEmpty()) return
        val language = targetLanguage(ReadAloudPrefs.voice(context), body)
        error = null
        val gen = ++readGen
        reading = true
        readingBack = true
        var finished = false
        readAloud.speak(listOf("Your reply.") + splitForSpeech(body), object : ReadAloudListener {
            override fun onDone() {
                if (gen != readGen) return
                finished = true
                reading = false
                readingBack = false
            }
            override fun onError(message: String) {
                if (gen != readGen) return
                finished = true
                reading = false
                readingBack = false
                error = message
            }
        }, language = language)
        if (finished && gen == readGen) { reading = false; readingBack = false }
    }

    fun applySpoken(spoken: String, finalize: Boolean) {
        val merged = mergeSpokenText(voicePrefix, voiceSuffix, spoken)
        val result = if (finalize && TypingPrefs.tidy(context)) tidyPunctuation(merged.text, merged.cursor, merged.cursor)
            else Tidied(merged.text, merged.cursor, merged.cursor)
        field = TextFieldValue(result.text, TextRange(result.start, result.end))
        services.drafts.edit(address = current.address, body = result.text, subscriptionId = sim?.id)
        ownRevision = services.drafts.read().revision
    }

    fun startDictation() {
        stopReading()
        if (!voice.isAvailable()) { error = "Voice input is not available on this device."; return }
        error = null
        val selStart = field.selection.min.coerceIn(0, field.text.length)
        val selEnd = field.selection.max.coerceIn(selStart, field.text.length)
        voicePrefix = field.text.substring(0, selStart)
        voiceSuffix = field.text.substring(selEnd)
        voiceLastPartial = ""
        voiceStopping = false
        val gen = ++voiceGen
        var finished = false
        val started = voice.start(object : VoiceListener {
            override fun onPartial(text: String) {
                if (gen != voiceGen || text.isBlank()) return
                voiceLastPartial = text
                applySpoken(text, finalize = false)
            }
            override fun onFinal(text: String) {
                if (gen != voiceGen) return
                finished = true
                voiceSession = null
                voiceStopping = false
                val committed = text.ifBlank { voiceLastPartial }
                if (committed.isNotBlank()) applySpoken(committed, finalize = true)
            }
            override fun onError(message: String, noSpeech: Boolean) {
                if (gen != voiceGen) return
                finished = true
                voiceSession = null
                val wasStopping = voiceStopping
                voiceStopping = false
                if (voiceLastPartial.isNotBlank()) {
                    applySpoken(voiceLastPartial, finalize = true)
                    if (!noSpeech && !wasStopping) error = message
                } else if (!wasStopping) {
                    error = message
                }
            }
        })
        if (started == null) {
            voiceSession = null
            error = "Could not start voice input."
        } else if (!finished && gen == voiceGen) {
            voiceSession = started
        } else if (gen != voiceGen) {
            started.cancel()
        }
    }

    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startDictation() else error = "Allow microphone access to dictate messages."
    }

    fun beginVoiceInput() {
        stopReading()
        if (!voice.isAvailable()) { error = "Voice input is not available on this device."; return }
        if (voice.hasPermission()) startDictation() else askMic.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun closeAll() {
        cancelAutoAdvance()
        cancelVoice()
        stopReading()
        onDismiss()
    }

    fun duplicateRiskFor(send: SmsConfirmation) = attempts.any {
        it.attempt.recipient == send.recipient && it.attempt.bodyDigest == smsBodyDigest(send.draft.body) &&
            it.attempt.stage in setOf("SUBMITTED", "PARTIAL")
    }

    BackHandler { closeAll() }

    // Automatically read each message when Voice Mode opens and when advancing to the next thread.
    LaunchedEffect(safeIndex) { readCurrentMessage() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { cancelAutoAdvance(); cancelVoice(); stopReading() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); cancelAutoAdvance(); cancelVoice(); stopReading() }
    }

    confirmation?.let { send ->
        val duplicateRisk = duplicateRiskFor(send)
        AlertDialog(
            onDismissRequest = { if (!busy) confirmation = null },
            title = { Text("Send real SMS?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("To: ${send.recipient}")
                    Text(state.subscriptions.firstOrNull { it.id == send.draft.subscriptionId }?.let { "SIM ${it.slot + 1} · ${it.label}" } ?: "Selected SIM is no longer active")
                    Text("${send.parts.size} SMS part(s). Carrier charges may apply. Submission cannot be cancelled.")
                    if (duplicateRisk) Text("A matching earlier attempt is unconfirmed or partially sent. Check Google Messages first; sending again can duplicate messages and charges.", color = MaterialTheme.colorScheme.error)
                    Text(send.draft.body)
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, modifier = Modifier.testTag("voice-mode-confirm-send"), onClick = {
                    busy = true; confirmation = null; error = null
                    scope.launch {
                        try {
                            services.controller.submit(send)
                            replying = false
                            statusNote = "Reply sent."
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { error = failure.message ?: "Submission could not be confirmed. Check Google Messages." }
                        finally { busy = false }
                    }
                }) { Text("Send ${send.parts.size} part(s)") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmation = null }) { Text("Cancel") } }
        )
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().imePadding()
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp)
        ) {
            // Top bar
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Voice mode · ${safeIndex + 1} of ${queue.size}",
                    Modifier.weight(1f).semantics { heading() }.testTag("voice-mode-header"),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                TextButton(
                    onClick = { cancelAutoAdvance(); cancelVoice(); stopReading(); onOpenConversation(current.key) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("voice-mode-open")
                ) { Text("Open") }
                TextButton(
                    onClick = { closeAll() },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("voice-mode-close")
                ) { Text("Close") }
            }

            // Scrollable middle: sender, auto-next toggle, live status, message text, and optional inline reply editor
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ConversationAvatar(current.title, current.key.hashCode(), 44.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            current.title,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("voice-mode-sender")
                        )
                        val subtitle = listOf(
                            effectiveCategory(current, metadata[current.key]),
                            formatConversationTime(current.last.date, now(), zone, Locale.getDefault())
                        ).joinToString(" · ")
                        Text(subtitle, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (queue.size > 1 && !replying) FilterChip(
                        selected = autoAdvance,
                        onClick = {
                            autoAdvance = !autoAdvance
                            if (!autoAdvance) cancelAutoAdvance()
                        },
                        label = { Text("Auto-next") },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("voice-mode-auto-next")
                    )
                }
                Spacer(Modifier.height(12.dp))
                val liveStatus = when {
                    listening && voiceStopping -> "Finishing voice input…"
                    listening -> "Listening… speak your reply."
                    readingBack -> "Reading your reply back…"
                    reading -> "Reading aloud…"
                    waitingNext -> "Next message…"
                    statusNote != null -> statusNote
                    replying -> "Edit or tap Read back, then Send."
                    else -> "Tap Repeat, Reply, or ${if (hasNext) "Next" else "Done"}."
                }
                if (liveStatus != null) Text(
                    liveStatus,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (reading || listening || waitingNext) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 10.dp).testTag("voice-mode-status")
                )
                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        latestSpeakableText(current),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(16.dp).testTag("voice-mode-message")
                    )
                }

                if (replying) {
                    Spacer(Modifier.height(14.dp))
                    if (state.subscriptions.size > 1) Row(
                        Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        state.subscriptions.forEach { option ->
                            FilterChip(
                                selected = option.id == sim?.id,
                                modifier = Modifier.testTag("voice-mode-sim-${option.id}"),
                                onClick = { services.drafts.edit(address = current.address, subscriptionId = option.id) },
                                label = { Text("SIM ${option.slot + 1} · ${option.label}") }
                            )
                        }
                    }
                    TextField(
                        value = field,
                        onValueChange = { typed ->
                            if (voiceSession != null) cancelVoice()
                            val before = field.text
                            val result = if (TypingPrefs.tidy(context)) tidyWhileTyping(before, typed.text, typed.selection.start, typed.selection.end)
                                else Tidied(typed.text, typed.selection.start, typed.selection.end)
                            field = if (result.text == typed.text) typed else TextFieldValue(result.text, TextRange(result.start, result.end))
                            services.drafts.edit(address = current.address, body = result.text, subscriptionId = sim?.id)
                            ownRevision = services.drafts.read().revision
                        },
                        placeholder = { Text("Speak or type your reply") },
                        modifier = Modifier.fillMaxWidth().testTag("voice-mode-reply-box"),
                        minLines = 2, maxLines = 6, shape = RoundedCornerShape(18.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent
                        )
                    )
                    currentAttempt?.let { op ->
                        Text(smsAttemptLabel(op), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                    }
                }

                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp).testTag("voice-mode-error"))
                }
            }

            // Bottom thumb-reachable controls (well clear of the system navigation bar)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(10.dp))
            if (replying) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            if (listening) {
                                if (voiceStopping) cancelVoice() else { voiceStopping = true; voiceSession?.stop() }
                            } else beginVoiceInput()
                        },
                        enabled = !busy && currentAttempt == null,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp).testTag("voice-mode-mic")
                    ) {
                        Icon(
                            painter = painterResource(if (listening) R.drawable.ic_stop else R.drawable.ic_mic),
                            contentDescription = null,
                            tint = if (listening) MaterialTheme.colorScheme.error else LocalContentColor.current
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (listening) "Stop" else "Speak", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { if (readingBack) stopReading() else readBackReply() },
                        enabled = field.text.isNotBlank() && !busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp).testTag("voice-mode-read-back")
                    ) { Text(if (readingBack) "Stop" else "Read back", maxLines = 1) }
                    TextButton(
                        onClick = { cancelAutoAdvance(); cancelVoice(); stopReading(); replying = false; error = null },
                        modifier = Modifier.heightIn(min = 52.dp).testTag("voice-mode-reply-cancel")
                    ) { Text("Back") }
                }
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        if (voiceSession != null) cancelVoice()
                        stopReading()
                        busy = true; error = null
                        scope.launch {
                            try {
                                if (TypingPrefs.tidy(context)) tidyPunctuation(services.drafts.read().body).text.let { tidy -> services.drafts.edit(body = tidy) }
                                val send = services.controller.confirm(services.drafts.read())
                                if (needsSendReview(current.messages.isNotEmpty(), send.parts.size, duplicateRiskFor(send))) confirmation = send
                                else {
                                    services.controller.submit(send)
                                    replying = false
                                    statusNote = "Reply sent."
                                }
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { error = failure.message ?: "Could not send the message." }
                            finally { busy = false }
                        }
                    },
                    enabled = !busy && currentAttempt == null && draft.body.isNotBlank() && sim != null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("voice-mode-send")
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Send reply")
                }
            } else {
                val activePlayback = reading || waitingNext
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { readCurrentMessage() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp).testTag("voice-mode-repeat")
                    ) { Text("Repeat", maxLines = 1) }
                    OutlinedButton(
                        onClick = { if (activePlayback) stopReading() else readCurrentMessage() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp).testTag("voice-mode-play-stop")
                    ) { Text(if (activePlayback) "Stop" else "Listen", maxLines = 1) }
                    Button(
                        onClick = {
                            cancelAutoAdvance(); cancelVoice(); stopReading(); markCurrentReadIfNeeded()
                            if (hasNext) index = safeIndex + 1 else closeAll()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp).testTag("voice-mode-next")
                    ) { Text(if (hasNext) "Next" else "Done", maxLines = 1) }
                }
                if (replyStatus is ReplyState.Ready) {
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            cancelAutoAdvance()
                            markCurrentReadIfNeeded()
                            replying = true
                            beginVoiceInput()
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("voice-mode-reply")
                    ) {
                        Icon(painter = painterResource(R.drawable.ic_mic), contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Reply by voice")
                    }
                } else if (replyStatus is ReplyState.OtherDraftWaiting) {
                    Text(
                        if (replyStatus.address.isBlank()) "An unsent SMS draft is waiting. Open that conversation to send or discard it."
                        else "An unsent SMS to ${replyStatus.address} is waiting. Send or discard it before replying here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp).testTag("voice-mode-other-draft")
                    )
                }
            }
        }
    }
}
