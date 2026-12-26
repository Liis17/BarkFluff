package com.barkfluff.client.adapter

import java.io.File
import com.barkfluff.client.utils.AttachmentOpenFile

/**
 * I/O boundary for message attachments. A row may ask for a URL or a cached copy, but it never
 * knows where the cache lives and never owns a network coroutine.
 */
interface AttachmentLoader {
    suspend fun url(fileId: String): String?
    suspend fun download(fileId: String, onProgress: (Int) -> Unit = {}): File?
    suspend fun downloadAuto(fileId: String, maxBytes: Long, onProgress: (Int) -> Unit = {}): File?
    fun cached(fileId: String): File?
    fun documentFile(fileId: String): File? = cached(fileId)
    fun openable(fileId: String): AttachmentOpenFile? = null
    fun hasCached(fileId: String): Boolean
    fun hasOrdinaryCached(fileId: String): Boolean = hasCached(fileId) && !isOfflineSaved(fileId)
    fun deleteCached(fileId: String)
    fun isOfflineSaved(fileId: String): Boolean = false
}

class CallbackAttachmentLoader(
    private val urlProvider: suspend (String) -> String?,
    private val downloadProvider: suspend (String, (Int) -> Unit) -> File?,
    private val cachedProvider: (String) -> File? = { null },
    private val deleteProvider: (String) -> Unit = {},
    private val autoDownloadProvider: suspend (String, Long, (Int) -> Unit) -> File? = { _, _, _ -> null },
) : AttachmentLoader {
    override suspend fun url(fileId: String): String? = urlProvider(fileId)
    override suspend fun download(fileId: String, onProgress: (Int) -> Unit): File? =
        downloadProvider(fileId, onProgress)
    override suspend fun downloadAuto(fileId: String, maxBytes: Long, onProgress: (Int) -> Unit): File? =
        autoDownloadProvider(fileId, maxBytes, onProgress)
    override fun cached(fileId: String): File? = cachedProvider(fileId)
    override fun hasCached(fileId: String): Boolean = cached(fileId) != null
    override fun hasOrdinaryCached(fileId: String): Boolean = cached(fileId) != null
    override fun deleteCached(fileId: String) = deleteProvider(fileId)
    override fun isOfflineSaved(fileId: String): Boolean = false
}

object EmptyAttachmentLoader : AttachmentLoader {
    override suspend fun url(fileId: String): String? = null
    override suspend fun download(fileId: String, onProgress: (Int) -> Unit): File? = null
    override suspend fun downloadAuto(fileId: String, maxBytes: Long, onProgress: (Int) -> Unit): File? = null
    override fun cached(fileId: String): File? = null
    override fun hasCached(fileId: String): Boolean = false
    override fun hasOrdinaryCached(fileId: String): Boolean = false
    override fun deleteCached(fileId: String) = Unit
    override fun isOfflineSaved(fileId: String): Boolean = false
}
