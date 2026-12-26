package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.domain.gateway.MessageGateway
import com.barkfluff.client.domain.model.ChatInfo
import com.barkfluff.client.domain.model.FederatedSendReceipt
import com.barkfluff.client.domain.model.PinnedMessagePage
import com.barkfluff.client.grpc.MessageErrorCodes
import com.barkfluff.client.insertMessageInChronologicalOrder
import com.google.protobuf.Timestamp
import io.grpc.Metadata
import io.grpc.Status
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RegularChatSessionTest {
    @Test
    fun deletedMessagesAreHiddenOnLoadAndOnUpdate() {
        val timeline = ConfirmedMessageTimeline()
        val deleted = message(2).toBuilder().setIsDeleted(true).build()
        timeline.replace(listOf(message(1), deleted))
        assertEquals(listOf(1L), timeline.messages().map { it.id })
        timeline.upsert(message(1).toBuilder().setIsDeleted(true).build())
        assertEquals(emptyList<Long>(), timeline.messages().map { it.id })
    }

    @Test
    fun outOfOrderSentReadsAndRealtimeMessagesStayChronological() = runTest {
        val timeline = ConfirmedMessageTimeline()
        val rows = mutableListOf<MessageItem>()
        val sent341 = CompletableDeferred<Shared.Message>()
        val sent346 = CompletableDeferred<Shared.Message>()
        val read341 = async { addConfirmedMessage(timeline, rows, sent341.await()) }
        val read346 = async { addConfirmedMessage(timeline, rows, sent346.await()) }

        sent346.complete(message(346))
        runCurrent()
        addConfirmedMessage(timeline, rows, message(345))
        sent341.complete(message(341))
        runCurrent()
        read346.await()
        read341.await()

        assertEquals(listOf(341L, 345L, 346L), rows.filter(::isMessage).map { it.messageId })
        assertEquals(1, rows.count { it.type == MessageType.DATE_SEPARATOR })
    }

    @Test
    fun confirmedMessagesUseNanosecondsAndIdAsTieBreakers() {
        val timeline = ConfirmedMessageTimeline()
        val rows = mutableListOf<MessageItem>()
        listOf(
            message(9, seconds = 100, nanos = 200),
            message(10, seconds = 100, nanos = 100),
            message(8, seconds = 100, nanos = 100),
        ).forEach { addConfirmedMessage(timeline, rows, it) }

        assertEquals(listOf(8L, 10L, 9L), rows.filter(::isMessage).map { it.messageId })
    }

    @Test
    fun catchUpBypassesShortCachedTailAndLoadsServerPagesUntilShortPage() = runTest {
        val serverMessages = (11L..15L).map { message(it) }
        val gateway = RecordingMessageGateway { cursor, limit ->
            serverMessages.filter { it.id > cursor }.take(limit)
        }
        val shortCachedTail = listOf(message(11))
        var cacheReads = 0
        val savedPages = mutableListOf<List<Long>>()
        val session = RegularChatSession(
            messages = gateway,
            cache = null,
            readAfterCache = { _, _, cursor, limit ->
                cacheReads++
                shortCachedTail.filter { it.id > cursor }.take(limit)
            },
            saveMessages = { _, _, page ->
                savedPages += page.map { it.id }
                page
            },
        )

        val loaded = session.catchUpAfter(CacheScope("test"), "chat", afterMessageId = 10, pageSize = 2).getOrThrow()

        assertEquals(listOf(11L, 12L, 13L, 14L, 15L), loaded.messages.map { it.id })
        assertFalse(loaded.hasMoreAfter)
        assertEquals(listOf(10L, 12L, 14L), gateway.cursors)
        assertEquals(0, cacheReads)
        assertEquals(listOf(listOf(11L, 12L), listOf(13L, 14L), listOf(15L)), savedPages)
    }

    @Test
    fun catchUpWithConfirmedEmptyHistoryProbesTheLatestPage() = runTest {
        val serverMessages = listOf(message(1), message(2))
        val gateway = RecordingMessageGateway { cursor, limit ->
            serverMessages.filter { it.id > cursor }.take(limit)
        }
        val session = RegularChatSession(messages = gateway, cache = null)

        val loaded = session.catchUpAfter(CacheScope("test"), "chat", afterMessageId = 0, pageSize = 30).getOrThrow()

        assertEquals(listOf(1L, 2L), loaded.messages.map { it.id })
        assertEquals(listOf(0L), gateway.cursors)
    }

    @Test
    fun catchUpSkipsRejectedMessagesAndAdvancesThroughTheServerPage() = runTest {
        val serverMessages = (11L..13L).map { message(it) }
        val gateway = RecordingMessageGateway { cursor, limit ->
            serverMessages.filter { it.id > cursor }.take(limit)
        }
        val scope = CacheScope("test")
        val session = RegularChatSession(
            messages = gateway,
            cache = null,
            saveMessages = { _, _, page -> page.filterNot { it.id == 12L } },
        )

        val catchUp = session.catchUpAfter(scope, "chat", afterMessageId = 10, pageSize = 2).getOrThrow()
        val latest = session.catchUpAfter(scope, "chat", afterMessageId = 0).getOrThrow()

        assertEquals(listOf(11L, 13L), catchUp.messages.map { it.id })
        assertEquals(listOf(11L, 13L), latest.messages.map { it.id })
        assertEquals(listOf(10L, 12L, 0L), gateway.cursors)
    }

    @Test
    fun catchUpUsesServerChronologyWhenNewerMessagesHaveLowerIds() = runTest {
        val messages = listOf(
            message(100, seconds = 100),
            message(90, seconds = 101),
            message(120, seconds = 102),
            message(80, seconds = 103),
        )
        val gateway = RecordingMessageGateway { cursor, limit ->
            messages.dropWhile { it.id != cursor }.take(limit + 1)
        }
        val session = RegularChatSession(messages = gateway, cache = null)

        val page = session.catchUpAfter(CacheScope("test"), "chat", afterMessageId = 100, pageSize = 2).getOrThrow()

        assertEquals(listOf(90L, 120L, 80L), page.messages.map { it.id })
        assertEquals(listOf(100L, 120L), gateway.cursors)
        assertFalse(page.hasMoreAfter)
    }

    @Test
    fun catchUpStopsAtPageLimitAndReportsRemainingTail() = runTest {
        val serverMessages = (11L..20L).map { message(it) }
        val gateway = RecordingMessageGateway { cursor, limit ->
            serverMessages.filter { it.id > cursor }.take(limit)
        }
        val session = RegularChatSession(messages = gateway, cache = null, saveMessages = { _, _, page -> page })

        val loaded = session.catchUpAfter(CacheScope("test"), "chat", afterMessageId = 10, pageSize = 2, maxPages = 2)
            .getOrThrow()

        assertEquals(listOf(11L, 12L, 13L, 14L), loaded.messages.map { it.id })
        assertTrue(loaded.hasMoreAfter)
        assertEquals(listOf(10L, 12L), gateway.cursors)
    }

    @Test
    fun catchUpRetriesDeletedCursorFromOlderConfirmedCursor() = runTest {
        val serverMessages = (101L..105L).map { message(it) }
        val gateway = RecordingMessageGateway(
            loadPage = { cursor, limit -> serverMessages.filter { it.id > cursor }.take(limit) },
            failure = { cursor -> if (cursor == 100L) messageNotFound() else null },
        )
        val session = RegularChatSession(messages = gateway, cache = null)

        val loaded = session.catchUpAfter(
            CacheScope("test"), "chat", afterMessageId = 100, pageSize = 2, fallbackAfterMessageId = 99,
        ).getOrThrow()

        assertEquals(listOf(101L, 102L, 103L, 104L, 105L), loaded.messages.map { it.id })
        assertEquals(listOf(100L, 99L, 102L, 104L), gateway.cursors)
    }

    @Test
    fun missingCursorWithoutOlderAnchorFallsBackToLatestPage() = runTest {
        val serverMessages = (101L..105L).map { message(it) }
        val gateway = RecordingMessageGateway(
            loadPage = { cursor, limit -> serverMessages.filter { it.id > cursor }.take(limit) },
            failure = { cursor -> if (cursor == 100L) messageNotFound() else null },
        )
        val session = RegularChatSession(messages = gateway, cache = null)

        val loaded = session.catchUpAfter(CacheScope("test"), "chat", afterMessageId = 100, pageSize = 2).getOrThrow()

        assertEquals(listOf(101L, 102L), loaded.messages.map { it.id })
        assertEquals(listOf(100L, 0L), gateway.cursors)
    }

    @Test
    fun missingOlderFallbackCursorUsesLatestPageOnce() = runTest {
        val serverMessages = (101L..105L).map { message(it) }
        val gateway = RecordingMessageGateway(
            loadPage = { cursor, limit -> serverMessages.filter { it.id > cursor }.take(limit) },
            failure = { cursor -> if (cursor == 100L || cursor == 99L) messageNotFound() else null },
        )
        val session = RegularChatSession(messages = gateway, cache = null)

        val loaded = session.catchUpAfter(
            CacheScope("test"), "chat", afterMessageId = 100, pageSize = 2, fallbackAfterMessageId = 99,
        ).getOrThrow()

        assertEquals(listOf(101L, 102L), loaded.messages.map { it.id })
        assertEquals(listOf(100L, 99L, 0L), gateway.cursors)
    }

    @Test
    fun anotherDeletedCursorKeepsTheVerifiedPrefixInsteadOfJumpingToTheLatestPage() = runTest {
        val gateway = RecordingMessageGateway(
            loadPage = { cursor, _ ->
                if (cursor == 99L) listOf(message(99), message(101), message(102))
                else listOf(message(200))
            },
            failure = { cursor -> if (cursor == 100L || cursor == 102L) messageNotFound() else null },
        )
        val session = RegularChatSession(messages = gateway, cache = null)

        val page = session.catchUpAfter(
            CacheScope("test"), "chat", afterMessageId = 100, pageSize = 2, fallbackAfterMessageId = 99,
        ).getOrThrow()

        assertEquals(listOf(101L), page.messages.map { it.id })
        assertTrue(page.hasMoreAfter)
        assertEquals(listOf(100L, 99L, 102L), gateway.cursors)
    }

    @Test
    fun catchUpDoesNotFallbackForAccessOrTransientFailures() = runTest {
        listOf(Status.PERMISSION_DENIED, Status.UNAVAILABLE).forEach { status ->
            val gateway = RecordingMessageGateway(
                loadPage = { _, _ -> emptyList() },
                failure = { cursor -> if (cursor == 100L) status.asRuntimeException() else null },
            )
            val session = RegularChatSession(messages = gateway, cache = null)

            val result = session.catchUpAfter(CacheScope("test"), "chat", afterMessageId = 100, fallbackAfterMessageId = 99)

            assertTrue(result.isFailure)
            assertEquals(listOf(100L), gateway.cursors)
        }
    }

    @Test
    fun normalForwardPaginationStillUsesCacheFirst() = runTest {
        val gateway = RecordingMessageGateway { _, _ -> emptyList() }
        val session = RegularChatSession(
            messages = gateway,
            cache = null,
            readAfterCache = { _, _, _, _ -> listOf(message(11)) },
        )

        val page = session.after(CacheScope("test"), "chat", afterMessageId = 10, pageSize = 30).getOrThrow()

        assertEquals(listOf(11L), page.messages.map { it.id })
        assertFalse(page.hasMoreAfter)
        assertEquals(emptyList<Long>(), gateway.cursors)
    }

    @Test
    fun offlineNavigationReadsCachedPagesAndStopsAtCacheBoundary() = runTest {
        val gateway = RecordingMessageGateway { _, _ -> error("Offline history must not request messages") }
        val scope = CacheScope("test")
        val session = RegularChatSession(
            messages = gateway,
            cache = null,
            readAfterCache = { _, _, cursor, _ -> if (cursor == 10L) listOf(message(11)) else emptyList() },
        )

        val page = session.after(scope, "chat", 10, preferCache = false, cacheOnly = true).getOrThrow()
        val end = session.after(scope, "chat", 11, preferCache = false, cacheOnly = true).getOrThrow()
        val start = session.before(scope, "chat", 10, preferCache = false, cacheOnly = true).getOrThrow()

        assertEquals(listOf(11L), page.messages.map { it.id })
        assertTrue(end.messages.isEmpty())
        assertTrue(start.messages.isEmpty())
        assertEquals(emptyList<Long>(), gateway.cursors)
    }

    private fun message(id: Long, seconds: Long = id, nanos: Int = 0): Shared.Message =
        Shared.Message.newBuilder()
            .setId(id)
            .setSentAt(Timestamp.newBuilder().setSeconds(seconds).setNanos(nanos).build())
            .build()

    private fun messageNotFound(): Throwable {
        val trailers = Metadata().apply {
            put(Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER), MessageErrorCodes.MESSAGE_NOT_FOUND)
        }
        return Status.NOT_FOUND.asRuntimeException(trailers)
    }

    private fun addConfirmedMessage(
        timeline: ConfirmedMessageTimeline,
        rows: MutableList<MessageItem>,
        message: Shared.Message,
    ) {
        timeline.upsert(message)
        insertMessageInChronologicalOrder(
            target = rows,
            message = message,
            item = MessageItem(
                messageId = message.id,
                senderId = message.senderId,
                text = "",
                timestamp = message.sentAt.seconds * 1000,
                attachments = emptyList(),
            ),
            messageForId = timeline::message,
            startOfDay = { it / 86_400_000L },
            dateSeparator = { MessageItem.createDateSeparator("day:$it") },
        )
    }

    private fun isMessage(item: MessageItem): Boolean =
        item.type == MessageType.MESSAGE || item.type == MessageType.SYSTEM

    private class RecordingMessageGateway(
        private val failure: (Long) -> Throwable? = { null },
        private val loadPage: (Long, Int) -> List<Shared.Message>,
    ) : MessageGateway {
        val cursors = mutableListOf<Long>()

        override suspend fun loadMessages(
            chatId: String,
            fromMessageId: Long,
            offsetBefore: Int,
            offsetAfter: Int,
            count: Int,
        ): Result<List<Shared.Message>> {
            cursors += fromMessageId
            failure(fromMessageId)?.let { return Result.failure(it) }
            return Result.success(loadPage(fromMessageId, if (fromMessageId > 0L) offsetAfter else count))
        }

        override suspend fun sendMessage(
            chatId: String,
            text: String,
            fileIds: List<String>,
            replyToMessageId: Long,
            forwardedMessageIds: List<Long>,
            clientOperationId: String?,
            replyQuote: Shared.ReplyQuote?,
        ): Result<Shared.Message> = unused()

        override suspend fun sendFirstFederatedMessage(
            userUuid: String,
            text: String,
            clientOperationId: String,
        ): Result<FederatedSendReceipt> = unused()

        override suspend fun editMessage(messageId: Long, text: String, fileIds: List<String>): Result<Shared.Message> = unused()
        override suspend fun deleteMessage(messageId: Long): Result<Unit> = unused()
        override suspend fun markAsRead(messageIds: List<Long>): Result<Unit> = unused()
        override suspend fun markChatAsReadUpTo(chatId: String, upToMessageId: Long): Result<Boolean> = unused()
        override suspend fun chatInfo(chatId: String): Result<ChatInfo> = unused()
        override suspend fun pinnedMessages(chatId: String, offset: Int, size: Int): Result<PinnedMessagePage> = unused()
        override suspend fun pinMessage(chatId: String, messageId: Long): Result<Shared.PinnedMessageInfo> = unused()
        override suspend fun unpinMessage(chatId: String, messageId: Long): Result<Unit> = unused()
        override suspend fun unpinAllMessages(chatId: String): Result<Int> = unused()
        override suspend fun attachments(
            chatId: String,
            type: Shared.MessageAttachmentType,
            pageSize: Int,
            fileNameQuery: String,
        ): Result<List<barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo>> = unused()

        private fun <T> unused(): Result<T> = Result.failure(UnsupportedOperationException("unused test gateway method"))
    }
}
