package com.barkfluff.client.notifications

internal class PendingActionExecutionGate {
    private val executing = mutableSetOf<String>()

    suspend fun <T : Any> execute(pendingId: String, action: suspend () -> T): T? {
        if (pendingId.isBlank()) return null
        val claimed = synchronized(executing) { executing.add(pendingId) }
        if (!claimed) return null
        return try {
            action()
        } finally {
            synchronized(executing) { executing.remove(pendingId) }
        }
    }
}
