package com.barkfluff.client.history

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageHistoryCommitSignalTest {

    @Test
    fun committedSignalNamesChatAfterItsPageIsStored() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = InMemoryHistoryStore()
            val remote = ScriptedRemote { _, cursors, follow ->
                if (follow) emptyList() else cursors.map { cursor ->
                    snapshot(
                        scope = "scope",
                        revision = 1,
                        highWater = 10,
                        lastFormed = 0,
                        chunk = part(0, 1, 10, "tail", msgRange(1, 10)),
                        complete = true,
                        chat = cursor.chat,
                    )
                } + allCompleteFrame()
            }
            val coordinator = MessageHistorySyncCoordinator(
                engine = MessageHistorySyncEngine(store, remote),
                store = store,
                catalog = { listOf(regular) },
                scope = scope,
                random = { 0.0 },
                catalogRefreshMs = 60_000L,
                followWindowMs = 60_000L,
                followReopenMs = 10L,
            )
            val committed = CompletableDeferred<HistoryChatKey>()
            // UNDISPATCHED: подписка активна до старта координатора, иначе сигнал потеряется.
            val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.committed.collect { if (!committed.isCompleted) committed.complete(it) }
            }

            coordinator.start()
            val chat = withTimeout(10_000L) { committed.await() }

            assertEquals(regular, chat)
            collector.cancel()
            coordinator.stop()
        } finally {
            scope.cancel()
        }
    }
}
