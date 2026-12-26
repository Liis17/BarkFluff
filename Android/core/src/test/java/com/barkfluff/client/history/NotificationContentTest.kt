package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.messages.MessagesApiOuterClass.MessageReadState
import barkfluff.shared.Shared
import com.google.protobuf.Timestamp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NotificationContentTest {
    private fun message(id: Long) = Shared.Message.newBuilder().setId(id).setHistoryRevision(5).build()

    private fun snapshot(ids: List<Long>, boundary: Long) = GetMessageReadStatesResponse.newBuilder()
        .setChatId("chat").setChatType(Shared.ChatType.CHAT_TYPE_REGULAR)
        .setResult(MessageHistoryResult.MESSAGE_HISTORY_RESULT_SNAPSHOT)
        .setHiddenAt(Timestamp.newBuilder().setSeconds(boundary).setNanos(123_456_789))
        .addAllReadStates(ids.map { id ->
            MessageReadState.newBuilder().setMessageId(id).setIsEdited(id == 10L || id == 100L)
                .setHistoryRevision(if (id == 10L || id == 100L) 5 else 1).build()
        }).build()

    @Test fun replayWithoutTimestampNeverSynthesizesANewCutoff() {
        assertNull(Timestamp.getDefaultInstance().notificationHiddenAt())
        assertNull(Timestamp.newBuilder().setSeconds(-1).build().notificationHiddenAt())
        assertNull(Timestamp.newBuilder().setSeconds(Long.MAX_VALUE).build().notificationHiddenAt())
    }

    @Test fun lostHideUsesLatestValidMemberBoundaryAcrossBatches() = runBlocking {
        val ids = (1L..201L).toSet()
        val result = notificationReadStates("chat", ids, 7, { true }) { _, part ->
            when (part.first()) {
                1L -> snapshot(part, 20)
                101L -> snapshot(part, 10)
                else -> snapshot(part, 99).toBuilder().setChatId("other").build()
            }
        }
        assertEquals(20_123L, result.hiddenAtMillis)
        assertEquals((1L..200L).toSet(), result.unread)
        assertTrue(result.missing.isEmpty())
    }

    @Test fun distantEditsUseSeparateAnchorsAndUnchangedIdsNeedNoCalls() = runBlocking {
        val targets = (1L..100L).associateWith { 1L }
        val states = notificationReadStates("chat", targets.keys, 7, { true }) { _, ids -> snapshot(ids, 10) }
        assertEquals(setOf(10L, 100L), states.edited)
        val anchors = mutableListOf<Long>()
        val applied = mutableListOf<Long>()
        assertTrue(reconcileNotificationContent(targets, states, { true }, { id, _ ->
            anchors += id
            listOf(message(id - 1), message(id))
        }) { applied += it.id })
        assertEquals(listOf(100L, 10L), anchors)
        assertEquals(anchors, applied)
        assertTrue(reconcileNotificationContent(targets + mapOf(10L to 5L, 100L to null), states, { true },
            { _, _ -> error("updated and receipt-only IDs need no content") }) { error("unexpected edit") })
    }

    @Test fun nearbyEditsShareOnePageIncludingZeroRevisionEditHint() = runBlocking {
        val targets = mapOf(10L to 0L, 12L to 1L, 13L to 0L)
        val states = NotificationReadStates(unread = targets.keys, revisions = mapOf(10L to 0L, 12L to 2L, 13L to 0L),
            edited = setOf(10L, 12L))
        val applied = mutableListOf<Long>()
        assertTrue(reconcileNotificationContent(targets, states, { true }, { id, _ ->
            assertEquals(12L, id)
            targets.keys.map(::message)
        }) { applied += it.id })
        assertEquals(listOf(10L, 12L), applied)
    }

    @Test fun oldServerUsesOneWindowAndNeverRemovesIdsAbsentFromPage() = runBlocking {
        val targets = mapOf(10L to 0L, 100L to 0L)
        for (states in listOf(null, NotificationReadStates(unread = targets.keys))) {
            var requests = 0
            val applied = mutableListOf<Long>()
            assertTrue(reconcileNotificationContent(targets, states, { true }, { id, _ ->
                requests++
                listOf(message(id))
            }) { applied += it.id })
            assertEquals(1, requests)
            assertEquals(listOf(100L), applied)
        }
    }

    @Test fun changedOwnerDuringPageLoadDiscardsTheWholeResult() = runBlocking {
        var current = true
        assertFalse(reconcileNotificationContent(mapOf(1L to 0L), null, { current }, { id, _ ->
            current = false
            listOf(message(id))
        }) { error("old session was applied") })
    }

    @Test fun pendingBurstDoesNotTriggerUnlimitedHistoryRequests() = runBlocking {
        val targets = (1L..100L).associateWith { 0L }
        var requests = 0
        val states = NotificationReadStates(unread = targets.keys, revisions = targets.mapValues { 5L })
        assertFalse(reconcileNotificationContent(targets, states, { true }, { id, _ ->
            requests++
            listOf(message(id))
        }) {})
        assertEquals(25, requests)
    }
}
