package com.barkfluff.client

import barkfluff.shared.Shared
import com.barkfluff.client.cache.ChatReadConfirmed
import com.barkfluff.client.cache.LocalReadBadgeOwner
import com.barkfluff.client.cache.ChatReadMessages
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.ChatPage
import com.barkfluff.client.domain.model.LastMessageSummary
import com.barkfluff.client.chat.isLocalSender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatListRealtimeMergeTest {

    @Test
    fun `new message during list load survives remote response and is cached`() = runTest {
        val original = chat(countUnread = 1L, lastMessageId = 4L, lastActivityAt = 40L)
        val gateway = DeferredChatGateway()
        val journal = ChatListEventJournal()
        val cache = MemoryChatListCache(listOf(original))
        val load = async(start = CoroutineStart.UNDISPATCHED) {
            val page = gateway.chats()
            mergeChatListSnapshot(listOf(original), page.chats, true, journal.snapshot(), USER_ID).also {
                cache.save(it)
            }
        }

        journal.record(
            ChatListRealtimeEvent.NewMessage(
                chatId = CHAT_ID,
                senderId = PEER_ID,
                messageId = 5L,
                text = "realtime",
                sentAtMillis = 50L,
            )
        )
        gateway.complete(listOf(chat(countUnread = 1L, lastMessageId = 4L, lastActivityAt = 40L)))

        val merged = load.await().single()
        assertEquals(5L, merged.lastMessage?.id)
        assertEquals(50L, merged.lastActivityAt)
        assertEquals(2L, merged.countUnread)
        assertEquals(listOf(merged), cache.read())
    }

    @Test
    fun `read during list load clears stale unread count in memory and cache`() = runTest {
        val original = chat(countUnread = 3L, lastMessageId = 12L, lastActivityAt = 120L, firstUnreadId = 10L)
        val gateway = DeferredChatGateway()
        val journal = ChatListEventJournal()
        val cache = MemoryChatListCache(listOf(original))
        val load = async(start = CoroutineStart.UNDISPATCHED) {
            val page = gateway.chats()
            mergeChatListSnapshot(listOf(original), page.chats, true, journal.snapshot(), USER_ID).also {
                cache.save(it)
            }
        }

        journal.record(ChatListRealtimeEvent.Read(CHAT_ID, throughMessageId = 12L))
        gateway.complete(listOf(chat(countUnread = 3L, lastMessageId = 12L, lastActivityAt = 120L, firstUnreadId = 10L)))

        val merged = load.await().single()
        assertEquals(0L, merged.countUnread)
        assertEquals(0L, merged.firstUnreadMessageId)
        assertEquals(listOf(merged), cache.read())
    }

    @Test
    fun `incoming message after read during load remains unread`() = runTest {
        val original = chat(countUnread = 4L, lastMessageId = 12L, lastActivityAt = 120L, firstUnreadId = 10L)
        val gateway = DeferredChatGateway()
        val journal = ChatListEventJournal()
        val cache = MemoryChatListCache(listOf(original))
        val load = async(start = CoroutineStart.UNDISPATCHED) {
            val page = gateway.chats()
            mergeChatListSnapshot(listOf(original), page.chats, true, journal.snapshot(), USER_ID).also {
                cache.save(it)
            }
        }

        journal.record(ChatListRealtimeEvent.Read(CHAT_ID, throughMessageId = 12L))
        journal.record(
            ChatListRealtimeEvent.NewMessage(
                chatId = CHAT_ID,
                senderId = PEER_ID,
                messageId = 13L,
                text = "after read",
                sentAtMillis = 130L,
            )
        )
        gateway.complete(listOf(chat(countUnread = 4L, lastMessageId = 12L, lastActivityAt = 120L, firstUnreadId = 10L)))

        val merged = load.await().single()
        assertEquals(13L, merged.lastMessage?.id)
        assertEquals(1L, merged.countUnread)
        assertEquals(listOf(merged), cache.read())
    }

    @Test
    fun `exact first unread ID decrements once and later IDs keep possible unread count`() {
        val original = chat(countUnread = 3L, lastMessageId = 12L, firstUnreadId = 10L)
        val read = ChatListRealtimeEvent.ReadMessages(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageIds = listOf(10L, 11L, 12L),
            locallyAdjustedMessageIds = listOf(10L, 11L, 12L),
        )

        val merged = applyChatListRealtimeEvents(listOf(original), listOf(read, read), USER_ID).single()

        assertEquals(2L, merged.countUnread)
        assertEquals(0L, merged.firstUnreadMessageId)
    }

    @Test
    fun `ReadBy echo for later pending ID cannot subtract saved first unread count`() {
        val afterRestart = chat(countUnread = 1L, lastMessageId = 11L, firstUnreadId = 10L)
        val echo = ChatListRealtimeEvent.ReadConfirmed(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageId = 11L,
            occurredAtMillis = 20L,
        )

        val merged = applyChatListRealtimeEvents(listOf(afterRestart), listOf(echo, echo), USER_ID).single()

        assertEquals(1L, merged.countUnread)
        assertEquals(10L, merged.firstUnreadMessageId)
    }

    @Test
    fun `ReadBy confirmations for later IDs preserve first unread while a new message increments once`() {
        val baseline = chat(countUnread = 1L, lastMessageId = 12L, firstUnreadId = 10L)
        val events = listOf(
            ChatListRealtimeEvent.ReadConfirmed(SCOPE_ID, CHAT_ID, 11L, occurredAtMillis = 20L),
            ChatListRealtimeEvent.ReadConfirmed(SCOPE_ID, CHAT_ID, 12L, occurredAtMillis = 21L),
            ChatListRealtimeEvent.NewMessage(CHAT_ID, PEER_ID, 13L, "new after reads", 130L),
        )

        val merged = applyChatListRealtimeEvents(listOf(baseline), events, USER_ID).single()

        assertEquals(2L, merged.countUnread)
        assertEquals(10L, merged.firstUnreadMessageId)
        assertEquals(13L, merged.lastMessage?.id)
    }

    @Test
    fun `duplicate ReadBy exact confirmation only reduces the badge once`() {
        val baseline = chat(countUnread = 1L, lastMessageId = 10L, firstUnreadId = 10L)
        val confirmation = ChatListRealtimeEvent.ReadConfirmed(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageId = 10L,
            occurredAtMillis = 20L,
        )

        val merged = applyChatListRealtimeEvents(listOf(baseline), listOf(confirmation, confirmation), USER_ID).single()

        assertEquals(0L, merged.countUnread)
        assertEquals(0L, merged.firstUnreadMessageId)
    }

    @Test
    fun `ack after restart preserves the local badge and requests a fresh list`() {
        val owner = LocalReadBadgeOwner(SCOPE_ID, CHAT_ID, 10L)
        val cachedLocalSnapshot = chat(countUnread = 0L, lastMessageId = 10L, firstUnreadId = 0L)
        val confirmation = ChatListRealtimeEvent.ReadConfirmed(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageId = 10L,
            occurredAtMillis = 20L,
            requiresListRefresh = true,
        )

        val afterReplay = reduceChatListRealtimeEvents(
            listOf(cachedLocalSnapshot),
            listOf(confirmation, confirmation),
            USER_ID,
            initialLocalReadBadgeOwners = setOf(owner),
        )

        assertEquals(0L, afterReplay.chats.single().countUnread)
        assertEquals(setOf(owner), afterReplay.localReadBadgeOwners)
        assertTrue(confirmation.requiresListRefresh)
        val mappedAck = chatReadOverlayEventForScope(
            ChatReadConfirmed(SCOPE_ID, CHAT_ID, 10L, occurredAtMillis = 20L, requiresListRefresh = true),
            SCOPE_ID,
        )
        assertTrue(mappedAck is ChatListRealtimeEvent.ReadConfirmed && mappedAck.requiresListRefresh)

        val requestThatPredatesAck = filterReadEventsForSnapshot(
            listOf(confirmation),
            SCOPE_ID,
            requestStartedAtMillis = 10L,
            authoritativeChatIds = setOf(CHAT_ID),
        )
        assertEquals(
            listOf(confirmation),
            filterReadEventsForSnapshot(
                listOf(confirmation),
                SCOPE_ID,
                requestStartedAtMillis = confirmation.occurredAtMillis,
                authoritativeChatIds = setOf(CHAT_ID),
            ),
        )
        val staleResponse = reduceChatListRealtimeEvents(
            listOf(chat(countUnread = 1L, lastMessageId = 10L, firstUnreadId = 10L)),
            requestThatPredatesAck,
            USER_ID,
        )
        assertEquals(0L, staleResponse.chats.single().countUnread)

        val requestStartedAfterAck = filterReadEventsForSnapshot(
            listOf(confirmation),
            SCOPE_ID,
            requestStartedAtMillis = 21L,
            authoritativeChatIds = setOf(CHAT_ID),
        )
        assertTrue(requestStartedAfterAck.isEmpty())
        assertEquals(
            0L,
            reduceChatListRealtimeEvents(
                listOf(chat(countUnread = 0L, lastMessageId = 10L, firstUnreadId = 0L)),
                requestStartedAfterAck,
                USER_ID,
            ).chats.single().countUnread,
        )
    }

    @Test
    fun `folded local read owner hydrates and late rejection restores only that exact delta`() {
        val original = chat(countUnread = 2L, lastMessageId = 11L, firstUnreadId = 10L)
        val read = ChatListRealtimeEvent.ReadMessages(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageIds = listOf(10L),
            locallyAdjustedMessageIds = listOf(10L),
        )
        val owner = LocalReadBadgeOwner(SCOPE_ID, CHAT_ID, 10L)
        val snapshotReplay = reduceChatListRealtimeEvents(listOf(original), listOf(read), USER_ID)
        assertEquals(1L, snapshotReplay.chats.single().countUnread)
        assertEquals(setOf(owner), snapshotReplay.localReadBadgeOwners)

        val hydrated = reduceChatListRealtimeEvents(
            snapshotReplay.chats,
            emptyList(),
            USER_ID,
            initialLocalReadBadgeOwners = snapshotReplay.localReadBadgeOwners,
        )
        val rejectionAfterSnapshotStart = ChatListRealtimeEvent.ReadRejected(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageIds = listOf(10L),
            locallyAdjustedMessageIds = emptyList(),
        )
        val rejected = reduceChatListRealtimeEvents(
            hydrated.chats,
            listOf(rejectionAfterSnapshotStart),
            USER_ID,
            initialLocalReadBadgeOwners = hydrated.localReadBadgeOwners,
        )

        assertEquals(2L, rejected.chats.single().countUnread)
        assertTrue(rejected.localReadBadgeOwners.isEmpty())
    }

    @Test
    fun `new authoritative snapshot drops prior owners before later rejection replay`() {
        val owner = LocalReadBadgeOwner(SCOPE_ID, CHAT_ID, 10L)
        val remainingServerUnread = chat(countUnread = 1L, lastMessageId = 12L, firstUnreadId = 11L)
        val activeOwners = retainLocalReadBadgeOwnersForUnlistedChats(setOf(owner), setOf(CHAT_ID))
        val rejection = ChatListRealtimeEvent.ReadRejected(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageIds = listOf(10L),
            locallyAdjustedMessageIds = emptyList(),
        )

        val result = reduceChatListRealtimeEvents(
            listOf(remainingServerUnread),
            listOf(rejection),
            USER_ID,
            initialLocalReadBadgeOwners = activeOwners,
        )

        assertEquals(1L, result.chats.single().countUnread)
        assertTrue(result.localReadBadgeOwners.isEmpty())
    }

    @Test
    fun `replaying an exact read over its owned delta does not decrement again`() {
        val owner = LocalReadBadgeOwner(SCOPE_ID, CHAT_ID, 10L)
        val chatWithOwnedDelta = chat(countUnread = 1L, lastMessageId = 11L, firstUnreadId = 10L)
        val read = ChatListRealtimeEvent.ReadMessages(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageIds = listOf(10L),
            locallyAdjustedMessageIds = listOf(10L),
        )

        val result = reduceChatListRealtimeEvents(
            listOf(chatWithOwnedDelta),
            listOf(read),
            USER_ID,
            initialLocalReadBadgeOwners = setOf(owner),
        )

        assertEquals(1L, result.chats.single().countUnread)
        assertEquals(setOf(owner), result.localReadBadgeOwners)
    }

    @Test
    fun `ambiguous server count and rejection do not restore an older local delta`() {
        val authoritative = chat(countUnread = 2L, lastMessageId = 12L, firstUnreadId = 10L)
        val reject = ChatListRealtimeEvent.ReadRejected(
            scopeId = SCOPE_ID,
            chatId = CHAT_ID,
            messageIds = listOf(12L),
            locallyAdjustedMessageIds = emptyList(),
        )
        val afterReject = applyChatListRealtimeEvents(listOf(authoritative), listOf(reject), USER_ID).single()
        assertEquals(2L, afterReject.countUnread)

        val withNewMessage = chat(countUnread = 2L, lastMessageId = 13L, firstUnreadId = 10L)
        val oldConfirmations = listOf(11L, 12L).map { id ->
            ChatListRealtimeEvent.ReadConfirmed(SCOPE_ID, CHAT_ID, id, occurredAtMillis = 50L)
        }
        val replay = filterReadEventsForSnapshot(oldConfirmations, SCOPE_ID, requestStartedAtMillis = 100L)
        assertTrue(replay.isEmpty())
        assertEquals(2L, applyChatListRealtimeEvents(listOf(withNewMessage), replay, USER_ID).single().countUnread)
    }

    @Test
    fun `permanent reject rolls back only a delta applied to this reduction`() {
        val original = chat(countUnread = 3L, lastMessageId = 12L, firstUnreadId = 10L)
        val events = listOf(
            ChatListRealtimeEvent.ReadMessages(
                scopeId = SCOPE_ID,
                chatId = CHAT_ID,
                messageIds = listOf(10L),
                locallyAdjustedMessageIds = listOf(10L),
            ),
            ChatListRealtimeEvent.ReadRejected(SCOPE_ID, CHAT_ID, listOf(10L), listOf(10L)),
            ChatListRealtimeEvent.ReadRejected(SCOPE_ID, CHAT_ID, listOf(10L), listOf(10L)),
        )

        val merged = applyChatListRealtimeEvents(listOf(original), events, USER_ID).single()

        assertEquals(3L, merged.countUnread)
        assertEquals(10L, merged.firstUnreadMessageId)
    }

    @Test
    fun `local and reject overlay events are scoped and stale journal entries do not replay`() {
        val event = ChatReadMessages(SCOPE_ID, CHAT_ID, listOf(10L), listOf(10L), occurredAtMillis = 30L)
        val rejected = com.barkfluff.client.cache.ChatReadRejected(
            SCOPE_ID,
            CHAT_ID,
            listOf(10L),
            listOf(10L),
            occurredAtMillis = 50L,
        )
        assertTrue(chatReadOverlayEventForScope(event, "other-scope") == null)
        assertTrue(chatReadOverlayEventForScope(event, SCOPE_ID) is ChatListRealtimeEvent.ReadMessages)
        assertTrue(chatReadOverlayEventForScope(rejected, "other-scope") == null)
        assertTrue(chatReadOverlayEventForScope(rejected, SCOPE_ID) is ChatListRealtimeEvent.ReadRejected)
        assertTrue(filterReadEventsForSnapshot(listOf(
            ChatListRealtimeEvent.ReadMessages(SCOPE_ID, CHAT_ID, listOf(10L), listOf(10L), 30L),
            chatReadOverlayEventForScope(rejected, SCOPE_ID)!!,
        ), SCOPE_ID, requestStartedAtMillis = 40L).single() is ChatListRealtimeEvent.ReadRejected)
    }

    @Test
    fun `hidden IDs remain explicit for page cache removal while unrelated chat events replay`() {
        val events = listOf(
            ChatListRealtimeEvent.Hidden(OTHER_CHAT_ID),
            ChatListRealtimeEvent.NewMessage(CHAT_ID, PEER_ID, 7L, "new", 70L),
        )

        assertEquals(setOf(OTHER_CHAT_ID), hiddenChatIds(events))
        val merged = applyChatListRealtimeEvents(
            listOf(chat(id = CHAT_ID, countUnread = 0L, lastMessageId = 4L), chat(id = OTHER_CHAT_ID)),
            events,
            USER_ID,
        )
        assertEquals(listOf(CHAT_ID), merged.map { it.id })
    }

    @Test
    fun `paging replays hidden regular and private chats against the expanded base`() {
        val regular = chat(id = CHAT_ID, countUnread = 0L, lastMessageId = 4L)
        val hiddenRegularId = OTHER_CHAT_ID
        val hiddenPrivateId = "00000000-0000-0000-0000-000000000003"
        val expandedPage = listOf(
            regular,
            chat(id = hiddenRegularId, countUnread = 0L, lastMessageId = 5L),
            chat(id = hiddenPrivateId, countUnread = 0L, lastMessageId = 6L)
                .copy(chatType = Shared.ChatType.CHAT_TYPE_PRIVATE),
        )
        val events = listOf(
            ChatListRealtimeEvent.Hidden(hiddenRegularId),
            ChatListRealtimeEvent.Hidden(hiddenPrivateId),
            ChatListRealtimeEvent.NewMessage(CHAT_ID, PEER_ID, 7L, "new", 70L),
            ChatListRealtimeEvent.PrivateMessage(hiddenPrivateId, PEER_ID, 8L, 80L),
        )

        val merged = applyChatListRealtimeEvents(expandedPage, events, USER_ID)

        assertEquals(listOf(CHAT_ID), merged.map { it.id })
        assertEquals(7L, merged.single().lastMessage?.id)
    }

    @Test
    fun `new message raises its chat and private message creates one unread`() {
        val existing = chat(countUnread = 0L, lastMessageId = 4L, lastActivityAt = 40L)
        val older = chat(id = OTHER_CHAT_ID, countUnread = 0L, lastMessageId = 3L, lastActivityAt = 30L)
        val privateChatId = "00000000-0000-0000-0000-000000000003"
        val privateMessage = ChatListRealtimeEvent.PrivateMessage(
            chatId = privateChatId,
            senderId = PEER_ID,
            messageId = 21L,
            sentAtMillis = 130L,
        )

        val merged = mergeChatListSnapshot(
            cachedChats = listOf(existing, older),
            remoteChats = listOf(existing, older),
            isCompleteSnapshot = true,
            realtimeEvents = listOf(
                ChatListRealtimeEvent.NewMessage(CHAT_ID, PEER_ID, 5L, "new", 50L),
                ChatListRealtimeEvent.Read(privateChatId, throughMessageId = 20L),
                privateMessage,
                privateMessage,
            ),
            currentUserId = USER_ID,
        )

        assertEquals(privateChatId, merged.first().id)
        assertEquals(CHAT_ID, merged[1].id)
        assertEquals(5L, merged[1].lastMessage?.id)
        assertEquals(1L, merged.first().countUnread)
        assertEquals(21L, merged.first().lastMessage?.id)
    }

    @Test
    fun `remote uuid message without local numeric id stays incoming and identifies federated peer`() {
        val remoteUuid = "8dcf93cb-743a-4af8-88c9-21d86d080f2a"
        val merged = applyChatListRealtimeEvents(
            initialChats = emptyList(),
            events = listOf(
                ChatListRealtimeEvent.NewMessage(
                    chatId = CHAT_ID,
                    senderId = 0L,
                    messageId = 1L,
                    text = "remote",
                    sentAtMillis = 10L,
                    senderUuid = remoteUuid,
                ),
            ),
            currentUserId = USER_ID,
        ).single()

        assertEquals(remoteUuid, merged.remotePeerUuid)
        assertTrue(merged.isFederated)
        assertEquals(listOf(USER_ID), merged.memberIds)
        assertEquals(1L, merged.countUnread)
        assertEquals(remoteUuid, merged.lastMessage?.senderUuid)
        assertEquals(false, isLocalSender(0L, USER_ID))
    }

    @Test
    fun `hidden chat during list load is not restored or cached`() = runTest {
        val gateway = DeferredChatGateway()
        val journal = ChatListEventJournal()
        val cache = MemoryChatListCache(listOf(chat()))
        val load = async(start = CoroutineStart.UNDISPATCHED) {
            val page = gateway.chats()
            mergeChatListSnapshot(emptyList(), page.chats, true, journal.snapshot(), USER_ID).also {
                cache.save(it)
            }
        }

        journal.record(ChatListRealtimeEvent.Hidden(CHAT_ID))
        gateway.complete(listOf(chat()))

        assertTrue(load.await().isEmpty())
        assertTrue(cache.read().isEmpty())
    }

    private class DeferredChatGateway {
        private val response = CompletableDeferred<ChatPage>()

        suspend fun chats(): ChatPage = response.await()

        fun complete(chats: List<ChatSummary>) {
            response.complete(ChatPage(chats, chats.size))
        }
    }

    private class MemoryChatListCache(initial: List<ChatSummary>) {
        private var rows = initial

        suspend fun save(chats: List<ChatSummary>) {
            rows = chats
        }

        suspend fun read(): List<ChatSummary> = rows
    }

    private fun chat(
        id: String = CHAT_ID,
        countUnread: Long = 0L,
        lastMessageId: Long? = null,
        lastActivityAt: Long = lastMessageId?.times(10) ?: 0L,
        firstUnreadId: Long = 0L,
    ) = ChatSummary(
        id = id,
        title = "Alice",
        picture = "",
        isGroupChat = false,
        lastMessage = lastMessageId?.let { id ->
            LastMessageSummary(id, PEER_ID, "message-$id", lastActivityAt, listOf(PEER_ID))
        },
        memberIds = listOf(USER_ID, PEER_ID),
        countUnread = countUnread,
        firstUnreadMessageId = firstUnreadId,
        lastActivityAt = lastActivityAt,
    )

    private companion object {
        const val SCOPE_ID = "node|1"
        const val CHAT_ID = "00000000-0000-0000-0000-000000000001"
        const val USER_ID = 1L
        const val PEER_ID = 2L
        const val OTHER_CHAT_ID = "00000000-0000-0000-0000-000000000002"
    }
}
