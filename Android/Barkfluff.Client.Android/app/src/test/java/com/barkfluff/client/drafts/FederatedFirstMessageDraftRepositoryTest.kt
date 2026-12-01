package com.barkfluff.client.drafts

import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.FederatedFirstMessage
import com.barkfluff.client.cache.FederatedFirstMessageCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FederatedFirstMessageDraftRepositoryTest {

    @Test
    fun `open existing chat unless a first message draft must be retried`() {
        val draft = FederatedFirstMessage(
            targetUuid = PEER,
            text = "unsent text",
            clientOperationId = "operation-id",
            attempted = true,
            accepted = false,
            rejected = false,
            chatId = "chat-id",
            revision = 1,
        )

        assertEquals("chat-id", resolveFederatedChatIdForOpen("chat-id", null))
        assertEquals("chat-id", resolveFederatedChatIdForOpen("chat-id", draft.copy(text = " ")))
        assertEquals("", resolveFederatedChatIdForOpen("chat-id", draft))
        assertEquals("", resolveFederatedChatIdForOpen("", draft))
        assertFalse(hasFirstMessageEditDuringAckClear(3L, 3L))
        assertTrue(hasFirstMessageEditDuringAckClear(3L, 4L))
    }

    @Test
    fun `write survives Activity cancellation and new Activity loads before saving newer text`() = runTest {
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val cache = FakeCache()
        val firstWriteEntered = CompletableDeferred<Unit>()
        val finishFirstWrite = CompletableDeferred<Unit>()
        cache.beforeSave = { text ->
            if (text == "old text") {
                firstWriteEntered.complete(Unit)
                finishFirstWrite.await()
            }
        }
        val repository = repository(appScope, cache)
        val session = repository.captureSession(SCOPE)!!

        val oldActivity = launch { repository.saveText(session, PEER, "old text") }
        runCurrent()
        firstWriteEntered.await()
        oldActivity.cancel()
        oldActivity.join()

        var loadedAfterRecreation: String? = null
        val newActivity = launch {
            loadedAfterRecreation = repository.load(session, PEER)?.text
            repository.saveText(session, PEER, "new text")
        }
        runCurrent()
        assertFalse(newActivity.isCompleted)

        finishFirstWrite.complete(Unit)
        advanceUntilIdle()
        newActivity.join()

        assertEquals("old text", loadedAfterRecreation)
        assertEquals(listOf("old text", "new text"), cache.savedTexts)
        assertEquals("new text", cache.value?.text)
        appScope.cancel()
    }

    @Test
    fun `late ACK for an earlier operation leaves a newer draft intact`() = runTest {
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val cache = FakeCache()
        val repository = repository(appScope, cache)
        val session = repository.captureSession(SCOPE)!!

        val sent = repository.prepareSend(session, PEER, "sent text")!!
        val newer = repository.saveText(session, PEER, "new text")!!

        assertNotEquals(sent.clientOperationId, newer.clientOperationId)
        assertFalse(repository.markAccepted(session, PEER, sent.clientOperationId, "chat-id"))
        assertFalse(repository.clearAcceptedOperation(session, PEER, sent.clientOperationId))
        assertEquals("new text", repository.load(session, PEER)?.text)
        appScope.cancel()
    }

    @Test
    fun `text edited while ACK delete waits remains the next first message draft`() = runTest {
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val cache = FakeCache()
        val repository = repository(appScope, cache)
        val session = repository.captureSession(SCOPE)!!
        val sent = repository.prepareSend(session, PEER, "sent text")!!
        assertTrue(repository.markAccepted(session, PEER, sent.clientOperationId, "chat-id"))

        val deleteEntered = CompletableDeferred<Unit>()
        val finishDelete = CompletableDeferred<Unit>()
        cache.beforeDelete = {
            deleteEntered.complete(Unit)
            finishDelete.await()
        }
        var editVersion = 0L
        val versionBeforeDelete = editVersion
        var deleted = false
        val deleting = launch {
            deleted = repository.clearAcceptedOperation(session, PEER, sent.clientOperationId)
        }
        runCurrent()
        deleteEntered.await()

        editVersion++
        val savingNewText = launch { repository.saveText(session, PEER, "new text") }
        runCurrent()
        assertFalse(savingNewText.isCompleted)

        finishDelete.complete(Unit)
        advanceUntilIdle()
        deleting.join()
        savingNewText.join()
        assertTrue(deleted)

        val latest = repository.load(session, PEER)!!
        assertEquals("new text", latest.text)
        assertNotEquals(sent.clientOperationId, latest.clientOperationId)
        assertTrue(hasFirstMessageEditDuringAckClear(versionBeforeDelete, editVersion))
        appScope.cancel()
    }

    @Test
    fun `logout invalidates queued writes but a new device session can save`() = runTest {
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val cache = FakeCache()
        val firstWriteEntered = CompletableDeferred<Unit>()
        val finishFirstWrite = CompletableDeferred<Unit>()
        cache.beforeSave = { text ->
            if (text == "in flight") {
                firstWriteEntered.complete(Unit)
                finishFirstWrite.await()
            }
        }
        var currentSession = FederatedFirstMessageSession(SCOPE, "device-before-logout")
        val repository = FederatedFirstMessageDraftRepository(appScope, { currentSession }, cache)
        val oldSession = repository.captureSession(SCOPE)!!

        val inFlight = launch { repository.saveText(oldSession, PEER, "in flight") }
        runCurrent()
        firstWriteEntered.await()
        var staleWrite: FederatedFirstMessage? = null
        val queuedAfterInFlight = launch { staleWrite = repository.saveText(oldSession, PEER, "stale text") }
        runCurrent()
        val invalidation = launch { repository.invalidateScope(SCOPE) }
        runCurrent()
        assertFalse(invalidation.isCompleted)

        finishFirstWrite.complete(Unit)
        advanceUntilIdle()
        inFlight.join()
        queuedAfterInFlight.join()
        invalidation.join()
        assertNull(staleWrite)
        assertEquals(listOf("in flight"), cache.savedTexts)

        currentSession = FederatedFirstMessageSession(SCOPE, "device-after-login")
        val newSession = repository.captureSession(SCOPE)!!
        assertFalse(repository.isCurrent(oldSession))
        assertNull(repository.load(oldSession, PEER))
        assertNotNull(repository.saveText(newSession, PEER, "current text"))
        assertEquals("current text", cache.value?.text)
        appScope.cancel()
    }

    private fun repository(appScope: CoroutineScope, cache: FakeCache) =
        FederatedFirstMessageDraftRepository(appScope, { SESSION }, cache)

    private class FakeCache : FederatedFirstMessageCache {
        var value: FederatedFirstMessage? = null
        var beforeSave: suspend (String) -> Unit = {}
        var beforeDelete: suspend () -> Unit = {}
        val savedTexts = mutableListOf<String>()
        private var nextId = 0

        override suspend fun federatedFirstMessage(scope: CacheScope, targetUuid: String): FederatedFirstMessage? = value

        override suspend fun saveFederatedFirstMessageText(
            scope: CacheScope,
            targetUuid: String,
            text: String,
        ): FederatedFirstMessage {
            beforeSave(text)
            val old = value
            val sameOperation = old != null && !(old.text != text && old.attempted)
            val saved = FederatedFirstMessage(
                targetUuid = targetUuid,
                text = text,
                clientOperationId = if (sameOperation) old!!.clientOperationId else "op-${++nextId}",
                attempted = sameOperation && old?.attempted == true,
                accepted = sameOperation && old?.accepted == true,
                rejected = sameOperation && old?.rejected == true,
                chatId = if (sameOperation) old?.chatId.orEmpty() else "",
                revision = (old?.revision ?: 0L) + 1L,
            )
            value = saved
            savedTexts += text
            return saved
        }

        override suspend fun beginFederatedFirstMessageSend(scope: CacheScope, targetUuid: String): FederatedFirstMessage? {
            val current = value ?: return null
            if (current.text.isBlank() || current.accepted) return current
            return current.copy(attempted = true).also { value = it }
        }

        override suspend fun markFederatedFirstMessageAccepted(
            scope: CacheScope,
            targetUuid: String,
            operationId: String,
            chatId: String,
        ): Boolean {
            val current = value?.takeIf { it.clientOperationId == operationId } ?: return false
            value = current.copy(accepted = true, chatId = chatId)
            return true
        }

        override suspend fun markFederatedFirstMessageRejected(
            scope: CacheScope,
            targetUuid: String,
            operationId: String,
        ): Boolean {
            val current = value?.takeIf { it.clientOperationId == operationId } ?: return false
            value = current.copy(rejected = true)
            return true
        }

        override suspend fun deleteFederatedFirstMessage(
            scope: CacheScope,
            targetUuid: String,
            operationId: String,
        ): Boolean {
            beforeDelete()
            if (value?.clientOperationId != operationId) return false
            value = null
            return true
        }
    }

    companion object {
        private val SCOPE = CacheScope("https://node.test|7")
        private val SESSION = FederatedFirstMessageSession(SCOPE, "device-1")
        private const val PEER = "00000000-0000-0000-0000-000000000123"
    }
}
