package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass
import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryFrame
import com.barkfluff.client.grpc.GrpcApiTransport
import kotlinx.coroutines.flow.Flow

/** Сборка proto-запросов истории поверх общего Messages channel; логики состояний здесь нет. */
internal class GrpcMessageHistoryRemote(private val transport: GrpcApiTransport) : MessageHistoryRemote {

    override fun sync(
        cursors: List<HistoryCursorRequest>,
        maxChunksPerChat: Int,
        follow: Boolean,
    ): Flow<MessageHistoryFrame> {
        require(cursors.size <= HistoryLimits.MAX_BATCH_CHATS) { "batch size ${cursors.size}" }
        val request = MessagesApiOuterClass.SyncMessageHistoryRequest.newBuilder()
            .addAllChats(cursors.map { cursor ->
                MessagesApiOuterClass.MessageHistoryCursor.newBuilder()
                    .setChatId(cursor.chat.chatId)
                    .setChatType(cursor.chat.chatType)
                    .setScopeId(cursor.serverScopeId)
                    .setLastChunkId(cursor.lastChunkId)
                    .setLastChunkHash(cursor.lastChunkHash)
                    .setHasCache(cursor.hasCache)
                    .setExpectedRevision(cursor.expectedRevision)
                    .build()
            })
            .setMaxChunksPerChat(maxChunksPerChat)
            .setFollow(follow)
            .build()
        return transport.syncMessageHistory(request)
    }

    override fun validate(
        chat: HistoryChatKey,
        serverScopeId: String,
        chunkId: Long,
        knownHash: String,
    ): Flow<MessageHistoryFrame> = transport.validateMessageChunk(
        MessagesApiOuterClass.ValidateMessageChunkRequest.newBuilder()
            .setChatId(chat.chatId)
            .setChatType(chat.chatType)
            .setScopeId(serverScopeId)
            .setChunkId(chunkId)
            .setKnownHash(knownHash)
            .build(),
    )

    override suspend fun readStates(chat: HistoryChatKey, messageIds: List<Long>): GetMessageReadStatesResponse {
        require(messageIds.size in 1..HistoryLimits.MAX_READ_STATE_IDS) { "read state batch ${messageIds.size}" }
        return transport.getMessageReadStates(
            MessagesApiOuterClass.GetMessageReadStatesRequest.newBuilder()
                .setChatId(chat.chatId)
                .setChatType(chat.chatType)
                .addAllMessageIds(messageIds)
                .build(),
        ).getOrThrow()
    }
}

/** Пределы контракта: 1..100 чатов в батче и 1..100 ID на RPC прочтений. */
internal object HistoryLimits {
    const val MAX_BATCH_CHATS = 100
    const val MAX_READ_STATE_IDS = 100
}
