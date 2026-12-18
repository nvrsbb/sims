package com.axiomstead.foldsms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudTest {
    private fun sms(id: Long, outgoing: Boolean, text: String, date: Long = id * 1_000L) =
        DeviceMessage(DeviceMessageKind.SMS, id, "+639175550199", text, "", date, outgoing, true, -1, 0, 0, false)

    private fun thread(address: String, messages: List<DeviceMessage>, contactName: String? = null) =
        DeviceConversation("thread-1", 1, address, messages, contactName)

    @Test fun readsOnlyLatestIncomingMessageEvenInOneSidedThreads() {
        val conv = thread(
            address = "+639175550199",
            contactName = "Ana Cruz",
            messages = listOf(
                sms(1, false, "Earlier message"),
                sms(2, true, "On my way"),
                sms(3, false, "I'm downstairs"),
                sms(4, false, "Unit 10 right?")
            )
        )
        assertEquals(listOf("From Ana Cruz.", "Unit 10 right?"), spokenUtterances(conv))

        val oneSidedBusiness = thread("Smart", (1L..5L).map { sms(it, false, "Promo alert $it") })
        assertEquals(listOf("From Smart.", "Promo alert 5"), spokenUtterances(oneSidedBusiness))
    }

    @Test fun voiceModeQueuePrefersUnreadThreadsAndFallsBackToTopReadable() {
        fun unreadSms(id: Long, text: String) =
            DeviceMessage(DeviceMessageKind.SMS, id, "+639175550199", text, "", id * 1_000L, false, false, -1, 0, 0, false)
        val unread1 = DeviceConversation("t1", 1, "0917", listOf(unreadSms(1, "First unread")))
        val read1 = DeviceConversation("t2", 2, "0918", listOf(sms(2, false, "Already read")))
        val unread2 = DeviceConversation("t3", 3, "Smart", listOf(unreadSms(3, "Second unread")))
        val empty = DeviceConversation("t4", 4, "0919", listOf(unreadSms(4, "   ")))
        assertEquals(listOf("t1", "t3"), voiceModeQueue(listOf(unread1, read1, unread2, empty)).map { it.key })

        val readOnly = (1L..4L).map { DeviceConversation("r$it", it, "0917", listOf(sms(it, false, "Msg $it"))) }
        assertEquals(listOf("r1", "r2"), voiceModeQueue(readOnly, maxFallback = 2).map { it.key })
    }

    @Test fun readsLatestOutgoingMessageWhenUserSentLast() {
        val conv = thread(
            address = "+639175550199",
            contactName = "Ana Cruz",
            messages = listOf(sms(1, false, "Where are you?"), sms(2, true, "Five minutes away"))
        )
        assertEquals(listOf("You said.", "Five minutes away"), spokenUtterances(conv))
    }

    @Test fun omitsDigitOnlyAddressAndAnnouncesNamedSender() {
        val unsaved = thread("+639175550199", listOf(sms(1, false, "Package arrived")))
        assertEquals(listOf("Package arrived"), spokenUtterances(unsaved))

        val named = thread("Smart", listOf(sms(1, false, "Balance is 100")))
        assertEquals(listOf("From Smart.", "Balance is 100"), spokenUtterances(named))
    }

    @Test fun replacesUrlsAndCollapsesWhitespace() {
        assertEquals(
            "Track here: a link. Thanks!",
            cleanForSpeech("Track here:\n  https://example.com/pkg?id=12345.   Thanks!")
        )
    }

    @Test fun handlesMmsImagesAttachmentsAndEmptyMessages() {
        val picOnly = DeviceMessage(
            DeviceMessageKind.MMS, 1, "+639175550199", "", "", 1_000L, false, true, -1, 1, 1, false,
            mmsParts = listOf(DeviceMmsPart(10, "image/jpeg", "", "photo.jpg"))
        )
        val withSubject = DeviceMessage(
            DeviceMessageKind.MMS, 2, "+639175550199", "", "Receipt", 2_000L, false, true, -1, 1, 1, false,
            mmsParts = listOf(DeviceMmsPart(11, "image/png", "", "r.png"))
        )
        val fileOnly = DeviceMessage(
            DeviceMessageKind.MMS, 3, "+639175550199", "", "", 3_000L, false, true, -1, 1, 0, false,
            mmsParts = listOf(DeviceMmsPart(12, "application/pdf", "", "bill.pdf"))
        )
        val blank = sms(4, false, "   ")
        assertEquals(listOf("Picture message"), spokenUtterances(thread("+639175550199", listOf(picOnly))))
        assertEquals(listOf("Receipt. Picture message"), spokenUtterances(thread("+639175550199", listOf(withSubject))))
        assertEquals(listOf("Attachment"), spokenUtterances(thread("+639175550199", listOf(fileOnly, blank))))
        assertTrue(spokenUtterances(thread("+639175550199", listOf(blank))).isEmpty())
    }

    @Test fun splitsLongMessagesWithoutDroppingWords() {
        val longText = (1..20).joinToString(" ") { "word$it" }
        val parts = splitForSpeech(longText, maxChars = 35)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.length <= 35 })
        assertEquals(longText, parts.joinToString(" "))
    }

    @Test fun detectsTagalogAndTaglishWithoutFalsePositivesOnEnglish() {
        listOf(
            "Ok na po",
            "Sa lobby lang",
            "Ok na sa gate",
            "On the way na ako",
            "Salamat!",
            "Sige, mamaya na",
            "Kuya, nasa gate na",
            "Hi Ate, saan ka na?"
        ).forEach { text -> assertTrue("Expected Tagalog/Taglish: $text", looksTagalog(text)) }

        listOf(
            "I ate lunch at 12",
            "Your OTP is 482913. Do not share this code.",
            "Package arriving today at Unit 10",
            "N/A",
            "Please check your Smart balance"
        ).forEach { text -> assertFalse("Expected English: $text", looksTagalog(text)) }
    }

    @Test fun conversationLanguageUsesMessageTextAndRespectsExplicitChoice() {
        val englishFromKuya = thread("+639175550199", listOf(sms(1, false, "See you at five")), contactName = "Kuya Ben")
        val taglishFromAna = thread("+639175550199", listOf(sms(1, false, "On the way na po")), contactName = "Ana Cruz")
        assertEquals(SpokenLanguage.ENGLISH, conversationLanguage(ReadAloudVoiceChoice.AUTO, englishFromKuya))
        assertEquals(SpokenLanguage.FILIPINO, conversationLanguage(ReadAloudVoiceChoice.AUTO, taglishFromAna))
        assertEquals(SpokenLanguage.FILIPINO, conversationLanguage(ReadAloudVoiceChoice.FILIPINO, englishFromKuya))
        assertEquals(SpokenLanguage.ENGLISH, conversationLanguage(ReadAloudVoiceChoice.ENGLISH, taglishFromAna))
        assertEquals(SpokenLanguage.SYSTEM, conversationLanguage(ReadAloudVoiceChoice.SYSTEM, taglishFromAna))
    }

    @Test fun pickBestVoicePrefersLocalInstalledFilipinoAndPhilippineEnglish() {
        val voices = listOf(
            TtsVoiceInfo("fil-net", "fil", "PH", quality = 500, networkRequired = true, installed = true),
            TtsVoiceInfo("fil-missing", "fil", "PH", quality = 500, networkRequired = false, installed = false),
            TtsVoiceInfo("tl-local", "tl", "PH", quality = 400, networkRequired = false, installed = true),
            TtsVoiceInfo("fil-local-std", "fil", "PH", quality = 300, networkRequired = false, installed = true),
            TtsVoiceInfo("fil-local-hi", "fil", "PH", quality = 400, networkRequired = false, installed = true),
            TtsVoiceInfo("en-us-hi", "en", "US", quality = 400, networkRequired = false, installed = true),
            TtsVoiceInfo("en-ph-local", "en", "PH", quality = 300, networkRequired = false, installed = true)
        )
        assertEquals("fil-local-hi", pickBestVoice(voices, SpokenLanguage.FILIPINO))
        assertEquals("en-ph-local", pickBestVoice(voices, SpokenLanguage.ENGLISH))
        assertNull(pickBestVoice(voices, SpokenLanguage.SYSTEM))
        assertTrue(hasFilipinoVoice(voices))
        assertFalse(hasFilipinoVoice(voices.filter { it.language == "en" || it.networkRequired || !it.installed }))
    }
}
