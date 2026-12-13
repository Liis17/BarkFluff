package com.barkfluff.client.utils

import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException

/** App-facing owner for private, durable, per-scope offline media. */
object OfflineMediaStore {
    @Volatile private var store: OfflineMediaFileStore? = null
    @Volatile private var scopeProvider: () -> String? = { null }

    fun init(context: Context, currentScope: () -> String? = { null }) {
        val appContext = context.applicationContext
        val root = File(appContext.noBackupFilesDir, "offline_media")
        if (!root.exists()) root.mkdirs()
        scopeProvider = currentScope
        store = OfflineMediaFileStore(root)
    }

    fun currentScopeId(): String? = runCatching(scopeProvider).getOrNull()?.takeIf(String::isNotBlank)

    fun getFile(fileId: String, scopeId: String? = currentScopeId()): File? =
        if (MediaSessionGate.isOpen(scopeId)) store?.getFile(scopeId, fileId) else null

    fun isSaved(fileId: String, scopeId: String? = currentScopeId()): Boolean =
        MediaSessionGate.isOpen(scopeId) && store?.isSaved(scopeId, fileId) == true

    fun captureSaveToken(
        fileId: String,
        scopeId: String? = currentScopeId(),
        sessionToken: MediaSessionToken? = MediaSessionGate.capture(scopeId),
    ): OfflineMediaWriteToken? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        if (sessionToken?.scopeId != scope || !MediaSessionGate.isCurrent(sessionToken)) return null
        return store?.captureSaveToken(scope, fileId, sessionToken)
    }

    fun isCurrent(writeToken: OfflineMediaWriteToken): Boolean =
        writeToken.sessionToken?.let(MediaSessionGate::isCurrent) == true

    suspend fun snapshot(scopeId: String? = currentScopeId()): OfflineMediaSnapshot =
        if (!MediaSessionGate.isOpen(scopeId)) {
            OfflineMediaSnapshot(OfflineMediaFileStore.DEFAULT_LIMIT_BYTES, 0L, emptyList())
        } else requireNotNull(store) { "OfflineMediaStore is not initialized" }.snapshot(scopeId)

    suspend fun setLimit(
        limitBytes: Long,
        scopeId: String? = currentScopeId(),
        sessionToken: MediaSessionToken? = MediaSessionGate.capture(scopeId),
    ) {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: throw CancellationException("Media session is closed")
        if (sessionToken?.scopeId != scope || !MediaSessionGate.isCurrent(sessionToken)) {
            throw CancellationException("Media session is closed")
        }
        requireNotNull(store) { "OfflineMediaStore is not initialized" }.setLimit(scope, limitBytes, sessionToken)
    }

    suspend fun save(
        fileId: String,
        fileName: String,
        mimeType: String,
        source: File,
        scopeId: String? = currentScopeId(),
        writeToken: OfflineMediaWriteToken? = null,
    ): OfflineMediaSaveResult {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return OfflineMediaSaveResult.CANCELLED
        val sessionToken = writeToken?.sessionToken ?: MediaSessionGate.capture(scope)
            ?: return OfflineMediaSaveResult.CANCELLED
        val token = writeToken ?: requireNotNull(store) { "OfflineMediaStore is not initialized" }
            .captureSaveToken(scope, fileId, sessionToken) ?: return OfflineMediaSaveResult.CANCELLED
        if (token.sessionToken == null || token.sessionToken != sessionToken || !MediaSessionGate.isCurrent(sessionToken)) {
            return OfflineMediaSaveResult.CANCELLED
        }
        return requireNotNull(store) { "OfflineMediaStore is not initialized" }
            .save(scope, fileId, fileName, mimeType, source, token)
    }

    suspend fun delete(fileId: String, scopeId: String? = currentScopeId()): Boolean =
        if (!MediaSessionGate.isOpen(scopeId)) false
        else requireNotNull(store) { "OfflineMediaStore is not initialized" }.delete(scopeId, fileId)

    suspend fun clearScope(scopeId: String?): Boolean =
        requireNotNull(store) { "OfflineMediaStore is not initialized" }.clearScope(scopeId)
}
