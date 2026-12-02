package com.barkfluff.client.cache

import barkfluff.shared.Shared
import com.google.protobuf.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CachedMessageIndexTest {
    @Test
    fun caseFoldingMatchesFinalSigmaAndPreservesLettersAndPunctuation() {
        assertEquals("σ", "ς".foldMessageSearchCase())
        assertEquals("οσ", "ΟΣ".foldMessageSearchCase())
        assertEquals("ёж еж %_\\😀", "ЁЖ ЕЖ %_\\😀".foldMessageSearchCase())
    }

    @Test
    fun unsupportedAttachmentAndContentEnumsDoNotPreventCachingThePayload() {
        val message = Shared.Message.newBuilder()
            .setId(42L)
            .setTypeValue(99)
            .setContent(
                Shared.MessageContent.newBuilder()
                    .setText("History")
                    .addAttachments(Shared.MessageAttachment.newBuilder().setTypeValue(99))
                    .addAttachments(Shared.MessageAttachment.newBuilder().setType(Shared.MessageAttachmentType.IMAGE)),
            )
            .build()

        val cached = message.toCachedMessageEntity("scope", "chat")

        assertEquals(99, cached.contentTypeNumber)
        assertEquals(1 shl Shared.MessageAttachmentType.IMAGE.number, cached.attachmentTypeMask)
        assertEquals(message, Shared.Message.parseFrom(cached.payload))
    }

    @Test
    fun privateAroundWindowUsesExactTargetAndTimestampNanosInsteadOfMessageIdOrder() {
        val messages = listOf(
            encrypted(100, 10, 0),
            encrypted(80, 5, 100),
            encrypted(70, 5, 300),
            encrypted(65, 5, 400),
            encrypted(90, 5, 500),
            encrypted(60, 5, 600),
            encrypted(55, 5, 700),
            encrypted(50, 5, 800),
        )

        assertEquals(
            listOf(70L, 65L, 90L, 60L, 55L),
            selectPrivateMessageWindow(90, messages, beforeCount = 2, afterCount = 2)?.map { it.id },
        )
        assertNull(selectPrivateMessageWindow(999, messages, beforeCount = 1, afterCount = 1))
    }

    private fun encrypted(id: Long, seconds: Long, nanos: Int) = Shared.EncryptedMessage.newBuilder()
        .setId(id)
        .setChatId("private")
        .setSentAt(Timestamp.newBuilder().setSeconds(seconds).setNanos(nanos))
        .build()
}
