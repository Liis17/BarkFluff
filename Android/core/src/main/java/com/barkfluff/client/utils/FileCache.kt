package com.barkfluff.client.utils

import android.content.Context
import android.util.Log
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException

/** Scoped LRU for ordinary media. Offline-saved files are resolved before this cache. */
object FileCache {

    private const val TAG = "FileCache"
    private const val CACHE_DIR = "media_files"
    @Volatile private var cache: ScopedMediaFileCache? = null
    @Volatile private var scopeProvider: () -> String? = { null }

    fun init(context: Context, currentScope: () -> String? = { null }) {
        val root = File(context.cacheDir, CACHE_DIR)
        if (!root.exists()) root.mkdirs()
        scopeProvider = currentScope
        MediaSessionGate.initialize(context, currentScope)
        cache = ScopedMediaFileCache(root)
        cache?.scheduleStartupCleanup()
    }

    /** Cache key of an attachment. File IDs are unique only within the node that owns the bytes. */
    fun cacheKey(fileId: String, originServer: String): String =
        if (originServer.isBlank()) fileId else "$originServer/$fileId"

    fun currentScopeId(): String? = runCatching(scopeProvider).getOrNull()?.takeIf(String::isNotBlank)

    fun hasFile(fileId: String, scopeId: String? = currentScopeId()): Boolean =
        MediaSessionGate.isOpen(scopeId) &&
            (isOfflineSaved(fileId, scopeId) || cache?.hasOrdinaryFile(fileId, scopeId) == true)

    fun captureWriteToken(fileId: String, scopeId: String? = currentScopeId()): MediaCacheWriteToken? {
        val sessionToken = MediaSessionGate.capture(scopeId) ?: return null
        return cache?.captureWriteToken(fileId, scopeId, sessionToken)
    }

    fun getFile(fileId: String, scopeId: String? = currentScopeId()): File? {
        if (fileId.isBlank() || !MediaSessionGate.isOpen(scopeId)) return null
        OfflineMediaStore.getFile(fileId, scopeId)?.let { return it }
        return cache?.getFile(fileId, scopeId)
    }

    /** Temporary oversize opens are source candidates for explicit pinning, not normal cache hits. */
    fun getTransientFile(fileId: String, scopeId: String? = currentScopeId()): File? =
        if (MediaSessionGate.isOpen(scopeId)) cache?.getTransientFile(fileId, scopeId) else null

    /** True only for an ordinary cache entry; pinned files are not removable through this API. */
    fun hasOrdinaryFile(fileId: String, scopeId: String? = currentScopeId()): Boolean =
        MediaSessionGate.isOpen(scopeId) && cache?.hasOrdinaryFile(fileId, scopeId) == true

    fun isOfflineSaved(fileId: String, scopeId: String? = currentScopeId()): Boolean =
        MediaSessionGate.isOpen(scopeId) && OfflineMediaStore.isSaved(fileId, scopeId)

    fun saveFile(
        fileId: String,
        data: ByteArray,
        scopeId: String? = currentScopeId(),
        writeToken: MediaCacheWriteToken? = null,
    ): File {
        val scope = requireNotNull(scopeId?.takeIf(String::isNotBlank)) { "A media cache scope is required" }
        val token = writeToken ?: captureWriteToken(fileId, scope)
            ?: throw CancellationException("Media session is closed")
        if (!MediaSessionGate.isCurrent(token.sessionToken)) throw CancellationException("Media session is closed")
        val saved = requireNotNull(cache) { "FileCache is not initialized" }.saveFile(fileId, data, scope, token)
        Log.d(TAG, "Saved file: ${saved.name} (${data.size} bytes)")
        return saved
    }

