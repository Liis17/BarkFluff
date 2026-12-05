package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.shared.Shared
import io.grpc.Status
import kotlinx.coroutines.CancellationException

/**
 * Прочтения окна истории. Контент и прочтения хранятся отдельно: ответ GetMessageReadStates не меняет
 * кеш сообщений и не инвалидирует хеш чанка.
 *
 * Наборы читателей объединяются монотонно: прочтение, пришедшее live-событием во время запроса, не
 * откатывается более старым ответом. Поколение [reset] (выход, смена аккаунта, сброс чата) отбрасывает
 * ответы, начатые до него.
 */
class HistoryReadStates(
    private val chat: HistoryChatKey,
    private val remote: MessageHistoryRemote,
) {
    private var generation = 0L
    private val readers = mutableMapOf<Long, MutableSet<Long>>()
    private val federatedReaders = mutableMapOf<Long, MutableSet<String>>()

    /** Live-watermark приватного чата по каждому читателю: последний прочитанный ID. Растёт монотонно. */
    private val privateWatermarks = mutableMapOf<Long, Long>()

    /** Сбрасывает накопленные прочтения и watermark и отменяет незавершённые ответы текущего поколения. */
    fun reset() {
        generation++
        readers.clear()
        federatedReaders.clear()
        privateWatermarks.clear()
    }

    /**
     * Live-watermark приватного чата из PrivateMessagesReadEvent: читатель [userId] прочитал все сообщения
     * с ID ≤ [lastReadMessageId]. Значение только растёт: более старое событие не откатывает прочтение.
     */
    fun applyPrivateWatermark(userId: Long, lastReadMessageId: Long) {
        require(chat.chatType == Shared.ChatType.CHAT_TYPE_PRIVATE) { "watermark applies to private chats only" }
        if (lastReadMessageId > (privateWatermarks[userId] ?: 0L)) privateWatermarks[userId] = lastReadMessageId
    }

    /**
     * Локальные читатели сообщения: накопленные прочтения и, для приватного чата, пользователи, чей watermark
     * покрывает [messageId]. Ответ сервера уже включён в накопленные прочтения через [refresh].
     */
    fun readersOf(messageId: Long): Set<Long> {
        val result = readers[messageId].orEmpty().toMutableSet()
        privateWatermarks.forEach { (userId, watermark) -> if (messageId <= watermark) result += userId }
        return result
    }

    /** Live-событие Updates с полным набором локальных читателей: объединяется, не заменяет. */
    fun applyLive(messageId: Long, readBy: Collection<Long>, federatedReadBy: Collection<String> = emptyList()) {
        merge(messageId, readBy, federatedReadBy)
    }

    /** Копии сообщений с накопленными прочтениями. Кеш не меняется; сообщения без прочтений возвращаются как есть. */
    fun apply(messages: List<Shared.Message>): List<Shared.Message> = messages.map { message ->
        val known = readers[message.id]
        val knownFederated = federatedReaders[message.id]
        if (known == null && knownFederated == null) {
            message
        } else {
            message.toBuilder()
                .clearReadBy()
                .addAllReadBy((known.orEmpty() + message.readByList).distinct().sorted())
                .clearFederatedReadBy()
                .addAllFederatedReadBy((knownFederated.orEmpty() + message.federatedReadByList).distinct().sorted())
                .build()
        }
    }

    /**
     * Пакетно восстанавливает прочтения ID (батчи до [MAX_BATCH] ID). Возвращает true, если набор
     * какого-либо сообщения вырос. Ответ, пришедший после [reset], отбрасывается.
     */
    suspend fun refresh(messageIds: Collection<Long>): Boolean {
        val ids = messageIds.filter { it > 0L }.distinct()
        val startedAt = generation
        var changed = false
        for (batch in ids.chunked(MAX_BATCH)) {
            if (fetch(batch, startedAt)) changed = true
        }
        return changed
    }

    /** Один батч; при RESOURCE_EXHAUSTED делится пополам, пока не станет одним ID. */
    private suspend fun fetch(ids: List<Long>, startedAt: Long): Boolean {
        val response = try {
            remote.readStates(chat, ids)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!error.isResourceExhausted()) throw error
            if (ids.size <= 1) return false
            val half = ids.size / 2
            val left = fetch(ids.subList(0, half).toList(), startedAt)
            val right = fetch(ids.subList(half, ids.size).toList(), startedAt)
            return left || right
        }
        if (startedAt != generation) return false
        if (response.result == MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNAVAILABLE) {
            throw HistoryChatUnavailableException(chat)
        }
        var changed = false
        response.readStatesList.forEach { state ->
            if (merge(state.messageId, state.readByList, state.federatedReadByList)) changed = true
        }
        return changed
    }

    private fun merge(messageId: Long, readBy: Collection<Long>, federatedReadBy: Collection<String>): Boolean {
        val localBefore = readers[messageId]?.size ?: 0
        val federatedBefore = federatedReaders[messageId]?.size ?: 0
        if (readBy.isNotEmpty()) readers.getOrPut(messageId) { mutableSetOf() }.addAll(readBy)
        if (federatedReadBy.isNotEmpty()) federatedReaders.getOrPut(messageId) { mutableSetOf() }.addAll(federatedReadBy)
        return (readers[messageId]?.size ?: 0) > localBefore || (federatedReaders[messageId]?.size ?: 0) > federatedBefore
    }

    private companion object {
        const val MAX_BATCH = HistoryLimits.MAX_READ_STATE_IDS
    }
}

/** grpc-kotlin отдаёт статус как StatusException, поэтому код берётся из любого исключения статуса. */
private fun Exception.isResourceExhausted(): Boolean =
    Status.fromThrowable(this).code == Status.Code.RESOURCE_EXHAUSTED
