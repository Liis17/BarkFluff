package com.barkfluff.client.history

import barkfluff.shared.Shared
import com.google.protobuf.ByteString
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Приватная история: окно из чанков поверх тех же кеша и координатора, что и обычный чат. */
class PrivateChunkHistoryTest {

    private fun secret(sequence: Long): Shared.EncryptedMessage =
        Shared.EncryptedMessage.newBuilder()
            .setId(2_000L + sequence)
            .setServerSequence(sequence)
            .setChatId(privateChat.chatId)
            .setCiphertext(ByteString.copyFromUtf8("cipher-$sequence"))
            .setNonce(ByteString.copyFromUtf8("nonce-$sequence"))
            .build()

    private fun chunk(id: Long, highWater: Long): HistoryChunk {
        val bounds = historyChunkBounds(id, highWater)
        return HistoryChunk(
            chunkId = id,
            firstSequence = bounds.first,
            lastSequence = bounds.last,
            hash = "p$id",
            privateMessages = bounds.map { secret(it) },
        )
    }

    private suspend fun seedPrivate(store: InMemoryHistoryStore, highWater: Long, chunkIds: List<Long>) {
        store.commit(
            privateChat,
            HistoryPageCommit(
                formedChunks = chunkIds.filter { it > 0L }.map { chunk(it, highWater) },
                tail = chunkIds.firstOrNull { it == 0L }?.let { chunk(0, highWater) },
                dropTail = false,
                anchor = HistoryAnchor("scope", lastFormedChunkId(highWater), "h", 1, highWater),
            ),
        )
    }

    /** Порт без сети: sync недоступен; ревалидация считается пройденной по кешу и только подсчитывается. */
    private class OfflineSyncPort : HistorySyncPort {
        var awaits = 0
        var validations = 0
        override suspend fun await(chat: HistoryChatKey): Result<Unit> {
            awaits++
            return Result.failure(IllegalStateException("offline"))
        }

        override suspend fun validateChunk(chat: HistoryChatKey, chunkId: Long): HistoryValidationOutcome {
            validations++
            return HistoryValidationOutcome.UNCHANGED
        }
    }

    private class NoLookup : HistoryTargetLookup<Shared.EncryptedMessage> {
        var calls = 0
        override suspend fun around(messageId: Long): Result<List<Shared.EncryptedMessage>> {
            calls++
            return Result.success(emptyList())
        }
    }

    @Test
    fun privateWindowOpensFromCacheWithoutAnyNetworkCall() = runBlocking {
        val store = InMemoryHistoryStore()
        seedPrivate(store, highWater = 70, chunkIds = listOf(1, 0))
        val sync = OfflineSyncPort()
        val timeline = ChatHistoryTimeline(privateChat, store, sync, NoLookup(), PrivateHistorySlots)

        val snapshot = timeline.cached()!!

        assertEquals((1L..70L).toList(), snapshot.messages.map { it.serverSequence })
        assertEquals(0, sync.awaits)
        assertEquals(0, sync.validations)
    }

    @Test
    fun privateTargetInCacheIsFoundWithoutLookup() = runBlocking {
        val store = InMemoryHistoryStore()
        seedPrivate(store, highWater = 400, chunkIds = (1L..7L).toList() + 0L)
        val lookup = NoLookup()
        val timeline = ChatHistoryTimeline(privateChat, store, OfflineSyncPort(), lookup, PrivateHistorySlots)

        val snapshot = timeline.jumpTo(2_000L + 275L, requireSync = false).getOrThrow()

        assertTrue(snapshot.messages.any { it.id == 2_275L })
        assertEquals("кеш сообщения не запрашивает legacy-поиск", 0, lookup.calls)
    }

    @Test
    fun unsupportedFromSyncIsReturnedUnchangedSoCallerCanFallBack() = runBlocking {
        val store = InMemoryHistoryStore()
        val unsupported = MessageHistoryUnsupportedException("no chunk API")
        val sync = object : HistorySyncPort {
            override suspend fun await(chat: HistoryChatKey): Result<Unit> = Result.failure(unsupported)
            override suspend fun validateChunk(chat: HistoryChatKey, chunkId: Long) = HistoryValidationOutcome.UNCHANGED
        }

        val failure = ChatHistoryTimeline(privateChat, store, sync, NoLookup(), PrivateHistorySlots)
            .openLatest().exceptionOrNull()

        assertTrue("Unsupported должен дойти до вызывающего без подмены", failure === unsupported)
    }

    @Test
    fun decryptionFailureOfOneSlotDoesNotBreakTheWindow() {
        val slots = (1L..5L).map { secret(it) }

        val views = decryptPrivateSlots(slots) { slot ->
            if (slot.serverSequence == 3L) throw IllegalStateException("bad tag")
            "text-${slot.serverSequence}"
        }

        assertEquals(slots, views.map { it.message })
        assertEquals(listOf("text-1", "text-2", null, "text-4", "text-5"), views.map { it.plaintext })
    }

    @Test
    fun syncedPrivateChunkKeepsOnlyCiphertextInStore() = runBlocking {
        val store = InMemoryHistoryStore()
        val remote = ScriptedRemote { _, _, _ ->
            listOf(
                snapshot("S", 5, 70, 1, chunk = privatePart(1, 1, 50, "p1", (1L..50L).map { secret(it) }), chat = privateChat),
                snapshot("S", 5, 70, 1, chunk = privatePart(0, 51, 70, "pt", (51L..70L).map { secret(it) }), complete = true, chat = privateChat),
                allCompleteFrame(),
            )
        }

        MessageHistorySyncEngine(store, remote).sync(listOf(privateChat))

        val stored = store.chunks(privateChat, listOf(1L)).single()
        assertTrue("в кеш истории попадают только сообщения шифротекста", stored.messages.isEmpty())
        assertEquals(50, stored.privateMessages.size)
        assertEquals(ByteString.copyFromUtf8("cipher-1"), stored.privateMessages.first().ciphertext)
        assertEquals(ByteString.copyFromUtf8("nonce-1"), stored.privateMessages.first().nonce)
        assertNull(store.findMessage(privateChat, 2_001L))
    }

    private fun privatePart(
        chunkId: Long,
        first: Long,
        last: Long,
        hash: String,
        messages: List<Shared.EncryptedMessage>,
    ): barkfluff.messages.MessagesApiOuterClass.MessageHistoryChunkPart =
        barkfluff.messages.MessagesApiOuterClass.MessageHistoryChunkPart.newBuilder()
            .setChunkId(chunkId)
            .setFirstSequence(first)
            .setLastSequence(last)
            .setHash(hash)
            .addAllPrivateMessages(messages)
            .setPartIndex(0)
            .setLastPart(true)
            .build()
}
