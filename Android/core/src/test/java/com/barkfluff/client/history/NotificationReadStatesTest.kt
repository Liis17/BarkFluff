package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.messages.MessagesApiOuterClass.MessageReadState
import barkfluff.shared.Shared
import io.grpc.Status
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationReadStatesTest {
    private fun snapshot(ids: List<Long>) = GetMessageReadStatesResponse.newBuilder()
        .setChatType(Shared.ChatType.CHAT_TYPE_REGULAR).setChatId("chat")
        .setResult(MessageHistoryResult.MESSAGE_HISTORY_RESULT_SNAPSHOT)
        .addAllReadStates(ids.map { MessageReadState.newBuilder().setMessageId(it)
            .addReadBy(if (it % 2 == 0L) 7 else 8).build() }).build()

    @Test fun batchesSplitAndOnlySuccessfulSnapshotsRemoveMissingIds() = runBlocking {
        val sizes = mutableListOf<Int>()
        val result = notificationReadStates("chat", (1L..103L).toSet(), 7, { true }) { _, ids ->
            sizes += ids.size
            when {
                ids.size > 50 -> throw Status.RESOURCE_EXHAUSTED.asException()
                ids.first() == 51L -> throw Status.UNAVAILABLE.asException()
                else -> snapshot(ids - 3L)
            }
        }
        assertEquals(listOf(100, 50, 50, 3), sizes)
        assertEquals(setOf(3L), result.missing)
        assertEquals((2L..50 step 2).toSet() + 102L, result.read)
        assertEquals((1L..49 step 2).toSet() - 3L + setOf(101L, 103L), result.unread)
    }

    @Test fun invalidSnapshotsAndLateResponsesAreIgnored() = runBlocking {
        for (response in listOf(
            snapshot(listOf(4L)), snapshot(listOf(1L, 1L)),
            snapshot(emptyList()).toBuilder().setChatId("other").build(),
            snapshot(emptyList()).toBuilder().setChatType(Shared.ChatType.CHAT_TYPE_PRIVATE).build(),
            snapshot(emptyList()).toBuilder().setResult(MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNCHANGED).build(),
        )) {
            assertEquals(NotificationReadStates(), notificationReadStates("chat", setOf(1L), 7, { true }) { _, _ -> response })
        }
        var current = true
        val stale = notificationReadStates("chat", setOf(1L), 7, { current }) { _, _ ->
            current = false
            snapshot(emptyList())
        }
        assertEquals(NotificationReadStates(), stale)
    }

    @Test fun unavailableChatIsDistinctFromTemporaryTransportFailure() = runBlocking {
        val result = notificationReadStates("chat", setOf(1L), 7, { true }) { _, _ ->
            snapshot(emptyList()).toBuilder().setResult(MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNAVAILABLE).build()
        }
        assertTrue(result.unavailable)
        assertEquals(NotificationReadStates(), notificationReadStates("chat", setOf(1L), 7, { true }) { _, _ ->
            throw Status.UNAVAILABLE.asException()
        })
    }
}
