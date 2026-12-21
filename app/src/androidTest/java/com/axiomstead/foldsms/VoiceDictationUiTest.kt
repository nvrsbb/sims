package com.axiomstead.foldsms

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.provider.Telephony
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Fake voice and SMS platforms only: tests never open the microphone or send real SMS. */
@org.junit.runner.RunWith(RetryRunner::class)
class VoiceDictationUiTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefix = "voice-${UUID.randomUUID()}"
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
        VoiceInputPrefs.setPreferOffline(context, true)
        smsDatabase.close(); metaDatabase.close()
        listOf(consentPrefs, smsDraftPrefs, samplePrefs).forEach { it.edit().clear().commit() }
    }

    private class FakeVoicePlatform(
        var available: Boolean = true,
        var permitted: Boolean = true,
        var offlinePacks: List<String>? = listOf("en-US", "fil-PH")
    ) : VoicePlatform {
        var listener: VoiceListener? = null
        var startCount = 0
        var stopCount = 0
        var cancelCount = 0
        val downloaded = mutableListOf<String>()
        override fun isAvailable() = available
        override fun hasPermission() = permitted
        override fun checkOfflinePacks(onResult: (List<String>?) -> Unit) { onResult(offlinePacks) }
        override fun downloadOfflinePack(languageTag: String): Boolean {
            downloaded += languageTag
            return true
        }
        override fun start(listener: VoiceListener): VoiceSession? {
            if (!available || !permitted) return null
            startCount++
            this.listener = listener
            return object : VoiceSession {
                override fun stop() { stopCount++ }
                override fun cancel() { cancelCount++ }
            }
        }
    }

    private fun openInbox(voice: FakeVoicePlatform) {
        consent.setEnabled(true)
        sms.rows = listOf(DeviceSms(1, 10, "2025550101", "Are you coming?", now - 60_000, Telephony.Sms.MESSAGE_TYPE_INBOX, 7, true))
        val services = SmsServices(sms, consent, drafts, smsDatabase.sends(), mms, voice = voice)
        compose.setContent {
            MaterialTheme {
                FoldSmsApp(
                    ThemeStore(samplePrefs),
                    smsServices = services,
                    deviceMetadataStore = DeviceMetadataStore(metaDatabase.deviceMetadata()),
                    wide = false,
                    intentLauncher = { launched += it }
                )
            }
        }
        compose.waitUntil(UI_WAIT_MS) { compose.onAllNodesWithTag("device-inbox-list").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openThread(voice: FakeVoicePlatform) {
        openInbox(voice)
        compose.onNodeWithTag("device-thread-thread-10").performClick()
        compose.waitUntil(UI_WAIT_MS) { compose.onAllNodesWithTag("reply-voice").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun speakingStreamsPartialThenFinalTextForEditingWithoutSending() {
        val voice = FakeVoicePlatform()
        openThread(voice)
        compose.onNodeWithTag("reply-voice").performClick()
        compose.onNodeWithTag("reply-listening").assertExists()
        compose.onNodeWithContentDescription("Stop speaking").assertExists()
        compose.runOnIdle { voice.listener!!.onPartial("on my") }
        compose.onNodeWithTag("reply-composer").assertTextContains("on my")
        compose.runOnIdle { assertTrue(sms.requests.isEmpty()) }
        compose.runOnIdle { voice.listener!!.onFinal("on my way") }
        compose.onNodeWithTag("reply-listening").assertDoesNotExist()
        compose.onNodeWithContentDescription("Speak message").assertExists()
        compose.onNodeWithTag("reply-composer").assertTextContains("On my way")
        compose.onNodeWithTag("reply-composer").performTextInput(" now")
        compose.onNodeWithTag("reply-composer").assertTextContains("On my way now")
        compose.runOnIdle {
            assertEquals("On my way now", drafts.read().body)
            assertTrue(sms.requests.isEmpty())
        }
    }

    @Test fun speakingAppendsToExistingTextWithOneSpace() {
        val voice = FakeVoicePlatform()
        openThread(voice)
        compose.onNodeWithTag("reply-composer").performTextInput("See you soon")
        compose.onNodeWithTag("reply-voice").performClick()
        compose.runOnIdle { voice.listener!!.onFinal("at the lobby") }
        compose.onNodeWithTag("reply-composer").assertTextContains("See you soon at the lobby")
    }

    @Test fun tappingStopPreservesCapturedPartialEvenWhenRecognizerReportsNoMatch() {
        val voice = FakeVoicePlatform()
        openThread(voice)
        compose.onNodeWithTag("reply-voice").performClick()
        compose.runOnIdle { voice.listener!!.onPartial("be right there") }
        compose.onNodeWithTag("reply-voice").performClick()
        compose.runOnIdle { assertEquals(1, voice.stopCount) }
        compose.runOnIdle { voice.listener!!.onError("Didn't catch anything. Tap the mic to try again.", noSpeech = true) }
        compose.onNodeWithTag("reply-listening").assertDoesNotExist()
        compose.onNodeWithTag("reply-composer").assertTextContains("Be right there")
        compose.onNodeWithTag("reply-error").assertDoesNotExist()
    }

    @Test fun typingOrLeavingConversationCancelsActiveListening() {
        val voice = FakeVoicePlatform()
        openThread(voice)
        compose.onNodeWithTag("reply-voice").performClick()
        val staleListener = voice.listener!!
        compose.onNodeWithTag("reply-composer").performTextInput("Typed")
        compose.runOnIdle { assertEquals(1, voice.cancelCount) }
        compose.onNodeWithTag("reply-listening").assertDoesNotExist()
        compose.runOnIdle { staleListener.onPartial("should be ignored") }
        compose.onNodeWithTag("reply-composer").assertTextContains("Typed")

        compose.onNodeWithTag("reply-voice").performClick()
        compose.onNodeWithTag("device-conversation-back").performClick()
        compose.runOnIdle { assertEquals(2, voice.cancelCount) }
    }

    @Test fun unavailableServiceOrNoSpeechShowsPlainErrorAndKeepsDraft() {
        val unavailable = FakeVoicePlatform(available = false)
        openThread(unavailable)
        compose.onNodeWithTag("reply-composer").performTextInput("Keep me")
        compose.onNodeWithTag("reply-voice").performClick()
        compose.onNodeWithTag("reply-error").assertTextContains("not available", substring = true)
        compose.onNodeWithTag("reply-composer").assertTextContains("Keep me")
        compose.runOnIdle { assertEquals(0, unavailable.startCount) }
    }

    @Test fun settingsShowsOfflineVoiceInputTogglePackStatusDownloadAndSettingsShortcut() {
        val voice = FakeVoicePlatform(offlinePacks = emptyList())
        openInbox(voice)
        compose.onNodeWithTag("device-inbox-actions").performClick()
        compose.onNodeWithText("Settings").performClick()

        compose.onNodeWithTag("settings-voice-offline").performScrollTo().assertIsSelected()
        compose.onNodeWithTag("settings-voice-offline").performClick()
        compose.runOnIdle { assertFalse(VoiceInputPrefs.preferOffline(context)) }
        compose.onNodeWithTag("settings-offline-speech-status").performScrollTo().assertTextContains("No offline speech pack", substring = true)
        compose.onNodeWithTag("settings-download-offline-en").performScrollTo().performClick()
        compose.onNodeWithTag("settings-offline-download-note").performScrollTo().assertTextContains("Requested offline English", substring = true)
        compose.runOnIdle { assertEquals(listOf("en-US"), voice.downloaded) }
        compose.onNodeWithTag("settings-voice-input").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, launched.last().action) }
        compose.onNodeWithTag("settings-done").performClick()
    }
}
