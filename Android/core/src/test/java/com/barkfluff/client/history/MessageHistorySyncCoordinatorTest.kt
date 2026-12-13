package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryFrame
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.shared.Shared
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class MessageHistorySyncCoordinatorTest {

    private val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val awaitTimeoutMs = 10_000L

    @After
    fun tearDown() {
        testScope.cancel()
    }

    private fun chat(id: Int) = HistoryChatKey("chat-$id", Shared.ChatType.CHAT_TYPE_REGULAR)

    private fun catalogOf(count: Int): List<HistoryChatKey> = (1..count).map { chat(it) }

    /** Сервер с одним хвостом из 10 сообщений на каждый запрошенный чат. */
    private fun tailPerChat(cursors: List<HistoryCursorRequest>): List<MessageHistoryFrame> {
        val frames = mutableListOf<MessageHistoryFrame>()
        cursors.forEach { cursor ->
            frames += snapshot(
                scope = "scope-${cursor.chat.chatId}",
                revision = 1,
                highWater = 10,
                lastFormed = 0,
                chunk = part(0, 1, 10, "t-${cursor.chat.chatId}", msgRange(1, 10)),
                complete = true,
                chat = cursor.chat,
            )
        }
        frames += allCompleteFrame()
        return frames
    }

    private fun coordinator(
        store: InMemoryHistoryStore,
        remote: ScriptedRemote,
        catalog: List<HistoryChatKey>,
        followWindowMs: Long = 60_000L,
    ) = MessageHistorySyncCoordinator(
        engine = MessageHistorySyncEngine(store, remote),
        store = store,
        catalog = { catalog },
        scope = testScope,
        random = { 0.0 },
        catalogRefreshMs = 60_000L,
        followWindowMs = followWindowMs,
        followReopenMs = 10L,
    )

    @Test
    fun startupSyncsCatalogInBatchesOfAtMostOneHundredChats() = runBlocking {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(230)
        val remote = ScriptedRemote { _, cursors, follow ->
            if (follow) emptyList() else tailPerChat(cursors)
        }
        val coordinator = coordinator(store, remote, catalog)

        coordinator.start()
        try {
            withTimeout(awaitTimeoutMs) { catalog.forEach { assertEquals(Result.success(Unit), coordinator.await(it)) } }
        } finally {
            coordinator.stop()
        }

        assertEquals(230, store.anchors.size)
        val batchSizes = remote.syncCalls.take(3).map { it.size }
        assertEquals(listOf(100, 100, 30), batchSizes)
        // Каждый чат отправляет курсор (первичный запуск — без кеша).
        assertTrue(remote.syncCalls.first().all { !it.hasCache })
    }

    @Test
    fun unknownChatIsRejectedWhileKnownChatsStillSync() = runBlocking {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(2)
        val remote = ScriptedRemote { _, cursors, follow -> if (follow) emptyList() else tailPerChat(cursors) }
        val coordinator = coordinator(store, remote, catalog)

        coordinator.start()
        try {
            withTimeout(awaitTimeoutMs) { assertEquals(Result.success(Unit), coordinator.await(chat(1))) }
            val stranger = chat(99)
            val rejected = coordinator.await(stranger)
            assertTrue(rejected.exceptionOrNull() is HistoryChatUnavailableException)

            // Ключ вне каталога не отменяет и не блокирует синхронизацию известных чатов.
            coordinator.invalidate(stranger)
            withTimeout(awaitTimeoutMs) { assertEquals(Result.success(Unit), coordinator.await(chat(2))) }
        } finally {
            coordinator.stop()
        }
    }

    @Test
    fun invalidationOfKnownChatReSyncsFromSavedAnchor() = runBlocking {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(1)
        val remote = ScriptedRemote { _, cursors, follow -> if (follow) emptyList() else tailPerChat(cursors) }
        val coordinator = coordinator(store, remote, catalog)

        coordinator.start()
        try {
            withTimeout(awaitTimeoutMs) { coordinator.await(chat(1)) }
            coordinator.invalidate(chat(1))
            withTimeout(awaitTimeoutMs) {
                // Ожидаем вторую синхронизацию того же чата от сохранённого anchor, а не первичный запуск.
                while (remote.syncCalls.size < 2) kotlinx.coroutines.delay(1)
            }
        } finally {
            coordinator.stop()
        }
        assertTrue(remote.syncCalls[1].single().hasCache)
        assertEquals("scope-chat-1", remote.syncCalls[1].single().serverScopeId)
    }

    @Test
    fun unsupportedServerFailsWaitersAndStopsUntilRestarted() = runBlocking {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(1)
        val remote = ScriptedRemote { _, _, _ -> throw MessageHistoryUnsupportedException("UNIMPLEMENTED") }
        val coordinator = coordinator(store, remote, catalog)

        coordinator.start()
        try {
            val result = withTimeout(awaitTimeoutMs) { coordinator.await(chat(1)) }
            assertTrue(result.exceptionOrNull() is MessageHistoryUnsupportedException)
            // Повторные ожидания отказываются сразу, без нового stream.
            val again = withTimeout(awaitTimeoutMs) { coordinator.await(chat(1)) }
            assertTrue(again.exceptionOrNull() is MessageHistoryUnsupportedException)
        } finally {
            coordinator.stop()
        }
        assertEquals(1, remote.syncCalls.size)
    }

    @Test
    fun onlyOneStreamRunsAtATimeUnderConcurrentInvalidations() = runBlocking {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(120)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val remote = ScriptedRemote { _, cursors, follow ->
            val now = active.incrementAndGet()
            maxActive.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            try {
                if (follow) emptyList() else tailPerChat(cursors)
            } finally {
                active.decrementAndGet()
            }
        }
        val coordinator = coordinator(store, remote, catalog)

        coordinator.start()
        try {
            withTimeout(awaitTimeoutMs) { catalog.forEach { coordinator.await(it) } }
            catalog.take(30).forEach { coordinator.invalidate(it) }
            withTimeout(awaitTimeoutMs) { catalog.take(30).forEach { coordinator.await(it) } }
        } finally {
            coordinator.stop()
        }
        assertEquals(1, maxActive.get())
    }

    @Test
    fun transientFailureBacksOffAndRecovers() = runBlocking {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(1)
        val remote = ScriptedRemote { call, cursors, follow ->
            if (call == 0 && !follow) throw IOException("network down")
            if (follow) emptyList() else tailPerChat(cursors)
        }
        val coordinator = coordinator(store, remote, catalog)

        coordinator.start()
        try {
            val result = withTimeout(awaitTimeoutMs) { coordinator.await(chat(1)) }
            assertEquals(Result.success(Unit), result)
        } finally {
            coordinator.stop()
        }
        assertTrue(remote.syncCalls.size >= 2)
        assertFalse(store.anchors.isEmpty())
    }

    @Test
    fun prioritizedVisibleChatIsInFirstBatch() = runBlocking {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(150)
        val remote = ScriptedRemote { _, cursors, follow -> if (follow) emptyList() else tailPerChat(cursors) }
        val coordinator = coordinator(store, remote, catalog)

        coordinator.prioritize(chat(120))
        coordinator.start()
        try {
            withTimeout(awaitTimeoutMs) { coordinator.await(chat(1)) }
        } finally {
            coordinator.stop()
        }
        assertTrue(remote.syncCalls.first().any { it.chat == chat(120) })
    }

    @Test
    fun stopAndPurgeClearsOnlyThisAccountStore() = runBlocking {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(2)
        val remote = ScriptedRemote { _, cursors, follow -> if (follow) emptyList() else tailPerChat(cursors) }
        val coordinator = coordinator(store, remote, catalog)

        coordinator.start()
        withTimeout(awaitTimeoutMs) { coordinator.await(chat(2)) }
        assertEquals(2, store.anchors.size)

        coordinator.stopAndPurge()

        assertTrue(store.anchors.isEmpty())
        assertTrue(store.chunks.isEmpty())
    }

    /** Кеш чата regular: anchor на ревизии [revision] и сформированный чанк 1. */
    private fun seedRegular(store: InMemoryHistoryStore, revision: Long) {
        store.anchors[regular] = HistoryAnchor("S", lastChunkId = 1, lastChunkHash = "h1", observedRevision = revision, highWater = 70)
        store.chunks[regular] = mutableMapOf(1L to HistoryChunk(1, 1, 50, "h1", messages = msgRange(1, 50)))
    }

    /** Ответ обычного sync при сохранённом anchor 1: UNCHANGED для anchor, затем авторитетный хвост 51..70. */
    private fun tailSync(): List<MessageHistoryFrame> = listOf(
        unchangedFrame(regular, chunkId = 1, first = 1, last = 50, hash = "h1", complete = false),
        snapshot(scope = "S", revision = 5, highWater = 70, lastFormed = 1, chunk = part(0, 51, 70, "t0", msgRange(51, 70)), complete = true),
        allCompleteFrame(),
    )

    private fun virtualCoordinator(
        store: InMemoryHistoryStore,
        remote: MessageHistoryRemote,
        scope: CoroutineScope,
        catalog: List<HistoryChatKey> = listOf(regular),
    ) = MessageHistorySyncCoordinator(
        engine = MessageHistorySyncEngine(store, remote),
        store = store,
        catalog = { catalog },
        scope = scope,
        random = { 0.0 },
        catalogRefreshMs = 60_000L,
        followWindowMs = 180_000L,
        followReopenMs = 10L,
    )

    @Test
    fun persistentChatErrorIsIsolatedWhileOtherChatsKeepSyncing() = runTest {
        val store = InMemoryHistoryStore()
        val catalog = listOf(chat(1), chat(2), chat(3))
        val poisoned = chat(1)
        val remote = FollowRemote(syncFrames = { cursors ->
            if (cursors.any { it.chat == poisoned }) throw StatusException(Status.DATA_LOSS)
            tailPerChat(cursors)
        })
        val coordinator = virtualCoordinator(store, remote, backgroundScope, catalog)

        coordinator.start()
        try {
            // Общий предел: без изоляции пакет с испорченным чатом повторяется бесконечно и ожидания не завершаются.
            val results = withTimeout(60_000L) { catalog.map { async { coordinator.await(it) } }.awaitAll() }
            assertEquals(Result.success(Unit), results[1])
            assertEquals(Result.success(Unit), results[2])
            assertTrue(results[0].exceptionOrNull() is StatusException)
        } finally {
            coordinator.stop()
        }
    }

    @Test
    fun failedCatalogRefreshNeverPurgesCachedHistory() = runTest {
        val store = InMemoryHistoryStore()
        seedRegular(store, revision = 5)
        val remote = FollowRemote(syncFrames = { tailSync() })
        val coordinator = MessageHistorySyncCoordinator(
            engine = MessageHistorySyncEngine(store, remote),
            store = store,
            catalog = { throw IOException("ListChats unavailable") },
            scope = backgroundScope,
            random = { 0.0 },
            catalogRefreshMs = 60_000L,
            followWindowMs = 180_000L,
            followReopenMs = 10L,
        )

        coordinator.start()
        try {
            // Каталог не загружен: повторы идут с backoff, очистка не происходит ни на одном шаге.
            advanceTimeBy(30_000L)
        } finally {
            coordinator.stop()
        }

        assertEquals(HistoryAnchor("S", 1, "h1", 5, 70), store.anchors[regular])
        assertEquals(0, remote.syncCalls.value)
    }

    @Test
    fun validationDoesNotWaitForActiveFollowWindow() = runTest {
        val store = InMemoryHistoryStore()
        seedRegular(store, revision = 5)
        val remote = FollowRemote(syncFrames = { tailSync() })
        remote.validateFrames = { _, _ -> listOf(unchangedFrame(regular, chunkId = 1, first = 1, last = 50, hash = "h1")) }
        val coordinator = virtualCoordinator(store, remote, backgroundScope)

        coordinator.start()
        try {
            assertEquals(Result.success(Unit), coordinator.await(regular))
            remote.followCalls.first { it >= 1 }
            // Follow держит окно 180 с; ревалидация обязана пройти сразу, а не после закрытия окна.
            val outcome = withTimeout(1_000L) { coordinator.validateChunk(regular, 1) }
            assertEquals(HistoryValidationOutcome.UNCHANGED, outcome)
        } finally {
            coordinator.stop()
        }
    }

    @Test
    fun changedRevisionInInitialFollowPageResyncsChat() = runTest {
        val store = InMemoryHistoryStore()
        seedRegular(store, revision = 5)
        val remote = FollowRemote(
            syncFrames = { tailSync() },
            // Начальная страница follow уже на ревизии 6: изменение между commit и стартом follow.
            followFrames = { listOf(snapshot(scope = "S", revision = 6, highWater = 70, lastFormed = 1, complete = false)) },
        )
        val coordinator = virtualCoordinator(store, remote, backgroundScope)

        coordinator.start()
        try {
            withTimeout(1_000L) { remote.syncCalls.first { it >= 2 } }
            assertTrue(remote.syncCursors[1].single().hasCache)
        } finally {
            coordinator.stop()
        }
    }

    @Test
    fun invalidationInterruptsActiveFollowInsteadOfWaitingForWindow() = runTest {
        val store = InMemoryHistoryStore()
        seedRegular(store, revision = 5)
        val remote = FollowRemote(syncFrames = { tailSync() })
        val coordinator = virtualCoordinator(store, remote, backgroundScope)

        coordinator.start()
        try {
            assertEquals(Result.success(Unit), coordinator.await(regular))
            remote.followCalls.first { it >= 1 }
            coordinator.invalidate(regular)
            withTimeout(1_000L) { remote.syncCalls.first { it >= 2 } }
        } finally {
            coordinator.stop()
        }
    }

    @Test
    fun idleRotationOfLargeCatalogDoesNotRefreshCatalogOnEveryRotation() = runTest {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(150)
        val catalogCalls = AtomicInteger(0)
        val remote = FollowRemote(syncFrames = { cursors -> tailPerChat(cursors) })
        // Периоды по умолчанию: ротация 15 с, каталог реже. Часы — виртуальное время теста.
        val coordinator = MessageHistorySyncCoordinator(
            engine = MessageHistorySyncEngine(store, remote),
            store = store,
            catalog = {
                catalogCalls.incrementAndGet()
                catalog
            },
            scope = backgroundScope,
            random = { 0.0 },
            clock = { testScheduler.currentTime },
        )

        coordinator.start()
        try {
            advanceTimeBy(120_000L)
        } finally {
            coordinator.stop()
        }

        // За две минуты простоя несколько ротационных пакетов прошло, а каталог загружен один раз.
        assertTrue(remote.syncCalls.value >= 3)
        assertEquals(1, catalogCalls.get())
    }

    @Test
    fun repeatedUnavailableChatDoesNotRereadCatalogOnEveryRotation() = runTest {
        val store = InMemoryHistoryStore()
        val catalog = catalogOf(101)
        val unavailableChat = chat(1)
        val catalogCalls = AtomicInteger(0)
        val remote = FollowRemote(syncFrames = { cursors ->
            // Федеративный чат, который сервер не отдаёт: UNAVAILABLE в каждом ротационном пакете.
            cursors.filter { it.chat == unavailableChat }.map { resultFrame(MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNAVAILABLE, unavailableChat) } +
                tailPerChat(cursors.filter { it.chat != unavailableChat })
        })
        val coordinator = MessageHistorySyncCoordinator(
            engine = MessageHistorySyncEngine(store, remote),
            store = store,
            catalog = {
                catalogCalls.incrementAndGet()
                catalog
            },
            scope = backgroundScope,
            random = { 0.0 },
            clock = { testScheduler.currentTime },
        )

        coordinator.start()
        try {
            advanceTimeBy(120_000L)
        } finally {
            coordinator.stop()
        }

        // Несколько ротаций прошли с недоступным чатом внутри, но каталог не перечитывается на каждой:
        // первое признание недоступности даёт одно перечитывание, повтор не даёт новых данных.
        assertTrue("ротация должна пройти несколько раз", remote.syncCalls.value >= 3)
        assertTrue("каталог перечитан ${catalogCalls.get()} раз", catalogCalls.get() <= 2)
    }

    @Test
    fun chatListChangeEventRefreshesCatalogWhileIdle() = runTest {
        val store = InMemoryHistoryStore()
        val catalogCalls = AtomicInteger(0)
        val remote = FollowRemote(syncFrames = { cursors -> tailPerChat(cursors) })
        val coordinator = MessageHistorySyncCoordinator(
            engine = MessageHistorySyncEngine(store, remote),
            store = store,
            catalog = {
                catalogCalls.incrementAndGet()
                catalogOf(1)
            },
            scope = backgroundScope,
            random = { 0.0 },
            clock = { testScheduler.currentTime },
        )

        coordinator.start()
        try {
            advanceTimeBy(1_000L)
            assertEquals(1, catalogCalls.get())
            coordinator.catalogChanged()
            advanceTimeBy(1_000L)
        } finally {
            coordinator.stop()
        }

        assertEquals(2, catalogCalls.get())
    }

    @Test
    fun isolatedChatIsLeftOutOfFollowWindowSoOtherChatsFollowWithoutRepeatedFailures() = runTest {
        val store = InMemoryHistoryStore()
        val poisoned = chat(1)
        val catalog = listOf(chat(1), chat(2), chat(3))
        val remote = FollowRemote(
            syncFrames = { cursors ->
                if (cursors.any { it.chat == poisoned }) throw StatusException(Status.DATA_LOSS)
                tailPerChat(cursors)
            },
            // Сервер отвечает DATA_LOSS в начальных страницах follow, если окно содержит испорченный чат.
            followError = { cursors -> if (cursors.any { it.chat == poisoned }) StatusException(Status.DATA_LOSS) else null },
        )
        val coordinator = virtualCoordinator(store, remote, backgroundScope, catalog)

        coordinator.start()
        try {
            withTimeout(60_000L) {
                assertEquals(Result.success(Unit), coordinator.await(chat(2)))
                assertEquals(Result.success(Unit), coordinator.await(chat(3)))
            }
            remote.followCalls.first { it >= 1 }
            advanceTimeBy(60_000L)
        } finally {
            coordinator.stop()
        }

        // Follow не переоткрывался из-за ошибок: испорченный чат из окна исключён после изоляции.
        assertEquals(1, remote.followCalls.value)
        assertTrue(remote.followCursors.all { cursors -> cursors.none { it.chat == poisoned } })
    }

    @Test
    fun invalidatingIsolatedChatReturnsItToFollowWindow() = runTest {
        val store = InMemoryHistoryStore()
        val poisoned = chat(1)
        var poisonActive = true
        val remote = FollowRemote(
            syncFrames = { cursors ->
                if (poisonActive && cursors.any { it.chat == poisoned }) throw StatusException(Status.DATA_LOSS)
                tailPerChat(cursors)
            },
            followError = { cursors ->
                if (poisonActive && cursors.any { it.chat == poisoned }) StatusException(Status.DATA_LOSS) else null
            },
        )
        val coordinator = virtualCoordinator(store, remote, backgroundScope, listOf(chat(1), chat(2), chat(3)))

        coordinator.start()
        try {
            withTimeout(60_000L) {
                assertEquals(Result.success(Unit), coordinator.await(chat(2)))
                assertEquals(Result.success(Unit), coordinator.await(chat(3)))
            }
            remote.followCalls.first { it >= 1 }
            poisonActive = false
            coordinator.invalidate(poisoned)
            withTimeout(1_000L) { remote.followCalls.first { it >= 2 } }
        } finally {
            coordinator.stop()
        }

        // Инвалидация сняла изоляцию: чат снова в окне follow.
        assertTrue(remote.followCursors.last().any { it.chat == poisoned })
    }

    @Test
    fun catalogChangeSignalledDuringBatchIsNotHiddenBehindNextFollow() = runTest {
        val store = InMemoryHistoryStore()
        val catalogCalls = AtomicInteger(0)
        var coordinator: MessageHistorySyncCoordinator? = null
        val remote = FollowRemote(syncFrames = { cursors ->
            // Список чатов меняется во время пакета: сигнал приходит, пока очередь занята.
            coordinator?.catalogChanged()
            tailPerChat(cursors)
        })
        val created = MessageHistorySyncCoordinator(
            engine = MessageHistorySyncEngine(store, remote),
            store = store,
            catalog = {
                catalogCalls.incrementAndGet()
                listOf(chat(1))
            },
            scope = backgroundScope,
            random = { 0.0 },
            clock = { testScheduler.currentTime },
        )
        coordinator = created

        created.start()
        try {
            withTimeout(1_000L) { created.await(chat(1)) }
            advanceTimeBy(1_000L)
        } finally {
            created.stop()
        }

        // Пересверка каталога не откладывается на окно follow: после пакета каталог перечитывается сразу.
        assertEquals(2, catalogCalls.get())
    }

    @Test
    fun invalidationInterruptsBackoffSoOtherChatSyncsWithoutWaitingForIt() = runTest {
        val store = InMemoryHistoryStore()
        val catalog = listOf(chat(1), chat(2))
        var calls = 0
        val remote = FollowRemote(syncFrames = { cursors ->
            if (calls++ == 0) throw IOException("network down")
            tailPerChat(cursors)
        })
        val coordinator = MessageHistorySyncCoordinator(
            engine = MessageHistorySyncEngine(store, remote),
            store = store,
            catalog = { catalog },
            scope = backgroundScope,
            // Первая ошибка даёт паузу в 1 с: другой чат не должен ждать её целиком.
            random = { 1.0 },
            clock = { testScheduler.currentTime },
            catalogRefreshMs = 60_000L,
            followWindowMs = 180_000L,
            followReopenMs = 10L,
        )

        coordinator.start()
        try {
            remote.syncCalls.first { it >= 1 }
            coordinator.invalidate(chat(2))
            assertEquals(Result.success(Unit), withTimeout(500L) { coordinator.await(chat(2)) })
        } finally {
            coordinator.stop()
        }
    }
}

