package com.barkfluff.client.history

import barkfluff.shared.Shared
import com.barkfluff.client.domain.model.ChatSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageHistoryHubTest {

    private fun chat(id: String, type: Shared.ChatType) = ChatSummary(
        id = id,
        title = id,
        picture = "",
        isGroupChat = false,
        lastMessage = null,
        memberIds = emptyList(),
        countUnread = 0,
        firstUnreadMessageId = 0,
        chatType = type,
    )

    @Test
    fun catalogKeepsRegularAndPrivateChatsAndSkipsSecretChats() {
        val keys = historyChatKeys(
            listOf(
                chat("regular", Shared.ChatType.CHAT_TYPE_REGULAR),
                chat("secret", Shared.ChatType.CHAT_TYPE_SECRET),
                chat("private", Shared.ChatType.CHAT_TYPE_PRIVATE),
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
}
