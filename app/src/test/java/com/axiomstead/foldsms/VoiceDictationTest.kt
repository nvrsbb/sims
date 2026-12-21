package com.axiomstead.foldsms

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceDictationTest {
    @Test fun emptyBoxTakesSpokenTextDirectly() {
        assertEquals(MergedSpeech("hello world", 11), mergeSpokenText("", "", "  hello world  "))
    }

    @Test fun appendingToExistingWordAddsOneSpace() {
        assertEquals(MergedSpeech("On my way traffic is heavy", 26), mergeSpokenText("On my way", "", "traffic is heavy"))
    }

    @Test fun existingTrailingSpaceDoesNotDoubleSpace() {
        assertEquals(MergedSpeech("On my way. see you", 18), mergeSpokenText("On my way. ", "", "see you"))
    }

    @Test fun insertingInMiddleAddsSpacesOnlyWhereNeeded() {
        assertEquals(MergedSpeech("Meet me at five", 7), mergeSpokenText("Meet ", "at five", "me"))
        assertEquals(MergedSpeech("Meet me at five", 7), mergeSpokenText("Meet ", " at five", "me"))
        assertEquals(MergedSpeech("Hello world!", 11), mergeSpokenText("Hello", "!", "world"))
        assertEquals(MergedSpeech("(draft)", 6), mergeSpokenText("(", ")", "draft"))
    }

    @Test fun spokenLeadingPunctuationAttachesWithoutSpace() {
        assertEquals(MergedSpeech("Yes, sure", 9), mergeSpokenText("Yes", "", ", sure"))
    }

    @Test fun blankSpeechLeavesExistingTextUntouched() {
        assertEquals(MergedSpeech("Keep this", 4), mergeSpokenText("Keep", " this", "   "))
    }

    @Test fun preferOfflineTriesDeviceLocaleThenEnUsThenCloud() {
        assertEquals(
            listOf(
                VoiceAttempt(VoiceRoute.ON_DEVICE, "en-PH"),
                VoiceAttempt(VoiceRoute.ON_DEVICE, "en-US"),
                VoiceAttempt(VoiceRoute.CLOUD, null)
            ),
            buildVoiceAttempts(preferOffline = true, onDeviceAvailable = true, cloudAvailable = true, defaultLocaleTag = "en-PH")
        )
        // Does not duplicate en-US when already the default locale.
        assertEquals(
            listOf(
                VoiceAttempt(VoiceRoute.ON_DEVICE, "en-US"),
                VoiceAttempt(VoiceRoute.CLOUD, null)
            ),
            buildVoiceAttempts(preferOffline = true, onDeviceAvailable = true, cloudAvailable = true, defaultLocaleTag = "en-US")
        )
    }

    @Test fun preferOnlineTriesCloudFirstThenFallsBackToOnDevice() {
        assertEquals(
            listOf(
                VoiceAttempt(VoiceRoute.CLOUD, null),
                VoiceAttempt(VoiceRoute.ON_DEVICE, "fil-PH"),
                VoiceAttempt(VoiceRoute.ON_DEVICE, "en-US")
            ),
            buildVoiceAttempts(preferOffline = false, onDeviceAvailable = true, cloudAvailable = true, defaultLocaleTag = "fil-PH")
        )
        assertEquals(
            listOf(VoiceAttempt(VoiceRoute.CLOUD, null)),
            buildVoiceAttempts(preferOffline = true, onDeviceAvailable = false, cloudAvailable = true, defaultLocaleTag = "en-PH")
        )
    }

    @Test fun fallbackTriggersOnlyOnRecoverableErrorsBeforeSpeechStarts() {
        assertTrue(shouldFallbackVoiceError(VoiceRoute.ON_DEVICE, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, hasPartialSpeech = false))
        assertTrue(shouldFallbackVoiceError(VoiceRoute.ON_DEVICE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, hasPartialSpeech = false))
        assertTrue(shouldFallbackVoiceError(VoiceRoute.CLOUD, SpeechRecognizer.ERROR_NETWORK, hasPartialSpeech = false))
        assertTrue(shouldFallbackVoiceError(VoiceRoute.CLOUD, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, hasPartialSpeech = false))

        // Never silently restart once speech was captured or on mic/no-match/busy errors.
        assertFalse(shouldFallbackVoiceError(VoiceRoute.CLOUD, SpeechRecognizer.ERROR_NETWORK, hasPartialSpeech = true))
        assertFalse(shouldFallbackVoiceError(VoiceRoute.ON_DEVICE, SpeechRecognizer.ERROR_NO_MATCH, hasPartialSpeech = false))
        assertFalse(shouldFallbackVoiceError(VoiceRoute.ON_DEVICE, SpeechRecognizer.ERROR_SPEECH_TIMEOUT, hasPartialSpeech = false))
        assertFalse(shouldFallbackVoiceError(VoiceRoute.ON_DEVICE, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, hasPartialSpeech = false))
        assertFalse(shouldFallbackVoiceError(VoiceRoute.ON_DEVICE, SpeechRecognizer.ERROR_AUDIO, hasPartialSpeech = false))
        assertFalse(shouldFallbackVoiceError(VoiceRoute.ON_DEVICE, SpeechRecognizer.ERROR_RECOGNIZER_BUSY, hasPartialSpeech = false))
    }

    @Test fun errorCodesMapToPlainMessages() {
        val codes = listOf(
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_CLIENT
        )
        codes.forEach { code -> assertTrue("code $code should give a message", voiceErrorMessage(code).isNotBlank()) }
        assertTrue(voiceErrorMessage(SpeechRecognizer.ERROR_NO_MATCH).contains("Try again", ignoreCase = true))
        assertTrue(voiceErrorMessage(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS).contains("microphone", ignoreCase = true))
        assertTrue(voiceErrorMessage(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE).contains("Settings", ignoreCase = true))
        assertTrue(voiceErrorMessage(SpeechRecognizer.ERROR_NETWORK, triedOfflineAndCloud = true).contains("Wi-Fi", ignoreCase = true))
    }
}
