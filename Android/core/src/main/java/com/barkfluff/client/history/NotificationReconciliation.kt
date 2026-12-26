package com.barkfluff.client.history

import com.barkfluff.client.data.PushRegistration
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Serialize in-process and durable scans. A stale WorkManager request is finished, not retried. */
class NotificationReconciliation(
    private val current: () -> PushRegistration?,
    private val scan: suspend (PushRegistration) -> Boolean,
) {
    private val mutex = Mutex()

    suspend fun run(expectedId: String? = null): Boolean = withTimeoutOrNull(60_000) {
        mutex.withLock {
            val registration = current() ?: return@withLock true
            if (expectedId != null && expectedId != registration.id) return@withLock true
            scan(registration) || current() != registration
        }
    } ?: false
}
