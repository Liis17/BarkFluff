package com.barkfluff.client.grpc

import barkfluff.messages.MessagesApiOuterClass
import com.barkfluff.client.domain.model.MessageSearchUnavailableException
import com.google.protobuf.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageSearchResponseMapperTest {
    @Test
    fun globalPageFromNodeWithoutChatFilterIsRejected() {
        val result = response().build().toMessageSearchPage(CHAT)

        assertTrue(result.exceptionOrNull() is MessageSearchUnavailableException)
    }

    @Test
    fun pageOfAnotherChatIsRejected() {
        assertTrue(response().setChatId("other").build().toMessageSearchPage(CHAT).isFailure)
    }

    @Test
    fun confirmedChatPageKeepsPreciseTimeAndTotal() {
        val page = response().setChatId(CHAT.uppercase()).setTotalCount(0).build().toMessageSearchPage(CHAT).getOrThrow()

        assertEquals(0, page.totalCount)
        assertEquals(12L, page.hits.single().sentAtSeconds)
        assertEquals(345_678_901, page.hits.single().sentAtNanos)
        assertEquals(12_345L, page.hits.single().sentAtMillis)
    }

    @Test
    fun globalSearchDoesNotRequireConfirmation() {
        val page = response().build().toMessageSearchPage("").getOrThrow()

        assertEquals(1, page.hits.size)
        assertNull(page.totalCount)
    }

    private fun response() = MessagesApiOuterClass.SearchMessagesResponse.newBuilder().addHits(
        MessagesApiOuterClass.MessageSearchHit.newBuilder().setMessageId(5).setChatId(CHAT)
            .setSentAt(Timestamp.newBuilder().setSeconds(12).setNanos(345_678_901)),
    )

    private companion object {
        const val CHAT = "9f78b089-6015-45d6-bdaf-ef405d43e7b7"
    }
}
