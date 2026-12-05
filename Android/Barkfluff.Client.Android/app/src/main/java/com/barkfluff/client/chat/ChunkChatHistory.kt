package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.domain.gateway.MessageGateway
import com.barkfluff.client.grpc.MessageErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode
import com.barkfluff.client.history.ChatHistoryTimeline
import com.barkfluff.client.history.HistoryChatKey
import com.barkfluff.client.history.HistoryReadStates
import com.barkfluff.client.history.HistoryReplyPreviews
import com.barkfluff.client.history.HistoryTargetLookup
import com.barkfluff.client.history.MessageHistorySession
import com.barkfluff.client.history.RegularHistorySlots
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/**
 * Связка экрана обычного чата с историей по чанкам: окно, прочтения и превью ответов. Экран получает
 * готовые сообщения и не знает о кеше, координаторе и legacy-запросах. Все вызовы сериализуются внутри
 * [ChatHistoryTimeline]; ошибки отдаются как есть, решение о fallback принимает экран.
 */
class ChunkChatHistory(
    session: MessageHistorySession,
    chatId: String,
    messages: MessageGateway,
) {
    private val chat = HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_REGULAR)
    private val lookup = HistoryTargetLookup<Shared.Message> { messageId -> aroundLegacy(messages, chatId, messageId) }
    private val timeline = ChatHistoryTimeline(chat, session.store, session.coordinator, lookup, RegularHistorySlots)
    private val readStates = HistoryReadStates(chat, session.remote)
    private val replyPreviews = HistoryReplyPreviews(chat, session.store, lookup)

    /** Чат закоммичен или стал недоступен в кеше: окно нужно перечитать. */
    val committed: Flow<Unit> = session.coordinator.committed.filter { it == chat }.map { }

    suspend fun cached() = timeline.cached()
    suspend fun open() = timeline.openLatest()
    suspend fun resync() = timeline.resync()
    suspend fun refresh() = timeline.refresh()
    suspend fun loadOlder() = timeline.loadOlder()
    suspend fun loadNewer() = timeline.loadNewer()
    suspend fun jumpTo(messageId: Long, requireSync: Boolean = true) = timeline.jumpTo(messageId, requireSync)

    /** Прочтения ID окна пакетами; true — у какого-либо сообщения набор читателей вырос. */
    suspend fun refreshReads(messageIds: List<Long>): Boolean = readStates.refresh(messageIds)

    /** Live-прочтение из Updates: объединяется с накопленным, не откатывается. */
    fun applyLiveRead(messageId: Long, readBy: List<Long>) = readStates.applyLive(messageId, readBy)

    /** Сообщения с накопленными прочтениями; кеш не меняется. */
    fun withKnownReads(messages: List<Shared.Message>): List<Shared.Message> = readStates.apply(messages)

    /** Превью для ответов без встроенного превью: ключ — ID сообщения-ответа. Оригиналы ищутся параллельно внутри лимита. */
    suspend fun replyPreviewsFor(messages: List<Shared.Message>): Map<Long, Shared.ReplyInfo> = coroutineScope {
        messages
            .filter { it.replyToMessageId > 0L && !it.hasReplyTo() }
            .map { message -> async { replyPreviews.resolve(message.replyToMessageId)?.let { message.id to it } } }
            .awaitAll()
            .filterNotNull()
            .toMap()
    }

    /** Смена аккаунта или выход: прочтения и превью не переходят в другое поколение. */
    suspend fun reset() {
        readStates.reset()
        replyPreviews.reset()
    }

    private suspend fun aroundLegacy(
        messages: MessageGateway,
        chatId: String,
        messageId: Long,
    ): Result<List<Shared.Message>> = messages
        .loadMessages(chatId, fromMessageId = messageId, offsetBefore = LOOKUP_RADIUS, offsetAfter = LOOKUP_RADIUS)
        .recoverCatching { error ->
            // Сообщения нет на сервере: это ответ «цели нет», а не ошибка сети.
            if (error.grpcErrorCode().equals(MessageErrorCodes.MESSAGE_NOT_FOUND, ignoreCase = true)) emptyList()
            else throw error
        }

    private companion object {
        /** Окно legacy-запроса только для определения serverSequence цели. */
        const val LOOKUP_RADIUS = 10
    }
}
