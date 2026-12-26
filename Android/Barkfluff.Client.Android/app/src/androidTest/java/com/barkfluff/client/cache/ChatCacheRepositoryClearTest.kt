package com.barkfluff.client.cache

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.crypto.PrivateChatCrypto
import com.barkfluff.client.domain.gateway.ChatDraftGateway
import com.barkfluff.client.domain.model.ChatDraftData
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.LastMessageSummary
import com.barkfluff.client.domain.model.MessageSearchQuery
import com.barkfluff.client.domain.model.UserBadgeInfo
import com.barkfluff.client.drafts.ChatDraftRepository
import com.barkfluff.client.drafts.ChatDraftSyncState
import com.barkfluff.client.drafts.ComposerAttachmentStore
import com.barkfluff.client.drafts.ProtectedChatDraftRepository
import com.barkfluff.client.drafts.ProtectedChatDraftSendSnapshot
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatCacheRepositoryClearTest {

    private lateinit var context: Context
    private lateinit var globalParam: GlobalParam
    private lateinit var cache: ChatCacheRepository
    private lateinit var scope: CacheScope
    private lateinit var repositories: MutableList<ChatCacheRepository>
    private var originalSocketBeacon = ""
    private var originalSocketMessages = ""
    private var originalUserId = 0L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        globalParam = GlobalParam(context)
        originalSocketBeacon = globalParam.socketBeacon
        originalSocketMessages = globalParam.socketMessages
        originalUserId = globalParam.userId
        globalParam.socketBeacon = "https://clear-cache-test.local"
        globalParam.userId = 987654321L
        scope = CacheScope("https://clear-cache-test.local|987654321")
        cache = ChatCacheRepository(context)
        repositories = mutableListOf(cache)
    }

    @After
    fun tearDown() = runBlocking {
        repositories.asReversed().forEach { it.clearAll() }
        GlobalParam(context).apply {
            socketBeacon = originalSocketBeacon
            socketMessages = originalSocketMessages
            userId = originalUserId
        }
        Unit
    }

    @Test
    fun clearHistoryCacheKeepsDurableStateAndDatabaseCanBeReopened() = runBlocking {
        cache.saveChatPage(scope, listOf(chat("chat")), totalCount = 1)
        cache.saveMessages(scope, "chat", listOf(message(1)))
        cache.savePrivateMessages(scope, "chat", listOf(encryptedMessage(2)))
        cache.saveSecretMessage(scope, "secret-chat", "secret-1", "Peer", "secret", 1)
        cache.saveChatDraft(scope, draft("chat", revision = "draft-revision"))
        cache.replaceUserBadges(
            userId = 42L,
            badges = listOf(UserBadgeInfo(7, "Helper", "", "full.png", "mini.png", 1234L, true)),
        )
        saveComposerAttachment()
        cache.saveOutgoing(scope, outgoing("queued").copy(notificationReadMessageId = 42L))

        cache.clearHistoryCache()

        assertEquals(null, cache.readChatList(scope))
        assertEquals(0, cache.stats().chatCount)
        assertTrue(cache.latestMessages(scope, "chat", 10).isEmpty())
        assertTrue(cache.latestPrivateMessages(scope, "chat", 10).isEmpty())
        assertTrue(cache.readUserBadges(42L).isEmpty())
        assertEquals(OutgoingMessageState.QUEUED, cache.outgoing(scope, "queued")?.state)
        assertEquals(42L, cache.readyPendingChatReadRanges(scope, nowMillis = Long.MAX_VALUE).single().upToMessageId)
        assertEquals(1, cache.readChatDrafts(scope).size)
        assertEquals(1, cache.readComposerAttachments(scope, "chat").size)
        assertEquals(1, cache.latestSecretMessages(scope, "secret-chat", 10).size)

        val reopenedCache = ChatCacheRepository(context)
        repositories += reopenedCache
        reopenedCache.saveMessages(scope, "chat", listOf(message(3)))
        assertEquals(3L, reopenedCache.latestMessages(scope, "chat", 10).single().id)
    }

    @Test
    fun privateCachePagesTraverseEveryMessageByIdBeforeAndAfterSearchTarget() = runBlocking {
        val chatId = "private-cache-pages"
        cache.savePrivateMessages(scope, chatId, (1L..125L).map { encryptedMessage(it, chatId) })

        val traversed = mutableListOf<Long>()
        var beforeCursor: Long? = null
        do {
            val page = cache.cachedPrivateMessagesPage(scope, chatId, beforeCursor, limit = 50)
            traversed += page.messages.map { it.id }
            beforeCursor = page.nextBeforeMessageId
        } while (beforeCursor != null)

        val afterFirst = cache.cachedPrivateMessagesAfterPage(scope, chatId, afterMessageId = 60, limit = 50)
        val afterSecond = cache.cachedPrivateMessagesAfterPage(
            scope, chatId, afterMessageId = checkNotNull(afterFirst.nextAfterMessageId), limit = 50,
        )

        assertEquals((1L..125L).toSet(), traversed.toSet())
        assertEquals(125, traversed.size)
        assertEquals((61L..110L).toList(), afterFirst.messages.map { it.id })
        assertEquals((111L..125L).toList(), afterSecond.messages.map { it.id })
        assertEquals(null, afterSecond.nextAfterMessageId)
    }

    @Test
    fun staleChatSnapshotCannotUnhideMessageFromBeforeSearchBackfill() = runBlocking {
        val cachedMessage = message(42L).toBuilder()
            .setSentAt(com.google.protobuf.Timestamp.newBuilder().setSeconds(123L).setNanos(42))
            .setContent(barkfluff.shared.Shared.MessageContent.newBuilder().setText("cached text"))
            .build()
        val snapshot = chat("chat").copy(
            lastMessage = LastMessageSummary(cachedMessage.id, cachedMessage.senderId, "cached text", 123000L, emptyList()),
        )
        cache.saveChatPage(scope, listOf(snapshot), totalCount = 1)
        cache.saveMessages(scope, snapshot.id, listOf(cachedMessage))
        val databaseField = ChatCacheRepository::class.java.getDeclaredField("database").apply { isAccessible = true }
        val database = databaseField.get(cache) as ChatCacheDatabase
        database.openHelper.writableDatabase.execSQL(
            "UPDATE cached_messages SET searchText = NULL, sentAtSeconds = 0, sentAtNanos = 0 " +
                "WHERE scopeId = ? AND chatId = ? AND messageId = ?",
            arrayOf<Any>(scope.id, snapshot.id, cachedMessage.id),
        )

        cache.markChatSearchHidden(scope, snapshot.id)
        cache.saveChatPage(scope, listOf(snapshot), totalCount = 1)
        assertEquals(1, cache.backfillSearchIndex(scope))
        assertTrue(cache.searchRegularMessages(scope, MessageSearchQuery(text = "cached"), 30).isEmpty())
    }

    @Test
    fun pushedMessageFillsOnlyMissingRowAndServerCopyReplacesIt() = runBlocking {
        val server = message(1).toBuilder()
            .setContent(barkfluff.shared.Shared.MessageContent.newBuilder().setText("server"))
            .build()
        val pushed = { id: Long ->
            com.barkfluff.client.notifications.pushedMessageForCache(
                mapOf(
                    "message_id" to "$id", "sender_id" to "5", "content_type" to "0",
                    "attachment_count" to "0", "message_text" to "push",
                ),
                currentUserId = 7,
                receivedAtMillis = 1_000 * id,
            )!!
        }

        cache.saveMessages(scope, "chat", listOf(server))
        cache.saveMessageIfAbsent(scope, "chat", pushed(1))
        cache.saveMessageIfAbsent(scope, "chat", pushed(2))
        assertEquals("server", cache.cachedMessage(scope, "chat", 1)?.content?.text)
        assertEquals("push", cache.cachedMessage(scope, "chat", 2)?.content?.text)
        // Paging must not trust sparse push rows: the server fills the range instead.
        assertEquals(listOf(1L, 2L), cache.latestMessages(scope, "chat", 10).map { it.id }.sorted())
        assertEquals(emptyList<Long>(), cache.messagesAfter(scope, "chat", 1, 10).map { it.id })
        assertEquals(listOf(1L), cache.messagesBefore(scope, "chat", 3, 10).map { it.id })

        cache.saveMessages(scope, "chat", listOf(server.toBuilder().setId(2).build()))
        assertEquals("server", cache.cachedMessage(scope, "chat", 2)?.content?.text)
    }

    @Test
    fun exactReadEnqueueDeduplicatesAndFreshServerBaselineOwnsTheBadgeAfterward() = runBlocking {
        val chatId = "read-overlay-chat"
        val original = unreadChat(chatId, countUnread = 3L)
        cache.saveChatPage(scope, listOf(original), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L), serverMessage(11L)))

        val accepted = cache.enqueuePendingMessageReads(scope, chatId, listOf(10L, 11L, 10L))

        assertEquals(listOf(10L, 11L), accepted.messageIds)
        assertEquals(listOf(10L), accepted.locallyAdjustedMessageIds)
        assertEquals(2L, cache.readChatList(scope)!!.chats.single().countUnread)
        assertEquals(listOf(10L, 11L), cache.readyPendingReads(scope, Long.MAX_VALUE).map { it.messageId })

        val duplicate = cache.enqueuePendingMessageReads(scope, chatId, listOf(10L, 11L))
        assertTrue(duplicate.messageIds.isEmpty())
        assertEquals(2L, cache.readChatList(scope)!!.chats.single().countUnread)

        val authoritative = unreadChat(chatId, countUnread = 2L)
        cache.saveChatPage(
            scope,
            listOf(authoritative),
            totalCount = 1,
            replaceExisting = true,
            authoritativeChatIds = setOf(chatId),
            readSnapshotStartedAtMillis = 0L,
        )
        assertTrue(cache.pendingReadOverlays(scope).all { it.localUnreadAdjustment == 0 })
        cache.rejectPendingMessageRead(scope, 10L)
        cache.rejectPendingMessageRead(scope, 11L)

        assertEquals(2L, cache.readChatList(scope)!!.chats.single().countUnread)
        assertTrue(cache.readyPendingReads(scope, Long.MAX_VALUE).isEmpty())
        val cachedReads = cache.latestMessages(scope, chatId, 10).associateBy { it.id }
        assertTrue(cachedReads.values.none { globalParam.userId in it.readByList })
    }

    @Test
    fun mergingUnacknowledgedHistoryKeepsOptimisticReadPending() = runBlocking {
        val chatId = "pending-read-during-history-merge"
        val message = serverMessage(10L)
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 1L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(message))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(message.id))

        val merged = cache.saveMessages(scope, chatId, listOf(message)).single()

        assertTrue(globalParam.userId in merged.readByList)
        assertEquals(0L, cache.pendingReadOverlays(scope).single().serverAcknowledgedAtMillis)
        assertEquals(listOf(message.id), cache.readyPendingReads(scope, Long.MAX_VALUE).map { it.messageId })
    }

    @Test
    fun exactRejectRestoresOnlyTheBadgeDeltaAppliedBeforeAnyNewServerBaseline() = runBlocking {
        val chatId = "exact-reject-without-snapshot"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 3L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L), serverMessage(11L)))

        cache.enqueuePendingMessageReads(scope, chatId, listOf(10L, 11L))
        cache.rejectPendingMessageRead(scope, 10L)
        cache.rejectPendingMessageRead(scope, 11L)

        assertEquals(3L, cache.readChatList(scope)!!.chats.single().countUnread)
    }

    @Test
    fun rejectionCommittedBeforeSnapshotSaveIsPreservedByItsExactOwner() = runBlocking {
        val chatId = "reject-before-snapshot-save"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 2L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L), serverMessage(11L)))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(10L))
        val owner = LocalReadBadgeOwner(scope.id, chatId, 10L)
        assertEquals(1L, cache.readChatList(scope)!!.chats.single().countUnread)

        cache.rejectPendingMessageRead(scope, 10L)
        assertEquals(2L, cache.readChatList(scope)!!.chats.single().countUnread)

        cache.saveChatPage(
            scope,
            listOf(unreadChat(chatId, countUnread = 1L).copy(firstUnreadMessageId = 0L)),
            totalCount = 1,
            localReadBadgeOwners = setOf(owner),
            authoritativeChatIds = setOf(chatId),
            readSnapshotStartedAtMillis = 1L,
        )

        assertEquals(2L, cache.readChatList(scope)!!.chats.single().countUnread)
    }

    @Test
    fun authoritativeSnapshotReplacesOlderOwnerBeforeLaterReject() = runBlocking {
        val chatId = "authoritative-baseline-after-local-read"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 2L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L), serverMessage(11L)))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(10L))

        cache.saveChatPage(
            scope,
            listOf(unreadChat(chatId, countUnread = 2L)),
            totalCount = 1,
            authoritativeChatIds = setOf(chatId),
            readSnapshotStartedAtMillis = Long.MAX_VALUE,
        )
        assertEquals(0, cache.pendingReadOverlays(scope).single().localUnreadAdjustment)
        cache.rejectPendingMessageRead(scope, 10L)

        assertEquals(2L, cache.readChatList(scope)!!.chats.single().countUnread)
    }

    @Test
    fun readByEchoConfirmsExactIncomingRowAcrossRepositoryRestartAndDuplicateSubscribers() = runBlocking {
        val chatId = "read-by-echo-chat"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 1L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L), serverMessage(11L)))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(11L))
        assertEquals(0, cache.pendingReadOverlays(scope).single().localUnreadAdjustment)

        val reopened = ChatCacheRepository(context)
        repositories += reopened
        val first = reopened.updateReadBy(scope, chatId, 11L, listOf(2L, globalParam.userId))
        val replay = cache.updateReadBy(scope, chatId, 11L, listOf(2L, globalParam.userId))

        assertTrue(first.confirmedIncoming)
        assertFalse(first.unreadContributionConfirmed)
        assertTrue(replay.confirmedIncoming)
        assertEquals(1L, cache.readChatList(scope)!!.chats.single().countUnread)
        assertTrue(cache.pendingReadOverlays(scope).single().serverAcknowledgedAtMillis > 0L)
    }

    @Test
    fun firstRpcAckEmitsRefreshWhenTheLocalBadgeWasAlreadyReduced() = runBlocking {
        val chatId = "rpc-ack-refresh-chat"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 1L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L)))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(10L))
        assertEquals(0L, cache.readChatList(scope)!!.chats.single().countUnread)
        val owner = LocalReadBadgeOwner(scope.id, chatId, 10L)
        assertEquals(setOf(owner), cache.readChatList(scope)!!.localReadBadgeOwners)
        val reopened = ChatCacheRepository(context)
        repositories += reopened
        assertEquals(setOf(owner), reopened.readChatList(scope)!!.localReadBadgeOwners)

        val confirmedEvent = async(start = CoroutineStart.UNDISPATCHED) {
            cache.chatReadOverlayEvents.filterIsInstance<ChatReadConfirmed>().first()
        }
        cache.acknowledgePendingMessageRead(scope, 10L)

        val event = withTimeout(5_000) { confirmedEvent.await() }
        assertEquals(chatId, event.chatId)
        assertEquals(10L, event.messageId)
        assertTrue(event.requiresListRefresh)
        assertEquals(0L, cache.readChatList(scope)!!.chats.single().countUnread)
    }

    @Test
    fun replayedReadByForAlreadyAcknowledgedLocalReadRequestsRefreshWithoutSecondDecrement() = runBlocking {
        val chatId = "replayed-ack-refresh-chat"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 1L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L)))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(10L))
        cache.acknowledgePendingMessageRead(scope, 10L)

        val confirmations = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000) {
                cache.chatReadOverlayEvents.filterIsInstance<ChatReadConfirmed>().take(2).toList()
            }
        }
        val updates = listOf(
            async(Dispatchers.IO) {
                cache.updateReadBy(scope, chatId, 10L, listOf(2L, globalParam.userId))
            },
            async(Dispatchers.IO) {
                cache.updateReadBy(scope, chatId, 10L, listOf(2L, globalParam.userId))
            },
        ).awaitAll()

        assertTrue(updates.all { it.confirmedIncoming })
        assertTrue(updates.none { it.unreadContributionConfirmed })
        assertTrue(withTimeout(5_000) { confirmations.await() }.all { it.requiresListRefresh })
        assertEquals(0L, cache.readChatList(scope)!!.chats.single().countUnread)
    }

    @Test
    fun readByForOwnOutgoingMessageNeverReducesUnreadBadge() = runBlocking {
        val chatId = "outgoing-read-by-chat"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 1L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(20L).toBuilder().setSenderId(globalParam.userId).build()))

        val result = cache.updateReadBy(scope, chatId, 20L, listOf(globalParam.userId))

        assertFalse(result.confirmedIncoming)
        assertFalse(result.unreadContributionConfirmed)
        assertEquals(1L, cache.readChatList(scope)!!.chats.single().countUnread)
    }

    @Test
    fun ambiguousOrAlreadyLocallyWrittenReadByRequestsFreshListWithoutGuessing() = runBlocking {
        val chatId = "ambiguous-read-by-chat"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 1L)), totalCount = 1)

        val missingMessage = cache.updateReadBy(scope, chatId, 11L, listOf(2L, globalParam.userId))
        cache.saveMessages(
            scope,
            chatId,
            listOf(serverMessage(10L).toBuilder().addReadBy(globalParam.userId).build()),
        )
        val alreadyWritten = cache.updateReadBy(scope, chatId, 10L, listOf(2L, globalParam.userId))

        assertTrue(missingMessage.needsListRefresh)
        assertFalse(missingMessage.unreadContributionConfirmed)
        assertTrue(alreadyWritten.confirmedIncoming)
        assertTrue(alreadyWritten.needsListRefresh)
        assertFalse(alreadyWritten.unreadContributionConfirmed)
        assertEquals(1L, cache.readChatList(scope)!!.chats.single().countUnread)
    }

    @Test
    fun duplicateReadBySubscribersApplyTheExactFirstUnreadTransitionOnlyOnce() = runBlocking {
        val chatId = "duplicate-read-by-chat"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 1L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L)))

        val reopened = ChatCacheRepository(context)
        repositories += reopened
        val subscriberUpdates = listOf(
            async(Dispatchers.IO) { cache.updateReadBy(scope, chatId, 10L, listOf(2L, globalParam.userId)) },
            async(Dispatchers.IO) { reopened.updateReadBy(scope, chatId, 10L, listOf(2L, globalParam.userId)) },
        ).awaitAll()

        assertEquals(1, subscriberUpdates.count { it.unreadContributionConfirmed })
        assertEquals(0L, cache.readChatList(scope)!!.chats.single().countUnread)
    }

    @Test
    fun serverBaselineAfterReadByAndRejectKeepsOnlyRemainingUnreadCount() = runBlocking {
        val chatId = "partial-read-and-reject-chat"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 3L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L), serverMessage(11L), serverMessage(12L)))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(11L, 12L))
        assertEquals(3L, cache.readChatList(scope)!!.chats.single().countUnread)

        cache.saveMessages(
            scope,
            chatId,
            listOf(serverMessage(11L).toBuilder().addReadBy(globalParam.userId).build()),
        )
        val serverBaseline = unreadChat(chatId, countUnread = 2L)
        cache.saveChatPage(
            scope,
            listOf(serverBaseline),
            totalCount = 1,
            replaceExisting = true,
            authoritativeChatIds = setOf(chatId),
            readSnapshotStartedAtMillis = Long.MAX_VALUE,
        )
        cache.rejectPendingMessageRead(scope, 12L)

        assertEquals(2L, cache.readChatList(scope)!!.chats.single().countUnread)
        assertTrue(cache.pendingReadOverlays(scope).isEmpty())
    }

    @Test
    fun savingNextPageWithHiddenIdsDoesNotRePersistHiddenChatsOrOptimisticFlags() = runBlocking {
        val visibleChatId = "page-visible-chat"
        val hiddenRegularChatId = "page-hidden-regular-chat"
        val hiddenPrivateChatId = "page-hidden-private-chat"
        cache.saveChatPage(
            scope,
            listOf(
                chat(visibleChatId),
                chat(hiddenRegularChatId),
                chat(hiddenPrivateChatId).copy(chatType = barkfluff.shared.Shared.ChatType.CHAT_TYPE_PRIVATE),
            ),
            totalCount = 3,
        )
        cache.saveMessages(scope, hiddenRegularChatId, listOf(serverMessage(30L)))
        cache.enqueuePendingMessageReads(scope, hiddenRegularChatId, listOf(30L))

        cache.saveChatPage(
            scope,
            listOf(chat(visibleChatId), chat("newly-paged-chat")),
            totalCount = 2,
            removedChatIds = setOf(hiddenRegularChatId, hiddenPrivateChatId),
        )

        assertEquals(
            setOf(visibleChatId, "newly-paged-chat"),
            cache.readChatList(scope)!!.chats.map { it.id }.toSet(),
        )
        assertTrue(cache.pendingReadOverlays(scope).isEmpty())
        assertFalse(globalParam.userId in cache.cachedMessage(scope, hiddenRegularChatId, 30L)!!.readByList)
    }

    @Test
    fun removeChatRollsBackOnlyUnconfirmedFlagsAndKeepsHistoryWhenNotWiped() = runBlocking {
        val chatId = "remove-chat-pending-read"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 2L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L), serverMessage(11L)))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(10L, 11L))
        cache.acknowledgePendingMessageRead(scope, 11L)

        cache.removeChat(scope, chatId, totalCount = 0, contentWiped = false)

        val messages = cache.latestMessages(scope, chatId, 10).associateBy { it.id }
        assertFalse(globalParam.userId in messages.getValue(10L).readByList)
        assertTrue(globalParam.userId in messages.getValue(11L).readByList)
        assertTrue(cache.pendingReadOverlays(scope).isEmpty())
    }

    @Test
    fun acknowledgedExactReadsRemainUntilFreshListRequestStartsAfterAck() = runBlocking {
        val chatId = "acknowledged-read-overlay-chat"
        cache.saveChatPage(scope, listOf(unreadChat(chatId, countUnread = 2L)), totalCount = 1)
        cache.saveMessages(scope, chatId, listOf(serverMessage(10L), serverMessage(11L)))
        cache.enqueuePendingMessageReads(scope, chatId, listOf(10L, 11L))

        cache.acknowledgePendingMessageRead(scope, 10L)
        cache.acknowledgePendingMessageRead(scope, 11L)
        val acknowledgedRows = cache.pendingReadOverlays(scope)
        val latestAcknowledgedAt = acknowledgedRows.maxOf { it.serverAcknowledgedAtMillis }
        assertTrue(acknowledgedRows.all { it.serverAcknowledgedAtMillis > 0L })
        assertTrue(cache.readyPendingReads(scope, Long.MAX_VALUE).isEmpty())
        cache.rejectPendingMessageRead(scope, 10L)
        assertTrue(cache.pendingReadOverlays(scope).any { it.messageId == 10L })
        assertTrue(cache.cachedMessage(scope, chatId, 10L)!!.readByList.contains(globalParam.userId))

        cache.saveChatPage(
            scope,
            listOf(unreadChat(chatId, countUnread = 0L).copy(firstUnreadMessageId = 0L)),
            totalCount = 1,
            authoritativeChatIds = setOf(chatId),
            readSnapshotStartedAtMillis = latestAcknowledgedAt + 1L,
        )
        assertTrue(cache.pendingReadOverlays(scope).isEmpty())
    }

    @Test
    fun secretHistoryHandoffIsVisibleOnReturnAndRetryUsesTheSameRow() = runBlocking {
        cache.saveSecretMessage(scope, "secret-chat", "init:durable-envelope", "Peer", "first text", 123000)
        val reopened = ChatCacheRepository(context)
        repositories += reopened
        assertEquals("first text", reopened.latestSecretMessages(scope, "secret-chat", 10).single().plaintext)
        reopened.saveSecretMessage(scope, "secret-chat", "init:durable-envelope", "Peer", "first text", 123000)
        val rows = cache.latestSecretMessages(scope, "secret-chat", 10)
        assertEquals(1, rows.size)
        assertEquals(123000L, rows.single().sentAtMillis)
    }

    @Test
    fun protectedDraftPersistsAcrossRepositoryRecreationAndIsDeviceScoped() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "private-chat", ProtectedChatDraftKind.PRIVATE)
        val lease = cache.openProtectedChatDraft(key, "private-draft-v1")
        val ciphertext = byteArrayOf(3, 1, 4, 1, 5)
        val nonce = ByteArray(12) { it.toByte() }
        assertTrue(cache.saveProtectedChatDraft(
            lease,
            1L,
            ProtectedChatDraftContent(ciphertext = ciphertext, nonce = nonce),
        ))
        assertTrue(cache.readChatDrafts(scope).isEmpty())

        val reopenedCache = ChatCacheRepository(context)
        repositories += reopenedCache
        val reopenedLease = reopenedCache.openProtectedChatDraft(key, "private-draft-v1")
        val restored = reopenedCache.readProtectedChatDraft(reopenedLease)!!
        assertTrue(ciphertext.contentEquals(restored.content.ciphertext))
        assertTrue(nonce.contentEquals(restored.content.nonce))

        val otherDevice = ProtectedChatDraftKey(scope, "device-b", "private-chat", ProtectedChatDraftKind.PRIVATE)
        assertEquals(null, reopenedCache.readProtectedChatDraft(reopenedCache.openProtectedChatDraft(otherDevice, "private-draft-v1")))
    }

    @Test
    fun protectedDraftSurvivesHistoryCleanupUntilTheChatIsRemoved() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "private-chat", ProtectedChatDraftKind.PRIVATE)
        val lease = cache.openProtectedChatDraft(key, "private-draft-v1")
        val content = ProtectedChatDraftContent(ciphertext = byteArrayOf(1, 2, 3), nonce = ByteArray(12))
        assertTrue(cache.saveProtectedChatDraft(lease, 1L, content))

        cache.clearHistoryCache()
        assertTrue(cache.isProtectedDraftLeaseCurrent(lease))
        assertTrue(content.ciphertext!!.contentEquals(cache.readProtectedChatDraft(lease)?.content?.ciphertext))

        val beforeRemoval = cache.protectedDraftInvalidations.value
        cache.saveChatPage(scope, emptyList(), 0, removedChatIds = listOf(key.chatId))
        assertTrue(cache.protectedDraftInvalidations.value > beforeRemoval)
        assertFalse(cache.isProtectedDraftLeaseCurrent(lease))
        assertFalse(cache.saveProtectedChatDraft(lease, 2L, content))
        assertEquals(null, cache.readProtectedChatDraft(cache.openProtectedChatDraft(key, "private-draft-v1")))
    }

    @Test
    fun staleSendCannotClearNewerTextAndCleanupFencesLateWrites() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "secret-chat", ProtectedChatDraftKind.SECRET)
        val lease = cache.openProtectedChatDraft(key, "secret-v1:secret-chat:42:peer-device")
        assertTrue(cache.saveProtectedChatDraft(lease, 1L, ProtectedChatDraftContent(plaintext = "sent")))
        assertTrue(cache.saveProtectedChatDraft(lease, 2L, ProtectedChatDraftContent(plaintext = "newer")))

        assertFalse(cache.clearProtectedChatDraftAfterSend(lease, 1L))
        assertEquals("newer", cache.readProtectedChatDraft(lease)?.content?.plaintext)

        cache.clearProtectedChatDrafts(
            scope = scope,
            deviceId = key.deviceId,
            chatId = key.chatId,
            kind = key.kind,
        )
        assertFalse(cache.saveProtectedChatDraft(lease, 3L, ProtectedChatDraftContent(plaintext = "late write")))
        val fresh = cache.openProtectedChatDraft(key, "secret-v1:secret-chat:42:peer-device")
        assertEquals(null, cache.readProtectedChatDraft(fresh))
    }

    @Test
    fun alreadySavedPrivateDraftCanBeSentWithoutReplacingItsCiphertext() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "private-send", ProtectedChatDraftKind.PRIVATE)
        val binding = "private-draft-v1"
        val lease = cache.openProtectedChatDraft(key, binding)
        val chatKey = ByteArray(32) { it.toByte() }
        val aad = PrivateChatCrypto.privateChatDraftAad(scope.id, key.deviceId, key.chatId)
        val text = "saved private draft"
        val (ciphertext, nonce) = PrivateChatCrypto.encrypt(text.toByteArray(), chatKey, aad)
        assertTrue(cache.saveProtectedChatDraft(lease, 1L, ProtectedChatDraftContent(ciphertext = ciphertext, nonce = nonce)))
        val drafts = ProtectedChatDraftRepository(cache)
        val send = checkNotNull(drafts.beginSend(
            ProtectedChatDraftSendSnapshot(text, text, 1L, binding, lease),
            matchesExisting = { content ->
                PrivateChatCrypto.decrypt(checkNotNull(content.ciphertext), checkNotNull(content.nonce), chatKey, aad)
                    .toString(Charsets.UTF_8) == text
            },
        ) { error("already persisted plaintext should not be encrypted again") })

        assertTrue(send.prepared.await())
        assertTrue(ciphertext.contentEquals(cache.readProtectedChatDraft(lease)?.content?.ciphertext))
        assertTrue(drafts.acknowledgeSend(send))
        assertEquals(null, cache.readProtectedChatDraft(lease))
    }

    @Test
    fun sendingGenerationRemainsDurableUntilAckEvenAfterRepositoryRecreation() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "secret-chat", ProtectedChatDraftKind.SECRET)
        val binding = "secret-v1:secret-chat:42:peer-device"
        val lease = cache.openProtectedChatDraft(key, binding)
        val drafts = ProtectedChatDraftRepository(cache)
        val sending = ProtectedChatDraftSendSnapshot("sending", "sending", 1L, binding, lease)
        val send = checkNotNull(drafts.beginSend(sending) { ProtectedChatDraftContent(plaintext = "sending") })
        assertTrue(send.prepared.await())

        val reopenedCache = ChatCacheRepository(context)
        repositories += reopenedCache
        val afterProcessRestart = ProtectedChatDraftRepository(reopenedCache)
        val reopenedLease = afterProcessRestart.open(key, binding)
        val restored = afterProcessRestart.read(reopenedLease)
        assertEquals("sending", restored?.content?.plaintext)
        assertEquals(1L, restored?.generation)

        // Simulate the old process disappearing without an ACK: creating a fresh repository does
        // not inherit its in-memory marker and the durable source generation is still available.
    }

    @Test
    fun reopenWaitsForDelayedAckAndDoesNotRestoreTheAcknowledgedGeneration() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "secret-chat-ack-reopen", ProtectedChatDraftKind.SECRET)
        val binding = "secret-v1:secret-chat-ack-reopen:42:peer-device"
        val lease = cache.openProtectedChatDraft(key, binding)
        val drafts = ProtectedChatDraftRepository(cache)
        val send = checkNotNull(
            drafts.beginSend(ProtectedChatDraftSendSnapshot("source", "source", 1L, binding, lease)) {
                ProtectedChatDraftContent(plaintext = "source")
            },
        )
        assertTrue(send.prepared.await())

        val reopened = async(start = CoroutineStart.UNDISPATCHED) {
            val freshLease = drafts.open(key, binding)
            drafts.read(freshLease)?.content?.plaintext
        }
        assertFalse(reopened.isCompleted)
        assertTrue(drafts.acknowledgeSend(send))
        assertEquals(null, reopened.await())
    }

    @Test
    fun ackClearsOnlyTheSentGenerationAndCleanupDuringRpcFencesTheAck() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "secret-chat-ack", ProtectedChatDraftKind.SECRET)
        val binding = "secret-v1:secret-chat-ack:42:peer-device"
        val lease = cache.openProtectedChatDraft(key, binding)
        val drafts = ProtectedChatDraftRepository(cache)
        val send = checkNotNull(
            drafts.beginSend(ProtectedChatDraftSendSnapshot("sent", "sent", 1L, binding, lease)) {
                ProtectedChatDraftContent(plaintext = "sent")
            },
        )
        assertTrue(send.prepared.await())
        val reopened = async(start = CoroutineStart.UNDISPATCHED) {
            val freshLease = drafts.open(key, binding)
            drafts.read(freshLease)?.content?.plaintext
        }
        assertFalse(reopened.isCompleted)
        drafts.enqueueSave(lease, 2L) { ProtectedChatDraftContent(plaintext = "newer") }
        assertFalse(drafts.acknowledgeSend(send))
        assertEquals("newer", reopened.await())

        val cleanupKey = key.copy(chatId = "secret-chat-cleanup")
        val cleanupBinding = "secret-v1:secret-chat-cleanup:42:peer-device"
        val cleanupLease = cache.openProtectedChatDraft(cleanupKey, cleanupBinding)
        val cleanupSend = checkNotNull(
            drafts.beginSend(ProtectedChatDraftSendSnapshot("cleanup source", "cleanup source", 1L, cleanupBinding, cleanupLease)) {
                ProtectedChatDraftContent(plaintext = "cleanup source")
            },
        )
        assertTrue(cleanupSend.prepared.await())
        cache.clearProtectedChatDrafts(scope, cleanupKey.deviceId, cleanupKey.chatId, cleanupKey.kind)
        assertFalse(drafts.acknowledgeSend(cleanupSend))
        drafts.enqueueSave(cleanupLease, 2L) { ProtectedChatDraftContent(plaintext = "late old snapshot") }
        val cleanLease = drafts.open(cleanupKey, cleanupBinding)
        assertEquals(null, drafts.read(cleanLease))
    }

    @Test
    fun cleanupFencesFirstWriteBeforeAnyDraftRowExists() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "secret-chat", ProtectedChatDraftKind.SECRET)
        val lease = cache.openProtectedChatDraft(key, "secret-v1:secret-chat:42:peer-device")

        cache.clearProtectedChatDrafts(scope, key.deviceId, key.chatId, key.kind)

        assertFalse(cache.saveProtectedChatDraft(lease, 1L, ProtectedChatDraftContent(plaintext = "late")))
        assertEquals(null, cache.readProtectedChatDraft(cache.openProtectedChatDraft(key, "secret-v1:secret-chat:42:peer-device")))
    }

    @Test
    fun rolledBackDraftCleanupLeavesTheExistingLeaseUsable() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "secret-chat", ProtectedChatDraftKind.SECRET)
        val lease = cache.openProtectedChatDraft(key, "secret-v1:secret-chat:42:peer-device")
        val first = ProtectedChatDraftContent(plaintext = "before cleanup")
        val second = ProtectedChatDraftContent(plaintext = "after rollback")
        assertTrue(cache.saveProtectedChatDraft(lease, 1L, first))

        val databaseField = ChatCacheRepository::class.java.getDeclaredField("database").apply { isAccessible = true }
        val database = databaseField.get(cache) as ChatCacheDatabase
        val sqlite = database.openHelper.writableDatabase
        sqlite.execSQL(
            "CREATE TRIGGER fail_protected_draft_delete BEFORE DELETE ON protected_chat_drafts " +
                "BEGIN SELECT RAISE(ABORT, 'forced rollback'); END",
        )
        try {
            assertThrows(Exception::class.java) {
                runBlocking { cache.clearProtectedChatDrafts(scope, key.deviceId, key.chatId, key.kind) }
            }
        } finally {
            sqlite.execSQL("DROP TRIGGER fail_protected_draft_delete")
        }

        assertTrue(cache.saveProtectedChatDraft(lease, 2L, second))
        assertEquals("after rollback", cache.readProtectedChatDraft(lease)?.content?.plaintext)
    }

    @Test
    fun secretDraftBindingChangeCannotReusePriorSessionText() = runBlocking {
        val key = ProtectedChatDraftKey(scope, "device-a", "secret-chat", ProtectedChatDraftKind.SECRET)
        val oldSession = cache.openProtectedChatDraft(key, "secret-v1:secret-chat:42:peer-device:session-a")
        assertTrue(cache.saveProtectedChatDraft(oldSession, 1L, ProtectedChatDraftContent(plaintext = "old session")))

        val newSession = cache.openProtectedChatDraft(key, "secret-v1:secret-chat:42:peer-device:session-b")

        assertEquals(null, cache.readProtectedChatDraft(newSession))
        assertFalse(cache.saveProtectedChatDraft(oldSession, 2L, ProtectedChatDraftContent(plaintext = "late old session")))
    }

    @Test
    fun clearSecretHistoryLeavesOtherCachedDataAlone() = runBlocking {
        cache.saveChatPage(scope, listOf(chat("chat")), totalCount = 1)
        cache.saveMessages(scope, "chat", listOf(message(1)))
        cache.saveSecretMessage(scope, "secret-chat", "secret-1", "Peer", "secret", 1)
        cache.saveChatDraft(scope, draft("chat"))
        cache.saveOutgoing(scope, outgoing("queued"))

        cache.clearSecretHistory()

        assertTrue(cache.latestSecretMessages(scope, "secret-chat", 10).isEmpty())
        assertEquals(1, cache.latestMessages(scope, "chat", 10).size)
        assertEquals(1, cache.readChatDrafts(scope).size)
        assertNotNull(cache.outgoing(scope, "queued"))
    }

    @Test
    fun wipeAllClearsDraftRowsAndFlowButKeepsOutbox() = runBlocking {
        cache.saveChatDraft(scope, draft("dirty"))
        cache.saveChatDraft(
            scope,
            draft("delete-pending", revision = "remote-revision", state = ChatDraftSyncState.DELETE_PENDING)
        )
        cache.saveOutgoing(scope, outgoing("queued"))
        val remote = RecordingChatDraftGateway()
        val drafts = ChatDraftRepository(context, cache, remote)
        drafts.loadLocal()

        drafts.wipeAll(scope)

        assertTrue(cache.readChatDrafts(scope).isEmpty())
        assertTrue(drafts.drafts.value.isEmpty())
        assertEquals(setOf("queued"), cache.outgoingOperationIds(scope))
        assertEquals(listOf("delete-pending" to "remote-revision"), remote.deleted)
    }

    @Test
    fun wipeKeepsDraftsAndAttachmentsOfOtherAccountsAndServers() = runBlocking {
        val otherScopes = listOf(CacheScope("https://clear-cache-test.local|123"), CacheScope("https://other.local|987654321"))
        val store = ComposerAttachmentStore(context, cache)
        val selected = store.stageBytes(scope, "chat", byteArrayOf(1), 1, "DOCUMENT")
        val retained = otherScopes.map { other ->
            cache.saveChatDraft(other, draft("chat"))
            store.stageBytes(other, "chat", byteArrayOf(2), 1, "DOCUMENT")
        }
        cache.saveChatDraft(scope, draft("chat"))

        ChatDraftRepository(context, cache, RecordingChatDraftGateway()).wipeAll(scope)
        store.clearScope(scope)

        assertTrue(cache.readChatDrafts(scope).isEmpty())
        assertFalse(File(selected.path).exists())
        otherScopes.zip(retained).forEach { (other, attachment) ->
            assertEquals(listOf(draft("chat")), cache.readChatDrafts(other))
            assertEquals(listOf(attachment), store.restore(other, "chat"))
            assertTrue(File(attachment.path).isFile)
        }
    }

    @Test
    fun wipeWaitsForFirstUpsertAndDeletesItsRevisionBeforeRestore() = runBlocking {
        assertWipeWaitsForUpsert()
    }

    @Test
    fun wipeWaitsForUpsertEvenIfDraftWasEditedDuringSync() = runBlocking {
        assertWipeWaitsForUpsert(editWhileSync = true)
    }

    @Test
    fun wipeWaitsForClearAfterSentUpsert() = runBlocking {
        assertWipeWaitsForUpsert(afterSent = true)
    }

    private suspend fun assertWipeWaitsForUpsert(afterSent: Boolean = false, editWhileSync: Boolean = false) {
        withTimeout(10_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var serverDraft: ChatDraftData? = null
            val remote = object : ChatDraftGateway {
                override suspend fun get(chatId: String) = Result.success(serverDraft)
                override suspend fun upsert(chatId: String, text: String, replyToMessageId: Long, replyQuote: barkfluff.shared.Shared.ReplyQuote?): Result<ChatDraftData> {
                    started.complete(Unit)
                    release.await()
                    return Result.success(ChatDraftData(text, replyToMessageId, "first-revision", 1).also { serverDraft = it })
                }
                override suspend fun delete(chatId: String, expectedRevision: String): Result<Boolean> {
                    assertEquals("first-revision", expectedRevision)
                    serverDraft = null
                    return Result.success(true)
                }
            }
            val drafts = ChatDraftRepository(context, cache, remote)
            val draft = drafts.edit("chat", "unsynced", 0, null)!!
            val flush = async {
                if (afterSent) drafts.clearAfterSent("chat", draft.generation) else drafts.flushAll()
            }
            started.await()
            if (editWhileSync) drafts.edit("chat", "newer unsynced", 0, null)
            val wipe = async(start = CoroutineStart.UNDISPATCHED) { drafts.wipeAll(scope) }
            // Before the fix wipe completes immediately, although upsert has not returned.
            assertFalse("Wipe must wait for the in-flight upsert", wipe.isCompleted)
            release.complete(Unit)
            flush.await()
            wipe.await()

            assertEquals(null, serverDraft)
            assertTrue(cache.readChatDrafts(scope).isEmpty())
            assertEquals(null, drafts.restore("chat"))
        }
    }

    @Test
    fun wipePreservesAnEditMadeWhileRemoteDeleteIsInFlight() = runBlocking {
        withTimeout(10_000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val remote = object : ChatDraftGateway {
                override suspend fun get(chatId: String): Result<ChatDraftData?> = Result.success(null)
                override suspend fun upsert(chatId: String, text: String, replyToMessageId: Long, replyQuote: barkfluff.shared.Shared.ReplyQuote?): Result<ChatDraftData> =
                    error("Unexpected upsert")
                override suspend fun delete(chatId: String, expectedRevision: String): Result<Boolean> {
                    started.complete(Unit)
                    release.await()
                    return Result.success(true)
                }
            }
            cache.saveChatDraft(scope, draft("chat", revision = "r1", state = ChatDraftSyncState.SYNCED))
            val drafts = ChatDraftRepository(context, cache, remote)
            val wipe = async { drafts.wipeAll(scope) }
            started.await()
            val newer = drafts.edit("chat", "new edit", 0, null)!!
            release.complete(Unit)
            wipe.await()

            assertEquals(newer, drafts.drafts.value["chat"])
            assertEquals("new edit", cache.readChatDrafts(scope).single().text)
            assertEquals(newer.generation, cache.readChatDrafts(scope).single().generation)
        }
    }

    @Test
    fun composerClearRemovesComposerFilesAndKeepsOutbox() = runBlocking {
        val store = ComposerAttachmentStore(context, cache)
        val selected = store.stageBytes(scope, "chat", byteArrayOf(1), 1, "DOCUMENT")
        cache.saveOutgoing(scope, outgoing("queued"))

        store.clearScope(scope)

        assertFalse(File(selected.path).exists())
        assertTrue(cache.readComposerAttachments(scope, "chat").isEmpty())
        assertEquals(setOf("queued"), cache.outgoingOperationIds(scope))
    }

    @Test
    fun clearOutgoingKeepReadsPreservesPendingReadsAndSent() = runBlocking {
        cache.saveOutgoing(scope, outgoing("queued").copy(notificationReadMessageId = 42L))
        cache.saveOutgoing(scope, outgoing("sent", state = OutgoingMessageState.SENT))

        cache.clearOutgoingKeepReads(scope)

        assertEquals(null, cache.outgoing(scope, "queued"))
        assertEquals(OutgoingMessageState.SENT, cache.outgoing(scope, "sent")?.state)
        assertEquals(listOf(42L), cache.readyPendingChatReadRanges(scope, nowMillis = Long.MAX_VALUE).map { it.upToMessageId })
    }

    private suspend fun saveComposerAttachment() {
        val file = File(File(context.noBackupFilesDir, "composer"), "preview.txt").apply {
            parentFile?.mkdirs()
            writeText("preview")
        }
        cache.saveComposerAttachments(
            scope,
            "chat",
            listOf(
                ComposerAttachment(
                    attachmentIndex = 0,
                    path = file.absolutePath,
                    kind = "DOCUMENT",
                    fileName = file.name,
                    mimeType = "text/plain",
                    generation = 1,
                    createdAtMillis = 1,
                )
            )
        )
    }

    private fun quotedReply(id: Long, originalId: Long) = serverMessage(id).toBuilder()
        .setReplyToMessageId(originalId)
        .setReplyQuote(barkfluff.shared.Shared.ReplyQuote.newBuilder().setText("message").setOffset(0))
        .build()

    @Test
    fun deletingTheOriginalErasesItsQuotesOnlyInRepliesToIt() = runBlocking {
        cache.saveMessages(scope, "chat", listOf(serverMessage(1), serverMessage(2), quotedReply(3, 1), quotedReply(4, 2)))
        assertTrue(cache.latestMessages(scope, "chat", 10).single { it.id == 3L }.hasReplyQuote())

        cache.deleteMessage(scope, "chat", 1)

        val messages = cache.latestMessages(scope, "chat", 10).associateBy { it.id }
        assertFalse(messages.getValue(3).hasReplyQuote())
        assertTrue(messages.getValue(3).replyTo.isDeleted)
        assertEquals("message-3", messages.getValue(3).content.text)
        assertTrue(messages.getValue(4).hasReplyQuote())
    }

    @Test
    fun lateEventCannotBringTheQuoteOfADeletedOriginalBack() = runBlocking {
        cache.deleteMessage(scope, "chat", 1)

        val realtime = cache.saveRealtimeMessage(scope, "chat", quotedReply(3, 1))!!
        cache.saveMessageIfAbsent(scope, "chat", quotedReply(4, 1))

        assertFalse(realtime.hasReplyQuote())
        assertFalse(cache.withoutDeletedQuote(scope, "chat", quotedReply(5, 1)).hasReplyQuote())
        assertTrue(cache.withoutDeletedQuote(scope, "chat", quotedReply(5, 2)).hasReplyQuote())
        val saved = cache.latestMessages(scope, "chat", 10)
        assertEquals(setOf(3L, 4L), saved.map { it.id }.toSet())
        assertTrue(saved.none { it.hasReplyQuote() })
    }

    @Test
    fun draftKeepsItsQuoteInTheDatabase() = runBlocking {
        val quote = barkfluff.shared.Shared.ReplyQuote.newBuilder().setText("цитата").setOffset(3).build()
        val quoted = draft("quoted").copy(replyToMessageId = 42L, replyQuote = quote)
        cache.saveChatDraft(scope, quoted)
        cache.saveChatDraft(scope, draft("plain"))

        val drafts = cache.readChatDrafts(scope).associateBy { it.chatId }
        assertEquals(quoted, drafts.getValue("quoted"))
        assertEquals(null, drafts.getValue("plain").replyQuote)
    }

    private fun chat(chatId: String) = ChatSummary(
        id = chatId,
        title = chatId,
        picture = "",
        isGroupChat = false,
        lastMessage = null,
        memberIds = emptyList(),
        countUnread = 0,
        firstUnreadMessageId = 0,
    )

    private fun unreadChat(chatId: String, countUnread: Long) = ChatSummary(
        id = chatId,
        title = chatId,
        picture = "",
        isGroupChat = false,
        lastMessage = LastMessageSummary(12L, 2L, "last", 120L, listOf(2L)),
        memberIds = listOf(globalParam.userId, 2L),
        countUnread = countUnread,
        firstUnreadMessageId = 10L,
        lastActivityAt = 120L,
    )

    private fun serverMessage(id: Long) = barkfluff.shared.Shared.Message.newBuilder()
        .setId(id)
        .setSenderId(2L)
        .setType(barkfluff.shared.Shared.MessageContentType.GENERIC)
        .setContent(barkfluff.shared.Shared.MessageContent.newBuilder().setText("message-$id"))
        .build()

    private fun message(id: Long) = barkfluff.shared.Shared.Message.newBuilder()
        .setId(id)
        .build()

    private fun encryptedMessage(id: Long, chatId: String = "chat") = barkfluff.shared.Shared.EncryptedMessage.newBuilder()
        .setId(id)
        .setChatId(chatId)
        .build()

    private fun draft(
        chatId: String,
        revision: String = "",
        state: ChatDraftSyncState = ChatDraftSyncState.DIRTY,
    ) = CachedChatDraft(chatId, "draft", 0L, revision, 1L, state.ordinal)

    private fun outgoing(
        operationId: String,
        state: OutgoingMessageState = OutgoingMessageState.QUEUED,
    ) = OutgoingMessageRecord(
        operationId = operationId,
        batchId = null,
        chatId = "chat",
        chatTitle = "Chat",
        text = "queued",
        replyToMessageId = 0,
        draftGeneration = null,
        sendAsFile = false,
        existingFileIds = emptyList(),
        createdAtMillis = 1,
        state = state,
        progress = 0,
        attemptCount = 0,
        nextAttemptAtMillis = 0,
        failureCategory = null,
        failureDetail = null,
        leaseOwner = null,
        leaseExpiresAtMillis = 0,
        serverMessageId = 0,
        serverMessagePayload = null,
        attachments = emptyList(),
    )

    private class RecordingChatDraftGateway : ChatDraftGateway {
        val deleted = mutableListOf<Pair<String, String>>()

        override suspend fun get(chatId: String): Result<ChatDraftData?> = Result.success(null)

        override suspend fun upsert(chatId: String, text: String, replyToMessageId: Long, replyQuote: barkfluff.shared.Shared.ReplyQuote?): Result<ChatDraftData> =
            error("Unexpected draft upsert")

        override suspend fun delete(chatId: String, expectedRevision: String): Result<Boolean> {
            deleted += chatId to expectedRevision
            return Result.success(true)
        }
    }
}
