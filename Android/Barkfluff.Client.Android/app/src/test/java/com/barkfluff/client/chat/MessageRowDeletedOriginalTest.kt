package com.barkfluff.client.chat

import barkfluff.shared.Shared
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageRowDeletedOriginalTest {
    private val row = MessageRowUi(
        messageId = 10,
        senderId = 1,
        text = "ответ",
        timestamp = 1,
        attachments = emptyList(),
        replyTo = Shared.ReplyInfo.newBuilder().setMessageId(5).setTextPreview("оригинал").build(),
        replyQuote = Shared.ReplyQuote.newBuilder().setText("ориг").build(),
    )

    @Test
    fun replyToADeletedMessageLosesQuoteAndPreview() {
        val erased = row.withDeletedOriginals(setOf(5L))

        assertNull(erased.replyQuote)
        assertTrue(erased.replyTo!!.isDeleted)
        assertEquals("", erased.replyTo.textPreview)
        assertEquals("ответ", erased.text)
    }

    @Test
    fun otherRowsStayTheSameInstance() {
        assertSame(row, row.withDeletedOriginals(setOf(6L, 10L)))
        val plain = row.copy(replyTo = null, replyQuote = null)
        assertSame(plain, plain.withDeletedOriginals(setOf(5L)))
    }
}
