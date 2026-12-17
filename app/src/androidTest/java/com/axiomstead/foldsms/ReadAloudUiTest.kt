package com.axiomstead.foldsms

import android.content.Context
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

    @After fun clean() {
        smsDatabase.close(); metaDatabase.close()
        listOf(consentPrefs, smsDraftPrefs, samplePrefs).forEach { it.edit().clear().commit() }
    }

    private class FakeReadAloud : ReadAloudPlatform {
        val spoken = mutableListOf<List<String>>()
        var listener: ReadAloudListener? = null
        var stopCount = 0
        var shutdownCount = 0
        override fun speak(utterances: List<String>, listener: ReadAloudListener) {
            spoken += utterances
            this.listener = listener
        }
        override fun stop() { stopCount++ }
        override fun shutdown() { shutdownCount++ }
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

    private fun openThread(readAloud: FakeReadAloud, voice: FakeVoice = FakeVoice()) {
        consent.setEnabled(true)
        sms.rows = listOf(
            DeviceSms(1, 10, "09175550199", "I'm downstairs", now - 60_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true),
            DeviceSms(2, 10, "09175550199", "Unit 10 right?", now - 30_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true)
        )
        val contacts = FakeContactsList(true, listOf(ContactEntry("Ana Cruz", "0917 555 0199", 11, "lk-11")))
        val services = SmsServices(sms, consent, drafts, smsDatabase.sends(), mms, contacts = contacts, voice = voice, readAloud = readAloud)
        compose.setContent {
            MaterialTheme {
                FoldSmsApp(ThemeStore(samplePrefs), smsServices = services, deviceMetadataStore = DeviceMetadataStore(metaDatabase.deviceMetadata()), wide = false)
            }
        }
        compose.waitUntil(UI_WAIT_MS) { compose.onAllNodesWithText("Ana Cruz").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("device-thread-thread-10").performClick()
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
            tts.listener!!.onDone()
        }
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.onNodeWithContentDescription("Read aloud").assertExists()

        compose.onNodeWithTag("conversation-read-aloud").performClick()
        compose.onNodeWithTag("conversation-reading-stop").performClick()
        compose.onNodeWithTag("conversation-reading").assertDoesNotExist()
        compose.runOnIdle { assertTrue(tts.stopCount >= 1) }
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
