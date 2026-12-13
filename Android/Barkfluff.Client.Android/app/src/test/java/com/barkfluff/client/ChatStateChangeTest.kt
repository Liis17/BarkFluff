package com.barkfluff.client

import com.barkfluff.client.chatlist.ChatStatePatch
import com.barkfluff.client.chatlist.chatStateFromRemote
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.LastMessageSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatStateChangeTest {

    @Test
    fun `rollback restores only the fields the failed action changed and keeps a message received meanwhile`() {
        val base = chat(countUnread = 2L, lastMessageId = 10L)
        val optimistic = ChatStatePatch(archived = true)
        val events = listOf(
            ChatListRealtimeEvent.ChatStateChanged(CHAT_ID, optimistic),
            ChatListRealtimeEvent.NewMessage(CHAT_ID, senderId = PEER_ID, messageId = 11L, text = "new", sentAtMillis = 200L),
            ChatListRealtimeEvent.ChatStateChanged(CHAT_ID, optimistic.rollbackFor(base)),
        )

        val result = applyChatListRealtimeEvents(listOf(base), events, USER_ID).single()

        assertFalse(result.archived)
        assertEquals(11L, result.lastMessage?.id)
        assertEquals(3L, result.countUnread)
    }

    @Test
    fun `server state replaces archive, pin and unread flags and clears the pin time when unpinned`() {
        val pinnedArchived = chat(archived = true, pinned = true, pinnedAt = 500L, lastMessageId = 3L)
        val remote = chatStateFromRemote(archived = false, pinned = false, pinnedAtMillis = 900L, markedUnread = true)

        val result = applyChatListRealtimeEvents(
            listOf(pinnedArchived),
            listOf(ChatListRealtimeEvent.ChatStateChanged(CHAT_ID, remote)),
            USER_ID,
        ).single()

        assertFalse(result.archived)
        assertFalse(result.pinned)
        assertEquals(0L, result.pinnedAt)
        assertTrue(result.markedUnread)
        assertEquals(3L, result.lastMessage?.id)
    }

    @Test
    fun `state change for a chat that is not listed does not create it`() {
        val remote = chatStateFromRemote(archived = true, pinned = false, pinnedAtMillis = 0L, markedUnread = false)

        val result = applyChatListRealtimeEvents(
            emptyList(),
            listOf(ChatListRealtimeEvent.ChatStateChanged(CHAT_ID, remote)),
            USER_ID,
        )

        assertTrue(result.isEmpty())
    }

    private fun chat(
        archived: Boolean = false,
        pinned: Boolean = false,
        pinnedAt: Long = 0L,
        countUnread: Long = 0L,
        lastMessageId: Long = 1L,
    ) = ChatSummary(
        id = CHAT_ID,
        title = "chat",
        picture = "",
        isGroupChat = false,
        lastMessage = LastMessageSummary(
            id = lastMessageId,
            senderId = PEER_ID,
            text = "",
            sentAt = 100L,
            readBy = emptyList(),
        ),
        memberIds = listOf(USER_ID, PEER_ID),
        countUnread = countUnread,
        firstUnreadMessageId = 0L,
        lastActivityAt = 100L,
        archived = archived,
        pinned = pinned,
        pinnedAt = pinnedAt,
    )

    private companion object {
        const val CHAT_ID = "00000000-0000-0000-0000-0000000000c1"
        const val USER_ID = 1L
        const val PEER_ID = 2L
    }
}
