package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.repository.PrivateChatRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun serverTombstoneRemovesCachedPlaintextEvenWhenCacheFiltersItOut() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        val cachedMessage = message(1, plaintext = "cached plaintext")
        timeline.upsert(cachedMessage)

        val serverTombstone = cachedMessage.raw.toBuilder().setIsDeleted(true).build()
        val cacheAccepted = emptyList<PrivateChatRepository.DecryptedPrivateMessage>()
        // The production cache merge filters tombstones from its accepted rows.
        timeline.upsertServerPage(listOf(serverTombstone), cacheAccepted)

        assertTrue(serverTombstone.isDeleted)
        assertNull(timeline.message(1))
        timeline.upsert(cachedMessage)
        assertNull(timeline.message(1))
    }

    @Test
    fun emptyDeletedTailKeepsPagingUntilOlderLiveRowsArrive() = runTest {
        val pageSize = 50
        val pagination = PrivateHistoryPagination(pageSize)
        val timeline = PrivateChatTimeline(CHAT_ID)
        val initialTail = (101L..150L).map { message(it, isDeleted = true).raw }
        pagination.setInitialServerTail(initialTail)
        timeline.upsertServerPage(initialTail, emptyList())

        val gates = listOf(
            CompletableDeferred<List<Shared.EncryptedMessage>>(),
            CompletableDeferred<List<Shared.EncryptedMessage>>(),
        )
        val requestedCursors = mutableListOf<Long>()
        var requestCount = 0
        var continuePaging = true
        while (continuePaging) {
            val direction = pagination.directionsAtEdges(
                itemCount = timeline.snapshot().size,
                firstVisiblePosition = 0,
                lastVisiblePosition = timeline.snapshot().lastIndex,
                edgeThreshold = 3,
                online = true,
            ).firstOrNull() ?: break
            val cursor = checkNotNull(pagination.serverCursor(direction)).messageId
            requestedCursors += cursor
            val pageRequest = async { gates[requestCount].await() }
            val rawPage = if (requestCount == 0) {
                (51L..101L).map { message(it, isDeleted = true).raw }
            } else {
                (1L..51L).map { id -> message(id, isDeleted = id != 25L).raw }
            }
            gates[requestCount].complete(rawPage)
            val received = pageRequest.await()
            requestCount++

            val anchor = checkNotNull(received.firstOrNull { it.id == cursor })
            val knownIds = timeline.snapshot().map { it.raw.id }.toSet()
            val advanced = pagination.advanceServer(direction, anchor, received)
            val decrypted = received.map {
                PrivateChatRepository.DecryptedPrivateMessage(it, if (it.isDeleted) null else "message-${it.id}")
            }
            val accepted = decrypted.filterNot { it.raw.isDeleted }
            timeline.upsertServerPage(received, accepted)
            val addedVisibleRow = accepted.any { it.raw.id !in knownIds }
            continuePaging = pagination.shouldContinueAfterPage(
                direction = direction,
                online = true,
                cursorAdvanced = advanced,
                addedVisibleRow = addedVisibleRow,
                stillAtEdge = true,
            )
        }

        assertEquals(listOf(101L, 51L), requestedCursors)
        assertEquals(listOf(25L), timeline.snapshot().map { it.raw.id })
    }

    @Test
    fun initialHistoryFailureFallsBackToCachedPagesWhileOnline() = runTest {
        val pagination = PrivateHistoryPagination(pageSize = 50)
        pagination.setCachedTailPage(beforeMessageId = 40, afterMessageId = null)
        val responseGate = CompletableDeferred<Result<List<Shared.EncryptedMessage>>>()
        val request = async { responseGate.await() }
        responseGate.complete(Result.failure(IllegalStateException("history unavailable")))

        assertTrue(request.await().isFailure)
        pagination.serverPageFailed(PrivateHistoryDirection.BEFORE)

        assertEquals(PrivateHistorySource.CACHE, pagination.source(PrivateHistoryDirection.BEFORE, online = true))
        val cachePageGate = CompletableDeferred<Long?>()
        val cachePageRequest = async { cachePageGate.await() }
        cachePageGate.complete(20L)
        assertTrue(pagination.advanceCache(PrivateHistoryDirection.BEFORE, cachePageRequest.await()))
        assertEquals(20L, pagination.cacheCursor(PrivateHistoryDirection.BEFORE))
        assertNull(pagination.serverCursor(PrivateHistoryDirection.BEFORE))

        pagination.networkRestored()
        pagination.setInitialServerTail((21L..70L).map { message(it).raw })
        assertEquals(PrivateHistorySource.SERVER, pagination.source(PrivateHistoryDirection.BEFORE, online = true))
        assertEquals(20L, pagination.cacheCursor(PrivateHistoryDirection.BEFORE))
    }

    @Test
    fun laterHistoryFailureFallsBackToCacheAndNetworkRestoreRetriesServerCursor() = runTest {
        val pagination = PrivateHistoryPagination(pageSize = 50)
        pagination.setInitialServerTail((51L..100L).map { message(it).raw })
        pagination.setCachedTailPage(beforeMessageId = 40, afterMessageId = null)
        assertEquals(PrivateHistorySource.SERVER, pagination.source(PrivateHistoryDirection.BEFORE, online = true))

        val responseGate = CompletableDeferred<Result<List<Shared.EncryptedMessage>>>()
        val request = async { responseGate.await() }
        responseGate.complete(Result.failure(IllegalStateException("page unavailable")))
        assertTrue(request.await().isFailure)
        pagination.serverPageFailed(PrivateHistoryDirection.BEFORE)

        assertEquals(PrivateHistorySource.CACHE, pagination.source(PrivateHistoryDirection.BEFORE, online = true))
        val cachePageGate = CompletableDeferred<Long?>()
        val cachePageRequest = async { cachePageGate.await() }
        cachePageGate.complete(20L)
        assertTrue(pagination.advanceCache(PrivateHistoryDirection.BEFORE, cachePageRequest.await()))
        assertEquals(20L, pagination.cacheCursor(PrivateHistoryDirection.BEFORE))
        assertEquals(51L, pagination.serverCursor(PrivateHistoryDirection.BEFORE)?.messageId)

        pagination.networkRestored()
        assertEquals(PrivateHistorySource.SERVER, pagination.source(PrivateHistoryDirection.BEFORE, online = true))
        assertEquals(20L, pagination.cacheCursor(PrivateHistoryDirection.BEFORE))
    }

    @Test
    fun serverCursorMustAdvanceStrictlyAndRevokeClearsMixedCursors() {
        val pagination = PrivateHistoryPagination(pageSize = 3)
        val initial = (7L..9L).map { message(it).raw }
        pagination.setInitialServerTail(initial)
        pagination.setCachedTailPage(beforeMessageId = 4, afterMessageId = 12)

        assertFalse(pagination.advanceServer(PrivateHistoryDirection.BEFORE, initial.first(), listOf(initial.first())))
        assertEquals(PrivateHistorySource.CACHE, pagination.source(PrivateHistoryDirection.BEFORE, online = true))
        assertEquals(4L, pagination.cacheCursor(PrivateHistoryDirection.BEFORE))

        pagination.clear()
        assertNull(pagination.source(PrivateHistoryDirection.BEFORE, online = true))
        assertNull(pagination.source(PrivateHistoryDirection.AFTER, online = false))
    }

    @Test
    fun revokedSessionRejectsLateEmptyServerPageAndMixedNoProgressStops() = runTest {
        val pagination = PrivateHistoryPagination(pageSize = 3)
        val initial = (7L..9L).map { message(it).raw }
        pagination.setInitialServerTail(initial)
        pagination.setCachedTailPage(beforeMessageId = 4, afterMessageId = 12)
        val responseGate = CompletableDeferred<List<Shared.EncryptedMessage>>()
        val requestEntered = CompletableDeferred<Unit>()
        val delayedPage = async {
            requestEntered.complete(Unit)
            responseGate.await()
        }
        requestEntered.await()

        pagination.clear()
        responseGate.complete(listOf(message(6).raw, initial.first()))
        val lateRows = delayedPage.await()
        assertFalse(pagination.advanceServer(PrivateHistoryDirection.BEFORE, initial.first(), lateRows))
        assertNull(pagination.serverCursor(PrivateHistoryDirection.BEFORE))
        assertNull(pagination.source(PrivateHistoryDirection.BEFORE, online = true))

        pagination.setInitialServerTail(initial)
        pagination.setCachedTailPage(beforeMessageId = 4, afterMessageId = 12)
        assertFalse(pagination.advanceServer(PrivateHistoryDirection.BEFORE, initial.first(), listOf(initial.first())))
        assertEquals(PrivateHistorySource.CACHE, pagination.source(PrivateHistoryDirection.BEFORE, online = true))
        assertFalse(pagination.advanceCache(PrivateHistoryDirection.BEFORE, nextMessageId = 4))
        assertFalse(
            pagination.shouldContinueAfterPage(
                direction = PrivateHistoryDirection.BEFORE,
                online = true,
                cursorAdvanced = false,
                addedVisibleRow = false,
                stillAtEdge = true,
            ),
        )
        assertEquals(
            listOf(PrivateHistoryDirection.AFTER),
            pagination.directionsAtEdges(
                itemCount = 0,
                firstVisiblePosition = 0,
                lastVisiblePosition = -1,
                edgeThreshold = 3,
                online = true,
            ),
        )
        assertFalse(pagination.advanceCache(PrivateHistoryDirection.AFTER, nextMessageId = 12))
        assertTrue(
            pagination.directionsAtEdges(
                itemCount = 0,
                firstVisiblePosition = 0,
                lastVisiblePosition = -1,
                edgeThreshold = 3,
                online = true,
            ).isEmpty(),
        )
    }

    @Test
    fun delayedServerPagePreservesScrollAfterUserLeavesBottom() = runTest {
        val policy = PrivateHistoryScrollPolicy()
        val intent = policy.capture(wasAtBottom = true, targetMessageId = null)
        assertEquals(
            PrivateHistoryScrollAction.BOTTOM,
            policy.resolve(intent, isAtBottomNow = true, targetWasMissingBeforePage = false, pageContainsTarget = false),
        )

        val responseGate = CompletableDeferred<Unit>()
        val delayedResult = async {
            responseGate.await()
            policy.resolve(intent, isAtBottomNow = false, targetWasMissingBeforePage = false, pageContainsTarget = false)
        }
        policy.userStartedDragging()
        responseGate.complete(Unit)

        assertEquals(PrivateHistoryScrollAction.PRESERVE, delayedResult.await())
    }

    @Test
    fun delayedSearchPageDoesNotOverrideNewScrollIntentWithTargetJump() = runTest {
        val policy = PrivateHistoryScrollPolicy()
        val intent = policy.capture(wasAtBottom = false, targetMessageId = 77L)
        val responseGate = CompletableDeferred<Unit>()
        val delayedResult = async {
            responseGate.await()
            policy.resolve(intent, isAtBottomNow = false, targetWasMissingBeforePage = true, pageContainsTarget = true)
        }
        policy.userStartedDragging()
        responseGate.complete(Unit)

        assertEquals(PrivateHistoryScrollAction.PRESERVE, delayedResult.await())
    }

    @Test
    fun dragWhileBottomDiffCommitIsPendingCancelsScrollWithoutDroppingRows() = runTest {
        val policy = PrivateHistoryScrollPolicy()
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.upsert(message(1))
        val intent = policy.capture(wasAtBottom = true, targetMessageId = null)
        val scheduledAction = policy.resolve(
            intent,
            isAtBottomNow = true,
            targetWasMissingBeforePage = false,
            pageContainsTarget = false,
        )
        assertEquals(PrivateHistoryScrollAction.BOTTOM, scheduledAction)

        val diffCommit = CompletableDeferred<Unit>()
        val callbackAction = async {
            diffCommit.await()
            policy.resolveAtCommit(intent, scheduledAction)
        }
        policy.userStartedDragging()
        timeline.upsert(message(2))
        diffCommit.complete(Unit)

        assertEquals(PrivateHistoryScrollAction.PRESERVE, callbackAction.await())
        assertEquals(listOf(1L, 2L), timeline.snapshot().map { it.raw.id })
    }

    @Test
    fun dragWhileTargetDiffCommitIsPendingCancelsScrollWithoutDroppingTarget() = runTest {
        val policy = PrivateHistoryScrollPolicy()
        val timeline = PrivateChatTimeline(CHAT_ID)
        val intent = policy.capture(wasAtBottom = false, targetMessageId = 77L)
        val scheduledAction = policy.resolve(
            intent,
            isAtBottomNow = false,
            targetWasMissingBeforePage = true,
            pageContainsTarget = true,
        )
        assertEquals(PrivateHistoryScrollAction.TARGET, scheduledAction)

        val diffCommit = CompletableDeferred<Unit>()
        val callbackAction = async {
            diffCommit.await()
            policy.resolveAtCommit(intent, scheduledAction)
        }
        policy.userStartedDragging()
        timeline.upsert(message(77))
        diffCommit.complete(Unit)

        assertEquals(PrivateHistoryScrollAction.PRESERVE, callbackAction.await())
        assertEquals(listOf(77L), timeline.snapshot().map { it.raw.id })
    }

    @Test
    fun bottomAndTargetActionsRemainScheduledWhenNoDragOccursBeforeCommit() = runTest {
        val policy = PrivateHistoryScrollPolicy()
        val bottomIntent = policy.capture(wasAtBottom = true, targetMessageId = null)
        val bottom = policy.resolve(
            bottomIntent,
            isAtBottomNow = true,
            targetWasMissingBeforePage = false,
            pageContainsTarget = false,
        )
        val bottomCommit = CompletableDeferred<Unit>()
        val bottomCallback = async {
            bottomCommit.await()
            policy.resolveAtCommit(bottomIntent, bottom)
        }
        bottomCommit.complete(Unit)
        assertEquals(PrivateHistoryScrollAction.BOTTOM, bottomCallback.await())

        val targetIntent = policy.capture(wasAtBottom = false, targetMessageId = 77L)
        val target = policy.resolve(
            targetIntent,
            isAtBottomNow = false,
            targetWasMissingBeforePage = true,
            pageContainsTarget = true,
        )
        val targetCommit = CompletableDeferred<Unit>()
        val targetCallback = async {
            targetCommit.await()
            policy.resolveAtCommit(targetIntent, target)
        }
        targetCommit.complete(Unit)
        assertEquals(PrivateHistoryScrollAction.TARGET, targetCallback.await())
    }

    @Test
    fun dragWhilePreservedAnchorWaitsForNextLayoutSuppressesAnchorRestore() = runTest {
        val policy = PrivateHistoryScrollPolicy()
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.upsert(message(1))
        val renderIntent = policy.capture(wasAtBottom = false, targetMessageId = null)
        val nextLayout = CompletableDeferred<Unit>()
        val shouldRestoreAnchor = async {
            nextLayout.await()
            policy.isCurrent(renderIntent)
        }

        policy.userStartedDragging()
        timeline.upsert(message(2))
        nextLayout.complete(Unit)

        assertFalse(shouldRestoreAnchor.await())
        assertEquals(listOf(1L, 2L), timeline.snapshot().map { it.raw.id })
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
    fun windowReplacesLegacyRowsAndKeepsSentOverlayUntilWindowContainsIt() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.upsertAll(listOf(message(1), message(2), message(3)))

        timeline.replaceWindow(listOf(message(2), message(3), message(4)))
        assertEquals(listOf(2L, 3L, 4L), timeline.snapshot().map { it.raw.id })

        timeline.upsertOverlay(message(5, senderId = USER_ID))
        assertEquals(listOf(2L, 3L, 4L, 5L), timeline.snapshot().map { it.raw.id })

        timeline.replaceWindow(listOf(message(3), message(4)))
        assertEquals(listOf(3L, 4L, 5L), timeline.snapshot().map { it.raw.id })

        timeline.replaceWindow(listOf(message(4), message(5, senderId = USER_ID)))
        assertEquals(listOf(4L, 5L), timeline.snapshot().map { it.raw.id })

        timeline.replaceWindow(listOf(message(4)))
        assertEquals(listOf(4L), timeline.snapshot().map { it.raw.id })
    }

    @Test
    fun overlayIsIgnoredWhenWindowAlreadyContainsTheMessage() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.replaceWindow(listOf(message(5, senderId = USER_ID, plaintext = "from window")))

        timeline.upsertOverlay(message(5, senderId = USER_ID, plaintext = "sent"))

        assertEquals("from window", timeline.message(5)?.plaintext)
    }

    @Test
    fun windowTombstoneRemovesSentOverlay() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.replaceWindow(listOf(message(4)))
        timeline.upsertOverlay(message(7, senderId = USER_ID))
        assertTrue(timeline.isOverlay(7))

        timeline.replaceWindow(listOf(message(4)), windowSlotIds = setOf(4L, 7L))

        assertEquals(listOf(4L), timeline.snapshot().map { it.raw.id })
        assertFalse(timeline.isOverlay(7))
    }

    @Test
    fun deletedOverlayIsNotRestoredByWindowReplace() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.replaceWindow(emptyList())
        timeline.upsertOverlay(message(7, senderId = USER_ID))

        timeline.delete(7)
        timeline.replaceWindow(emptyList())

        assertTrue(timeline.snapshot().isEmpty())
    }

    @Test
    fun readCutoffAfterWindowCountsOnlyVisibleDecryptedIncomingRows() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.replaceWindow(
            listOf(
                message(1),
                message(2, plaintext = null),
                message(3, senderId = USER_ID),
                message(4),
            ),
        )
        timeline.upsertOverlay(message(5, senderId = USER_ID))

        assertEquals(1L, timeline.visibleIncomingReadCutoff(listOf(1, 2, 3, 5), USER_ID))
        assertEquals(4L, timeline.visibleIncomingReadCutoff(listOf(1, 4), USER_ID))
        assertNull(timeline.visibleIncomingReadCutoff(listOf(2, 3, 5), USER_ID))
    }

    @Test
    fun endingWindowKeepsRowsAsOrdinaryRows() {
        val timeline = PrivateChatTimeline(CHAT_ID)
        timeline.replaceWindow(listOf(message(1)))
        timeline.upsertOverlay(message(2, senderId = USER_ID))

        timeline.endWindow()

        assertFalse(timeline.isWindowShown)
        assertEquals(listOf(1L, 2L), timeline.snapshot().map { it.raw.id })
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
        isDeleted: Boolean = false,
    ): PrivateChatRepository.DecryptedPrivateMessage {
        val raw = Shared.EncryptedMessage.newBuilder()
            .setId(id)
            .setChatId(CHAT_ID)
            .setSenderId(senderId)
            .setIsDeleted(isDeleted)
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
