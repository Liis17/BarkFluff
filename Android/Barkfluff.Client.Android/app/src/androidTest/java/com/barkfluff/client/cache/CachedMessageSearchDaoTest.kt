package com.barkfluff.client.cache

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.shared.Shared
import com.barkfluff.client.domain.model.MessageSearchCursor
import com.google.protobuf.Timestamp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CachedMessageSearchDaoTest {
    private lateinit var database: ChatCacheDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            ChatCacheDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun substringSearchTreatsSqlPunctuationAndEmojiLiterallyAndKeepsYoDistinct() = runBlocking {
        makeChats("regular")
        save(
            message(1, "price 10% today"),
            message(2, "under_score"),
            message(3, "back\\slash"),
            message(4, "quoted 'word'"),
            message(5, "😀 ЁЖ"),
            message(6, "😀 ЕЖ"),
            message(7, "ΟΣ"),
        )

        assertEquals(listOf(1L), search("%").map { it.messageId })
        assertEquals(listOf(2L), search("_").map { it.messageId })
        assertEquals(listOf(3L), search("\\").map { it.messageId })
        assertEquals(listOf(4L), search("'word'").map { it.messageId })
        assertEquals(listOf(5L, 6L), search("😀").map { it.messageId })
        assertEquals(listOf(5L), search("ёж").map { it.messageId })
        assertEquals(listOf(5L), search("ЁЖ").map { it.messageId })
        assertEquals(listOf(6L), search("еж").map { it.messageId })
        assertEquals(listOf(7L), search("Σ").map { it.messageId })
    }

    @Test
    fun searchUsesVisibleRegularChatsAndExcludesPushAndSystemRows() = runBlocking {
        makeChats(
            "regular" to Shared.ChatType.CHAT_TYPE_REGULAR.number,
            "private" to Shared.ChatType.CHAT_TYPE_PRIVATE.number,
            "secret" to Shared.ChatType.CHAT_TYPE_SECRET.number,
        )
        database.cacheDao().upsertChats(listOf(chat("hidden", Shared.ChatType.CHAT_TYPE_REGULAR.number)))
        save(CHAT, message(1, "needle"))
        save("hidden", message(2, "needle"))
        database.cacheDao().deleteChat(SCOPE, "hidden")
        save(CHAT, message(3, "needle", clientOperationId = "push-preview"))
        save(CHAT, message(4, "needle", type = Shared.MessageContentType.SYSTEM))
        save("private", message(5, "needle"))
        save("secret", message(6, "needle"))

        assertEquals(listOf(1L), search("needle").map { it.messageId })

        database.cacheDao().upsertSearchVisibility(
            CachedChatSearchVisibilityEntity(
                scopeId = SCOPE,
                chatId = CHAT,
                isHidden = true,
                visibleAfterSeconds = null,
                visibleAfterNanos = null,
                visibleAfterMessageId = null,
                hasPreciseNanos = false,
                isPrivateChat = true,
            )
        )
        assertEquals(listOf(1L), search("needle").map { it.messageId })
    }

    @Test
    fun authorDateAndAttachmentFiltersMatchServerSearchRules() = runBlocking {
        makeChats("regular")
        save(
            message(10, "filter", senderId = 7, seconds = 100, attachments = listOf(Shared.MessageAttachmentType.IMAGE)),
            message(11, "filter", senderId = 8, seconds = 200),
            message(12, "filter", senderId = 7, seconds = 300, attachments = listOf(Shared.MessageAttachmentType.MESSAGE_ATTACHMENT_TYPE_UNKNOWN)),
            message(13, "filter", senderId = 7, seconds = 400, attachments = listOf(Shared.MessageAttachmentType.FORWARDED_MESSAGE)),
            message(14, "filter", senderId = 0, senderUuid = "peer-uuid", seconds = 500),
        )

        assertEquals(listOf(13L, 12L, 10L), search("filter", authorId = 7).map { it.messageId })
        assertEquals(listOf(11L, 10L), search("filter", beforeMillis = 300_000).map { it.messageId })
        assertEquals(listOf(14L, 13L, 12L, 11L), search("filter", fromMillis = 200_000).map { it.messageId })
        assertEquals(listOf(10L), search("filter", presence = 1).map { it.messageId })
        assertEquals(listOf(14L, 13L, 12L, 11L), search("filter", presence = 2).map { it.messageId })
        assertEquals(listOf(10L), search("filter", typeMask = 1 shl Shared.MessageAttachmentType.IMAGE.number).map { it.messageId })
        assertEquals(listOf(14L), search("filter", authorUuid = "peer-uuid").map { it.messageId })
        database.cacheDao().upsertChats(listOf(chat(OTHER_SCOPE, "regular", Shared.ChatType.CHAT_TYPE_REGULAR.number)))
        save(OTHER_SCOPE, "regular", message(15, "filter"))
        assertEquals(listOf(15L), search("filter", scope = OTHER_SCOPE).map { it.messageId })
        assertEquals(listOf(10L), search("filter", scope = SCOPE, typeMask = 1 shl Shared.MessageAttachmentType.IMAGE.number).map { it.messageId })
    }

    @Test
    fun chatFilterPagesAndCountsOnlyTheRequestedChat() = runBlocking {
        makeChats("regular", "other")
        (1L..50L).forEach { save(if (it % 2 == 0L) CHAT else "other", message(it, "interleaved", seconds = it / 4)) }
        save(CHAT, message(51, "unrelated"))

        val found = mutableListOf<Long>()
        var cursor: MessageSearchCursor? = null
        do {
            val page = search("interleaved", cursor = cursor, limit = 8, chatId = CHAT)
            found += page.take(7).map { it.messageId }
            val last = page.take(7).last()
            cursor = MessageSearchCursor(last.sentAtSeconds, last.sentAtNanos, last.messageId, CHAT)
        } while (page.size > 7)

        assertEquals((1L..50L).filter { it % 2 == 0L }.reversed(), found)
        assertEquals(25, count("interleaved", CHAT))
        assertEquals(50, count("interleaved", ""))
        assertEquals(0, count("interleaved", "missing"))
    }

    @Test
    fun paginationIsBoundedAndUsesTimestampAndMessageCursor() = runBlocking {
        makeChats("regular")
        save((1L..300L).map { message(it, "large result", seconds = 123) })

        val first = search("large", limit = 21)
        assertEquals(21, first.size)
        assertEquals(300L, first.first().messageId)
        assertEquals(280L, first.last().messageId)
        val lastVisible = first[19]
        val next = search(
            "large",
            cursor = MessageSearchCursor(123, 0, lastVisible.messageId, CHAT),
            limit = 21,
        )
        assertEquals(21, next.size)
        assertEquals(280L, next.first().messageId)
        assertTrue(first.take(20).map { it.messageId }.intersect(next.map { it.messageId }.toSet()).isEmpty())
    }

    @Test
    fun replacingOrDeletingCachedMessagesChangesTheSearchableTextImmediately() = runBlocking {
        makeChats("regular")
        val original = message(1, "old phrase").toCachedMessageEntity(SCOPE, CHAT)
        database.cacheDao().upsertMessages(listOf(original))
        assertEquals(listOf(1L), search("old phrase").map { it.messageId })

        database.cacheDao().upsertMessages(listOf(message(1, "new phrase").toCachedMessageEntity(SCOPE, CHAT)))
        assertTrue(search("old phrase").isEmpty())
        assertEquals(listOf(1L), search("new phrase").map { it.messageId })

        database.cacheDao().deleteMessage(SCOPE, CHAT, 1)
        assertTrue(search("new phrase").isEmpty())
    }

    @Test
    fun cachedPrivateAroundQueryKeepsTheOfflineTargetAndOnlyItsChatNeighbors() = runBlocking {
        database.cacheDao().upsertPrivateMessages(
            (1L..6L).map { id ->
                CachedPrivateMessageEntity(SCOPE, "private-a", id, id * 1000, byteArrayOf(id.toByte()))
            } + listOf(CachedPrivateMessageEntity(SCOPE, "private-b", 4, 4000, byteArrayOf(4)))
        )

        val first = database.cacheDao().firstPrivateMessagesPage(SCOPE, "private-a", 3)
        val next = database.cacheDao().privateMessagesBeforePage(SCOPE, "private-a", first.last().messageId, 3)
        assertEquals(listOf(6L, 5L, 4L), first.map { it.messageId })
        assertEquals(listOf(3L, 2L, 1L), next.map { it.messageId })
    }

    @Test
    fun privateBeforeKeysetIsBoundedAndUsesTheCompositePrimaryKeyAtVolume() = runBlocking {
        database.cacheDao().upsertPrivateMessages((1L..3_000L).map { id ->
            CachedPrivateMessageEntity(SCOPE, "private-a", id, id * 1000, byteArrayOf(id.toByte()))
        })
        val first = database.cacheDao().firstPrivateMessagesPage(SCOPE, "private-a", 100)
        val second = database.cacheDao().privateMessagesBeforePage(SCOPE, "private-a", first.last().messageId, 100)
        assertEquals(100, first.size)
        assertEquals(100, second.size)
        assertEquals(3000L, first.first().messageId)
        assertEquals(2901L, first.last().messageId)
        assertEquals(2900L, second.first().messageId)
        assertTrue(first.map { it.messageId }.intersect(second.map { it.messageId }.toSet()).isEmpty())

        val details = mutableListOf<String>()
        database.openHelper.readableDatabase.query(
            "EXPLAIN QUERY PLAN SELECT * FROM cached_private_messages " +
                "WHERE scopeId = ? AND chatId = ? AND messageId < ? " +
                "ORDER BY messageId DESC LIMIT ?",
            arrayOf<Any>(SCOPE, "private-a", 2901L, 100),
        ).use { cursor ->
            while (cursor.moveToNext()) details += cursor.getString(3)
        }
        val plan = details.joinToString(" ")
        assertTrue(plan.contains("SEARCH") && plan.contains("cached_private_messages"))
        assertFalse(plan.contains("TEMP B-TREE"))
    }

    @Test
    fun searchBackfillAdvancesByScopedPrimaryKeyWithoutRepeatingRows() = runBlocking {
        makeChats("chat-a", "chat-b")
        database.cacheDao().upsertMessages(
            (1L..350L).map { message(it, "legacy").toCachedMessageEntity(SCOPE, "chat-a").copy(searchText = null) } +
                (1L..100L).map { message(it, "legacy").toCachedMessageEntity(SCOPE, "chat-b").copy(searchText = null) }
        )

        val first = database.cacheDao().firstMessagesSearchBackfillPage(SCOPE, 100)
        val second = database.cacheDao().messagesAfterSearchProgress(SCOPE, first.last().chatId, first.last().messageId, 100)
        assertEquals(100, first.size)
        assertEquals(100, second.size)
        assertEquals("chat-a", first.first().chatId)
        assertEquals(100L, first.last().messageId)
        assertEquals(101L, second.first().messageId)
        assertTrue(first.map { it.chatId to it.messageId }.intersect(second.map { it.chatId to it.messageId }.toSet()).isEmpty())

        val details = mutableListOf<String>()
        database.openHelper.readableDatabase.query(
            "EXPLAIN QUERY PLAN SELECT * FROM cached_messages WHERE scopeId = ? " +
                "AND (chatId > ? OR (chatId = ? AND messageId > ?)) " +
                "ORDER BY chatId, messageId LIMIT ?",
            arrayOf<Any>(SCOPE, first.last().chatId, first.last().chatId, first.last().messageId, 100),
        ).use { cursor ->
            while (cursor.moveToNext()) details += cursor.getString(3)
        }
        val plan = details.joinToString(" ")
        assertTrue(plan.contains("SEARCH") && plan.contains("cached_messages"))
        assertFalse(plan.contains("TEMP B-TREE"))
    }

    private suspend fun makeChats(vararg chats: Pair<String, Int>) {
        database.cacheDao().upsertChats(chats.map { (id, type) -> chat(id, type) })
    }

    private suspend fun makeChats(vararg ids: String) {
        database.cacheDao().upsertChats(ids.map { chat(it, Shared.ChatType.CHAT_TYPE_REGULAR.number) })
    }

    private suspend fun save(vararg messages: Shared.Message) = save(SCOPE, CHAT, *messages)

    private suspend fun save(scope: String, chatId: String, vararg messages: Shared.Message) {
        database.cacheDao().upsertMessages(messages.map { it.toCachedMessageEntity(scope, chatId) })
    }

    private suspend fun save(chatId: String, vararg messages: Shared.Message) = save(SCOPE, chatId, *messages)

    private suspend fun save(messages: List<Shared.Message>) = save(SCOPE, CHAT, *messages.toTypedArray())

    private suspend fun search(
        text: String,
        scope: String = SCOPE,
        authorId: Long? = null,
        authorUuid: String = "",
        fromMillis: Long? = null,
        beforeMillis: Long? = null,
        presence: Int = 0,
        typeMask: Int = 0,
        cursor: MessageSearchCursor? = null,
        limit: Int = 50,
        chatId: String = "",
    ) = database.cacheDao().searchRegularMessages(
            scopeId = scope,
            chatId = chatId,
            needle = text.trim().foldMessageSearchCase(),
            authorId = authorId,
            authorUuid = authorUuid,
            sentFromMillis = fromMillis,
            sentBeforeMillis = beforeMillis,
            attachmentPresence = presence,
            attachmentTypesMask = typeMask,
            cursorSeconds = cursor?.sentAtSeconds,
            cursorNanos = cursor?.sentAtNanos ?: 0,
            cursorMessageId = cursor?.messageId ?: 0L,
            cursorChatId = cursor?.chatId.orEmpty(),
            cursorIsPrivate = cursor?.isPrivateChat ?: false,
            limit = limit,
        )

    private suspend fun count(text: String, chatId: String) = database.cacheDao().countRegularMessages(
        scopeId = SCOPE, chatId = chatId, needle = text.foldMessageSearchCase(), authorId = null, authorUuid = "",
        sentFromMillis = null, sentBeforeMillis = null, attachmentPresence = 0, attachmentTypesMask = 0,
    )

    private fun chat(id: String, type: Int) = chat(SCOPE, id, type)

    private fun chat(scope: String, id: String, type: Int) = CachedChatEntity(
        scopeId = scope,
        chatId = id,
        title = id,
        picture = "",
        pictureFileId = "",
        picturePreviewFileId = "",
        isGroupChat = true,
        lastMessageId = null,
        lastMessageSenderId = null,
        lastMessageText = null,
        lastMessageSentAt = null,
        lastMessageReadBy = "",
        memberIds = "",
        countUnread = 0,
        firstUnreadMessageId = 0,
        chatTypeNumber = type,
        lastActivityAt = 0,
        privateInviteStateNumber = Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED.number,
        privateInviterUserId = 0,
        hasDraft = false,
    )

    private fun message(
        id: Long,
        text: String,
        senderId: Long = 7,
        senderUuid: String = "",
        seconds: Long = id,
        nanos: Int = 0,
        attachments: List<Shared.MessageAttachmentType> = emptyList(),
        type: Shared.MessageContentType = Shared.MessageContentType.GENERIC,
        clientOperationId: String = "",
    ) = Shared.Message.newBuilder()
        .setId(id)
        .setSenderId(senderId)
        .setSenderUuid(senderUuid)
        .setSentAt(Timestamp.newBuilder().setSeconds(seconds).setNanos(nanos))
        .setContent(Shared.MessageContent.newBuilder().setText(text).addAllAttachments(
            attachments.map { Shared.MessageAttachment.newBuilder().setType(it).build() },
        ))
        .setType(type)
        .setClientOperationId(clientOperationId)
        .build()

    private companion object {
        const val SCOPE = "server|1"
        const val OTHER_SCOPE = "server|2"
        const val CHAT = "regular"
    }
}
