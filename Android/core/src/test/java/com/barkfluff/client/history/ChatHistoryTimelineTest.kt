package com.barkfluff.client.history

import barkfluff.shared.Shared
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatHistoryTimelineTest {

    private fun text(sequence: Long, body: String): Shared.Message =
        Shared.Message.newBuilder()
            .setId(1_000L + sequence)
            .setServerSequence(sequence)
            .setContent(Shared.MessageContent.newBuilder().setText(body))
            .build()

    private fun chunk(id: Long, highWater: Long, body: String): HistoryChunk {
        val bounds = historyChunkBounds(id, highWater)
        return HistoryChunk(
            chunkId = id,
            firstSequence = bounds.first,
            lastSequence = bounds.last,
            hash = "h$id-$body",
            messages = bounds.map { text(it, "$body-$it") },
        )
    }

    /** Сохраняет высоту и все чанки, как успешная страница sync. */
    private suspend fun seed(store: InMemoryHistoryStore, highWater: Long, chunkIds: List<Long>) {
        store.commit(
            regular,
            HistoryPageCommit(
                formedChunks = chunkIds.filter { it > 0L }.map { chunk(it, highWater, "v") },
                tail = chunkIds.firstOrNull { it == 0L }?.let { chunk(0, highWater, "v") },
                dropTail = false,
                anchor = HistoryAnchor("scope", lastFormedChunkId(highWater), "h", 1, highWater),
            ),
        )
    }

    /**
     * Порт синхронизации, близкий к серверу: [serverChunks] — текущее содержимое чанков. Если чанк
     * на сервере изменился относительно кеша, он пишется целиком (REPLACED, как engine.validate); если
     * совпадает с кешем — UNCHANGED; если чанка нет ни в кеше, ни на сервере — NOT_FORMED.
     */
    private class FakeSyncPort(
        private val store: InMemoryHistoryStore,
        private val serverChunks: Map<Long, HistoryChunk> = emptyMap(),
        private val awaitResult: Result<Unit> = Result.success(Unit),
    ) : HistorySyncPort {
        val awaits = mutableListOf<HistoryChatKey>()
        val validated = mutableListOf<Long>()

        override suspend fun await(chat: HistoryChatKey): Result<Unit> {
            awaits += chat
            return awaitResult
        }

        override suspend fun validateChunk(chat: HistoryChatKey, chunkId: Long): HistoryValidationOutcome {
            validated += chunkId
            val server = serverChunks[chunkId]
            if (server != null) {
                store.commit(chat, HistoryPageCommit(listOf(server), tail = null, dropTail = false, anchor = null))
                return HistoryValidationOutcome.REPLACED
            }
            return if (store.chunkHash(chat, chunkId) != null) HistoryValidationOutcome.UNCHANGED
            else HistoryValidationOutcome.NOT_FORMED
        }
    }

    private class FakeLookup(private val messages: List<Shared.Message>) : HistoryTargetLookup<Shared.Message> {
        var calls = 0
        override suspend fun around(messageId: Long): Result<List<Shared.Message>> {
            calls++
            return Result.success(messages)
        }
    }

    private fun timeline(
        store: InMemoryHistoryStore,
        sync: HistorySyncPort,
        lookup: HistoryTargetLookup<Shared.Message> = FakeLookup(emptyList()),
    ) = ChatHistoryTimeline(regular, store, sync, lookup, RegularHistorySlots)

    @Test
    fun cachedWindowOpensWithoutAnySyncRequest() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 70, chunkIds = listOf(1, 0))
        val sync = FakeSyncPort(store)

        val snapshot = timeline(store, sync).cached()!!

        assertEquals((1L..70L).toList(), snapshot.messages.map { it.serverSequence })
        assertFalse(snapshot.hasOlder)
        assertFalse(snapshot.hasNewer)
        assertTrue("открытие из кеша не обращается к координатору", sync.awaits.isEmpty())
        assertTrue(sync.validated.isEmpty())
    }

    @Test
    fun emptyCacheDoesNotProduceWindow() = runBlocking {
        val store = InMemoryHistoryStore()

        assertNull(timeline(store, FakeSyncPort(store)).cached())
    }

    @Test
    fun changedVisibleChunkIsReplacedWholeByServerContent() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 70, chunkIds = listOf(1, 0))
        val sync = FakeSyncPort(store, serverChunks = mapOf(1L to chunk(1, 70, "new")))

        val snapshot = timeline(store, sync).openLatest().getOrThrow()

        assertEquals(listOf(1L), sync.validated)
        assertEquals("new-1", snapshot.messages.first().content.text)
        assertEquals("new-50", snapshot.messages[49].content.text)
    }

    @Test
    fun unchangedVisibleChunkKeepsCachedContent() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 70, chunkIds = listOf(1, 0))
        val sync = FakeSyncPort(store)

        val snapshot = timeline(store, sync).openLatest().getOrThrow()

        assertEquals(listOf(1L), sync.validated)
        assertEquals("v-1", snapshot.messages.first().content.text)
    }

    @Test
    fun loadingOlderChunksTrimsNewestSideAndKeepsNewerFlag() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 400, chunkIds = (1L..7L).toList() + 0L)
        val timeline = timeline(store, FakeSyncPort(store))
        timeline.openLatest().getOrThrow()

        var snapshot: HistoryWindowSnapshot<Shared.Message>? = null
        repeat(4) { snapshot = timeline.loadOlder().getOrThrow() }

        val loaded = snapshot!!
        assertEquals(151L, loaded.window.firstSequence)
        assertTrue("окно не больше 200 сообщений", loaded.messages.size <= HISTORY_WINDOW_MAX_SLOTS)
        assertTrue("после обрезки хвоста появилось «новее есть»", loaded.hasNewer)
        assertTrue(loaded.hasOlder)
    }

    @Test
    fun loadingNewerAfterHeadTrimResetsNoOlderFlag() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 400, chunkIds = (1L..7L).toList() + 0L)
        val timeline = timeline(store, FakeSyncPort(store))

        // Цель в первом чанке: окно начинается с 1, признака «старше есть» нет.
        val start = timeline.jumpTo(1_000L + 25L).getOrThrow()
        assertEquals(1L, start.window.firstSequence)
        assertFalse(start.hasOlder)

        // Прокрутка вниз: третий чанк переполняет окно, начало отрезается целым чанком.
        var snapshot = start
        repeat(3) { snapshot = timeline.loadNewer().getOrThrow() }

        assertEquals(51L, snapshot.window.firstSequence)
        assertTrue("после обрезки начала старые сообщения снова догружаются", snapshot.hasOlder)
        assertTrue(snapshot.messages.size <= HISTORY_WINDOW_MAX_SLOTS)
    }

    @Test
    fun jumpToMissingPositionUsesLimitedLookupOnlyForSequence() = runBlocking {
        val store = InMemoryHistoryStore()
        // Сообщение 275 лежит в чанке 6, которого в кеше нет.
        seed(store, highWater = 400, chunkIds = listOf(1, 2, 3, 4, 5, 7, 0))
        val lookup = FakeLookup(listOf(text(275, "target")))
        // Соседние чанки 5 и 7 в кеше есть и не изменились; чанк 6 сервер присылает целиком.
        val sync = FakeSyncPort(store, serverChunks = mapOf(6L to chunk(6, 400, "v")))

        val snapshot = timeline(store, sync, lookup).jumpTo(1_000L + 275L).getOrThrow()

        assertEquals(1, lookup.calls)
        assertTrue("валидируется чанк цели", 6L in sync.validated)
        assertTrue(snapshot.messages.any { it.serverSequence == 275L })
    }

    @Test
    fun jumpToTargetAbsentFromLookupFailsAsMissing() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 70, chunkIds = listOf(1, 0))

        val result = timeline(store, FakeSyncPort(store), FakeLookup(emptyList())).jumpTo(999_999L)

        val error = result.exceptionOrNull()
        assertTrue("ожидалась отмена как отсутствующая цель, получено $error", error is HistoryTargetMissingException)
    }

    @Test
    fun unsupportedServerPropagatesFromOpen() = runBlocking {
        val store = InMemoryHistoryStore()
        val unsupported = MessageHistoryUnsupportedException("UNIMPLEMENTED")
        val sync = FakeSyncPort(store, awaitResult = Result.failure(unsupported))

        val result = timeline(store, sync).openLatest()

        assertEquals(unsupported, result.exceptionOrNull())
    }

    @Test
    fun offlineJumpToCachedMessageDoesNotWaitForSync() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 70, chunkIds = listOf(1, 0))
        val sync = FakeSyncPort(store)

        val snapshot = timeline(store, sync).jumpTo(1_000L + 10L, requireSync = false).getOrThrow()

        assertTrue("офлайн-переход не ждёт синхронизацию", sync.awaits.isEmpty())
        assertTrue(snapshot.messages.any { it.serverSequence == 10L })
    }

    @Test
    fun resyncWaitsForSyncAndFailsWhenSyncFails() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 70, chunkIds = listOf(1, 0))
        val failure = IllegalStateException("sync stopped")
        val sync = FakeSyncPort(store, awaitResult = Result.failure(failure))

        val result = timeline(store, sync).resync()

        assertEquals(listOf(regular), sync.awaits)
        assertEquals(failure, result.exceptionOrNull())
    }

    @Test
    fun notFormedValidationDoesNotSilentlyShowWindow() = runBlocking {
        val store = InMemoryHistoryStore()
        seed(store, highWater = 70, chunkIds = listOf(0))
        // Чанк 1 отсутствует в кеше и сервер отвечает NOT_FORMED.
        val sync = FakeSyncPort(store)

        val result = timeline(store, sync).openLatest()

        assertTrue("окно с несформированным чанком не открывается", result.isFailure)
        assertNull(timeline(store, sync).cached()?.takeIf { it.messages.isNotEmpty() })
    }
}
