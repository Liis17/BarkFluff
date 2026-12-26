package com.barkfluff.client

import com.barkfluff.client.grpc.MessageErrorCodes
import io.grpc.Metadata
import io.grpc.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatOpeningTest {
    @Test fun consumedNotificationDoesNotOverrideRestoredGalleryNavigation() {
        assertEquals(0L, pendingNotificationMessageId("50", handled = true))
        assertEquals(50L, pendingNotificationMessageId("50", handled = false))
        assertEquals(0L, pendingNotificationMessageId(null, handled = false))
    }

    @Test fun cachedTailAndPendingDiffNeverContributeToFiftyUnread() {
        val unread = (1L..50L).toMutableSet()
        fun report(opening: ChatOpening, first: Int) {
            val ids = visibleMessageIdsWithinViewport(opening.canRead(false), first, first + 6) { it.toLong() }
            unread.removeAll(ids.toSet())
        }

        report(ChatOpening.Loading(fromNotification = true), 44)
        val position = ChatOpening.Position(1L)
        report(position.afterLayout(targetVisible = false, confirmedEmpty = false, listCommitted = true), 44)
        report(position.afterLayout(targetVisible = true, confirmedEmpty = false, listCommitted = false), 44)
        assertEquals(50, unread.size)
        report(position.afterLayout(targetVisible = true, confirmedEmpty = false, listCommitted = true), 1)
        assertEquals((8L..50L).toSet(), unread)
    }

    @Test fun missingCachedAnchorsCannotBeAcknowledgedEvenOnReturnToLatest() {
        val loading = ChatOpening.Loading(fromNotification = true)
        val miss = loading.atTail(serverConfirmed = false)
        assertTrue(miss.awaitingNotification)
        assertFalse(miss.afterLayout(true, false, true).canRead(false))
        assertFalse(miss.afterLayout(false, true, true).canRead(false))
        // Returning from search or scrolling to the end is not a fresh history result.
        assertEquals(miss, (miss as ChatOpening.Loading).atTail(serverConfirmed = false))
        assertEquals(ChatOpening.Position(0L), miss.atTail(serverConfirmed = true))
        assertEquals(ChatOpening.Position(0L), ChatOpening.Loading().atTail(serverConfirmed = false))
    }

    @Test fun reentryAndPendingNavigationRequireTheirOwnLayout() {
        val opened = ChatOpening.Position(1L).afterLayout(true, false, true)
        assertTrue(opened.canRead(false))
        assertFalse(opened.canRead(true))
        assertFalse(ChatOpening.Loading().afterLayout(true, false, true).canRead(false))
        assertFalse(ChatOpening.Denied.afterLayout(true, true, true).canRead(false))
        assertFalse(ChatOpening.Position(1L).afterLayout(false, true, true).canRead(false))
        assertTrue(ChatOpening.Position(0L).afterLayout(false, true, true).canRead(false))
    }

    @Test fun deletedUnreadCanFallBackToTheEventThenTheEnd() {
        assertEquals(listOf(1L, 50L), openingAnchors(1L, 50L))
        assertEquals(listOf(50L), openingAnchors(0L, 50L))
        assertEquals(listOf(50L), openingAnchors(50L, 50L))
        assertTrue(openingAnchors(-1L, 0L).isEmpty())
        val trailers = Metadata().apply {
            put(Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER), MessageErrorCodes.MESSAGE_NOT_FOUND)
        }
        val missing = Status.NOT_FOUND.asRuntimeException(trailers)
        assertTrue(missing.isMissingOpeningMessage())
        assertFalse(missing.isPermanentNotificationChatFailure())
    }

    @Test fun terminalLookupMustNotExposeCachedMessages() {
        val trailers = Metadata().apply {
            put(Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER),
                "604DD334-0484-4C6B-8113-354B9D2FDF2A")
        }
        assertTrue(Exception(Status.FAILED_PRECONDITION.asRuntimeException(trailers)).isPermanentNotificationChatFailure())
        assertTrue(Status.PERMISSION_DENIED.asException().isPermanentNotificationChatFailure())
        assertTrue(NoSuchElementException().isPermanentNotificationChatFailure())
        assertFalse(Status.UNAVAILABLE.asException().isPermanentNotificationChatFailure())
    }
}
