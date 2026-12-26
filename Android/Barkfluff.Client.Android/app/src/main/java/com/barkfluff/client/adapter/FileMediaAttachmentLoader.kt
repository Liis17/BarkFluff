package com.barkfluff.client.adapter

import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.AttachmentOpenFile
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.MediaSessionToken
import java.io.File

/** Production attachment loader. Network and cache ownership stays outside MessageAdapter. */
class FileMediaAttachmentLoader(
    private val mediaGateway: FileMediaGateway,
    private val scopeId: String? = FileCache.currentScopeId(),
) : AttachmentLoader {
    private val sessionToken: MediaSessionToken? = MediaSessionGate.capture(scopeId)
    private fun scopeIsCurrent() = scopeId != null && FileCache.currentScopeId() == scopeId &&
        MediaSessionGate.isCurrent(sessionToken)

    override suspend fun url(fileId: String): String? =
        if (scopeIsCurrent()) mediaGateway.downloadUrl(fileId).getOrNull() else null

    override suspend fun download(fileId: String, onProgress: (Int) -> Unit): File? {
        if (!scopeIsCurrent()) return null
        return mediaGateway.download(fileId, onProgress = onProgress)?.takeIf { scopeIsCurrent() }
    }

    override suspend fun downloadAuto(fileId: String, maxBytes: Long, onProgress: (Int) -> Unit): File? {
        if (!scopeIsCurrent()) return null
        return mediaGateway.downloadAuto(fileId, maxBytes, onProgress)?.takeIf { scopeIsCurrent() }
    }

    override fun cached(fileId: String): File? = FileCache.getFile(fileId, scopeId)
    override fun documentFile(fileId: String): File? = openable(fileId)?.file
    override fun openable(fileId: String): AttachmentOpenFile? =
        if (scopeIsCurrent()) AttachmentOpenFile.capture(fileId, scopeId) else null
    override fun hasCached(fileId: String): Boolean = FileCache.hasFile(fileId, scopeId)
    override fun hasOrdinaryCached(fileId: String): Boolean = FileCache.hasOrdinaryFile(fileId, scopeId)
    override fun deleteCached(fileId: String) {
        FileCache.deleteFile(fileId, scopeId)
    }
    override fun isOfflineSaved(fileId: String): Boolean = FileCache.isOfflineSaved(fileId, scopeId)
}
