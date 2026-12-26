package com.barkfluff.client.cache

import androidx.room.withTransaction
import barkfluff.shared.Shared
import com.barkfluff.client.history.HistoryAnchor
import com.barkfluff.client.history.HistoryChatKey
import com.barkfluff.client.history.HistoryChunk
import com.barkfluff.client.history.HistoryPageCommit
import com.barkfluff.client.history.MessageHistoryStore
import com.barkfluff.client.send.MediaDimensions
import com.barkfluff.client.send.applyKnownOutgoingMediaDimensions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Постоянный кеш истории по чанкам одного аккаунта ([scopeId] = CacheScope) поверх Room v13.
 * Страница записывается одной транзакцией: хвост, сформированные чанки и курсор либо появляются все вместе,
 * либо не появляются. Приватные слоты хранят только серверный шифротекст и метаданные, ключей здесь нет.
 */
internal class RoomMessageHistoryStore(
    private val scopeId: String,
    private val database: suspend () -> ChatCacheDatabase,
) : MessageHistoryStore {

    override suspend fun anchor(chat: HistoryChatKey): HistoryAnchor? =
        database().chatHistoryDao().state(scopeId, chat.chatId, chat.chatType.number)?.toDomain()

    override suspend fun chunkHash(chat: HistoryChatKey, chunkId: Long): String? =
        database().chatHistoryDao().chunkHash(scopeId, chat.chatId, chat.chatType.number, chunkId)

    override suspend fun chunks(chat: HistoryChatKey, chunkIds: Collection<Long>): List<HistoryChunk> {
        if (chunkIds.isEmpty()) return emptyList()
        val db = database()
        val dao = db.chatHistoryDao()
        val ids = chunkIds.distinct()
        val headers = dao.chunks(scopeId, chat.chatId, chat.chatType.number, ids)
        val slotsByChunk = dao.slots(scopeId, chat.chatId, chat.chatType.number, ids).groupBy { it.chunkId }
        // Разбор protobuf до 200 слотов не выполняется на вызывающем потоке: экран может быть на Main.
        return withContext(Dispatchers.Default) {
            headers.sortedBy { it.chunkId }.map { header ->
                header.toDomain(slotsByChunk[header.chunkId].orEmpty())
            }.withCachedMediaDimensions { messageIds ->
                db.cacheDao().messagesByIds(scopeId, chat.chatId, messageIds)
            }
        }
    }

    override suspend fun findMessage(chat: HistoryChatKey, messageId: Long): Shared.Message? {
        val slot = findSlot(chat, messageId, PAYLOAD_REGULAR) ?: return null
        return Shared.Message.parseFrom(slot.payload)
    }

    override suspend fun findPrivateMessage(chat: HistoryChatKey, messageId: Long): Shared.EncryptedMessage? {
        val slot = findSlot(chat, messageId, PAYLOAD_PRIVATE) ?: return null
        return Shared.EncryptedMessage.parseFrom(slot.payload)
    }

    private suspend fun findSlot(chat: HistoryChatKey, messageId: Long, payloadKind: Int): CachedHistorySlotEntity? =
        database().chatHistoryDao().slotByMessageId(scopeId, chat.chatId, chat.chatType.number, messageId, payloadKind)

    override suspend fun commit(chat: HistoryChatKey, commit: HistoryPageCommit) {
        val db = database()
        db.withTransaction {
            val dao = db.chatHistoryDao()
            if (commit.dropTail) {
                dao.deleteChunkSlots(scopeId, chat.chatId, chat.chatType.number, TAIL_CHUNK_ID)
                dao.deleteChunk(scopeId, chat.chatId, chat.chatType.number, TAIL_CHUNK_ID)
            }
            commit.tail?.let { writeChunk(dao, chat, it) }
            commit.formedChunks.forEach { writeChunk(dao, chat, it) }
            commit.anchor?.let { dao.upsertState(it.toEntity(chat)) }
        }
    }

    override suspend fun purgeChat(chat: HistoryChatKey) {
        val db = database()
        db.withTransaction {
            val dao = db.chatHistoryDao()
            dao.deleteChatSlots(scopeId, chat.chatId, chat.chatType.number)
            dao.deleteChatChunks(scopeId, chat.chatId, chat.chatType.number)
            dao.deleteState(scopeId, chat.chatId, chat.chatType.number)
        }
    }

    override suspend fun purgeAll() {
        val db = database()
        db.withTransaction {
            val dao = db.chatHistoryDao()
            dao.deleteScopeSlots(scopeId)
            dao.deleteScopeChunks(scopeId)
            dao.deleteScopeStates(scopeId)
        }
    }

    private suspend fun writeChunk(dao: ChatHistoryDao, chat: HistoryChatKey, chunk: HistoryChunk) {
        val chatType = chat.chatType.number
        // Замена чанка целиком: старые слоты удаляются до вставки, чтобы не остались лишние tombstone-строки.
        dao.deleteChunkSlots(scopeId, chat.chatId, chatType, chunk.chunkId)
        dao.insertChunks(
            listOf(
                CachedHistoryChunkEntity(
                    scopeId = scopeId,
                    chatId = chat.chatId,
                    chatType = chatType,
                    chunkId = chunk.chunkId,
                    firstSequence = chunk.firstSequence,
                    lastSequence = chunk.lastSequence,
                    hash = chunk.hash,
                ),
            ),
        )
        val slots = chunk.messages.map { message ->
            CachedHistorySlotEntity(
                scopeId = scopeId,
                chatId = chat.chatId,
                chatType = chatType,
                chunkId = chunk.chunkId,
                sequence = message.serverSequence,
                messageId = message.id,
                deleted = message.isDeleted,
                payloadKind = PAYLOAD_REGULAR,
                payload = message.toByteArray(),
            )
        } + chunk.privateMessages.map { message ->
            CachedHistorySlotEntity(
                scopeId = scopeId,
                chatId = chat.chatId,
                chatType = chatType,
                chunkId = chunk.chunkId,
                sequence = message.serverSequence,
                messageId = message.id,
                deleted = message.isDeleted,
                payloadKind = PAYLOAD_PRIVATE,
                payload = message.toByteArray(),
            )
        }
        if (slots.isNotEmpty()) dao.insertSlots(slots)
    }

    private fun CachedHistoryChatStateEntity.toDomain() = HistoryAnchor(
        serverScopeId = serverScopeId,
        lastChunkId = lastChunkId,
        lastChunkHash = lastChunkHash,
        observedRevision = observedRevision,
        highWater = highWater,
    )

    private fun HistoryAnchor.toEntity(chat: HistoryChatKey) = CachedHistoryChatStateEntity(
        scopeId = scopeId,
        chatId = chat.chatId,
        chatType = chat.chatType.number,
        serverScopeId = serverScopeId,
        lastChunkId = lastChunkId,
        lastChunkHash = lastChunkHash,
        observedRevision = observedRevision,
        highWater = highWater,
    )

    private fun CachedHistoryChunkEntity.toDomain(slots: List<CachedHistorySlotEntity>): HistoryChunk {
        val regular = slots.filter { it.payloadKind == PAYLOAD_REGULAR }
            .map { Shared.Message.parseFrom(it.payload) }
        val privates = slots.filter { it.payloadKind == PAYLOAD_PRIVATE }
            .map { Shared.EncryptedMessage.parseFrom(it.payload) }
        return HistoryChunk(
            chunkId = chunkId,
            firstSequence = firstSequence,
            lastSequence = lastSequence,
            hash = hash,
            messages = regular,
            privateMessages = privates,
        )
    }

    companion object {
        const val PAYLOAD_REGULAR = 0
        const val PAYLOAD_PRIVATE = 1
        private const val TAIL_CHUNK_ID = 0L
    }
}

