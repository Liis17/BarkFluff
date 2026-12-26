package com.barkfluff.client.send

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.OutgoingAttachmentKind
import com.barkfluff.client.cache.OutgoingAttachmentRecord
import com.barkfluff.client.cache.OutgoingFailureCategory
import com.barkfluff.client.cache.OutgoingMessageRecord
import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.grpc.GrpcApiTransport
import com.barkfluff.client.grpc.TokenCoordinator
import com.barkfluff.client.grpc.TokenValidity
import com.barkfluff.client.repository.ChatRepository
import barkfluff.shared.Shared
import com.google.protobuf.ByteString
import com.google.protobuf.Timestamp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import java.io.File
import java.io.IOException
import java.util.UUID
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import io.grpc.Metadata
import io.grpc.Status
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OutgoingMessageQueueTest {

    private lateinit var application: BarkFluffApplication
    private lateinit var globalParam: GlobalParam
    private lateinit var previousBeacon: String
    private var previousUserId = 0L

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        application = context.applicationContext as BarkFluffApplication
        globalParam = GlobalParam(context)
        previousBeacon = globalParam.socketBeacon
        previousUserId = globalParam.userId
        globalParam.socketBeacon = "outbox-test-${UUID.randomUUID()}"
        globalParam.userId = Long.MAX_VALUE - 7
    }

    @After
    fun tearDown() = runBlocking {
        application.outgoingMessageQueue.cancelAllForCurrentScope()
        globalParam.socketBeacon = previousBeacon
        globalParam.userId = previousUserId
    }

    @Test
    fun textIsPersistedBeforeEnqueueReturns() = runBlocking {
        val operationId = application.outgoingMessageQueue.enqueue(
            SendJob(chatId = "chat", chatTitle = "Chat", text = "offline text", attachments = emptyList())
        ).single()

        val record = application.chatCacheRepository.outgoing(scope(), operationId)

        assertNotNull(record)
        assertEquals("offline text", record!!.text)
        assertTrue(record.state != com.barkfluff.client.cache.OutgoingMessageState.STAGING)
    }

    @Test
    fun draftHandoffHoldsFromAcceptanceThroughDeliveryAndIgnoresStaleCancel() = runBlocking {
        val queue = application.outgoingMessageQueue
        val operationId = queue.enqueue(
            SendJob(chatId = "chat", chatTitle = "Chat", text = "offline text", attachments = emptyList(), draftGeneration = 7L)
        ).single()

        assertTrue(queue.hasDraftHandoff("chat", 7L, "offline text", 0L, null))
        assertFalse(queue.hasDraftHandoff("chat", 7L, "newer text", 0L, null))
        assertFalse(queue.hasDraftHandoff("chat", 8L, "offline text", 0L, null))

        // The worker may deliver while the chat is closed; the unacknowledged draft must still be recognised.
        val record = application.chatCacheRepository.outgoing(scope(), operationId)!!
        application.chatCacheRepository.saveOutgoing(
            scope(), record.copy(state = com.barkfluff.client.cache.OutgoingMessageState.SENT)
        )
        assertTrue(queue.hasDraftHandoff("chat", 7L, "offline text", 0L, null))

        queue.cancel(operationId)
        assertTrue(queue.hasDraftHandoff("chat", 7L, "offline text", 0L, null))
    }

    @Test
    fun quoteReachesEveryPartOfASeparateSendAndTheServerCall() = runBlocking {
        val quote = Shared.ReplyQuote.newBuilder().setText("цитата").setOffset(3).build()
        val operationIds = application.outgoingMessageQueue.enqueue(SendJob(
            chatId = "chat", chatTitle = "Chat", text = "caption", attachments = List(2) {
                AttachmentSpec.Voice(File(application.cacheDir, "quote-${UUID.randomUUID()}.ogg").apply { writeBytes(byteArrayOf(1)) })
            },
            replyId = 42L, sendSeparately = true, draftGeneration = 3L, replyQuote = quote,
        ))
        assertEquals(2, operationIds.size)
        for (id in operationIds) {
            val record = application.chatCacheRepository.outgoing(scope(), id)!!
            assertEquals(42L, record.replyToMessageId)
            assertEquals(quote, record.replyQuote)
        }
        assertTrue(application.outgoingMessageQueue.hasDraftHandoff("chat", 3L, "caption", 42L, quote))
        assertFalse(application.outgoingMessageQueue.hasDraftHandoff("chat", 3L, "caption", 42L, null))
        application.outgoingMessageQueue.cancelAllForCurrentScope()

        val operationId = saveQueuedText("quoted")
        val queued = application.chatCacheRepository.outgoing(scope(), operationId)!!
        application.chatCacheRepository.saveOutgoing(scope(), queued.copy(replyToMessageId = 42L, replyQuote = quote))
        var sentQuote: Shared.ReplyQuote? = null
        queueWith(TokenValidity.VALID, sendMessageCall = { _, _, _, _, _, sent, _ ->
            sentQuote = sent
            Result.success(message(9101, System.currentTimeMillis()))
        }).processReady()
        assertEquals(quote, sentQuote)
    }

    @Test
    fun ackAfterDeletionOfTheOriginalDoesNotRestoreTheQuote() = runBlocking {
        val cache = application.chatCacheRepository
        saveQueuedText("quoted")
        queueWith(TokenValidity.VALID, sendMessageCall = { _, _, _, _, _, _, _ ->
            cache.deleteMessage(scope(), "chat", 42L)
            Result.success(message(9102, System.currentTimeMillis()).toBuilder()
                .setReplyToMessageId(42L)
                .setReplyQuote(Shared.ReplyQuote.newBuilder().setText("цитата").setOffset(3))
                .build())
        }).processReady()

        val saved = cache.latestMessages(scope(), "chat", 10).single { it.id == 9102L }
        assertFalse(saved.hasReplyQuote())
        assertTrue(saved.replyTo.isDeleted)
    }

    @Test
    fun notificationReplyAndReadAreDurableBeforeAcceptanceAndCancelOnlyDeletesSend() = runBlocking {
        val operationId = enqueueReply()
        val record = application.chatCacheRepository.outgoing(scope(), operationId)!!
        assertEquals(0L, record.replyToMessageId)
        assertEquals(null, record.draftGeneration)
        assertEquals("reply", record.text)
        assertEquals(42L, record.notificationReadMessageId)
        assertEquals(42L, application.chatCacheRepository
            .readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().upToMessageId)

        application.outgoingMessageQueue.cancel(operationId)

        assertEquals(null, application.chatCacheRepository.outgoing(scope(), operationId))
        assertEquals(42L, application.chatCacheRepository
            .readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().upToMessageId)
    }

    @Test
    fun staleNotificationIsRejectedBeforeEitherJournalIsWritten() = runBlocking {
        val result = runCatching {
            application.outgoingMessageQueue.enqueue(SendJob("chat", "Chat", "reply", emptyList(),
                notificationReply = NotificationReplyMetadata("different-account", 42)))
        }
        assertTrue(result.isFailure)
        assertTrue(application.chatCacheRepository.outgoingOperationIds(scope()).isEmpty())
        assertTrue(application.chatCacheRepository.readyPendingReads(scope(), Long.MAX_VALUE).isEmpty())
        assertTrue(application.chatCacheRepository.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun duplicatePendingReplyConfirmationReusesItsDurableOperationAcrossQueues() = runBlocking {
        val operationId = UUID.randomUUID().toString()
        val request = SendJob(
            chatId = "chat",
            chatTitle = "Chat",
            text = "confirmed reply",
            attachments = emptyList(),
            notificationReply = NotificationReplyMetadata(scope().id, 42, operationId),
        )
        val start = CompletableDeferred<Unit>()
        val bothReady = CompletableDeferred<Unit>()
        val ready = AtomicInteger()
        fun signalReady() {
            if (ready.incrementAndGet() == 2) bothReady.complete(Unit)
        }
        val first = async {
            val queue = queueWith(TokenValidity.UNAVAILABLE)
            signalReady()
            start.await()
            queue.enqueue(request)
        }
        val second = async {
            val queue = queueWith(TokenValidity.UNAVAILABLE)
            signalReady()
            start.await()
            queue.enqueue(request)
        }
        bothReady.await()
        start.complete(Unit)

        assertEquals(listOf(operationId), first.await())
        assertEquals(listOf(operationId), second.await())
        assertEquals(setOf(operationId), application.chatCacheRepository.outgoingOperationIds(scope()))
        val queued = application.chatCacheRepository.outgoing(scope(), operationId)!!
        assertEquals("confirmed reply", queued.text)
        assertEquals(42L, queued.notificationReadMessageId)

        application.chatCacheRepository.saveOutgoing(scope(), queued.copy(state = OutgoingMessageState.SENT))
        val restoredProcessQueue = queueWith(TokenValidity.UNAVAILABLE)
        assertEquals(listOf(operationId), restoredProcessQueue.enqueue(request))
        assertEquals(OutgoingMessageState.SENT,
            application.chatCacheRepository.outgoing(scope(), operationId)!!.state)
        assertEquals(setOf(operationId), application.chatCacheRepository.outgoingOperationIds(scope()))
    }

    @Test
    fun readRetriesIndependentlyAfterSendWasCancelled() = runBlocking {
        val operationId = enqueueReply()
        application.outgoingMessageQueue.cancel(operationId)
        application.outgoingMessageQueue.drainPendingChatReadRanges(
            scope(), Long.MAX_VALUE,
            markRange = { _, _ ->
            Result.failure(IOException("offline"))
            },
        )
        assertTrue(application.chatCacheRepository.outgoingOperationIds(scope()).isEmpty())
        val pending = application.chatCacheRepository.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single()
        assertEquals(42L, pending.upToMessageId)
        assertTrue(pending.attemptCount > 0)
        assertTrue(pending.nextAttemptAtMillis > System.currentTimeMillis())

        application.outgoingMessageQueue.drainPendingChatReadRanges(
            scope(), Long.MAX_VALUE,
            markRange = { chatId, cutoff ->
                assertEquals("chat", chatId)
                assertEquals(42L, cutoff)
                Result.success(false)
            },
        )
        assertTrue(application.chatCacheRepository.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun rangeWorkerUsesOnlyUnimplementedForFallbackAndHonorsFiveCallBudget() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        cache.enqueueChatReadRange(scope, "chat", 100)
        var rangeCalls = 0
        var infoCalls = 0
        val queue = queueWith(TokenValidity.VALID)

        val used = queue.drainPendingChatReadRanges(
            scope, System.currentTimeMillis(),
            markRange = { _, _ -> rangeCalls++; Result.success(true) },
            getChatInfo = { infoCalls++; Result.failure(AssertionError("range API must be used")) },
        )

        assertEquals(5, used)
        assertEquals(5, rangeCalls)
        assertEquals(0, infoCalls)
        assertEquals(1, cache.readyPendingChatReadRanges(scope, Long.MAX_VALUE).size)
    }

    @Test
    fun permanentRangeRejectionRemovesOnlyTheRejectedCutoffWhenANewerOneArrives() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        cache.enqueueChatReadRange(scope, "chat", 100)
        val queue = queueWith(TokenValidity.VALID)

        queue.drainPendingChatReadRanges(
            scope,
            System.currentTimeMillis(),
            markRange = { chatId, _ ->
                cache.enqueueChatReadRange(scope, chatId, 120)
                Result.failure(permanentRangeError("604DD334-0484-4C6B-8113-354B9D2FDF2A"))
            },
        )

        val pending = cache.readyPendingChatReadRanges(scope, Long.MAX_VALUE).single()
        assertEquals(120L, pending.upToMessageId)
    }

    @Test
    fun transientRangeFailureIsDeferredInsteadOfFallingBackOrBeingRemoved() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        cache.enqueueChatReadRange(scope, "chat", 100)

        queueWith(TokenValidity.VALID).drainPendingChatReadRanges(
            scope,
            System.currentTimeMillis(),
            markRange = { _, _ -> Result.failure(IOException("offline")) },
        )

        val pending = cache.readyPendingChatReadRanges(scope, Long.MAX_VALUE).single()
        assertEquals(100L, pending.upToMessageId)
        assertTrue(pending.attemptCount > 0)
        assertTrue(pending.nextAttemptAtMillis > System.currentTimeMillis())
    }

    @Test
    fun exactReadsDeduplicateBatchByChatAndRespectPerActivationBudget() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        assertEquals(listOf(101L, 102L), cache.enqueuePendingMessageReads(scope, "chat-a", listOf(101L, 101L, 102L)).messageIds)
        cache.enqueuePendingMessageReads(scope, "chat-b", listOf(201L))
        val batches = mutableListOf<List<Long>>()

        val firstCalls = queueWith(TokenValidity.VALID).drainPendingReads(
            scope,
            nowMillis = Long.MAX_VALUE,
            maxCalls = 1,
            markRead = { ids -> batches += ids; Result.success(Unit) },
        )

        assertEquals(1, firstCalls)
        assertEquals(listOf(listOf(101L, 102L)), batches)
        assertEquals(listOf(201L), cache.readyPendingReads(scope, Long.MAX_VALUE).map { it.messageId })

        val secondCalls = queueWith(TokenValidity.VALID).drainPendingReads(
            scope,
            nowMillis = Long.MAX_VALUE,
            maxCalls = 1,
            markRead = { ids -> batches += ids; Result.success(Unit) },
        )
        assertEquals(1, secondCalls)
        assertEquals(listOf(listOf(101L, 102L), listOf(201L)), batches)
        assertTrue(cache.readyPendingReads(scope, Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun removedExactReadIsRecheckedAfterAuthorizationWaitBeforeRpc() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        cache.enqueuePendingMessageReads(scope, "chat", listOf(401L, 402L))
        val authorizationStarted = CompletableDeferred<Unit>()
        val allowAuthorization = CompletableDeferred<Unit>()
        val calls = mutableListOf<List<Long>>()
        val queue = queueWith(
            TokenValidity.VALID,
            validityCall = {
                authorizationStarted.complete(Unit)
                allowAuthorization.await()
            },
            markExactReadCall = { ids -> calls += ids; Result.success(Unit) },
        )

        val drain = async { queue.drainPendingReads(scope, Long.MAX_VALUE) }
        authorizationStarted.await()
        cache.removeChat(scope, "chat", totalCount = 0, contentWiped = false)
        allowAuthorization.complete(Unit)

        assertEquals(0, drain.await())
        assertTrue(calls.isEmpty())
        assertTrue(cache.readyPendingReads(scope, Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun exactReadTransientFailureRetriesAndNoAccessFinishesWholeChatBatch() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        cache.enqueuePendingMessageReads(scope, "chat", listOf(301L, 302L))

        queueWith(TokenValidity.VALID).drainPendingReads(
            scope,
            nowMillis = System.currentTimeMillis(),
            markRead = { Result.failure(IOException("temporary network failure")) },
        )

        val retried = cache.readyPendingReads(scope, Long.MAX_VALUE)
        assertEquals(listOf(301L, 302L), retried.map { it.messageId })
        assertTrue(retried.all { it.attemptCount == 1 && it.nextAttemptAtMillis > System.currentTimeMillis() })

        val calls = mutableListOf<List<Long>>()
        val used = queueWith(TokenValidity.VALID).drainPendingReads(
            scope,
            nowMillis = Long.MAX_VALUE,
            markRead = { ids ->
                calls += ids
                Result.failure(permanentRangeError("604DD334-0484-4C6B-8113-354B9D2FDF2A"))
            },
        )

        assertEquals(1, used)
        assertEquals(listOf(listOf(301L, 302L)), calls)
        assertTrue(cache.readyPendingReads(scope, Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun deletedLegacyCursorResetsAndDefersTheRangeForRetry() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        cache.enqueueChatReadRange(scope, "chat", 100)
        cache.useLegacyReadRangeFallback(scope, "chat", 100)
        cache.updatePendingChatReadRangeCursor(scope, "chat", 100, 55)

        val used = queueWith(TokenValidity.VALID).drainPendingChatReadRanges(
            scope,
            System.currentTimeMillis(),
            getChatInfo = { Result.success(ChatRepository.ChatInfo("chat", "Chat", "", false, 200, 50, 2, emptyList())) },
            loadPage = { _, cursor ->
                assertEquals(55L, cursor)
                Result.failure(permanentRangeError("C0EEF1D9-BE99-4645-9EBD-95FF36A2BF45"))
            },
        )

        assertEquals(2, used)
        val pending = cache.readyPendingChatReadRanges(scope, Long.MAX_VALUE).single()
        assertTrue(pending.legacyFallback)
        assertEquals(0L, pending.cursorBeforeMessageId)
        assertTrue(pending.attemptCount > 0)
    }

    @Test
    fun legacyFallbackContinuesAfterPageCrossesFirstUnreadIdAndPersistsCursor() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        cache.enqueueChatReadRange(scope, "chat", 100)
        val queue = queueWith(TokenValidity.VALID)
        var rangeCalls = 0
        var pageCalls = 0
        val markedBatches = mutableListOf<List<Long>>()

        val used = queue.drainPendingChatReadRanges(
            scope, System.currentTimeMillis(),
            markRange = { _, _ ->
                rangeCalls++
                Result.failure(Status.UNIMPLEMENTED.asRuntimeException())
            },
            getChatInfo = { chatId ->
                assertEquals("chat", chatId)
                Result.success(ChatRepository.ChatInfo("chat", "Chat", "", true, 200, 50, 2, emptyList()))
            },
            loadPage = { _, cursor ->
                pageCalls++
                if (pageCalls == 1) assertEquals(0L, cursor)
                else assertEquals(60L, cursor)
                val page = if (cursor == 0L) {
                    buildList {
                        add(message(60, 6_000))
                        repeat(49) { index -> add(message(1_000L + index, 6_100L + index * 100)) }
                    }
                } else {
                    buildList {
                        add(message(999, 0))
                        add(message(55, 1_000))
                        add(message(60, 2_000))
                        repeat(47) { index -> add(message(2_000L + index, 2_100L + index * 50)) }
                        add(message(60, 6_000))
                    }
                }
                Result.success(page)
            },
            markExact = { ids -> markedBatches += ids; Result.success(Unit) },
        )

        assertEquals(5, used)
        assertEquals(1, rangeCalls)
        assertEquals(2, pageCalls)
        assertEquals(listOf(listOf(60L)), markedBatches)
        val pending = cache.readyPendingChatReadRanges(scope, Long.MAX_VALUE).single()
        assertTrue(pending.legacyFallback)
        assertEquals(60L, pending.cursorBeforeMessageId)
        assertEquals(0, pending.attemptCount)

        val resumedCalls = queue.drainPendingChatReadRanges(
            scope, System.currentTimeMillis(),
            markRange = { _, _ -> Result.failure(AssertionError("legacy fallback must remain selected")) },
            getChatInfo = { Result.success(ChatRepository.ChatInfo("chat", "Chat", "", true, 200, 50, 2, emptyList())) },
            loadPage = { _, cursor ->
                when (cursor) {
                    60L -> Result.success(buildList {
                        add(message(999, 0))
                        add(message(55, 1_000))
                        add(message(60, 2_000))
                        repeat(47) { index -> add(message(2_000L + index, 2_100L + index * 50)) }
                        add(message(60, 6_000))
                    })
                    999L -> Result.success(emptyList())
                    else -> throw AssertionError("Unexpected legacy cursor: $cursor")
                }
            },
            markExact = { ids -> markedBatches += ids; Result.success(Unit) },
        )

        assertEquals(4, resumedCalls)
        assertEquals(listOf(listOf(60L), listOf(55L)), markedBatches)
        assertTrue(cache.readyPendingChatReadRanges(scope, Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun legacyDeletedCursorResetsAndRetriesInsteadOfCompleting() = runBlocking {
        val cache = application.chatCacheRepository
        val scope = scope()
        cache.enqueueChatReadRange(scope, "chat", 100)
        cache.useLegacyReadRangeFallback(scope, "chat", 100)
        cache.updatePendingChatReadRangeCursor(scope, "chat", 100, 77)
        val trailerKey = Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER)
        val trailers = Metadata().apply {
            put(trailerKey, "C0EEF1D9-BE99-4645-9EBD-95FF36A2BF45")
        }

        queueWith(TokenValidity.VALID).drainPendingChatReadRanges(
            scope, System.currentTimeMillis(),
            getChatInfo = { Result.success(ChatRepository.ChatInfo("chat", "Chat", "", false, 100, 50, 1, emptyList())) },
            loadPage = { _, _ -> Result.failure(Status.NOT_FOUND.asRuntimeException(trailers)) },
        )

        val pending = cache.readyPendingChatReadRanges(scope, Long.MAX_VALUE).single()
        assertEquals(0L, pending.cursorBeforeMessageId)
        assertEquals(1, pending.attemptCount)
        assertTrue(pending.nextAttemptAtMillis > System.currentTimeMillis())
    }

    @Test
    fun cancellingPendingSendsSchedulesRetainedReadWithoutAnotherWake() = runBlocking {
        val cache = application.chatCacheRepository
        // A future attempt cannot be consumed by a worker racing this assertion.
        val operationId = saveQueuedText("cancel with read", notificationReadMessageId = 42L)
        cache.retryPendingChatReadRange(scope(), "chat", 42L, 1, System.currentTimeMillis() + 3_600_000)

        application.outgoingMessageQueue.cancelPendingOutgoing()

        assertEquals(null, cache.outgoing(scope(), operationId))
        assertEquals(42L, cache.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().upToMessageId)
        val scopeHash = MessageDigest.getInstance("SHA-256").digest(scope().id.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val work = WorkManager.getInstance(application)
            .getWorkInfosForUniqueWork("outgoing-retry-$scopeHash").get()
        assertTrue("Retained reads must have scheduled work", work.any { !it.state.isFinished })
    }

    @Test
    fun notificationReplyProcessesThroughSentWhileReadRetriesIndependentlyWithoutResending() = runBlocking {
        val cache = application.chatCacheRepository
        val operationId = saveQueuedText("notification reply", notificationReadMessageId = 42L)
        var sends = 0
        val reply = message(9001, System.currentTimeMillis())
        val queue = queueWith(
            TokenValidity.VALID,
            sendMessageCall = { chatId, text, fileIds, replyToMessageId, operation, _, _ ->
                assertEquals("chat", chatId)
                assertEquals("notification reply", text)
                assertTrue(fileIds.isEmpty())
                assertEquals(0L, replyToMessageId)
                assertEquals(operationId, operation)
                sends++
                Result.success(reply)
            },
            markChatReadRangeCall = { _, _ -> Result.failure(IOException("offline")) },
        )

        queue.processReady()

        val sent = cache.outgoing(scope(), operationId)!!
        assertEquals(OutgoingMessageState.SENT, sent.state)
        assertEquals(42L, sent.notificationReadMessageId)
        assertEquals(1, sends)
        val deferredRead = cache.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single()
        assertEquals(42L, deferredRead.upToMessageId)
        assertTrue(deferredRead.attemptCount > 0)
        assertTrue(deferredRead.nextAttemptAtMillis > System.currentTimeMillis())

        cache.retryPendingChatReadRange(scope(), "chat", 42L, 0, System.currentTimeMillis())
        queueWith(TokenValidity.VALID,
            sendMessageCall = { _, _, _, _, _, _, _ -> sends++; Result.success(reply) },
            markChatReadRangeCall = { _, cutoff ->
                assertEquals(42L, cutoff)
                Result.success(false)
            },
        ).processReady()

        assertEquals(1, sends)
        assertTrue(cache.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).isEmpty())

        var metadataRecord = sent
        for (state in listOf(
            OutgoingMessageState.PREPARING,
            OutgoingMessageState.SENDING,
            OutgoingMessageState.FAILED,
            OutgoingMessageState.CANCEL_REQUESTED,
        )) {
            cache.saveOutgoing(scope(), metadataRecord.copy(state = state))
            metadataRecord = cache.outgoing(scope(), operationId)!!
            assertEquals(42L, metadataRecord.notificationReadMessageId)
            assertTrue(cache.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).isEmpty())
        }
    }

    @Test
    fun localCancelReturnsDuringSendingAndLateAckCannotRestoreTheDeletedOperation() = runBlocking {
        val cache = application.chatCacheRepository
        val operationId = saveQueuedText("accepted while cancel is waiting")
        val sendStarted = CompletableDeferred<Unit>()
        val allowSendToReturn = CompletableDeferred<Unit>()
        var sentOperationId: String? = null
        var sendCount = 0
        val queue = queueWith(
            TokenValidity.VALID,
            sendMessageCall = { _, _, _, _, operation, _, _ ->
                sentOperationId = operation
                sendCount++
                sendStarted.complete(Unit)
                allowSendToReturn.await()
                Result.success(message(9012, System.currentTimeMillis()))
            },
        )

        val processing = async { queue.processReady() }
        try {
            sendStarted.await()
            assertEquals(OutgoingMessageState.SENDING, cache.outgoing(scope(), operationId)?.state)

            withTimeout(5_000) {
                queue.cancel(
                    operationId,
                    expectedScopeId = scope().id,
                    expectedState = OutgoingMessageState.SENDING,
                )
            }
            assertEquals(null, cache.outgoing(scope(), operationId))

            allowSendToReturn.complete(Unit)
            processing.await()
        } finally {
            allowSendToReturn.complete(Unit)
        }

        val persisted = cache.outgoing(scope(), operationId)
        assertEquals(operationId, sentOperationId)
        assertEquals(1, sendCount)
        assertEquals(null, persisted)
        assertTrue(cache.messagesAfter(scope(), "chat", 0L, 20).none { it.id == 9012L })
    }

    @Test
    fun staleSendingCancelCannotDeleteSentOperationOrHistory() = runBlocking {
        val cache = application.chatCacheRepository
        val operationId = saveQueuedText("accepted before stale cancel")
        val queue = queueWith(
            TokenValidity.VALID,
            sendMessageCall = { _, _, _, _, _, _, _ -> Result.success(message(9017, System.currentTimeMillis())) },
        )

        queue.processReady()
        assertEquals(OutgoingMessageState.SENT, cache.outgoing(scope(), operationId)?.state)

        queue.cancel(
            operationId,
            expectedScopeId = scope().id,
            expectedState = OutgoingMessageState.SENDING,
        )

        assertEquals(OutgoingMessageState.SENT, cache.outgoing(scope(), operationId)?.state)
        assertTrue(cache.messagesAfter(scope(), "chat", 0L, 20).any { it.id == 9017L })
    }

    @Test
    fun settingsClearDuringHeldAckDoesNotRestoreSendOrHistoryAndKeepsReadRange() = runBlocking {
        val cache = application.chatCacheRepository
        val operationId = saveQueuedText("late acknowledgement", notificationReadMessageId = 42L)
        val sendStarted = CompletableDeferred<Unit>()
        val allowSendToReturn = CompletableDeferred<Unit>()
        val queue = queueWith(
            TokenValidity.VALID,
            sendMessageCall = { _, _, _, _, operation, _, _ ->
                assertEquals(operationId, operation)
                sendStarted.complete(Unit)
                allowSendToReturn.await()
                Result.success(message(9013, System.currentTimeMillis()))
            },
        )

        val processing = async { queue.processReady() }
        try {
            sendStarted.await()
            assertEquals(OutgoingMessageState.SENDING, cache.outgoing(scope(), operationId)?.state)

            queue.cancelPendingOutgoing()
            assertEquals(null, cache.outgoing(scope(), operationId))
            assertEquals(42L, cache.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().upToMessageId)

            allowSendToReturn.complete(Unit)
            processing.await()

            assertEquals(null, cache.outgoing(scope(), operationId))
            assertTrue(cache.messagesAfter(scope(), "chat", 0L, 20).none { it.id == 9013L })
            assertEquals(42L, cache.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().upToMessageId)
        } finally {
            allowSendToReturn.complete(Unit)
        }
    }

    @Test
    fun settingsClearRepairsQueuedReplyCardAfterSendCommitAndKeepsHistoryAndReadRange() = runBlocking {
        val cache = application.chatCacheRepository
        val operationId = saveQueuedText("already accepted", notificationReadMessageId = 44L)
        val record = requireNotNull(cache.outgoing(scope(), operationId))
        val sending = record.copy(
            state = OutgoingMessageState.SENDING,
            leaseOwner = "interrupted-worker",
            leaseExpiresAtMillis = System.currentTimeMillis() + 60_000L,
        )
        assertTrue(cache.markOutgoingSending(scope(), sending))
        assertTrue(cache.completeOutgoingSend(
            scope(), operationId, requireNotNull(sending.leaseOwner), sending.leaseExpiresAtMillis,
            message(9016, System.currentTimeMillis()),
        ))

        // The worker committed the ACK, but was interrupted before it updated the card.
        var replyStatus = "queued"
        val queue = queueWith(
            TokenValidity.VALID,
            notificationReplyStatusCall = { _, _, id, _, status ->
                assertEquals(operationId, id)
                replyStatus = status
            },
        )

        queue.cancelPendingOutgoing()

        assertEquals("sent", replyStatus)
        assertEquals(OutgoingMessageState.SENT, cache.outgoing(scope(), operationId)?.state)
        assertTrue(cache.messagesAfter(scope(), "chat", 0L, 20).any { it.id == 9016L })
        assertEquals(44L, cache.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().upToMessageId)
    }

    @Test
    fun acknowledgementCannotCompleteAReplacedSendingLease() = runBlocking {
        val cache = application.chatCacheRepository
        val operationId = saveQueuedText("stale lease acknowledgement")
        val sendStarted = CompletableDeferred<Unit>()
        val allowSendToReturn = CompletableDeferred<Unit>()
        val queue = queueWith(
            TokenValidity.VALID,
            sendMessageCall = { _, _, _, _, _, _, _ ->
                sendStarted.complete(Unit)
                allowSendToReturn.await()
                Result.success(message(9014, System.currentTimeMillis()))
            },
        )

        val processing = async { queue.processReady() }
        try {
            sendStarted.await()
            val sending = cache.outgoing(scope(), operationId)!!
            val replacementLeaseExpiresAt = sending.leaseExpiresAtMillis + 60_000L
            cache.saveOutgoing(scope(), sending.copy(
                leaseOwner = "replacement-lease",
                leaseExpiresAtMillis = replacementLeaseExpiresAt,
            ))

            allowSendToReturn.complete(Unit)
            processing.await()

            val current = cache.outgoing(scope(), operationId)
            assertEquals(OutgoingMessageState.SENDING, current?.state)
            assertEquals("replacement-lease", current?.leaseOwner)
            assertEquals(replacementLeaseExpiresAt, current?.leaseExpiresAtMillis)
            assertTrue(cache.messagesAfter(scope(), "chat", 0L, 20).none { it.id == 9014L })
        } finally {
            allowSendToReturn.complete(Unit)
        }
    }

    @Test
    fun lateAcknowledgementAfterAccountSwitchDoesNotWriteToTheOldScope() = runBlocking {
        val cache = application.chatCacheRepository
        val originalScope = scope()
        val originalUserId = globalParam.userId
        val operationId = saveQueuedText("scope changed during send")
        val sendStarted = CompletableDeferred<Unit>()
        val allowSendToReturn = CompletableDeferred<Unit>()
        val queue = queueWith(
            TokenValidity.VALID,
            sendMessageCall = { _, _, _, _, _, _, _ ->
                sendStarted.complete(Unit)
                allowSendToReturn.await()
                Result.success(message(9015, System.currentTimeMillis()))
            },
        )

        val processing = async { queue.processReady() }
        try {
            sendStarted.await()
            assertEquals(OutgoingMessageState.SENDING, cache.outgoing(originalScope, operationId)?.state)
            globalParam.userId = originalUserId + 1

            allowSendToReturn.complete(Unit)
            processing.await()

            assertEquals(OutgoingMessageState.SENDING, cache.outgoing(originalScope, operationId)?.state)
            assertTrue(cache.messagesAfter(originalScope, "chat", 0L, 20).none { it.id == 9015L })
            assertEquals(null, cache.outgoing(scope(), operationId))
        } finally {
            allowSendToReturn.complete(Unit)
            runCatching { processing.await() }
            globalParam.userId = originalUserId
            cache.clearOutgoing(originalScope)
        }
    }

    @Test
    fun replyNotificationIsRemovedOnlyAfterCancelAndStaleRetryCannotRestoreIt() = runBlocking {
        val cache = application.chatCacheRepository
        val operationId = saveQueuedText("push reply", notificationReadMessageId = 43L)
        val statusUpdates = mutableListOf<String>()
        val removedReplies = mutableListOf<String>()
        val queue = queueWith(
            TokenValidity.VALID,
            notificationReplyStatusCall = { _, _, _, _, status -> statusUpdates += status },
            removeNotificationReplyCall = { _, _, removedId -> removedReplies += removedId },
        )
        cache.outgoing(scope(), operationId)!!.let { record ->
            cache.saveOutgoing(scope(), record.copy(
                state = OutgoingMessageState.FAILED,
                failureCategory = OutgoingFailureCategory.NETWORK,
            ))
        }

        queue.retry(operationId, expectedScopeId = scope().id)
        assertEquals(listOf("queued"), statusUpdates)
        queue.cancel(
            operationId,
            expectedScopeId = scope().id,
            expectedState = OutgoingMessageState.QUEUED,
        )
        queue.retry(operationId, expectedScopeId = scope().id)

        assertEquals(listOf(operationId), removedReplies)
        assertEquals(listOf("queued"), statusUpdates)
        assertEquals(null, cache.outgoing(scope(), operationId))
        assertEquals(43L, cache.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().upToMessageId)
    }

    private suspend fun enqueueReply() = application.outgoingMessageQueue.enqueue(
        SendJob("chat", "Chat", "reply", emptyList(),
            notificationReply = NotificationReplyMetadata(scope().id, 42))
    ).single()

    @Test
    fun retryAfterRecreationSendsPersistedWaveformWithFinalIdWithoutSourceFile() = runBlocking {
        val cache = application.chatCacheRepository
        val operation = saveQueuedText("")
        val wave = ByteString.copyFrom(ByteArray(63) { 7 })
        val voice = OutgoingAttachmentRecord(
            attachmentIndex = 0, kind = OutgoingAttachmentKind.VOICE,
            uploadFileTypeNumber = barkfluff.files.FilesApiOuterClass.UploadFileType.MESSAGE_ATTACHMENT_VOICE.number,
            sourcePath = File(application.cacheDir, "missing-$operation.ogg").absolutePath,
            preparedPath = null, previewPath = null, fileName = "voice.ogg", mimeType = "audio/ogg",
            uploadOperationId = "upload", reservedFileId = "reserved", finalFileId = "final",
            trimStartMs = 0, trimEndMs = -1, compressTo480p = false, voiceWaveform = wave,
        )
        val queued = requireNotNull(cache.outgoing(scope(), operation))
        val quote = Shared.ReplyQuote.newBuilder().setText("цитата").setOffset(3).build()
        cache.saveOutgoing(scope(), queued.copy(attachments = listOf(voice), attemptCount = 1,
            replyToMessageId = 42L, replyQuote = quote))
        val queue = queueWith(TokenValidity.VALID, sendMessageCall = { _, _, ids, replyId, id, sentQuote, waveforms ->
            assertEquals(42L, replyId)
            assertEquals(quote, sentQuote)
            assertEquals(operation, id)
            assertEquals(listOf("final"), ids)
            assertEquals(mapOf("final" to wave), waveforms)
            Result.success(message(9019, System.currentTimeMillis()))
        })
        queue.processReady()
        assertEquals(OutgoingMessageState.SENT, cache.outgoing(scope(), operation)?.state)
    }

    @Test
    fun voiceFileIsCopiedToOutboxAndCancelDeletesItsCopy() = runBlocking {
        val source = File(application.cacheDir, "outbox-source-${UUID.randomUUID()}.ogg").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val operationId = application.outgoingMessageQueue.enqueue(
            SendJob(
                chatId = "chat",
                chatTitle = "Chat",
                text = "",
                attachments = listOf(AttachmentSpec.Voice(source))
            )
        ).single()
        source.delete()

        val copiedPath = application.chatCacheRepository.outgoing(scope(), operationId)
            ?.attachments
            ?.single()
            ?.sourcePath
        assertNotNull(copiedPath)
        assertTrue(File(copiedPath!!).isFile)

        application.outgoingMessageQueue.cancel(operationId)

        assertEquals(null, application.chatCacheRepository.outgoing(scope(), operationId))
        assertFalse(File(copiedPath).exists())
    }

    @Test
    fun unreachableIdentityKeepsTheSendQueuedForRetryInsteadOfFailingIt() = runBlocking {
        val operationId = saveQueuedText("sent right after the network returned")

        queueWith(TokenValidity.UNAVAILABLE).processReady()

        val record = application.chatCacheRepository.outgoing(scope(), operationId)!!
        assertEquals(OutgoingMessageState.QUEUED, record.state)
        assertEquals(OutgoingFailureCategory.NETWORK, record.failureCategory)
        assertEquals(1, record.attemptCount)
        assertTrue(record.nextAttemptAtMillis > System.currentTimeMillis())
    }

    @Test
    fun rejectedRefreshTokenStillFailsTheSendForTheUser() = runBlocking {
        val operationId = saveQueuedText("session was revoked")

        queueWith(TokenValidity.REJECTED).processReady()

        val record = application.chatCacheRepository.outgoing(scope(), operationId)!!
        assertEquals(OutgoingMessageState.FAILED, record.state)
        assertEquals(OutgoingFailureCategory.AUTH_REQUIRED, record.failureCategory)
    }

    /** Writes a QUEUED row directly: unlike enqueue() it does not wake the real worker that could race the test. */
    private suspend fun saveQueuedText(text: String, notificationReadMessageId: Long? = null): String {
        val operationId = UUID.randomUUID().toString()
        application.chatCacheRepository.saveOutgoing(scope(), OutgoingMessageRecord(
            operationId = operationId,
            batchId = null,
            chatId = "chat",
            chatTitle = "Chat",
            text = text,
            replyToMessageId = 0L,
            draftGeneration = null,
            sendAsFile = false,
            existingFileIds = emptyList(),
            createdAtMillis = System.currentTimeMillis(),
            state = OutgoingMessageState.QUEUED,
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
            notificationReadMessageId = notificationReadMessageId,
        ))
        return operationId
    }

    private fun queueWith(
        validity: TokenValidity,
        sendMessageCall: suspend (String, String, List<String>, Long, String, Shared.ReplyQuote?, Map<String, ByteString>) -> Result<Shared.Message> =
            { _, _, _, _, _, _, _ -> Result.failure(IOException("send callback not configured")) },
        markChatReadRangeCall: suspend (String, Long) -> Result<Boolean> =
            { _, _ -> Result.failure(IOException("read callback not configured")) },
        notificationReplyStatusCall: ((String, String, String, String, String) -> Unit)? = null,
        removeNotificationReplyCall: ((String, String, String) -> Unit)? = null,
        validityCall: (suspend () -> Unit)? = null,
        markExactReadCall: suspend (List<Long>) -> Result<Unit> =
            { Result.failure(IOException("exact read callback not configured")) },
    ): OutgoingMessageQueue {
        val context = application.applicationContext
        val coordinator = object : TokenCoordinator {
            override suspend fun validity(forceRefresh: Boolean): TokenValidity {
                validityCall?.invoke()
                return validity
            }
        }
        return OutgoingMessageQueue(
            context, application.chatCacheRepository, ChatRepository(context, GrpcApiTransport(context)), coordinator,
            sendMessageCall = sendMessageCall,
            markChatReadRangeCall = markChatReadRangeCall,
            notificationReplyStatusCall = notificationReplyStatusCall,
            removeNotificationReplyCall = removeNotificationReplyCall,
            markExactReadCall = markExactReadCall,
        )
    }

    private fun scope() = requireNotNull(CacheScope.from(globalParam))

    private fun permanentRangeError(code: String) = Status.FAILED_PRECONDITION.asRuntimeException(
        Metadata().apply { put(Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER), code) },
    )

    private fun message(id: Long, timestampMillis: Long) = Shared.Message.newBuilder()
        .setId(id)
        .setSentAt(Timestamp.newBuilder()
            .setSeconds(timestampMillis / 1_000L)
            .setNanos(((timestampMillis % 1_000L) * 1_000_000L).toInt())
            .build())
        .build()
}
