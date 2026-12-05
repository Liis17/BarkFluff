package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryFrame
import barkfluff.shared.Shared
import kotlinx.coroutines.flow.Flow

/** Слотов в сформированном чанке; см. Obsidian Backend/Messages-ChunkHistory-ClientGuide. */
internal const val HISTORY_CHUNK_SLOTS = 50L

/** Последние слоты истории всегда остаются хвостом, пока за ними не появится 20 более новых. */
internal const val HISTORY_TAIL_RESERVE = 20L

/** Ключ чата в кеше истории. Секретные чаты сюда не попадают: их историю кеш не хранит. */
data class HistoryChatKey(val chatId: String, val chatType: Shared.ChatType) {
    init {
        require(chatType == Shared.ChatType.CHAT_TYPE_REGULAR || chatType == Shared.ChatType.CHAT_TYPE_PRIVATE) {
            "History sync supports only regular and private chats"
        }
    }
}

/**
 * Курсор чата, сохранённый вместе с чанками. [lastChunkId] — последний полностью сохранённый сформированный
 * чанк; хвост им не является. [observedRevision] — наблюдаемая ревизия: более старые кадры отбрасываются.
 */
data class HistoryAnchor(
    val serverScopeId: String,
    val lastChunkId: Long,
    val lastChunkHash: String,
    val observedRevision: Long,
    val highWater: Long,
)

/**
 * Чанк истории. [chunkId] = 0 — изменяемый хвост. Слоты идут подряд по [firstSequence]..[lastSequence],
 * удалённые сообщения сохраняются как tombstone без содержимого. Для приватного чата заполнен [privateMessages].
 */
data class HistoryChunk(
    val chunkId: Long,
    val firstSequence: Long,
    val lastSequence: Long,
    val hash: String,
    val messages: List<Shared.Message> = emptyList(),
    val privateMessages: List<Shared.EncryptedMessage> = emptyList(),
) {
    val slotCount: Long get() = maxOf(0L, lastSequence - firstSequence + 1)
}

/**
 * Атомарная запись страницы. [formedChunks] — сформированные чанки по возрастанию. [tail] заменяет хвост
 * только если страница авторитетна. [dropTail] удаляет старый хвост без замены (частичная страница).
 * [anchor] = null — запись ревалидации одного чанка, курсор не меняется.
 */
data class HistoryPageCommit(
    val formedChunks: List<HistoryChunk>,
    val tail: HistoryChunk?,
    val dropTail: Boolean,
    val anchor: HistoryAnchor?,
)

/**
 * Локальное хранилище истории одного аккаунта (endpoint+account). Реализация в приложении — Room;
 * все методы записи атомарны. Данные чатов разделены по чату и типу, чанки — по номеру.
 */
interface MessageHistoryStore {
    suspend fun anchor(chat: HistoryChatKey): HistoryAnchor?
    suspend fun chunkHash(chat: HistoryChatKey, chunkId: Long): String?
    suspend fun chunks(chat: HistoryChatKey, chunkIds: Collection<Long>): List<HistoryChunk>

    /** Сохранённый слот обычного сообщения по его ID (включая tombstone), либо null, если в кеше его нет. */
    suspend fun findMessage(chat: HistoryChatKey, messageId: Long): Shared.Message?

    /** Сохранённый слот приватного сообщения (шифротекст) по его ID, либо null. */
    suspend fun findPrivateMessage(chat: HistoryChatKey, messageId: Long): Shared.EncryptedMessage?
    suspend fun commit(chat: HistoryChatKey, commit: HistoryPageCommit)
    suspend fun purgeChat(chat: HistoryChatKey)
    suspend fun purgeAll()
}

/** Один курсор запроса: сохранённый anchor плюс ревизия предыдущей страницы для продолжения. */
data class HistoryCursorRequest(
    val chat: HistoryChatKey,
    val serverScopeId: String,
    val lastChunkId: Long,
    val lastChunkHash: String,
    val hasCache: Boolean,
    val expectedRevision: Long,
)

/** Сетевой слой истории. Потоки отдают кадры в порядке сервера; отмена корутины закрывает stream. */
interface MessageHistoryRemote {
    fun sync(cursors: List<HistoryCursorRequest>, maxChunksPerChat: Int, follow: Boolean): Flow<MessageHistoryFrame>
    fun validate(chat: HistoryChatKey, serverScopeId: String, chunkId: Long, knownHash: String): Flow<MessageHistoryFrame>
    suspend fun readStates(chat: HistoryChatKey, messageIds: List<Long>): GetMessageReadStatesResponse
}

/** Сервер не реализует историю по чанкам (только явный UNIMPLEMENTED); клиент уходит на старый путь. */
class MessageHistoryUnsupportedException(message: String) : IllegalStateException(message)

/** Нарушен контракт кадров или границ чанка. Страница не записывается, чат повторяется позже. */
class MessageHistoryProtocolException(message: String) : IllegalStateException(message)

/** Номер последнего сформированного чанка при [highWater] слотах: 70 слотов дают один чанк, хвост — 20. */
internal fun lastFormedChunkId(highWater: Long): Long =
    maxOf(0L, Math.floorDiv(highWater - HISTORY_TAIL_RESERVE, HISTORY_CHUNK_SLOTS))