    fun saveFile(
        fileId: String,
        stream: InputStream,
        totalBytes: Long = -1,
        scopeId: String? = currentScopeId(),
        writeToken: MediaCacheWriteToken? = null,
    ): File {
        val scope = requireNotNull(scopeId?.takeIf(String::isNotBlank)) { "A media cache scope is required" }
        val token = writeToken ?: captureWriteToken(fileId, scope)
            ?: throw CancellationException("Media session is closed")
        if (!MediaSessionGate.isCurrent(token.sessionToken)) throw CancellationException("Media session is closed")
        return requireNotNull(cache) { "FileCache is not initialized" }.saveFile(fileId, stream, scope, token)
    }

    /** Places an existing local file in the scoped LRU cache. */
    fun adopt(fileId: String, source: File, scopeId: String? = currentScopeId()): File? {
        val sessionToken = MediaSessionGate.capture(scopeId) ?: return null
        val saved = cache?.adopt(fileId, source, scopeId, sessionToken) ?: return null
        return saved.takeIf { MediaSessionGate.isCurrent(sessionToken) }
    }

    /** Removes only the ordinary LRU entry; a pinned offline copy is independent. */
    fun deleteFile(fileId: String, scopeId: String? = currentScopeId()): Boolean =
        MediaSessionGate.isOpen(scopeId) && cache?.deleteFile(fileId, scopeId) == true

    suspend fun saveAuto(
        fileId: String,
        stream: InputStream,
        maxBytes: Long,
        contentLength: Long,
        onProgress: (Int) -> Unit,
        scopeId: String? = currentScopeId(),
        writeToken: MediaCacheWriteToken? = null,
    ): File {
        val scope = requireNotNull(scopeId?.takeIf(String::isNotBlank)) { "A media cache scope is required" }
        val token = writeToken ?: captureWriteToken(fileId, scope)
            ?: throw CancellationException("Media session is closed")
        if (!MediaSessionGate.isCurrent(token.sessionToken)) throw CancellationException("Media session is closed")
        return requireNotNull(cache) { "FileCache is not initialized" }
            .saveAuto(fileId, stream, scope, maxBytes, contentLength, onProgress, token)
    }

    /** Staging file of a streamed download; publish or discard it with the same cache. */
    fun createStaging(writeToken: MediaCacheWriteToken): File =
        requireNotNull(cache) { "FileCache is not initialized" }.createStaging(writeToken)

    /** Moves a complete staging file into the cache; the file is consumed even on failure. */
    fun publishStaging(file: File, writeToken: MediaCacheWriteToken): File =
        requireNotNull(cache) { "FileCache is not initialized" }.publishStaging(file, writeToken)

    fun discardStaging(file: File) {
        cache?.discardStaging(file)
    }

    /** Cache-only cleanup; pinned no-backup media is never touched. */
    fun clearAll(scopeId: String? = currentScopeId()): Boolean = cache?.clearScope(scopeId) == true

    /** Logout-only cleanup for files returned directly to active media viewers. */
    fun clearTransientScope(scopeId: String?): Boolean = cache?.clearTransientScope(scopeId) == true

    fun sizeBytes(scopeId: String? = currentScopeId()): Long =
        if (MediaSessionGate.isOpen(scopeId)) cache?.sizeBytes(scopeId) ?: 0L else 0L

    fun isTransientOpenFile(file: File, scopeId: String? = currentScopeId()): Boolean =
        MediaSessionGate.isOpen(scopeId) && cache?.isTransientFile(file, scopeId) == true

    fun isTransientOpenFile(fileId: String, file: File, scopeId: String): Boolean =
        MediaSessionGate.isOpen(scopeId) && cache?.isTransientFile(fileId, file, scopeId) == true

    /** The supplied path must be the saved, ordinary, or exact oversize open file for this session. */
    fun isValidOpenFile(
        fileId: String,
        file: File,
        scopeId: String,
        sessionToken: MediaSessionToken,
    ): Boolean {
        if (sessionToken.scopeId != scopeId || !MediaSessionGate.isCurrent(sessionToken)) return false
        val supplied = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val cached = getFile(fileId, scopeId)
        if (cached != null && runCatching { cached.canonicalFile }.getOrNull() == supplied) return true
        return isTransientOpenFile(fileId, file, scopeId)
    }
}
