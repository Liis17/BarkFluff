package com.barkfluff.client.drafts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ProtectedChatDraftKey
import com.barkfluff.client.cache.ProtectedChatDraftKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtectedChatDraftWriteQueueTest {

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun queuedWriteOutlivesActivityAndReadWaitsForLatestDeletion() = runTest {
        val firstWriteStarted = CompletableDeferred<Unit>()
        val firstWriteGate = CompletableDeferred<Unit>()
        val written = mutableListOf<String>()
        val queue = LatestWriteQueue<String, String>(backgroundScope) { _, value ->
            if (value == "before-close") {
                firstWriteStarted.complete(Unit)
                firstWriteGate.await()
            }
            written += value
        }

        val activityJob = kotlinx.coroutines.Job()
        val activityScope = kotlinx.coroutines.CoroutineScope(activityJob)
        val enqueued = CompletableDeferred<Unit>()
        val activitySave = activityScope.launch {
            queue.enqueue("draft", "before-close")
            enqueued.complete(Unit)
        }
        enqueued.await()
        firstWriteStarted.await()
        activityJob.cancelAndJoin()

        queue.enqueue("draft", "obsolete-text")
        queue.enqueue("draft", "")
        val read = async { queue.await("draft"); written.toList() }
        runCurrent()
        assertFalse(read.isCompleted)

        firstWriteGate.complete(Unit)
        assertEquals(listOf("before-close", ""), read.await())
        activitySave.join()
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun sendSnapshotFlushAndAckAreBarriersAroundAnInFlightRpc() = runTest {
        val writing = mutableListOf<String>()
        val originalSaveStarted = CompletableDeferred<Unit>()
        val originalSaveGate = CompletableDeferred<Unit>()
        val rpcStarted = CompletableDeferred<Unit>()
        val rpcGate = CompletableDeferred<Unit>()
        val queue = LatestWriteQueue<String, String>(
            backgroundScope,
            writer = { _, value ->
                if (value == "original-save") {
                    originalSaveStarted.complete(Unit)
                    originalSaveGate.await()
                }
                writing += value
            },
            isBarrier = { it == "send-snapshot" || it == "ACK-clear" },
        )

        queue.enqueue("draft", "original-save")
        queue.enqueue("draft", "send-snapshot")
        val rpc = async {
            queue.await("draft")
            rpcStarted.complete(Unit)
            rpcGate.await()
            queue.enqueue("draft", "ACK-clear")
            queue.await("draft")
        }
        originalSaveStarted.await()
        assertFalse(rpcStarted.isCompleted)
        originalSaveGate.complete(Unit)
        rpcStarted.await()
        assertEquals(listOf("original-save", "send-snapshot"), writing)

        queue.enqueue("draft", "newer-generation")
        rpcGate.complete(Unit)
        rpc.await()
        assertEquals(listOf("original-save", "send-snapshot", "newer-generation", "ACK-clear"), writing)
    }

    @Test
    fun reopeningWaitsForMatchingInFlightGenerationBeforeReading() = runTest {
        val registry = ProtectedChatDraftSendRegistry()
        val key = ProtectedChatDraftKey(CacheScope("scope"), "device", "chat", ProtectedChatDraftKind.SECRET)
        val send = ProtectedChatDraftSendIdentity(key, "binding", 4, 7, 11)
        val newer = send.copy(generation = 12)
        assertTrue(registry.tryBegin(send))
        assertFalse(registry.tryBegin(send))
        assertTrue(registry.tryBegin(newer))

        val reopened = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            registry.await(key)
            "read"
        }
        assertFalse(reopened.isCompleted)
        registry.complete(send)
        assertFalse(reopened.isCompleted)
        registry.complete(newer)
        assertEquals("read", reopened.await())
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun failedRpcReleasesReopenWithoutChangingTheDurableSourceGeneration() = runTest {
        val registry = ProtectedChatDraftSendRegistry()
        val key = ProtectedChatDraftKey(CacheScope("scope"), "device", "chat", ProtectedChatDraftKind.PRIVATE)
        val identity = ProtectedChatDraftSendIdentity(key, "private-binding", 5, 8, 17)
        val rows = mutableMapOf<ProtectedChatDraftKey, Pair<Long, String>>()
        val queue = LatestWriteQueue<ProtectedChatDraftKey, Pair<Long, String>>(backgroundScope) { draftKey, row ->
            rows[draftKey] = row
        }

        queue.enqueue(key, 17L to "source text")
        queue.await(key)
        assertTrue(registry.tryBegin(identity))
        val reopened = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            registry.await(key)
            queue.await(key)
            rows[key]
        }
        assertFalse(reopened.isCompleted)

        // This is the same in-flight release used by completeSendWithoutAck after an RPC error.
        registry.complete(identity)

        assertEquals(17L to "source text", reopened.await())
    }
}