// В чанках размеры локальных файлов могут отсутствовать. Ответ отправки и ListMessages
// содержат их в обычном кеше. Дополняем только окно для показа, не меняя сохранённые слоты.
internal suspend fun List<HistoryChunk>.withCachedMediaDimensions(
    load: suspend (List<Long>) -> List<CachedMessageEntity>,
): List<HistoryChunk> {
    val ids = flatMap { it.messages }.filter { message ->
        message.content.attachmentsList.any {
            it.fileId.isNotBlank() && (it.imageWidth <= 0 || it.imageHeight <= 0) &&
                (it.type == Shared.MessageAttachmentType.IMAGE || it.type == Shared.MessageAttachmentType.GIF ||
                    it.type == Shared.MessageAttachmentType.VIDEO)
        }
    }.map { it.id }
    if (ids.isEmpty()) return this
    val cached = load(ids).associateBy { it.messageId }
    if (cached.isEmpty()) return this
    return map { chunk ->
        chunk.copy(messages = chunk.messages.map restore@{ message ->
            val row = cached[message.id] ?: return@restore message
            val source = runCatching { Shared.Message.parseFrom(row.payload) }.getOrNull() ?: return@restore message
            val dimensions = source.content.attachmentsList
                .filter { it.fileId.isNotBlank() && it.imageWidth > 0 && it.imageHeight > 0 }
                .associate { it.fileId to MediaDimensions(it.imageWidth, it.imageHeight) }
            val content = message.content
            val attachments = applyKnownOutgoingMediaDimensions(content.attachmentsList, dimensions)
            if (attachments == content.attachmentsList) return@restore message
            message.toBuilder().setContent(content.toBuilder().clearAttachments().addAllAttachments(attachments)).build()
        })
    }
}
