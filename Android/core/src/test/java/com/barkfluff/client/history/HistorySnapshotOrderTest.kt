package com.barkfluff.client.history

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class HistorySnapshotOrderTest {

    @Test
    fun staleSnapshotCannotOverwriteNewerOne() = runTest {
        val order = HistorySnapshotOrder()
        var source = "старый снимок"
        var shown = ""
        val decryptFinished = CompletableDeferred<Unit>()

        // Медленная обработка: снимок прочитан, но показ ждёт расшифровки.
        val slow = launch {
            order.runOrdered {
                val snapshot = source
                decryptFinished.await()
                shown = snapshot
            }
        }
        runCurrent()

        // Более новое состояние и его применение начинаются позже, пока старый показ не завершён.
        source = "новый снимок"
        val fast = launch { order.runOrdered { shown = source } }
        runCurrent()

        assertEquals("новый снимок не должен обгонять незавершённый показ", "", shown)

        decryptFinished.complete(Unit)
        joinAll(slow, fast)

        assertEquals("новый снимок", shown)
    }
}
