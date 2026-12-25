package com.barkfluff.client.chatlist

import barkfluff.shared.Shared
import com.barkfluff.client.domain.model.ChatFolder
import com.barkfluff.client.domain.model.ChatSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatListLogicTest {

    @Test
    fun `start near the left edge deletes, near the right edge archives, middle pages folders`() {
        assertEquals(ChatGestureZone.CHAT_DELETE, chatGestureZoneForStart(startX = 100f, width = 1000f))
        assertEquals(ChatGestureZone.CHAT_ARCHIVE, chatGestureZoneForStart(startX = 900f, width = 1000f))
        assertEquals(ChatGestureZone.FOLDER_PAGING, chatGestureZoneForStart(startX = 500f, width = 1000f))
        assertEquals(ChatGestureZone.FOLDER_PAGING, chatGestureZoneForStart(startX = 500f, width = 0f))
    }

    @Test
    fun `archive row stays open only when more than half is revealed`() {
        assertTrue(isArchiveRowExpanded(revealPx = 60f, fullHeightPx = 100f))
        assertFalse(isArchiveRowExpanded(revealPx = 40f, fullHeightPx = 100f))
        assertFalse(isArchiveRowExpanded(revealPx = 50f, fullHeightPx = 100f))
    }

    @Test
    fun `archive pull follows the finger and stays within the row height`() {
        assertEquals(40f, archivePullHeight(startHeightPx = 0f, dragPx = 40f, fullHeightPx = 56f), 0f)
        val stretched = archivePullHeight(startHeightPx = 0f, dragPx = 300f, fullHeightPx = 56f)
        assertTrue(stretched > 56f && stretched < 56f * (1 + ARCHIVE_PULL_MAX_STRETCH))
        assertTrue(archivePullHeight(startHeightPx = 0f, dragPx = 400f, fullHeightPx = 56f) > stretched)
        assertTrue(archivePullHeight(startHeightPx = 0f, dragPx = 100_000f, fullHeightPx = 56f) < 56f * (1 + ARCHIVE_PULL_MAX_STRETCH))
        assertEquals(56f, archivePullHeight(startHeightPx = 0f, dragPx = 300f, fullHeightPx = 56f, maxStretchPx = 0f), 0f)
        assertEquals(0f, archivePullHeight(startHeightPx = 56f, dragPx = -200f, fullHeightPx = 56f), 0f)
        assertEquals(20f, archivePullHeight(startHeightPx = 56f, dragPx = -36f, fullHeightPx = 56f), 0f)
    }

    @Test
    fun `archive pull starts only on a vertical drag past the slop`() {
        assertTrue(startsArchivePull(dxPx = 0f, dyPx = 30f, touchSlopPx = 8f, startHeightPx = 0f))
        assertFalse(startsArchivePull(dxPx = 0f, dyPx = 5f, touchSlopPx = 8f, startHeightPx = 0f))
        assertFalse(startsArchivePull(dxPx = 80f, dyPx = 30f, touchSlopPx = 8f, startHeightPx = 0f))
        assertFalse(startsArchivePull(dxPx = 0f, dyPx = -30f, touchSlopPx = 8f, startHeightPx = 0f))
        assertTrue(startsArchivePull(dxPx = 0f, dyPx = -30f, touchSlopPx = 8f, startHeightPx = 56f))
    }

    @Test
    fun `archive zone toggles archive and unarchive and ignores unsupported nodes`() {
        val chat = chat("a")
        assertEquals(
            ChatSwipeAction.ARCHIVE,
            chatSwipeActionFor(ChatGestureZone.CHAT_ARCHIVE, chat, chatListStateSupported = true),
        )
        assertEquals(
            ChatSwipeAction.UNARCHIVE,
            chatSwipeActionFor(ChatGestureZone.CHAT_ARCHIVE, chat(id = "a", archived = true), chatListStateSupported = true),
        )
        assertNull(chatSwipeActionFor(ChatGestureZone.CHAT_ARCHIVE, chat, chatListStateSupported = false))
        assertNull(chatSwipeActionFor(ChatGestureZone.FOLDER_PAGING, chat, chatListStateSupported = true))
    }

    @Test
    fun `secret chats have no archive swipe but keep delete swipe`() {
        val secret = chat("s", type = Shared.ChatType.CHAT_TYPE_SECRET)
        assertNull(chatSwipeActionFor(ChatGestureZone.CHAT_ARCHIVE, secret, chatListStateSupported = true))
        assertEquals(
            ChatSwipeAction.DELETE,
            chatSwipeActionFor(ChatGestureZone.CHAT_DELETE, secret, chatListStateSupported = true),
        )
    }

    @Test
    fun `incoming message returns an archived chat unless its notifications are muted`() {
        val archived = chat("a", archived = true)
        // Возврат локальный: только смена archived, никакого запроса на сервер здесь не формируется.
        assertEquals(ChatStatePatch(archived = false), archiveReturnOnNewMessage(archived, senderId = 2L, currentUserId = 1L))
        assertNull(archiveReturnOnNewMessage(chat("a", archived = true, muted = true), senderId = 2L, currentUserId = 1L))
        assertNull(archiveReturnOnNewMessage(chat("b"), senderId = 2L, currentUserId = 1L))
    }

    @Test
    fun `own message does not return an archived chat`() {
        val archived = chat("a", archived = true)
        assertNull(archiveReturnOnNewMessage(archived, senderId = 1L, currentUserId = 1L))
    }

    @Test
    fun `mute menu item follows the chat state from the server`() {
        assertTrue(ChatListAction.UNMUTE in chatActionsFor(chat("a", muted = true), chatListStateSupported = true))
        assertTrue(ChatListAction.MUTE in chatActionsFor(chat("a"), chatListStateSupported = true))
    }

    @Test
    fun `archived chats are hidden from all chats and from folders`() {
        val folder = ChatFolder("f1", "Work", "💼", listOf("a", "b"), 0)
        val chats = listOf(chat("a", archived = true), chat("b"), chat("c"))

        assertEquals(listOf("b", "c"), chatsForPage(chats, emptyList(), null, false).map { it.id })
        assertEquals(listOf("b"), chatsForPage(chats, listOf(folder), "f1", false).map { it.id })
    }

    @Test
    fun `all chats skips folder chats when the option is enabled`() {
        val folder = ChatFolder("f1", "Work", "💼", listOf("a"), 0)
        val chats = listOf(chat("a"), chat("b"))
        assertEquals(listOf("b"), chatsForPage(chats, listOf(folder), null, excludeFolderChatsFromAll = true).map { it.id })
    }

    @Test
    fun `marked unread counts as one badge without messages`() {
        assertEquals(1L, chatUnreadBadgeCount(chat("a", markedUnread = true)))
        assertEquals(4L, chatUnreadBadgeCount(chat("a", countUnread = 4L, markedUnread = true)))
        assertEquals(0L, chatUnreadBadgeCount(chat("a")))
    }

    @Test
    fun `group chat offers leave, private chat offers delete`() {
        val group = chatActionsFor(chat("g", isGroup = true), chatListStateSupported = true)
        assertTrue(ChatListAction.LEAVE_GROUP in group)
        assertFalse(ChatListAction.DELETE_CHAT in group)

        val direct = chatActionsFor(chat("d"), chatListStateSupported = true)
        assertTrue(ChatListAction.DELETE_CHAT in direct)
    }

    @Test
    fun `unsupported nodes hide pin, archive and mark-unread actions`() {
        val actions = chatActionsFor(chat("a"), chatListStateSupported = false)
        assertFalse(ChatListAction.PIN in actions)
        assertFalse(ChatListAction.ARCHIVE in actions)
        assertFalse(ChatListAction.MARK_UNREAD in actions)
        assertTrue(ChatListAction.MUTE in actions)
    }

    @Test
    fun `secret chats have no pin or archive actions`() {
        val actions = chatActionsFor(
            chat("s", type = Shared.ChatType.CHAT_TYPE_SECRET),
            chatListStateSupported = true,
        )
        assertFalse(ChatListAction.PIN in actions)
        assertFalse(ChatListAction.ARCHIVE in actions)
    }

    @Test
    fun `unread chat offers mark read instead of mark unread`() {
        val actions = chatActionsFor(chat("a", countUnread = 2L), chatListStateSupported = true)
        assertTrue(ChatListAction.MARK_READ in actions)
        assertFalse(ChatListAction.MARK_UNREAD in actions)
    }

    @Test
    fun `folder icon uses vector when the pack has it, otherwise the legacy emoji`() {
        val known = { key: String -> key == "work" }
        assertEquals(FolderIconPresentation.Vector("work"), folderIconPresentation("work", "💼", known))
        assertEquals(FolderIconPresentation.Emoji("💼"), folderIconPresentation("missing", "💼", known))
        assertEquals(FolderIconPresentation.Neutral, folderIconPresentation("", "", known))
    }

    @Test
    fun `catalog maps keys to drawable names and falls back to the folder emoji`() {
        assertEquals("icon_all_chats", FolderIconCatalog.drawableName("all-chats"))
        assertEquals("📁", FolderIconCatalog.emojiFor("not-a-key"))
        assertTrue(FolderIconCatalog.keys.isNotEmpty())
    }

    @Test
    fun `preview is available only for regular chats`() {
        assertTrue(canPreviewChat(chat(id = "dm")))
        assertTrue(canPreviewChat(chat(id = "group", isGroup = true)))
        assertFalse(canPreviewChat(chat(id = "private", type = Shared.ChatType.CHAT_TYPE_PRIVATE)))
        assertFalse(canPreviewChat(chat(id = "secret", type = Shared.ChatType.CHAT_TYPE_SECRET)))
    }

    private fun chat(
        id: String,
        archived: Boolean = false,
        countUnread: Long = 0L,
        markedUnread: Boolean = false,
        muted: Boolean = false,
        isGroup: Boolean = false,
        type: Shared.ChatType = Shared.ChatType.CHAT_TYPE_REGULAR,
    ) = ChatSummary(
        id = id,
        title = id,
        picture = "",
        isGroupChat = isGroup,
        lastMessage = null,
        memberIds = emptyList(),
        countUnread = countUnread,
        firstUnreadMessageId = 0L,
        chatType = type,
        archived = archived,
        markedUnread = markedUnread,
        muted = muted,
    )
}
