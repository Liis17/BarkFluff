package com.barkfluff.client

import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.search.SearchChat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupMemberCandidatesTest {

    @Test
    fun `recent peers keep chat order and skip groups, saved messages and restricted accounts`() {
        val chats = listOf(
            direct("a", peer = 5),
            group("g"),
            direct("saved", peer = ME),
            direct("blocked", peer = 6, status = AccountStatus.BLOCKED),
            direct("secret-a", peer = 5),
            direct("b", peer = 7),
            direct("unknown-peer", peer = 0),
        )

        assertEquals(listOf(5L, 7L), recentChatPeerIds(chats, ME, limit = 10))
        assertEquals(listOf(5L), recentChatPeerIds(chats, ME, limit = 1))
    }

    @Test
    fun `only active human accounts other than the current user can join a group`() {
        assertTrue(user(5).canJoinGroup(ME))
        assertFalse(user(5, isBot = true).canJoinGroup(ME))
        assertFalse(user(ME).canJoinGroup(ME))
        assertFalse(user(5, status = AccountStatus.DELETED).canJoinGroup(ME))
    }

    private fun direct(id: String, peer: Long, status: AccountStatus = AccountStatus.ACTIVE) =
        SearchChat(chat(id, isGroup = false), otherUserId = peer, accountStatus = status)

    private fun group(id: String) = SearchChat(chat(id, isGroup = true))

    private fun chat(id: String, isGroup: Boolean) = ChatSummary(
        id = id, title = id, picture = "", isGroupChat = isGroup, lastMessage = null,
        memberIds = emptyList(), countUnread = 0L, firstUnreadMessageId = 0L,
    )

    private fun user(id: Long, isBot: Boolean = false, status: AccountStatus = AccountStatus.ACTIVE) = UserProfile(
        userId = id, username = "u$id", firstName = "", lastName = "", bio = "",
        profilePictureUrl = "", profilePicturePreviewUrl = "", registrationDate = 0L,
        accountStatus = status, isBot = isBot,
    )

    private companion object {
        const val ME = 1L
    }
}
