package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass
import barkfluff.shared.Shared
import com.barkfluff.client.grpc.GrpcApiTransport
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MessageHistoryHubTest {

    private fun chat(
        id: String,
        type: Shared.ChatType,
        invite: Shared.PrivateChatInviteState = Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED,
    ) = GrpcApiTransport.ChatData(
        id = id,
        title = id,
        picture = "",
        isGroupChat = false,
        lastMessage = null,
        memberIds = emptyList(),
        countUnread = 0,
        firstUnreadMessageId = 0,
        chatType = type,
        privateInviteState = invite,
    )

    /** Сервер ListChats: страницы по [all], ошибка на смещении [failAt]. */
    private fun listChats(all: List<GrpcApiTransport.ChatData>, failAt: Int? = null): suspend (Int, Int) -> Result<GrpcApiTransport.ChatPage> =
        { offset, size ->
            if (offset == failAt) Result.failure(IOException("page $offset"))
            else Result.success(GrpcApiTransport.ChatPage(all.drop(offset).take(size), totalCount = all.size))
        }

    @Test
    fun catalogReadsEveryPageUntilTotalCount() = runBlocking {
        val all = (1..120).map { chat("chat-$it", Shared.ChatType.CHAT_TYPE_REGULAR) }

        val keys = readHistoryCatalog(listChats(all))

        assertEquals(all.map { HistoryChatKey(it.id, Shared.ChatType.CHAT_TYPE_REGULAR) }, keys)
    }

    @Test
    fun failedPageFailsCatalogInsteadOfReturningPartialOrEmptyList() = runBlocking {
        val all = (1..120).map { chat("chat-$it", Shared.ChatType.CHAT_TYPE_REGULAR) }

        val error = runCatching { readHistoryCatalog(listChats(all, failAt = 50)) }.exceptionOrNull()

        assertTrue(error is IOException)
    }

    @Test
    fun catalogKeepsRegularAndAcceptedPrivateChatsOnly() {
        val keys = historyChatKeys(
            listOf(
                chat("regular", Shared.ChatType.CHAT_TYPE_REGULAR),
                chat("secret", Shared.ChatType.CHAT_TYPE_SECRET),
                chat("private", Shared.ChatType.CHAT_TYPE_PRIVATE),
                chat(
                    "invited",
                    Shared.ChatType.CHAT_TYPE_PRIVATE,
                    invite = Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_PENDING,
                ),
            ),
        )

        assertEquals(
            listOf(
                HistoryChatKey("regular", Shared.ChatType.CHAT_TYPE_REGULAR),
                HistoryChatKey("private", Shared.ChatType.CHAT_TYPE_PRIVATE),
            ),
            keys,
        )
    }

    @Test
    fun catalogSkipsFederatedChatsWhoseStatusIsNotActive() {
        val active = MessagesApiOuterClass.FederatedChatStatus.FEDERATED_CHAT_STATUS_ACTIVE.number
        val rejected = MessagesApiOuterClass.FederatedChatStatus.FEDERATED_CHAT_STATUS_REJECTED.number
        val keys = historyChatKeys(
            listOf(
                chat("federated-active", Shared.ChatType.CHAT_TYPE_REGULAR).copy(isFederated = true, federatedStatus = active),
                chat("federated-rejected", Shared.ChatType.CHAT_TYPE_REGULAR).copy(isFederated = true, federatedStatus = rejected),
                chat("federated-unspecified", Shared.ChatType.CHAT_TYPE_PRIVATE).copy(isFederated = true),
                chat("local", Shared.ChatType.CHAT_TYPE_REGULAR),
            ),
        )

        assertEquals(
            listOf(
                HistoryChatKey("federated-active", Shared.ChatType.CHAT_TYPE_REGULAR),
                HistoryChatKey("local", Shared.ChatType.CHAT_TYPE_REGULAR),
            ),
            keys,
        )
    }
}
