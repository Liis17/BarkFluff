package com.barkfluff.client.drafts

import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.FederatedFirstMessage
import com.barkfluff.client.cache.FederatedFirstMessageCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

internal data class FederatedFirstMessageSession(
    val cacheScope: CacheScope,
    val deviceId: String,
)

internal fun resolveFederatedChatIdForOpen(
    chatId: String,
    firstMessage: FederatedFirstMessage?,
): String = if (chatId.isNotBlank() && !firstMessage?.text.isNullOrBlank()) "" else chatId

internal fun hasFirstMessageEditDuringAckClear(editVersionBeforeClear: Long, currentEditVersion: Long): Boolean =
    editVersionBeforeClear != currentEditVersion

/** Serializes the first-message Room journal independently of Activity lifetime. */
class FederatedFirstMessageDraftRepository internal constructor(
    private val applicationScope: CoroutineScope,
    private val currentSession: () -> FederatedFirstMessageSession?,
    private val cache: FederatedFirstMessageCache,
) {
    private data class Key(val scope: CacheScope, val targetUuid: String)
    private class Gate(val mutex: Mutex = Mutex(), var users: Int = 0)

    private val gatesLock = Any()
    private val gates = mutableMapOf<Key, Gate>()
    private val sessionsLock = Any()
    private val invalidatedSessions = mutableSetOf<FederatedFirstMessageSession>()

    internal fun captureSession(scope: CacheScope): FederatedFirstMessageSession? {
        val session = currentSession()?.takeIf { it.cacheScope == scope && it.deviceId.isNotBlank() } ?: return null
        return synchronized(sessionsLock) {
            session.takeUnless { it in invalidatedSessions }
        }
    }

    internal fun isCurrent(session: FederatedFirstMessageSession): Boolean =
        currentSession() == session && synchronized(sessionsLock) { session !in invalidatedSessions }

    /** Fences queued writes before logout clears the scoped Room database. */
    internal suspend fun invalidateScope(scope: CacheScope) {
        val session = currentSession()?.takeIf { it.cacheScope == scope } ?: return
        synchronized(sessionsLock) { invalidatedSessions += session }
        val pendingGates = synchronized(gatesLock) {
            gates.filterKeys { it.scope == scope }.values.toList()
        }
        pendingGates.forEach { gate -> gate.mutex.withLock { } }
    }

    internal suspend fun load(
        session: FederatedFirstMessageSession,
        targetUuid: String,
    ): FederatedFirstMessage? = enqueue(session, targetUuid, null) { scope ->
        cache.federatedFirstMessage(scope, targetUuid)
    }

    internal suspend fun saveText(
        session: FederatedFirstMessageSession,
        targetUuid: String,
        text: String,
    ): FederatedFirstMessage? = enqueue(session, targetUuid, null) { scope ->
        cache.saveFederatedFirstMessageText(scope, targetUuid, text)
    }

    internal suspend fun prepareSend(
        session: FederatedFirstMessageSession,
        targetUuid: String,
        text: String,
    ): FederatedFirstMessage? = enqueue(session, targetUuid, null) { scope ->
        cache.saveFederatedFirstMessageText(scope, targetUuid, text)
        cache.beginFederatedFirstMessageSend(scope, targetUuid)
    }

    internal suspend fun markAccepted(
        session: FederatedFirstMessageSession,
        targetUuid: String,
        operationId: String,
        chatId: String,
    ): Boolean = enqueue(session, targetUuid, false) { scope ->
        cache.markFederatedFirstMessageAccepted(scope, targetUuid, operationId, chatId)
    }

    internal suspend fun markRejected(
        session: FederatedFirstMessageSession,
        targetUuid: String,
        operationId: String,
    ): Boolean = enqueue(session, targetUuid, false) { scope ->
        cache.markFederatedFirstMessageRejected(scope, targetUuid, operationId)
    }

    internal suspend fun clearAcceptedOperation(
        session: FederatedFirstMessageSession,
        targetUuid: String,
        operationId: String,
    ): Boolean = enqueue(session, targetUuid, false) { scope ->
        cache.deleteFederatedFirstMessage(scope, targetUuid, operationId)
            || cache.federatedFirstMessage(scope, targetUuid) == null
    }

    private suspend fun <T> enqueue(
        session: FederatedFirstMessageSession,
        targetUuid: String,
        rejectedValue: T,
        operation: suspend (CacheScope) -> T,
    ): T {
        val key = Key(session.cacheScope, targetUuid)
        val gate = acquire(key)
        val released = AtomicBoolean(false)
        fun release() {
            if (released.compareAndSet(false, true)) release(key, gate)
        }

        val task = applicationScope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                gate.mutex.withLock {
                    if (!isCurrent(session)) rejectedValue else operation(session.cacheScope)
                }
            } finally {
                release()
            }
        }
        task.invokeOnCompletion { release() }
        return task.await()
    }

    private fun acquire(key: Key): Gate = synchronized(gatesLock) {
        val gate = gates.getOrPut(key) { Gate() }
        gate.users++
        gate
    }

    private fun release(key: Key, gate: Gate) = synchronized(gatesLock) {
        gate.users--
        if (gate.users == 0 && gates[key] === gate) gates.remove(key)
    }
}
