package com.barkfluff.client.utils

import android.content.Context
import android.util.Log
import android.webkit.MimeTypeMap
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.MediaSessionToken
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class OfflineMediaSaveOutcome { SAVED, ALREADY_SAVED, LIMIT_EXCEEDED, NOT_AVAILABLE, SCOPE_CHANGED }

object OfflineMediaActions {
    suspend fun save(
        context: Context,
        gateway: FileMediaGateway,
        scopeId: String?,
        fileId: String,
        fileName: String,
        sessionToken: MediaSessionToken? = null,
        originServer: String = "",
        download: suspend () -> File? = { gateway.download(fileId, originServer) },
    ): OfflineMediaSaveOutcome {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return OfflineMediaSaveOutcome.SCOPE_CHANGED
        if (CacheScope.from(GlobalParam(context))?.id != scope) return OfflineMediaSaveOutcome.SCOPE_CHANGED
        val actionSession = sessionToken ?: MediaSessionGate.capture(scope)
            ?: return OfflineMediaSaveOutcome.SCOPE_CHANGED
        if (actionSession.scopeId != scope || !MediaSessionGate.isCurrent(actionSession)) {
            return OfflineMediaSaveOutcome.SCOPE_CHANGED
        }
        val cacheKey = FileCache.cacheKey(fileId, originServer)
        val writeToken = OfflineMediaStore.captureSaveToken(cacheKey, scope, actionSession)
            ?: return OfflineMediaSaveOutcome.SCOPE_CHANGED
        if (!OfflineMediaStore.isCurrent(writeToken) || !MediaSessionGate.isCurrent(actionSession)) {
            return OfflineMediaSaveOutcome.SCOPE_CHANGED
        }

        return try {
            val source = FileCache.getFile(cacheKey, scope) ?: FileCache.getTransientFile(cacheKey, scope)
                ?: download()
                ?: return OfflineMediaSaveOutcome.NOT_AVAILABLE
            if (CacheScope.from(GlobalParam(context))?.id != scope ||
                !OfflineMediaStore.isCurrent(writeToken) || !MediaSessionGate.isCurrent(actionSession)) {
                return OfflineMediaSaveOutcome.SCOPE_CHANGED
            }

            when (OfflineMediaStore.save(
                fileId = cacheKey,
                fileName = fileName.ifBlank { fileId },
                mimeType = mimeType(fileName),
                source = source,
                scopeId = scope,
                writeToken = writeToken,
            )) {
                com.barkfluff.client.utils.OfflineMediaSaveResult.SAVED -> OfflineMediaSaveOutcome.SAVED
                com.barkfluff.client.utils.OfflineMediaSaveResult.ALREADY_SAVED -> OfflineMediaSaveOutcome.ALREADY_SAVED
                com.barkfluff.client.utils.OfflineMediaSaveResult.LIMIT_EXCEEDED -> OfflineMediaSaveOutcome.LIMIT_EXCEEDED
                com.barkfluff.client.utils.OfflineMediaSaveResult.CANCELLED -> OfflineMediaSaveOutcome.NOT_AVAILABLE
            }
        } catch (error: IOException) {
            Log.w("OfflineMediaActions", "Could not save offline media", error)
            OfflineMediaSaveOutcome.NOT_AVAILABLE
        }
    }

    suspend fun remove(scopeId: String?, fileId: String): Boolean =
        withContext(Dispatchers.IO) { OfflineMediaStore.delete(fileId, scopeId) }

    suspend fun remove(scopeId: String?, fileIds: Iterable<String>): Boolean =
        withContext(Dispatchers.IO) { fileIds.distinct().all { OfflineMediaStore.delete(it, scopeId) } }

    private fun mimeType(fileName: String): String {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }
}
