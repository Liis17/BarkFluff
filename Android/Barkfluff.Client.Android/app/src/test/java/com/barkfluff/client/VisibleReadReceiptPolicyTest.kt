package com.barkfluff.client

import barkfluff.shared.Shared
import com.barkfluff.client.cache.exactReadHasKnownUnreadContribution
import com.barkfluff.client.cache.isConfirmedIncomingReadByCurrentUser
import com.barkfluff.client.notifications.pushedMessageForCache
import org.junit.Assert.assertEquals
import org.junit.Test

class VisibleReadReceiptPolicyTest {

    @Test
    fun `viewport capture is lifecycle gated and omits structural adapter rows`() {
        assertEquals(
            emptyList<Long>(),
            visibleMessageIdsWithinViewport(false, 1, 3) { error("stopped lifecycle must not inspect rows") },
        )
        assertEquals(
            listOf(10L, 11L),
            visibleMessageIdsWithinViewport(true, 1, 4) { position ->
                when (position) {
                    1 -> 10L
                    2 -> null // day separator
                    3 -> 11L
                    4 -> null // unread separator
                    else -> null
                }
            },
        )
    }

    @Test
    fun `only visible confirmed unread incoming messages are eligible`() {
        val messages = mapOf(
            1L to message(1L, PEER_ID),
            2L to message(2L, USER_ID),
            3L to message(3L, PEER_ID, readBy = listOf(USER_ID)),
            4L to message(4L, PEER_ID, type = Shared.MessageContentType.SYSTEM),
            5L to requireNotNull(pushedMessageForCache(
                mapOf(
                    "message_id" to "5",
                    "sender_id" to PEER_ID.toString(),
                    "content_type" to "0",
                    "attachment_count" to "0",
                    "message_text" to "preview",
                ),
                USER_ID,
                receivedAtMillis = 5_000L,
            )),
            7L to message(7L, PEER_ID),
        )

        val eligible = visibleConfirmedIncomingReadIds(
            visibleMessageIds = listOf(1L, 2L, 3L, 4L, 5L, 6L, 1L),
            currentUserId = USER_ID,
            alreadyQueuedMessageIds = emptySet(),
            confirmedMessage = messages::get,
        )

        assertEquals(listOf(1L, 4L), eligible)
    }

    @Test
    fun `cached local read flag and in-flight queue suppress reenqueue after recreation`() {
        val cachedRead = message(8L, PEER_ID, readBy = listOf(USER_ID))
        val eligible = visibleConfirmedIncomingReadIds(
            visibleMessageIds = listOf(8L, 9L),
            currentUserId = USER_ID,
            alreadyQueuedMessageIds = setOf(9L),
            confirmedMessage = mapOf(8L to cachedRead, 9L to message(9L, PEER_ID))::get,
        )

        assertEquals(emptyList<Long>(), eligible)
    }

    @Test
    fun `only exact first unread can own a local badge delta and outgoing ReadBy never decrements`() {
        assertEquals(true, exactReadHasKnownUnreadContribution(10L, 10L, 12L, 1L))
        assertEquals(false, exactReadHasKnownUnreadContribution(11L, 10L, 12L, 1L))
        assertEquals(true, isConfirmedIncomingReadByCurrentUser(PEER_ID, USER_ID, listOf(USER_ID, 9L)))
        assertEquals(false, isConfirmedIncomingReadByCurrentUser(USER_ID, USER_ID, listOf(USER_ID)))
    }

    private fun message(
        id: Long,
        senderId: Long,
        readBy: List<Long> = emptyList(),
        type: Shared.MessageContentType = Shared.MessageContentType.GENERIC,
    ) = Shared.Message.newBuilder()
        .setId(id)
        .setSenderId(senderId)
        .setType(type)
        .addAllReadBy(readBy)
        .build()

    private companion object {
        const val USER_ID = 7L
        const val PEER_ID = 8L
    }
}
