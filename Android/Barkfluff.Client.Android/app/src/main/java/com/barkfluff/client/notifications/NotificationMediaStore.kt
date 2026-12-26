package com.barkfluff.client.notifications

import java.io.InputStream

internal const val MAX_PREVIEW_BYTES = 512 * 1024
internal const val MAX_PREVIEW_EDGE = 512

internal fun previewSampleSize(width: Int, height: Int): Int? {
    if (width !in 1..8192 || height !in 1..8192 || width * height > 16_777_216) return null
    var sample = 1
    while (maxOf(width, height) > MAX_PREVIEW_EDGE * sample) sample *= 2
    return sample
}

internal fun readPreviewBytes(stream: InputStream, length: Long): ByteArray? {
    if (length == 0L || length > MAX_PREVIEW_BYTES) return null
    val bytes = ByteArray(if (length < 0) MAX_PREVIEW_BYTES else length.toInt())
    var used = 0
    while (used < bytes.size) {
        val count = stream.read(bytes, used, bytes.size - used)
        if (count <= 0) return if (length < 0 && used > 0) bytes.copyOf(used) else null
        used += count
    }
    // Unknown length at the boundary cannot be verified without exceeding the limit.
    return bytes.takeIf { length > 0 && (used == MAX_PREVIEW_BYTES || stream.read() == -1) }
}

internal data class NotificationMediaData(
    val bytes: ByteArray,
    val mimeType: String?,
    val durationMillis: Long = 0,
)

/** Revocation also invalidates queued work. A late completion cannot recreate a removed URI. */
internal class NotificationMediaStore(private val now: () -> Long) {
    private class Entry(val scopeId: String, val chatId: String) {
        var expiresAt = Long.MAX_VALUE
        var allowed: () -> Boolean = { false }
        var data: NotificationMediaData? = null
    }

    private val entries = linkedMapOf<String, Entry>()

    @Synchronized
    fun begin(uri: String, scopeId: String, chatId: String) {
        entries[uri] = Entry(scopeId, chatId)
    }

    @Synchronized
    fun pending(uri: String): Boolean = entries[uri]?.let { it.data == null } == true

    /** Returns the evicted URI if present. */
    @Synchronized
    fun publish(uri: String, data: NotificationMediaData, allowed: () -> Boolean): String? {
        val entry = entries[uri] ?: return null
        entry.expiresAt = now() + LIFETIME_MILLIS
        entry.allowed = allowed
        entry.data = data
        if (entries.values.count { it.data != null } <= MAX_ENTRIES) return null
        val oldest = entries.entries.first { it.value.data != null }.key
        entries.remove(oldest)
        return oldest
    }

    fun get(uri: String): NotificationMediaData? {
        val entry = synchronized(this) { entries[uri]?.takeIf { it.data != null } } ?: return null
        // The lock and session checks can call back into the notification layer.
        if (!entry.allowed()) return null
        return synchronized(this) {
            entry.data.takeIf { entries[uri] === entry && now() < entry.expiresAt }
        }
    }

    @Synchronized
    fun remove(uri: String): Boolean = entries.remove(uri)?.data != null

    @Synchronized
    fun revoke(scopeId: String, chatId: String?): List<String> {
        val matches = entries.filterValues { it.scopeId == scopeId && (chatId == null || it.chatId == chatId) }
        return matches.keys.filter { remove(it) }
    }

    companion object {
        const val LIFETIME_MILLIS = 15 * 60_000L
        private const val MAX_ENTRIES = 16
    }
}
