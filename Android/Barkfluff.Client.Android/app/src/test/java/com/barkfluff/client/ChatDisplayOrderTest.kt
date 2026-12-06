package com.barkfluff.client

import com.barkfluff.client.domain.model.ChatSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatDisplayOrderTest {

    @Test
    fun `pinned chats go first, latest pin first, then by activity`() {
        val chats = listOf(
            chat("recent", lastActivityAt = 900L),
            chat("pinnedOld", lastActivityAt = 100L, pinned = true, pinnedAt = 1_000L),
            chat("pinnedNew", lastActivityAt = 50L, pinned = true, pinnedAt = 2_000L),
            chat("older", lastActivityAt = 500L),
        )

        assertEquals(
            listOf("pinnedNew", "pinnedOld", "recent", "older"),
            chats.sortedWith(chatDisplayOrder).map { it.id },
        )
    }

    @Test
    fun `without pins the order stays by activity`() {
        val chats = listOf(chat("a", lastActivityAt = 1L), chat("b", lastActivityAt = 3L), chat("c", lastActivityAt = 2L))
        assertEquals(listOf("b", "c", "a"), chats.sortedWith(chatDisplayOrder).map { it.id })
    }

    private fun chat(
        id: String,
        lastActivityAt: Long,
        pinned: Boolean = false,
        pinnedAt: Long = 0L,
    ) = ChatSummary(
        id = id,
        title = id,
        picture = "",
        isGroupChat = false,
        lastMessage = null,
        memberIds = emptyList(),
        countUnread = 0L,
        firstUnreadMessageId = 0L,
        lastActivityAt = lastActivityAt,
        pinned = pinned,
        pinnedAt = pinnedAt,
    )
}
