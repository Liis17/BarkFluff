package com.barkfluff.client.utils

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** URL refresh state is keyed by scoped attachment key and one authenticated session generation. */
internal class ScopedAttachmentUrlCache {
    private class Entry(
        val scopeId: String,
        val sessionGeneration: Long,
        var url: String?,
        val isCurrent: () -> Boolean,
        val fetchFreshUrl: suspend () -> String?,
        val attemptedUrls: MutableSet<String> = mutableSetOf(),
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun put(
        cacheKey: String,
        scopeId: String,
        sessionGeneration: Long,
        url: String,
        isCurrent: () -> Boolean,
        fetchFreshUrl: suspend () -> String?,
    ) {
        entries[cacheKey] = Entry(scopeId, sessionGeneration, url, isCurrent, fetchFreshUrl)
    }

    fun get(cacheKey: String, scopeId: String, sessionGeneration: Long): String? {
        val entry = entries[cacheKey] ?: return null
        if (entry.scopeId != scopeId || entry.sessionGeneration != sessionGeneration || !entry.isCurrent()) {
            entries.remove(cacheKey, entry)
            return null
        }
        return entry.url
    }

    suspend fun refresh(cacheKey: String, sessionGeneration: Long, expiredUrl: String): String? =
        locks.getOrPut(cacheKey) { Mutex() }.withLock {
            val entry = entries[cacheKey] ?: return@withLock null
            if (entry.sessionGeneration != sessionGeneration || !entry.isCurrent()) {
                return@withLock null
            }
            val currentUrl = entry.url ?: return@withLock null
            if (currentUrl != expiredUrl) return@withLock currentUrl
            if (!entry.attemptedUrls.add(expiredUrl)) return@withLock null

            entry.url = null
            val freshUrl = try {
                entry.fetchFreshUrl()?.takeIf { it.isNotBlank() && it != expiredUrl }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (!entry.isCurrent() || entries[cacheKey] !== entry) {
                entries.remove(cacheKey, entry)
                return@withLock null
            }
            if (freshUrl == null) {
                entries.remove(cacheKey, entry)
                return@withLock null
            }
            entry.url = freshUrl
            freshUrl
        }
}
