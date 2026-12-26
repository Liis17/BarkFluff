package com.barkfluff.client.cache

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OutgoingMessageDaoTest {

    private lateinit var database: ChatCacheDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            ChatCacheDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun readyHeadsKeepsFifoInsideEachChatWhileAllowingTwoChats() = runBlocking {
        val dao = database.outgoingDao()
        dao.upsertMessage(message("a-first", "chat-a", 10))
        dao.upsertMessage(message("a-second", "chat-a", 20))
        dao.upsertMessage(message("b-first", "chat-b", 15))

        val ready = dao.readyHeads(
            scopeId = SCOPE,
            queuedState = OutgoingMessageState.QUEUED.name,
            sentState = OutgoingMessageState.SENT.name,
            cancelledState = OutgoingMessageState.CANCEL_REQUESTED.name,
            nowMillis = 100,
            limit = 2
        )

        assertEquals(listOf("a-first", "b-first"), ready.map { it.operationId })
    }

    @Test
    fun nextWakeAtSchedulesExpiryOfAbandonedLease() = runBlocking {
        val dao = database.outgoingDao()
        dao.upsertMessage(message("uploading", "chat-a", 10).copy(
            state = OutgoingMessageState.UPLOADING.name,
            leaseExpiresAtMillis = 12_345
        ))

        val wakeAt = dao.nextWakeAt(
            scopeId = SCOPE,
            queuedState = OutgoingMessageState.QUEUED.name,
            preparingState = OutgoingMessageState.PREPARING.name,
            uploadingState = OutgoingMessageState.UPLOADING.name,
            sendingState = OutgoingMessageState.SENDING.name
        )

        assertEquals(12_345L, wakeAt)
    }

    @Test
    fun readsAreScopedAndKeepTheirRetryWhenDuplicateIsInserted() = runBlocking {
        val dao = database.pendingReadDao()
        dao.insert(PendingMessageReadEntity(SCOPE, 42, "chat", 2, 100))
        dao.insert(PendingMessageReadEntity(SCOPE, 42, "chat"))
        dao.insert(PendingMessageReadEntity("other-account", 43, "chat"))
        assertEquals(emptyList<PendingMessageReadEntity>(), dao.ready(SCOPE, 99, 50))
        assertEquals(2, dao.ready(SCOPE, 100, 50).single().attemptCount)
        assertEquals(100L, dao.nextWakeAt(SCOPE))
        dao.clear(SCOPE)
        assertEquals(null, dao.nextWakeAt(SCOPE))
        assertEquals(1, dao.ready("other-account", 100, 50).size)
    }

    @Test
    fun clearBackoffMakesOnlyWaitingQueuedRowsReadyNow() = runBlocking {
        val dao = database.outgoingDao()
        dao.upsertMessage(message("waiting", "chat-a", 10).copy(nextAttemptAtMillis = 900))
        dao.upsertMessage(message("due", "chat-b", 20).copy(nextAttemptAtMillis = 50))
        dao.upsertMessage(message("failed", "chat-c", 30).copy(
            state = OutgoingMessageState.FAILED.name, nextAttemptAtMillis = 900
        ))
        dao.upsertMessage(message("other-account", "chat-d", 40).copy(scopeId = "other", nextAttemptAtMillis = 900))

        assertEquals(1, dao.clearBackoff(SCOPE, OutgoingMessageState.QUEUED.name, nowMillis = 100))

        assertEquals(0L, dao.message(SCOPE, "waiting")!!.nextAttemptAtMillis)
        assertEquals(50L, dao.message(SCOPE, "due")!!.nextAttemptAtMillis)
        assertEquals(900L, dao.message(SCOPE, "failed")!!.nextAttemptAtMillis)
        assertEquals(900L, dao.message("other", "other-account")!!.nextAttemptAtMillis)
    }

    @Test
    fun draftHandoffCountsSentRowsButOnlyForTheSameDraft() = runBlocking {
        val dao = database.outgoingDao()
        dao.upsertMessage(message("sent", "chat-a", 10).copy(
            text = "hello", draftGeneration = 3, state = OutgoingMessageState.SENT.name
        ))
        dao.upsertMessage(message("cancelled", "chat-a", 20).copy(
            text = "bye", draftGeneration = 5, state = OutgoingMessageState.CANCEL_REQUESTED.name
        ))

        assertEquals(1, draftHandoffs("chat-a", 3, "hello"))
        // Generations restart from 1 after a draft entry is removed, so a reused number alone is not a match.
        assertEquals(0, draftHandoffs("chat-a", 3, "hello again"))
        assertEquals(0, draftHandoffs("chat-a", 4, "hello"))
        assertEquals(0, draftHandoffs("chat-a", 3, "hello", replyToMessageId = 42))
        assertEquals(0, draftHandoffs("chat-b", 3, "hello"))
        assertEquals(0, draftHandoffs("chat-a", 5, "bye"))
        dao.upsertMessage(message("quoted", "chat-a", 30).copy(
            text = "quoted", draftGeneration = 6, replyQuoteText = "part", replyQuoteOffset = 2,
        ))
        assertEquals(1, draftHandoffs("chat-a", 6, "quoted", quoteText = "part", quoteOffset = 2))
        assertEquals(0, draftHandoffs("chat-a", 6, "quoted", quoteText = "part", quoteOffset = 3))
        assertEquals(0, draftHandoffs("chat-a", 6, "quoted"))
    }

    private suspend fun draftHandoffs(
        chatId: String,
        generation: Long,
        text: String,
        replyToMessageId: Long = 0,
        quoteText: String? = null,
        quoteOffset: Int? = null,
    ) = database.outgoingDao().draftHandoffs(
        SCOPE, chatId, generation, text, replyToMessageId, quoteText, quoteOffset,
        OutgoingMessageState.CANCEL_REQUESTED.name,
    )

    private fun message(operationId: String, chatId: String, createdAtMillis: Long) = OutgoingMessageEntity(
        scopeId = SCOPE,
        operationId = operationId,
        batchId = null,
        chatId = chatId,
        chatTitle = chatId,
        text = "text",
        replyToMessageId = 0,
        draftGeneration = null,
        sendAsFile = false,
        existingFileIds = "",
        createdAtMillis = createdAtMillis,
        state = OutgoingMessageState.QUEUED.name,
        progress = 0,
        attemptCount = 0,
        nextAttemptAtMillis = 0,
        lastFailureCategory = null,
        lastFailureDetail = null,
        leaseOwner = null,
        leaseExpiresAtMillis = 0,
        serverMessageId = 0,
        serverMessagePayload = null
    )

    private companion object {
        const val SCOPE = "server|user"
    }
}
