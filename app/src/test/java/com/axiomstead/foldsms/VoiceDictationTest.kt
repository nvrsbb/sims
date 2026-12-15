package com.axiomstead.foldsms

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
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

    @Test fun errorCodesMapToPlainMessages() {
        val codes = listOf(
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
            SpeechRecognizer.ERROR_CLIENT
        )
        codes.forEach { code -> assertTrue("code $code should give a message", voiceErrorMessage(code).isNotBlank()) }
        assertTrue(voiceErrorMessage(SpeechRecognizer.ERROR_NO_MATCH).contains("Try again", ignoreCase = true))
        assertTrue(voiceErrorMessage(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS).contains("microphone", ignoreCase = true))
    }
}
