package com.barkfluff.client.cache

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.shared.Shared
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.LastMessageSummary
import com.barkfluff.client.domain.model.MessageSearchQuery
import com.google.protobuf.Timestamp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatCacheSearchVisibilityTest {
    private lateinit var context: Context
    private lateinit var global: GlobalParam
    private lateinit var cache: ChatCacheRepository
    private lateinit var scope: CacheScope
    private var originalServer = ""
    private var originalUserId = 0L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        global = GlobalParam(context)
        originalServer = global.socketBeacon
        originalUserId = global.userId
        global.socketBeacon = "https://search-visibility-test.local"
        global.userId = 987654322L
        scope = CacheScope("https://search-visibility-test.local|987654322")
        cache = ChatCacheRepository(context)
    }

    @After
    fun tearDown() = runBlocking {
        cache.clearAll()
        GlobalParam(context).apply {
            socketBeacon = originalServer
            userId = originalUserId
        }
    }

    @Test
    fun hideNewMessageDeleteAndOfflineSearchNeverRevealOlderHistory() = runBlocking {
        cache.saveChatPage(scope, listOf(chat()), totalCount = 1)
        cache.saveMessages(scope, CHAT_ID, listOf(message(1, "older needle", 10)))
        assertEquals(listOf(1L), cache.cachedRegularMessageWindow(scope, CHAT_ID, 1, 15, 15)?.map { it.id })
        assertEquals(listOf(1L), search("needle").map { it.messageId })

        cache.markChatSearchHidden(scope, CHAT_ID)
        cache.removeChat(scope, CHAT_ID, totalCount = 0, contentWiped = false)
        assertNull(cache.cachedRegularMessageWindow(scope, CHAT_ID, 1, 15, 15))
        assertTrue(search("needle").isEmpty())

        val newMessage = message(2, "new needle", 20)
        cache.saveRealtimeMessage(scope, CHAT_ID, newMessage)
        cache.saveChatPage(scope, listOf(chat(newMessage)), totalCount = 1)
        assertEquals(listOf(2L), cache.cachedRegularMessageWindow(scope, CHAT_ID, 2, 15, 15)?.map { it.id })
        assertEquals(listOf(2L), search("needle").map { it.messageId })

        cache.deleteMessage(scope, CHAT_ID, newMessage.id)
        assertNull(cache.cachedRegularMessageWindow(scope, CHAT_ID, 2, 15, 15))
        assertTrue(search("needle").isEmpty())

        cache.saveChatPage(scope, listOf(chat(message(1, "older needle", 10))), totalCount = 1)
        assertTrue(search("needle").isEmpty())
    }

    @Test
    fun hideBoundaryUsesNewerCachedMessageWhenChatSummaryIsStale() = runBlocking {
        val summary = message(1, "old", 10)
        cache.saveChatPage(scope, listOf(chat(summary)), totalCount = 1)
        cache.saveMessages(scope, CHAT_ID, listOf(summary, message(2, "newer before hide", 20)))

        cache.markChatSearchHidden(scope, CHAT_ID)
        cache.saveRealtimeMessage(scope, CHAT_ID, message(3, "late delivery before hide", 15))

        assertTrue(search("late delivery before hide").isEmpty())
    }

    @Test
    fun deletingMessageThatRestoredVisibilityViaSnapshotHidesChatAgain() = runBlocking {
        val old = message(1, "older needle", 10)
        cache.saveChatPage(scope, listOf(chat(old)), totalCount = 1)
        cache.saveMessages(scope, CHAT_ID, listOf(old))
        cache.markChatSearchHidden(scope, CHAT_ID)

        val newer = message(2, "new needle", 20)
        cache.saveChatPage(scope, listOf(chat(newer)), totalCount = 1)
        cache.saveMessages(scope, CHAT_ID, listOf(newer))
        assertEquals(listOf(2L), search("needle").map { it.messageId })

        cache.deleteMessage(scope, CHAT_ID, newer.id)
        cache.saveMessages(scope, CHAT_ID, listOf(message(3, "late before hide needle", 15)))
        assertTrue(search("needle").isEmpty())
    }

    @Test
    fun acceptedPrivateHideRealtimeNewAndDeleteKeepsOlderHistoryHidden() = runBlocking {
        val old = encryptedMessage(11, 10)
        cache.saveChatPage(scope, listOf(privateChat(old)), totalCount = 1)
        cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(old))
        cache.markChatSearchHidden(scope, PRIVATE_CHAT_ID)
        cache.removeChat(scope, PRIVATE_CHAT_ID, totalCount = 0, contentWiped = false)

        assertTrue(cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.isEmpty())
        val restored = encryptedMessage(12, 20)
        cache.saveRealtimePrivateMessage(scope, PRIVATE_CHAT_ID, restored)
        cache.saveChatPage(scope, listOf(privateChat(restored)), totalCount = 1)
        assertEquals(listOf(12L), cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.map { it.id })
        assertTrue(cache.cachedPrivateMessagesAround(scope, PRIVATE_CHAT_ID, old.id).isEmpty())
        assertEquals(listOf(12L), cache.cachedPrivateMessagesAround(scope, PRIVATE_CHAT_ID, restored.id).map { it.id })

        cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(encryptedMessage(13, 15)))
        val filteredPage = cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null, limit = 1)
        assertTrue(filteredPage.messages.isEmpty())
        assertEquals(13L, filteredPage.nextBeforeMessageId)
        assertEquals(listOf(12L), cache.cachedPrivateMessagesPage(
            scope, PRIVATE_CHAT_ID, filteredPage.nextBeforeMessageId, limit = 1,
        ).messages.map { it.id })

        cache.deletePrivateMessage(scope, PRIVATE_CHAT_ID, restored.id)
        assertTrue(cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.isEmpty())
        assertTrue(cache.cachedPrivateMessagesAround(scope, PRIVATE_CHAT_ID, old.id).isEmpty())
    }

    @Test
    fun completeSnapshotRemovalHidesPrivateWindowEvenWithoutRealtimeEvent() = runBlocking {
        val old = encryptedMessage(11, 10)
        val snapshot = privateChat(old)
        cache.saveChatPage(scope, listOf(snapshot), totalCount = 1)
        cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(old))
        assertEquals(listOf(old.id), cache.cachedPrivateMessagesAround(scope, PRIVATE_CHAT_ID, old.id).map { it.id })

        cache.saveChatPage(
            scope, emptyList(), totalCount = 0, replaceExisting = true, removedChatIds = setOf(PRIVATE_CHAT_ID),
        )
        assertTrue(cache.cachedPrivateMessagesAround(scope, PRIVATE_CHAT_ID, old.id).isEmpty())

        cache.saveChatPage(scope, listOf(snapshot), totalCount = 1)
        assertTrue(cache.cachedPrivateMessagesAround(scope, PRIVATE_CHAT_ID, old.id).isEmpty())
        assertTrue(cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.isEmpty())
    }

    @Test
    fun acceptedPrivateHideSnapshotWitnessAndDeleteKeepsOlderHistoryHidden() = runBlocking {
        val old = encryptedMessage(21, 10)
        cache.saveChatPage(scope, listOf(privateChat(old)), totalCount = 1)
        cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(old))
        cache.markChatSearchHidden(scope, PRIVATE_CHAT_ID)
        cache.removeChat(scope, PRIVATE_CHAT_ID, totalCount = 0, contentWiped = false)

        val restored = encryptedMessage(22, 20)
        cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(restored))
        assertTrue(cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.isEmpty())
        cache.saveChatPage(scope, listOf(privateChat(restored)), totalCount = 1)
        assertEquals(listOf(22L), cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.map { it.id })
        assertTrue(cache.cachedPrivateMessagesAround(scope, PRIVATE_CHAT_ID, old.id).isEmpty())
        assertEquals(listOf(22L), cache.cachedPrivateMessagesAround(scope, PRIVATE_CHAT_ID, restored.id).map { it.id })

        cache.deletePrivateMessage(scope, PRIVATE_CHAT_ID, restored.id)
        cache.saveChatPage(scope, listOf(privateChat(old)), totalCount = 1)
        assertTrue(cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.isEmpty())
    }

    @Test
    fun staleRegularAndPrivateWritesCannotResurrectDeletedRowsAcrossRestartAndIdSpaces() = runBlocking {
        val regularDeleted = message(31, "regular", 10)
        val privateSameId = encryptedMessage(31, 10).toBuilder().setChatId(CHAT_ID).build()
        cache.deleteMessage(scope, CHAT_ID, regularDeleted.id)
        assertTrue(cache.saveMessages(scope, CHAT_ID, listOf(regularDeleted)).isEmpty())
        cache.savePrivateMessages(scope, CHAT_ID, listOf(privateSameId))

        assertNull(cache.cachedMessage(scope, CHAT_ID, regularDeleted.id))
        assertEquals(listOf(31L), cache.cachedPrivateMessagesPage(scope, CHAT_ID, null).messages.map { it.id })

        val privateDeleted = encryptedMessage(32, 11).toBuilder().setChatId(CHAT_ID).build()
        cache.deletePrivateMessage(scope, CHAT_ID, privateDeleted.id)
        assertTrue(cache.savePrivateMessages(scope, CHAT_ID, listOf(privateDeleted)).isEmpty())
        assertEquals(listOf(31L), cache.cachedPrivateMessagesPage(scope, CHAT_ID, null).messages.map { it.id })
    }

    @Test
    fun staleNewMessageCannotReplaceEditedRegularOrPrivatePayload() = runBlocking {
        val oldRegular = message(41, "original", 10)
        val editedRegular = oldRegular.toBuilder()
            .setContent(Shared.MessageContent.newBuilder().setText("edited"))
            .setIsEdited(true)
            .setEditedAt(Timestamp.newBuilder().setSeconds(30))
            .build()
        cache.saveMessages(scope, CHAT_ID, listOf(editedRegular))
        cache.saveMessages(scope, CHAT_ID, listOf(oldRegular))
        assertEquals("edited", cache.cachedMessage(scope, CHAT_ID, oldRegular.id)?.content?.text)

        val oldPrivate = encryptedMessage(42, 10, ciphertext = byteArrayOf(1))
        val editedPrivate = oldPrivate.toBuilder()
            .setCiphertext(com.google.protobuf.ByteString.copyFrom(byteArrayOf(2)))
            .setIsEdited(true)
            .setEditedAt(Timestamp.newBuilder().setSeconds(30))
            .build()
        cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(editedPrivate))
        cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(oldPrivate))
        assertEquals(
            byteArrayOf(2).toList(),
            cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.single { it.id == 42L }.ciphertext.toByteArray().toList(),
        )
        val softDeleted = editedPrivate.toBuilder().setIsDeleted(true).build()
        assertTrue(cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(softDeleted)).isEmpty())
        assertTrue(cache.savePrivateMessages(scope, PRIVATE_CHAT_ID, listOf(oldPrivate)).isEmpty())
        assertTrue(cache.cachedPrivateMessagesPage(scope, PRIVATE_CHAT_ID, null).messages.isEmpty())
    }

    private suspend fun search(text: String) = cache.searchRegularMessages(
        scope,
        MessageSearchQuery(text = text),
        limit = 30,
    )

    private fun chat(lastMessage: Shared.Message? = null) = ChatSummary(
        id = CHAT_ID,
        title = "Test chat",
        picture = "",
        isGroupChat = true,
        lastMessage = lastMessage?.let {
            LastMessageSummary(it.id, it.senderId, it.content.text, it.sentAt.seconds * 1_000L, it.readByList)
        },
        memberIds = emptyList(),
        countUnread = 0,
        firstUnreadMessageId = 0,
        chatType = Shared.ChatType.CHAT_TYPE_REGULAR,
        lastActivityAt = lastMessage?.sentAt?.seconds ?: 0,
    )

    private fun privateChat(lastMessage: Shared.EncryptedMessage) = ChatSummary(
        id = PRIVATE_CHAT_ID,
        title = "Private test chat",
        picture = "",
        isGroupChat = false,
        lastMessage = LastMessageSummary(
            lastMessage.id,
            lastMessage.senderId,
            "",
            lastMessage.sentAt.seconds * 1_000L + lastMessage.sentAt.nanos / 1_000_000L,
            emptyList(),
        ),
        memberIds = listOf(7L, 8L),
        countUnread = 0,
        firstUnreadMessageId = 0,
        chatType = Shared.ChatType.CHAT_TYPE_PRIVATE,
        lastActivityAt = lastMessage.sentAt.seconds,
        privateInviteState = Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED,
    )

    private fun message(id: Long, text: String, seconds: Long) = Shared.Message.newBuilder()
        .setId(id)
        .setSenderId(7)
        .setSentAt(Timestamp.newBuilder().setSeconds(seconds))
        .setContent(Shared.MessageContent.newBuilder().setText(text))
        .build()

    private fun encryptedMessage(id: Long, seconds: Long, ciphertext: ByteArray = byteArrayOf(id.toByte())) =
        Shared.EncryptedMessage.newBuilder()
            .setId(id)
            .setChatId(PRIVATE_CHAT_ID)
            .setSenderId(7)
            .setSentAt(Timestamp.newBuilder().setSeconds(seconds))
            .setCiphertext(com.google.protobuf.ByteString.copyFrom(ciphertext))
            .setNonce(com.google.protobuf.ByteString.copyFrom(ByteArray(12)))
            .build()

    private companion object {
        const val CHAT_ID = "ordinary-chat"
        const val PRIVATE_CHAT_ID = "private-chat"
    }
}
