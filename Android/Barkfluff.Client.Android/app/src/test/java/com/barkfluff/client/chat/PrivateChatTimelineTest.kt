package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.repository.PrivateChatRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PrivateChatTimelineTest {
    @Test
    fun duplicateAndOutOfOrderRowsAreDeduplicatedAndSortedByExactTimestampThenId() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.upsertAll(
            listOf(
                message(9, seconds = 100, nanos = 200),
                message(10, seconds = 100, nanos = 100),
                message(8, seconds = 100, nanos = 100),
                message(10, seconds = 100, nanos = 100),
            ),
        )

        assertEquals(listOf(8L, 10L, 9L), timeline.snapshot().map { it.raw.id })
    }

    @Test
    fun lateHistoryCannotReplaceEditOrResurrectDeletedMessage() = runTest {
        val timeline = PrivateChatTimeline(CHAT_ID)
        val history = CompletableDeferred<List<PrivateChatRepository.DecryptedPrivateMessage>>()
        val load = async { timeline.upsertAll(history.await()) }

        timeline.upsert(message(2, seconds = 102, plaintext = "edited", editedAtSeconds = 200))
        timeline.delete(3)
        timeline.upsert(message(4, seconds = 104))
        history.complete(
            listOf(
                message(1, seconds = 101),
                message(2, seconds = 102, plaintext = "stale"),
                message(3, plaintext = "deleted later"),
                message(5, seconds = 105),
            ),
        )
        runCurrent()
        load.await()

        val rows = timeline.snapshot()
        assertEquals(listOf(1L, 2L, 4L, 5L), rows.map { it.raw.id })
        assertEquals("edited", timeline.message(2)?.plaintext)
    }

    @Test
    fun rapidUpdatesRemainInOwnerSnapshotWhileAnEarlierRenderIsPending() = runTest {
        val timeline = PrivateChatTimeline(CHAT_ID)
        val renderCommit = CompletableDeferred<Unit>()
        timeline.upsert(message(1))
        val earlierRender = timeline.snapshot()
        val pendingCommit = async { renderCommit.await() }

        timeline.upsertAll((2L..20L).map { message(it) })
        val latestRender = timeline.snapshot()
        renderCommit.complete(Unit)
        runCurrent()
        pendingCommit.await()

        assertEquals(listOf(1L), earlierRender.map { it.raw.id })
        assertEquals((1L..20L).toList(), latestRender.map { it.raw.id })
    }

    @Test
    fun onlySuccessfullyDecryptedIncomingVisibleRowsCanAdvanceReadCutoff() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.upsertAll(
            listOf(
                message(1, senderId = PEER_ID),
                message(2, senderId = USER_ID),
                message(3, senderId = PEER_ID, plaintext = null),
            ),
        )

        assertEquals(1L, timeline.visibleIncomingReadCutoff(listOf(1, 2, 3), USER_ID))
        assertNull(timeline.visibleIncomingReadCutoff(listOf(2, 3), USER_ID))
    }

    @Test
    fun revokedTimelineClearsPlaintextAndTombstones() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.upsert(message(1, plaintext = "private"))
        timeline.delete(2)

        timeline.clear()
        timeline.upsert(message(1, plaintext = "fresh session"))
        timeline.upsert(message(2, plaintext = "not the deleted session row"))

        assertEquals(listOf("fresh session", "not the deleted session row"), timeline.snapshot().map { it.plaintext })
        assertTrue(timeline.message(1)?.plaintext == "fresh session")
    }

    @Test
    fun readReceiptsCoalesceMonotonicallyAndAllowOnlyOneInFlightRequest() {
        val state = PrivateReadReceiptState()

        assertNull(state.observe(active = false, eligibleCutoff = 10))
        assertEquals(10L, state.observe(active = true, eligibleCutoff = 10))
        assertNull(state.observe(active = true, eligibleCutoff = 15))
        assertEquals(15L, state.complete(cutoff = 10, succeeded = true, active = true))
        assertNull(state.complete(cutoff = 15, succeeded = true, active = true))
        assertNull(state.observe(active = true, eligibleCutoff = 12))
    }

    @Test
    fun failedReadCutoffRetriesOnlyAfterNextActivePeriod() {
        val state = PrivateReadReceiptState()

        assertEquals(20L, state.observe(active = true, eligibleCutoff = 20))
        assertNull(state.complete(cutoff = 20, succeeded = false, active = true))
        assertNull(state.observe(active = true, eligibleCutoff = 20))
        assertNull(state.observe(active = false, eligibleCutoff = null))
        assertNull(state.observe(active = true, eligibleCutoff = null))
        assertEquals(20L, state.observe(active = true, eligibleCutoff = 20))
    }

    private fun message(
        id: Long,
        seconds: Long = id,
        nanos: Int = 0,
        senderId: Long = PEER_ID,
        plaintext: String? = "message-$id",
        editedAtSeconds: Long? = null,
    ): PrivateChatRepository.DecryptedPrivateMessage {
        val raw = Shared.EncryptedMessage.newBuilder()
            .setId(id)
            .setChatId(CHAT_ID)
            .setSenderId(senderId)
            .setSentAt(com.google.protobuf.Timestamp.newBuilder().setSeconds(seconds).setNanos(nanos))
            .apply {
                if (editedAtSeconds != null) {
                    isEdited = true
                    editedAt = com.google.protobuf.Timestamp.newBuilder().setSeconds(editedAtSeconds).build()
                }
            }
            .build()
        return PrivateChatRepository.DecryptedPrivateMessage(raw, plaintext)
    }

    private companion object {
        const val CHAT_ID = "private-chat"
        const val USER_ID = 7L
        const val PEER_ID = 8L
    }
}
