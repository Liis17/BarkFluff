package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.MessageHistoryChunkPart
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryFrame
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.shared.Shared
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal val regular = HistoryChatKey("chat-1", Shared.ChatType.CHAT_TYPE_REGULAR)

internal val privateChat = HistoryChatKey("private-1", Shared.ChatType.CHAT_TYPE_PRIVATE)

internal fun msg(sequence: Long, deleted: Boolean = false): Shared.Message =
    Shared.Message.newBuilder().setId(1_000L + sequence).setServerSequence(sequence).setIsDeleted(deleted).build()

internal fun msgRange(from: Long, to: Long): List<Shared.Message> = (from..to).map { msg(it) }

internal fun part(
    chunkId: Long,
    first: Long,
    last: Long,
    hash: String,
    messages: List<Shared.Message>,
    partIndex: Int = 0,
    lastPart: Boolean = true,
): MessageHistoryChunkPart = MessageHistoryChunkPart.newBuilder()
    .setChunkId(chunkId)
    .setFirstSequence(first)
    .setLastSequence(last)
    .setHash(hash)
    .addAllMessages(messages)
    .setPartIndex(partIndex)
    .setLastPart(lastPart)
    .build()

/** Кадр снимка. [chunk] = null — завершающий кадр без части чанка. */
internal fun snapshot(
    scope: String,
    revision: Long,
    highWater: Long,
    lastFormed: Long,
    chunk: MessageHistoryChunkPart? = null,
    next: Long = 0L,
    complete: Boolean = false,
    chat: HistoryChatKey = regular,
): MessageHistoryFrame = MessageHistoryFrame.newBuilder()
    .setChatId(chat.chatId)
    .setChatType(chat.chatType)
    .setResult(MessageHistoryResult.MESSAGE_HISTORY_RESULT_SNAPSHOT)
    .setScopeId(scope)
    .setRevision(revision)
    .setHighWaterSequence(highWater)
    .setLastFormedChunkId(lastFormed)
    .setNextChunkId(next)
    .setComplete(complete)
    .apply { if (chunk != null) setChunk(chunk) }
    .build()

internal fun resultFrame(
    result: MessageHistoryResult,
    chat: HistoryChatKey = regular,
    complete: Boolean = true,
    revision: Long = 0L,
    chunk: MessageHistoryChunkPart? = null,
): MessageHistoryFrame = MessageHistoryFrame.newBuilder()
    .setChatId(chat.chatId)
    .setChatType(chat.chatType)
    .setResult(result)
    .setRevision(revision)
    .setComplete(complete)
    .apply { if (chunk != null) setChunk(chunk) }
    .build()

internal fun invalidatedFrame(chat: HistoryChatKey, revision: Long): MessageHistoryFrame = MessageHistoryFrame.newBuilder()
    .setChatId(chat.chatId)
    .setChatType(chat.chatType)
    .setRevision(revision)
    .setInvalidated(true)
    .build()

internal fun allCompleteFrame(): MessageHistoryFrame = MessageHistoryFrame.newBuilder().setAllComplete(true).build()

internal fun heartbeatFrame(): MessageHistoryFrame = MessageHistoryFrame.newBuilder().setHeartbeat(true).build()

/** Хранилище с той же атомарностью, что и Room-реализация: одна запись страницы — одна операция. */
internal class InMemoryHistoryStore : MessageHistoryStore {
    val anchors = mutableMapOf<HistoryChatKey, HistoryAnchor>()
    val chunks = mutableMapOf<HistoryChatKey, MutableMap<Long, HistoryChunk>>()
    var commitCount = 0
        private set

    override suspend fun anchor(chat: HistoryChatKey): HistoryAnchor? = anchors[chat]

    override suspend fun chunkHash(chat: HistoryChatKey, chunkId: Long): String? = chunks[chat]?.get(chunkId)?.hash

    override suspend fun chunks(chat: HistoryChatKey, chunkIds: Collection<Long>): List<HistoryChunk> =
        chunkIds.mapNotNull { chunks[chat]?.get(it) }

    override suspend fun findMessage(chat: HistoryChatKey, messageId: Long): Shared.Message? =
        chunks[chat]?.values?.firstNotNullOfOrNull { chunk -> chunk.messages.firstOrNull { it.id == messageId } }

    override suspend fun findPrivateMessage(chat: HistoryChatKey, messageId: Long): Shared.EncryptedMessage? =
        chunks[chat]?.values?.firstNotNullOfOrNull { chunk -> chunk.privateMessages.firstOrNull { it.id == messageId } }

    override suspend fun commit(chat: HistoryChatKey, commit: HistoryPageCommit) {
        commitCount++
        val map = chunks.getOrPut(chat) { mutableMapOf() }
        commit.formedChunks.forEach { map[it.chunkId] = it }
        if (commit.dropTail) map.remove(0L)
        commit.tail?.let { map[0L] = it }
        commit.anchor?.let { anchors[chat] = it }
    }

    override suspend fun purgeChat(chat: HistoryChatKey) {
        anchors.remove(chat)
        chunks.remove(chat)
    }

    override suspend fun purgeAll() {
        anchors.clear()
        chunks.clear()
    }
}

/** Сценарный remote: [handler] получает номер вызова и курсоры, возвращает кадры ответа. */
internal class ScriptedRemote(
    private val handler: (call: Int, cursors: List<HistoryCursorRequest>, follow: Boolean) -> List<MessageHistoryFrame>,
) : MessageHistoryRemote {
    val syncCalls = mutableListOf<List<HistoryCursorRequest>>()
    var validateHandler: (chat: HistoryChatKey, chunkId: Long, knownHash: String) -> List<MessageHistoryFrame> =
        { _, _, _ -> emptyList() }
    var readStatesHandler: (chat: HistoryChatKey, ids: List<Long>) -> GetMessageReadStatesResponse =
        { _, _ -> GetMessageReadStatesResponse.getDefaultInstance() }

    override fun sync(cursors: List<HistoryCursorRequest>, maxChunksPerChat: Int, follow: Boolean): Flow<MessageHistoryFrame> =
        flow {
            val call = syncCalls.size
            syncCalls += cursors
            handler(call, cursors, follow).forEach { emit(it) }
        }

    override fun validate(chat: HistoryChatKey, serverScopeId: String, chunkId: Long, knownHash: String): Flow<MessageHistoryFrame> =
        flow { validateHandler(chat, chunkId, knownHash).forEach { emit(it) } }

    override suspend fun readStates(chat: HistoryChatKey, messageIds: List<Long>): GetMessageReadStatesResponse =
        readStatesHandler(chat, messageIds)
}

internal fun unchangedFrame(
    chat: HistoryChatKey,
    chunkId: Long,
    first: Long,
    last: Long,
    hash: String,
    complete: Boolean = true,
): MessageHistoryFrame = MessageHistoryFrame.newBuilder()
    .setChatId(chat.chatId)
    .setChatType(chat.chatType)
    .setResult(MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNCHANGED)
    .setScopeId("S")
    .setRevision(5)
    .setHighWaterSequence(70)
    .setLastFormedChunkId(1)
    .setComplete(complete)
    .setChunk(part(chunkId, first, last, hash, emptyList()))
    .build()
