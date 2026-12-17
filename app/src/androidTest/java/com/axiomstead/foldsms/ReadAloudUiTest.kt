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
        var started = 0
        override fun isAvailable() = true
        override fun hasPermission() = true
        override fun start(listener: VoiceListener): VoiceSession {
            started++
            return object : VoiceSession { override fun stop() {} override fun cancel() {} }
        }
    }

    private fun openInbox(readAloud: FakeReadAloud, voice: FakeVoice = FakeVoice()) {
        ReadAloudPrefs.setVoice(context, ReadAloudVoiceChoice.AUTO)
        consent.setEnabled(true)
        sms.rows = listOf(
            DeviceSms(1, 10, "09175550199", "I'm downstairs", now - 60_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true),
            DeviceSms(2, 10, "09175550199", "Unit 10 right?", now - 30_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true),
            DeviceSms(3, 20, "09185550123", "Nasa lobby na po ako", now - 20_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true)
        )
        val contacts = FakeContactsList(true, listOf(ContactEntry("Ana Cruz", "0917 555 0199", 11, "lk-11")))
        val services = SmsServices(sms, consent, drafts, smsDatabase.sends(), mms, contacts = contacts, voice = voice, readAloud = readAloud)
        compose.setContent {
            MaterialTheme {
                FoldSmsApp(ThemeStore(samplePrefs), smsServices = services, deviceMetadataStore = DeviceMetadataStore(metaDatabase.deviceMetadata()), wide = false,
                    intentLauncher = { launched += it })
            }
        }
        compose.waitUntil(UI_WAIT_MS) { compose.onAllNodesWithText("Ana Cruz").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openThread(readAloud: FakeReadAloud, voice: FakeVoice = FakeVoice(), threadId: Long = 10) {
        openInbox(readAloud, voice)
        compose.onNodeWithTag("device-thread-thread-$threadId").performClick()
        compose.waitUntil(UI_WAIT_MS) { compose.onAllNodesWithTag("conversation-read-aloud").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun readAloudSpeaksLatestIncomingBurstAndClearsWhenDoneOrStopped() {
        val tts = FakeReadAloud()
        openThread(tts)
        compose.onNodeWithTag("conversation-read-aloud").performClick()
        compose.onNodeWithTag("conversation-reading").assertExists()
        compose.onNodeWithContentDescription("Stop reading aloud").assertExists()
        compose.runOnIdle {
            assertEquals(listOf(listOf("From Ana Cruz.", "I'm downstairs", "Unit 10 right?")), tts.spoken)
            assertEquals(listOf(SpokenLanguage.ENGLISH), tts.languages)
            tts.listener!!.onDone()
        }
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.onNodeWithContentDescription("Read aloud").assertExists()

        compose.onNodeWithTag("conversation-read-aloud").performClick()
        compose.onNodeWithTag("conversation-reading-stop").performClick()
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.runOnIdle { assertTrue(tts.stopCount >= 1) }
    }

    @Test fun autoVoiceDetectsTagalogConversationAndSettingsCanOverrideIt() {
        val tts = FakeReadAloud(filipinoAvailable = false)
        openThread(tts, threadId = 20)
        compose.onNodeWithTag("conversation-read-aloud").performClick()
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
        compose.onNodeWithTag("conversation-read-aloud").performClick()
        compose.runOnIdle { assertEquals(SpokenLanguage.FILIPINO, tts.languages.last()) }
    }

    @Test fun startingVoiceDictationOrLeavingConversationStopsReadAloud() {
        val tts = FakeReadAloud()
        val voice = FakeVoice()
        openThread(tts, voice)
        compose.onNodeWithTag("conversation-read-aloud").performClick()
        compose.onNodeWithTag("conversation-reading").assertExists()
        compose.onNodeWithTag("reply-voice").performClick()
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.onNodeWithTag("reply-listening").assertExists()
        compose.runOnIdle { assertEquals(1, voice.started); assertTrue(tts.stopCount >= 1) }

        val stopsBeforeBack = tts.stopCount
        compose.onNodeWithTag("conversation-read-aloud").performClick()
        compose.onNodeWithTag("device-conversation-back").performClick()
        compose.runOnIdle { assertTrue(tts.stopCount > stopsBeforeBack) }
    }

    @Test fun readAloudFailureShowsDismissibleError() {
        val tts = FakeReadAloud()
        openThread(tts)
        compose.onNodeWithTag("conversation-read-aloud").performClick()
        compose.runOnIdle { tts.listener!!.onError("Read aloud is not available on this device.") }
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.onNodeWithTag("conversation-read-error").assertTextContains("not available", substring = true)
        compose.onNodeWithText("Dismiss").performClick()
        compose.onNodeWithTag("conversation-read-error").assertDoesNotExist()
    }
}
