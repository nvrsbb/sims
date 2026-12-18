package com.axiomstead.foldsms

import android.content.Context
import android.content.Intent
import android.provider.Telephony
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Fake TTS and voice platforms only: tests never play audio, open the mic, or send real SMS. */
@org.junit.runner.RunWith(RetryRunner::class)
class ReadAloudUiTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefix = "read-aloud-${UUID.randomUUID()}"
    private val consentPrefs = context.getSharedPreferences("$prefix-consent", Context.MODE_PRIVATE)
    private val smsDraftPrefs = context.getSharedPreferences("$prefix-sms", Context.MODE_PRIVATE)
    private val samplePrefs = context.getSharedPreferences("$prefix-sample", Context.MODE_PRIVATE)
    private val consent = SmsConsentStore(consentPrefs)
    private val sms = FakeSmsPlatform(consent)
    private val mms = FakeMmsPlatform(consent)
    private val smsDatabase = Room.inMemoryDatabaseBuilder(context, SmsSendDatabase::class.java).build()
    private val metaDatabase = Room.inMemoryDatabaseBuilder(context, ConversationMetadataDatabase::class.java).build()
    private val drafts = SmsDraftStore(smsDraftPrefs)
    private val now = System.currentTimeMillis()
    private val launched = mutableListOf<Intent>()

    @After fun clean() {
        ReadAloudPrefs.setVoice(context, ReadAloudVoiceChoice.AUTO)
        smsDatabase.close(); metaDatabase.close()
        listOf(consentPrefs, smsDraftPrefs, samplePrefs).forEach { it.edit().clear().commit() }
    }

    private class FakeReadAloud(var filipinoAvailable: Boolean = true) : ReadAloudPlatform {
        val spoken = mutableListOf<List<String>>()
        val languages = mutableListOf<SpokenLanguage>()
        var listener: ReadAloudListener? = null
        var stopCount = 0
        var shutdownCount = 0
        override fun speak(utterances: List<String>, listener: ReadAloudListener, language: SpokenLanguage) {
            spoken += utterances
            languages += language
            this.listener = listener
        }
        override fun stop() { stopCount++ }
        override fun shutdown() { shutdownCount++ }
        override fun checkFilipinoVoice(onResult: (Boolean) -> Unit) { onResult(filipinoAvailable) }
    }

    private class FakeVoice : VoicePlatform {
        var listener: VoiceListener? = null
        var started = 0
        var stopped = 0
        var cancelled = 0
        override fun isAvailable() = true
        override fun hasPermission() = true
        override fun start(listener: VoiceListener): VoiceSession {
            started++
            this.listener = listener
            return object : VoiceSession {
                override fun stop() { stopped++ }
                override fun cancel() { cancelled++ }
            }
        }
    }

    private fun openInbox(readAloud: FakeReadAloud, voice: FakeVoice = FakeVoice(), actions: FakeActions? = null, rows: List<DeviceSms>? = null) {
        ReadAloudPrefs.setVoice(context, ReadAloudVoiceChoice.AUTO)
        consent.setEnabled(true)
        if (actions != null) sms.gate = sms.gate.copy(isDefaultApp = true)
        sms.rows = rows ?: listOf(
            DeviceSms(1, 10, "09175550199", "I'm downstairs", now - 60_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true),
            DeviceSms(2, 10, "09175550199", "Unit 10 right?", now - 30_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true),
            DeviceSms(3, 20, "09185550123", "Nasa lobby na po ako", now - 20_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true)
        )
        val contacts = FakeContactsList(true, listOf(ContactEntry("Ana Cruz", "0917 555 0199", 11, "lk-11")))
        val services = SmsServices(sms, consent, drafts, smsDatabase.sends(), mms, actions = actions, contacts = contacts, voice = voice, readAloud = readAloud)
        compose.setContent {
            MaterialTheme {
                FoldSmsApp(ThemeStore(samplePrefs), smsServices = services, deviceMetadataStore = DeviceMetadataStore(metaDatabase.deviceMetadata()), wide = false,
                    intentLauncher = { launched += it })
            }
        }
        compose.waitUntil(UI_WAIT_MS) { compose.onAllNodesWithTag("device-inbox-list").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openThread(readAloud: FakeReadAloud, voice: FakeVoice = FakeVoice(), threadId: Long = 10) {
        openInbox(readAloud, voice)
        compose.onNodeWithTag("device-thread-thread-$threadId").performClick()
        compose.waitUntil(UI_WAIT_MS) { compose.onAllNodesWithTag("device-conversation-actions").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun triggerMenuReadAloud() {
        compose.onNodeWithTag("device-conversation-actions").performClick()
        compose.onNodeWithText("Read latest aloud").performClick()
    }

    @Test fun conversationMenuReadsLatestMessageOnlyAndClearsWhenDoneOrStopped() {
        val tts = FakeReadAloud()
        openThread(tts)
        compose.onNodeWithTag("conversation-read-aloud").assertDoesNotExist() // moved out of top bar
        triggerMenuReadAloud()
        compose.onNodeWithTag("conversation-reading").assertExists()
        compose.runOnIdle {
            assertEquals(listOf(listOf("From Ana Cruz.", "Unit 10 right?")), tts.spoken)
            assertEquals(listOf(SpokenLanguage.ENGLISH), tts.languages)
            tts.listener!!.onDone()
        }
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()

        triggerMenuReadAloud()
        compose.onNodeWithTag("conversation-reading-stop").performClick()
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.runOnIdle { assertTrue(tts.stopCount >= 1) }
    }

    @Test fun autoVoiceDetectsTagalogConversationAndSettingsCanOverrideIt() {
        val tts = FakeReadAloud(filipinoAvailable = false)
        openThread(tts, threadId = 20)
        triggerMenuReadAloud()
        compose.runOnIdle {
            assertEquals(listOf(SpokenLanguage.FILIPINO), tts.languages)
            tts.listener!!.onDone()
        }
        compose.onNodeWithTag("device-conversation-back").performClick()
        compose.onNodeWithTag("device-inbox-actions").performClick()
        compose.onNodeWithText("Settings").performClick()
        compose.onNodeWithTag("settings-voice-status").performScrollTo().assertTextContains("No Filipino voice found", substring = true)
        compose.onNodeWithTag("settings-voice-fil").performScrollTo().performClick()
        compose.onNodeWithTag("settings-tts").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("com.android.settings.TTS_SETTINGS", launched.last().action) }
        compose.onNodeWithTag("settings-done").performClick()

        // Even an English thread now uses Filipino when explicitly chosen in Settings.
        compose.onNodeWithTag("device-thread-thread-10").performClick()
        triggerMenuReadAloud()
        compose.runOnIdle { assertEquals(SpokenLanguage.FILIPINO, tts.languages.last()) }
    }

    @Test fun startingVoiceDictationOrLeavingConversationStopsReadAloud() {
        val tts = FakeReadAloud()
        val voice = FakeVoice()
        openThread(tts, voice)
        triggerMenuReadAloud()
        compose.onNodeWithTag("conversation-reading").assertExists()
        compose.onNodeWithTag("reply-voice").performClick()
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.onNodeWithTag("reply-listening").assertExists()
        compose.runOnIdle { assertEquals(1, voice.started); assertTrue(tts.stopCount >= 1) }

        val stopsBeforeBack = tts.stopCount
        triggerMenuReadAloud()
        compose.onNodeWithTag("device-conversation-back").performClick()
        compose.runOnIdle { assertTrue(tts.stopCount > stopsBeforeBack) }
    }

    @Test fun readAloudFailureShowsDismissibleError() {
        val tts = FakeReadAloud()
        openThread(tts)
        triggerMenuReadAloud()
        compose.runOnIdle { tts.listener!!.onError("Read aloud is not available on this device.") }
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.onNodeWithTag("conversation-read-error").assertTextContains("not available", substring = true)
        compose.onNodeWithText("Dismiss").performClick()
        compose.onNodeWithTag("conversation-read-error").assertDoesNotExist()
    }

    @Test fun inboxListenButtonWalksUnreadQueueReadsLatestOnlyAndMarksRead() {
        val tts = FakeReadAloud()
        val actions = FakeActions(true)
        openInbox(
            readAloud = tts,
            actions = actions,
            rows = listOf(
                DeviceSms(1, 10, "09185550123", "Nasa gate na po", now - 10_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false),
                DeviceSms(2, 20, "Smart", "Old promo from yesterday", now - 50_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false),
                DeviceSms(3, 20, "Smart", "Your balance is 100", now - 20_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false),
                DeviceSms(4, 30, "09175550199", "Already read message", now - 30_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true)
            )
        )
        compose.onNodeWithTag("device-voice-mode").performClick()
        compose.onNodeWithTag("voice-mode-header").assertTextEquals("Voice mode · 1 of 2")
        compose.onNodeWithTag("voice-mode-message").assertTextEquals("Nasa gate na po")
        compose.runOnIdle {
            assertEquals(listOf("Nasa gate na po"), tts.spoken.last())
            assertEquals(SpokenLanguage.FILIPINO, tts.languages.last())
        }
        compose.onNodeWithTag("voice-mode-reply").assertExists()

        // Advance to the one-sided Business thread: marks thread 10 read, reads ONLY the latest Smart alert, hides Reply.
        compose.onNodeWithTag("voice-mode-next").performClick()
        compose.onNodeWithTag("voice-mode-header").assertTextEquals("Voice mode · 2 of 2")
        compose.onNodeWithTag("voice-mode-message").assertTextEquals("Your balance is 100")
        compose.onNodeWithTag("voice-mode-reply").assertDoesNotExist()
        compose.runOnIdle {
            assertTrue(10L in actions.read)
            assertEquals(listOf("From Smart.", "Your balance is 100"), tts.spoken.last())
            assertEquals(SpokenLanguage.ENGLISH, tts.languages.last())
        }

        // Done on the last item marks thread 20 read and closes Voice Mode.
        compose.onNodeWithTag("voice-mode-next").performClick()
        compose.onNodeWithTag("voice-mode-header").assertDoesNotExist()
        compose.runOnIdle { assertTrue(20L in actions.read) }
    }

    @Test fun voiceModeReplyDictatesReadsBackAndSendsOnceWhenConfirmed() {
        val tts = FakeReadAloud()
        val voice = FakeVoice()
        openInbox(
            readAloud = tts,
            voice = voice,
            rows = listOf(DeviceSms(1, 10, "09175550199", "Are you downstairs?", now - 10_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false))
        )
        compose.onNodeWithTag("device-voice-mode").performClick()
        compose.onNodeWithTag("voice-mode-reply").performClick()
        compose.runOnIdle {
            assertEquals(1, voice.started)
            assertTrue(tts.stopCount >= 1)
            voice.listener!!.onFinal("on my way na po")
        }
        compose.onNodeWithTag("voice-mode-reply-box").assertTextContains("On my way na po")
        compose.runOnIdle { assertTrue(sms.requests.isEmpty()) } // never auto-sends

        compose.onNodeWithTag("voice-mode-read-back").performClick()
        compose.runOnIdle {
            assertEquals(listOf("Your reply.", "On my way na po"), tts.spoken.last())
            assertEquals(SpokenLanguage.FILIPINO, tts.languages.last())
            tts.listener!!.onDone()
        }

        compose.waitUntil(UI_WAIT_MS) { runCatching { compose.onNodeWithTag("voice-mode-send").assertIsEnabled() }.isSuccess }
        compose.onNodeWithTag("voice-mode-send").performClick()
        compose.waitUntil(UI_WAIT_MS) { sms.requests.size == 1 }
        assertEquals(listOf("On my way na po"), sms.requests.single().parts)
        compose.onNodeWithTag("voice-mode-status").assertTextEquals("Reply sent.")
    }

    @Test fun voiceModeAutoAdvancesToNextMessageAfterDoneAndMarksAllRead() {
        val tts = FakeReadAloud()
        val actions = FakeActions(true)
        openInbox(
            readAloud = tts,
            actions = actions,
            rows = listOf(
                DeviceSms(1, 10, "09185550123", "Nasa gate na po", now - 10_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false),
                DeviceSms(2, 20, "Smart", "Your balance is 100", now - 20_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false)
            )
        )
        compose.onNodeWithTag("device-voice-mode").performClick()
        compose.onNodeWithTag("voice-mode-header").assertTextEquals("Voice mode · 1 of 2")
        compose.onNodeWithTag("voice-mode-auto-next").assertIsSelected()
        compose.onNodeWithTag("voice-mode-next").assertIsDisplayed()

        // Finishing message 1 automatically marks it read, pauses briefly, then starts reading message 2.
        compose.runOnIdle { tts.listener!!.onDone() }
        compose.waitUntil(UI_WAIT_MS) {
            runCatching { compose.onNodeWithTag("voice-mode-header").assertTextEquals("Voice mode · 2 of 2") }.isSuccess
        }
        compose.onNodeWithTag("voice-mode-message").assertTextEquals("Your balance is 100")
        compose.runOnIdle {
            assertTrue(10L in actions.read)
            assertEquals(listOf("From Smart.", "Your balance is 100"), tts.spoken.last())
            assertEquals(SpokenLanguage.ENGLISH, tts.languages.last())
            tts.listener!!.onDone()
        }
        compose.waitUntil(UI_WAIT_MS) { 20L in actions.read }
        compose.onNodeWithTag("voice-mode-status").assertTextEquals("All done · read 2 messages.")
    }

    @Test fun voiceModeAutoNextOffStaysOnCurrentMessage() {
        val tts = FakeReadAloud()
        val actions = FakeActions(true)
        openInbox(
            readAloud = tts,
            actions = actions,
            rows = listOf(
                DeviceSms(1, 10, "09185550123", "Nasa gate na po", now - 10_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false),
                DeviceSms(2, 20, "Smart", "Your balance is 100", now - 20_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false)
            )
        )
        compose.onNodeWithTag("device-voice-mode").performClick()
        compose.onNodeWithTag("voice-mode-auto-next").performClick()
        compose.onNodeWithTag("voice-mode-auto-next").assertIsNotSelected()

        compose.runOnIdle { tts.listener!!.onDone() }
        compose.waitUntil(UI_WAIT_MS) { 10L in actions.read }
        compose.onNodeWithTag("voice-mode-header").assertTextEquals("Voice mode · 1 of 2")
        compose.onNodeWithTag("voice-mode-status").assertTextEquals("Tap Repeat, Reply, or Next.")
        compose.runOnIdle { assertEquals(1, tts.spoken.size) }
    }

    @Test fun voiceModeStopCancelsPendingAutoAdvance() {
        val tts = FakeReadAloud()
        consent.setEnabled(true)
        sms.rows = listOf(
            DeviceSms(1, 10, "09185550123", "Nasa gate na po", now - 10_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false),
            DeviceSms(2, 20, "Smart", "Your balance is 100", now - 20_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, false)
        )
        val services = SmsServices(sms, consent, drafts, smsDatabase.sends(), mms, voice = FakeVoice(), readAloud = tts)
        compose.setContent {
            MaterialTheme {
                val state = rememberDeviceMessagesState(services)
                val queue = voiceModeQueue(state.conversations)
                if (queue.size == 2) VoiceModeSheet(
                    queue = queue,
                    state = state,
                    metadata = emptyMap(),
                    readAloud = tts,
                    canManage = false,
                    onMarkRead = {},
                    onOpenConversation = {},
                    onDismiss = {},
                    autoAdvanceDelayMs = 60_000L
                )
            }
        }
        compose.waitUntil(UI_WAIT_MS) { compose.onAllNodesWithTag("voice-mode-header").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { tts.listener!!.onDone() }
        compose.onNodeWithTag("voice-mode-status").assertTextEquals("Next message…")
        compose.onNodeWithTag("voice-mode-play-stop").assertTextEquals("Stop").performClick()
        compose.onNodeWithTag("voice-mode-header").assertTextEquals("Voice mode · 1 of 2")
        compose.onNodeWithTag("voice-mode-status").assertTextEquals("Tap Repeat, Reply, or Next.")
        compose.onNodeWithTag("voice-mode-play-stop").assertTextEquals("Listen")
        compose.runOnIdle { assertEquals(1, tts.spoken.size) }
    }
}
