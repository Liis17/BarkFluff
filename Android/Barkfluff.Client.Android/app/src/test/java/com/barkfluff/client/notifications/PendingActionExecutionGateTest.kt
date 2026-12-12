package com.barkfluff.client.notifications

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PendingActionExecutionGateTest {
    @Test
    fun `two consumers cannot durably enqueue one pending action twice`() = runBlocking {
        val gate = PendingActionExecutionGate()
        val enqueues = AtomicInteger()
        val firstEnteredEnqueue = CompletableDeferred<Unit>()
        val releaseFirstEnqueue = CompletableDeferred<Unit>()

        val first = async(Dispatchers.Default) {
            gate.execute(PENDING_ID) {
                enqueues.incrementAndGet()
                firstEnteredEnqueue.complete(Unit)
                releaseFirstEnqueue.await()
                true
            }
        }
        withTimeout(2_000) { firstEnteredEnqueue.await() }

        val second = async(Dispatchers.Default) {
            gate.execute(PENDING_ID) {
                enqueues.incrementAndGet()
                true
            }
        }
        assertNull(second.await())
        releaseFirstEnqueue.complete(Unit)

        assertTrue(first.await() == true)
        assertEquals(1, enqueues.get())
    }

    @Test
    fun `failed and cancelled executions release pending action for retry`() = runBlocking {
        val gate = PendingActionExecutionGate()
        runCatching { gate.execute(PENDING_ID) { error("enqueue failed") } }
        assertTrue(gate.execute(PENDING_ID) { true } == true)

        val entered = CompletableDeferred<Unit>()
        val active = launch(Dispatchers.Default) {
            gate.execute(PENDING_ID) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(2_000) { entered.await() }
        active.cancelAndJoin()
        assertTrue(gate.execute(PENDING_ID) { true } == true)
    }

    private companion object {
        const val PENDING_ID = "pending-action-id"
    }
}
