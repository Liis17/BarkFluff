package com.barkfluff.client.history

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Порядок применения снимков окна. Чтение снимка, его подготовка (расшифровка вне Main) и показ выполняются
 * одним блоком под замком: снимок, прочитанный позже, применяется позже, и старый результат не перезаписывает новый.
 */
class HistorySnapshotOrder {
    private val lock = Mutex()

    suspend fun <T> runOrdered(block: suspend () -> T): T = lock.withLock { block() }
}
