package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.grpc.MessageErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode
import com.barkfluff.client.history.ChatHistoryTimeline
import com.barkfluff.client.history.HistoryChatKey
import com.barkfluff.client.history.HistoryTargetLookup
import com.barkfluff.client.history.MessageHistorySession
import com.barkfluff.client.history.PrivateHistorySlots
import com.barkfluff.client.repository.PrivateChatRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/**
 * Связка приватного экрана с историей по чанкам: окно из шифротекстов. Окно возвращает серверные слоты без
 * расшифровки: текст получает экран через [PrivateChatRepository] и держит только в памяти. Прочтения приватного
 * чата окно не запрашивает. Legacy-поиск цели через [PrivateChatRepository.listEncryptedMessages] нужен только для
 * serverSequence и не требует ключа.
 */
class PrivateChunkChatHistory(
    session: MessageHistorySession,
    private val chatId: String,
    private val repo: PrivateChatRepository,
) {
    private val chat = HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_PRIVATE)
    private val lookup = HistoryTargetLookup<Shared.EncryptedMessage> { messageId -> aroundLegacy(messageId) }
    private val timeline = ChatHistoryTimeline(chat, session.store, session.coordinator, lookup, PrivateHistorySlots)

    /** Приватный чат закоммичен или стал недоступен в кеше: окно нужно перечитать. */
    val committed: Flow<Unit> = session.coordinator.committed.filter { it == chat }.map { }

    suspend fun cached() = timeline.cached()
    suspend fun open() = timeline.openLatest()
    suspend fun resync() = timeline.resync()
    suspend fun refresh() = timeline.refresh()
    suspend fun loadOlder() = timeline.loadOlder()
    suspend fun loadNewer() = timeline.loadNewer()
    suspend fun jumpTo(messageId: Long, requireSync: Boolean = true) = timeline.jumpTo(messageId, requireSync)

    private suspend fun aroundLegacy(messageId: Long): Result<List<Shared.EncryptedMessage>> = repo
        .listEncryptedMessages(chatId, fromMessageId = messageId, offsetBefore = LOOKUP_RADIUS, offsetAfter = LOOKUP_RADIUS)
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
