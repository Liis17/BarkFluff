package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.MessageHistoryFrame
import barkfluff.shared.Shared
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
}
