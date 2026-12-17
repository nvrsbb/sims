package com.axiomstead.foldsms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudTest {
    private fun sms(id: Long, outgoing: Boolean, text: String, date: Long = id * 1_000L) =
        DeviceMessage(DeviceMessageKind.SMS, id, "+639175550199", text, "", date, outgoing, true, -1, 0, 0, false)

    private fun thread(address: String, messages: List<DeviceMessage>, contactName: String? = null) =
        DeviceConversation("thread-1", 1, address, messages, contactName)

    @Test fun readsConsecutiveIncomingBurstOldestFirstWithContactName() {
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
        assertEquals(listOf("From Ana Cruz.", "I'm downstairs", "Unit 10 right?"), spokenUtterances(conv))
    }

    @Test fun capsIncomingBurstToLatestFiveMessages() {
        val msgs = (1L..7L).map { sms(it, false, "Msg $it") }
        val utterances = spokenUtterances(thread("+639175550199", msgs))
        assertEquals(listOf("Msg 3", "Msg 4", "Msg 5", "Msg 6", "Msg 7"), utterances)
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
}