/**
 * Remote для follow: обычный sync отдаёт [syncFrames]; follow отдаёт [followFrames] и затем держит поток открытым
 * до отмены. Счётчики вызовов — состояния, по которым тесты ждут, а не задержки.
 */
private class FollowRemote(
    private val syncFrames: (List<HistoryCursorRequest>) -> List<MessageHistoryFrame>,
    private val followFrames: (call: Int) -> List<MessageHistoryFrame> = { emptyList() },
    private val followError: (List<HistoryCursorRequest>) -> Throwable? = { null },
) : MessageHistoryRemote {
    val followCalls = MutableStateFlow(0)
    val followCursors = mutableListOf<List<HistoryCursorRequest>>()
    val syncCalls = MutableStateFlow(0)
    val syncCursors = mutableListOf<List<HistoryCursorRequest>>()
    var validateFrames: (chat: HistoryChatKey, chunkId: Long) -> List<MessageHistoryFrame> = { _, _ -> emptyList() }

    override fun sync(cursors: List<HistoryCursorRequest>, maxChunksPerChat: Int, follow: Boolean): Flow<MessageHistoryFrame> =
        flow {
            if (follow) {
                val call = followCalls.value
                followCalls.update { it + 1 }
                followCursors += cursors
                followError(cursors)?.let { throw it }
                followFrames(call).forEach { emit(it) }
                awaitCancellation()
            } else {
                syncCursors += cursors
                syncCalls.update { syncCursors.size }
                syncFrames(cursors).forEach { emit(it) }
            }
        }

    override fun validate(chat: HistoryChatKey, serverScopeId: String, chunkId: Long, knownHash: String): Flow<MessageHistoryFrame> =
        flow { validateFrames(chat, chunkId).forEach { emit(it) } }

    override suspend fun readStates(chat: HistoryChatKey, messageIds: List<Long>): GetMessageReadStatesResponse =
        GetMessageReadStatesResponse.getDefaultInstance()
}
