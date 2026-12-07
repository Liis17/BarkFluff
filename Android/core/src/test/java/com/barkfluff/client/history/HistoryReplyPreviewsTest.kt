package com.barkfluff.client.history

import barkfluff.shared.Shared
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class HistoryReplyPreviewsTest {

    private fun original(id: Long, body: String, deleted: Boolean = false): Shared.Message =
        Shared.Message.newBuilder()
            .setId(id)
            .setSenderId(42)
            .setServerSequence(id)
            .setIsDeleted(deleted)
            .setContent(Shared.MessageContent.newBuilder().setText(body))
            .build()

    private fun storeWith(vararg messages: Shared.Message): InMemoryHistoryStore {
        val store = InMemoryHistoryStore()
        val chunk = HistoryChunk(
            chunkId = 1,
            firstSequence = 1,
            lastSequence = messages.size.toLong(),
            hash = "h",
            messages = messages.toList(),
        )
        kotlinx.coroutines.runBlocking {
            store.commit(regular, HistoryPageCommit(listOf(chunk), tail = null, dropTail = false, anchor = null))
        }
        return store
    }

    private class CountingLookup(private val answer: suspend (Long) -> Result<List<Shared.Message>>) : HistoryTargetLookup<Shared.Message> {
        val calls = AtomicInteger()
        override suspend fun around(messageId: Long): Result<List<Shared.Message>> {
            calls.incrementAndGet()
            return answer(messageId)
        }
    }

    @Test
    fun cachedOriginalIsPreviewedWithoutLookupAndTruncated() = runBlocking {
        val long = "x".repeat(250)
        val store = storeWith(original(3, long))
        val lookup = CountingLookup { Result.success(emptyList()) }

        val preview = HistoryReplyPreviews(regular, store, lookup).resolve(3)!!

        assertEquals(3L, preview.messageId)
        assertEquals("x".repeat(200), preview.textPreview)
        assertFalse(preview.isDeleted)
        assertEquals(0, lookup.calls.get())
    }

    @Test
    fun deletedCachedOriginalDoesNotExposeOldText() = runBlocking {
        val store = storeWith(original(4, "secret", deleted = true))

        val preview = HistoryReplyPreviews(regular, store, CountingLookup { Result.success(emptyList()) }).resolve(4)!!

        assertTrue(preview.isDeleted)
        assertEquals("", preview.textPreview)
    }

    @Test
    fun cachedPreviewIsDroppedWhenChatRevisionMovesPastOriginalDeletion() = runBlocking {
        val store = InMemoryHistoryStore()
        suspend fun commitChunk(message: Shared.Message, revision: Long) = store.commit(
            regular,
            HistoryPageCommit(
                formedChunks = listOf(HistoryChunk(1, 1, 1, "h$revision", messages = listOf(message))),
                tail = null,
                dropTail = false,
                anchor = HistoryAnchor("S", lastChunkId = 1, lastChunkHash = "h$revision", observedRevision = revision, highWater = 1),
            ),
        )
        commitChunk(original(5, "old"), revision = 3)
        val previews = HistoryReplyPreviews(regular, store, CountingLookup { Result.success(emptyList()) })
        assertEquals("old", previews.resolve(5)!!.textPreview)

        // Оригинал удалён: коммит поднял ревизию чата. Старый текст превью не должен пережить этот коммит.
        commitChunk(original(5, "old", deleted = true), revision = 4)

        val preview = previews.resolve(5)!!
        assertTrue(preview.isDeleted)
        assertEquals("", preview.textPreview)
    }

    @Test
    fun missingOriginalIsLookedUpOnceForConcurrentRequests() = runBlocking {
        val store = InMemoryHistoryStore()
        val gate = CompletableDeferred<Unit>()
        val lookup = CountingLookup { id ->
            gate.await()
            Result.success(listOf(original(id, "remote")))
        }
        val previews = HistoryReplyPreviews(regular, store, lookup)

        val first = async { previews.resolve(9) }
        val second = async { previews.resolve(9) }
        gate.complete(Unit)

        assertEquals("remote", first.await()!!.textPreview)
        assertEquals("remote", second.await()!!.textPreview)
        assertEquals(1, lookup.calls.get())
    }

    @Test
    fun lookupWithoutOriginalMarksReplyUnavailable() = runBlocking {
        val preview = HistoryReplyPreviews(regular, InMemoryHistoryStore(), CountingLookup { Result.success(emptyList()) })
            .resolve(11)!!

        assertTrue(preview.isDeleted)
        assertEquals("", preview.textPreview)
    }

    @Test
    fun transientLookupFailureIsNotCachedAsDeletion() = runBlocking {
        val failures = AtomicInteger(1)
        val lookup = CountingLookup {
            if (failures.getAndDecrement() > 0) Result.failure(IllegalStateException("network"))
            else Result.success(listOf(original(12, "later")))
        }
        val previews = HistoryReplyPreviews(regular, InMemoryHistoryStore(), lookup)

        assertNull(previews.resolve(12))
        assertEquals("later", previews.resolve(12)!!.textPreview)
        assertEquals(2, lookup.calls.get())
    }
}
