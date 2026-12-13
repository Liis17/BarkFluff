package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.domain.gateway.MessageGateway
import com.barkfluff.client.grpc.MessageErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode

internal class ConfirmedMessageTimeline {
    private val messagesById = mutableMapOf<Long, Shared.Message>()

    fun replace(messages: Iterable<Shared.Message>) {
        messagesById.clear()
        messages.forEach(::upsert)
    }

    fun upsert(message: Shared.Message) {
        if (message.isDeleted) remove(message.id) else messagesById[message.id] = message
    }

    fun remove(messageId: Long) {
        messagesById.remove(messageId)
    }

    fun message(messageId: Long): Shared.Message? = messagesById[messageId]

    fun messages(): List<Shared.Message> = messagesById.values.sortedWith(messageChronologicalOrder)
}

/**
 * Deep module for a regular-chat timeline. It owns cache-first reads and cursor semantics; the
 * ViewModel only turns returned protobuf messages into immutable UI rows.
 */
class RegularChatSession(
    private val messages: MessageGateway,
    private val cache: ChatCacheRepository?,
    private val readAfterCache: suspend (CacheScope, String, Long, Int) -> List<Shared.Message> =
        { scope, chatId, afterMessageId, limit ->
            cache?.messagesAfter(scope, chatId, afterMessageId, limit).orEmpty()
        },
    private val saveMessages: suspend (CacheScope, String, List<Shared.Message>) -> List<Shared.Message> =
        { scope, chatId, page -> cache?.saveMessages(scope, chatId, page) ?: page },
) {
    data class Page(
        val messages: List<Shared.Message>,
        val hasMoreBefore: Boolean,
        val hasMoreAfter: Boolean,
        val fromCache: Boolean = false,
    )

    suspend fun cached(scope: CacheScope?, chatId: String, pageSize: Int = 30): List<Shared.Message> =
        scope?.let { cache?.latestMessages(it, chatId, pageSize) }.orEmpty()

    suspend fun initial(
        scope: CacheScope?,
        chatId: String,
        firstUnreadMessageId: Long = 0L,
        pageSize: Int = 30,
    ): Result<Page> {
        val cached = scope?.let { cache?.latestMessages(it, chatId, pageSize) }.orEmpty()
        if (cached.isNotEmpty()) {
            return Result.success(Page(cached, hasMoreBefore = cached.size >= pageSize, hasMoreAfter = false, fromCache = true))
        }
        return messages.loadMessages(
            chatId = chatId,
            fromMessageId = firstUnreadMessageId,
            offsetBefore = if (firstUnreadMessageId > 0L) 15 else 0,
            offsetAfter = if (firstUnreadMessageId > 0L) pageSize else 0,
            count = if (firstUnreadMessageId > 0L) pageSize else pageSize,
        ).map { loaded ->
            val accepted = scope?.let { saveMessages(it, chatId, loaded) } ?: loaded
            Page(
                messages = accepted,
                hasMoreBefore = loaded.size >= if (firstUnreadMessageId > 0L) 15 else pageSize,
                hasMoreAfter = firstUnreadMessageId > 0L,
            )
        }
    }

    suspend fun before(
        scope: CacheScope?,
        chatId: String,
        beforeMessageId: Long,
        pageSize: Int = 30,
        preferCache: Boolean = true,
        cacheOnly: Boolean = false,
    ): Result<Page> {
        if (beforeMessageId <= 0L) return Result.success(Page(emptyList(), false, false, true))
        val cached = if (preferCache || cacheOnly) {
            scope?.let { cache?.messagesBefore(it, chatId, beforeMessageId, pageSize) }.orEmpty()
        } else emptyList()
        if (cacheOnly || cached.isNotEmpty()) {
            return Result.success(Page(cached, cached.size >= pageSize, hasMoreAfter = true, fromCache = true))
        }
        return messages.loadMessages(chatId, beforeMessageId, offsetBefore = pageSize, offsetAfter = 0).map { loaded ->
            val accepted = scope?.let { saveMessages(it, chatId, loaded) } ?: loaded
            Page(accepted, loaded.size >= pageSize, hasMoreAfter = true)
        }
    }

    suspend fun after(
        scope: CacheScope?,
        chatId: String,
        afterMessageId: Long,
        pageSize: Int = 30,
        preferCache: Boolean = true,
        cacheOnly: Boolean = false,
    ): Result<Page> {
        if (afterMessageId <= 0L) return Result.success(Page(emptyList(), false, false, true))
        val cached = if (preferCache || cacheOnly) {
            scope?.let { readAfterCache(it, chatId, afterMessageId, pageSize) }.orEmpty()
        } else emptyList()
        if (cacheOnly || cached.isNotEmpty()) {
            return Result.success(Page(cached, hasMoreBefore = true, hasMoreAfter = cached.size >= pageSize, fromCache = true))
        }
        return messages.loadMessages(chatId, afterMessageId, offsetBefore = 0, offsetAfter = pageSize).map { loaded ->
            val accepted = scope?.let { saveMessages(it, chatId, loaded) } ?: loaded
            Page(accepted, hasMoreBefore = true, hasMoreAfter = loaded.size >= pageSize)
        }
    }

    suspend fun catchUpAfter(
        scope: CacheScope?,
        chatId: String,
        afterMessageId: Long,
        pageSize: Int = 30,
        maxPages: Int = 10,
        fallbackAfterMessageId: Long = 0L,
    ): Result<Page> {
        // Ограничение страниц: после долгого отсутствия в активном чате не тянем всю историю
        // в память одним проходом — остаток догружается обычной пагинацией вниз.
        val loaded = linkedMapOf<Long, Shared.Message>()
        var cursor = afterMessageId.coerceAtLeast(0L)
        var hasMoreAfter = false
        var pageIndex = 0
        var retriedDeletedCursor = false
        while (pageIndex < maxPages) {
            if (cursor == 0L) {
                val latest = latestPage(scope, chatId, pageSize)
                if (latest.isFailure) return Result.failure(latest.exceptionOrNull()!!)
                val page = latest.getOrThrow()
                page.messages.filter { it.id > 0L }.forEach { loaded[it.id] = it }
                return Result.success(page.copy(messages = loaded.values.sortedWith(messageChronologicalOrder)))
            }

            val pageResult = messages.loadMessages(chatId, cursor, offsetBefore = 0, offsetAfter = pageSize)
            if (pageResult.isFailure) {
                val error = pageResult.exceptionOrNull()!!
                if (!isMissingMessageCursor(error)) return Result.failure(error)
                loaded.remove(cursor)
                val olderCursor = loaded.values.maxWithOrNull(messageChronologicalOrder)?.id
                    ?: fallbackAfterMessageId.takeIf { it > 0L && it != cursor }
                if (retriedDeletedCursor && loaded.isNotEmpty()) {
                    // Keep the contiguous prefix so forward pagination can resume from it.
                    hasMoreAfter = true
                    break
                }
                cursor = if (retriedDeletedCursor) 0L else olderCursor ?: 0L
                retriedDeletedCursor = true
                continue
            }

            // The server orders by timestamp and ID and includes the reference row in the response.
            val page = pageResult.getOrThrow()
            val accepted = scope?.let { saveMessages(it, chatId, page) } ?: page
            val newerMessages = page.filter { it.id > 0L && it.id != cursor }
            hasMoreAfter = newerMessages.size >= pageSize
            if (newerMessages.isEmpty()) break
            accepted.filter { it.id > 0L && it.id != cursor }.forEach { loaded[it.id] = it }
            cursor = newerMessages.maxWith(messageChronologicalOrder).id
            pageIndex++
            if (!hasMoreAfter) break
        }

        return Result.success(Page(loaded.values.sortedWith(messageChronologicalOrder), hasMoreBefore = true, hasMoreAfter = hasMoreAfter))
    }

    private suspend fun latestPage(scope: CacheScope?, chatId: String, pageSize: Int): Result<Page> =
        messages.loadMessages(chatId, fromMessageId = 0L, count = pageSize).map { page ->
            val accepted = scope?.let { saveMessages(it, chatId, page) } ?: page
            Page(accepted, hasMoreBefore = page.size >= pageSize, hasMoreAfter = false)
        }

    private fun isMissingMessageCursor(error: Throwable): Boolean =
        error.grpcErrorCode().equals(MessageErrorCodes.MESSAGE_NOT_FOUND, ignoreCase = true)

    suspend fun cacheMessage(scope: CacheScope?, chatId: String, message: Shared.Message) {
        scope?.let { saveMessages(it, chatId, listOf(message)) }
    }

    suspend fun markRead(messageIds: List<Long>): Result<Unit> =
        if (messageIds.isEmpty()) Result.success(Unit) else messages.markAsRead(messageIds)
}
