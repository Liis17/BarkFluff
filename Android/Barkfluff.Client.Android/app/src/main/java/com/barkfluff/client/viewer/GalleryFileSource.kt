package com.barkfluff.client.viewer

import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.MediaSessionToken
import java.io.File

/** Единственная точка, через которую просмотрщик получает файл для воспроизведения. */
interface GalleryFileSource {
    fun cached(fileId: String): File?

    /** null — файл недоступен. Отмена корутины прерывает загрузку. */
    suspend fun load(fileId: String): File?
}

/** Скачивает файл целиком. Результат принимается только в сессии, для которой открыт просмотрщик. */
class DownloadGalleryFileSource(private val gateway: FileMediaGateway) : GalleryFileSource {
    private var session: MediaSessionToken? = null

    private fun session(): MediaSessionToken? =
        session ?: MediaSessionGate.capture(FileCache.currentScopeId())?.also { session = it }

    override fun cached(fileId: String): File? {
        val token = session()?.takeIf(MediaSessionGate::isCurrent) ?: return null
        return FileCache.getFile(fileId, token.scopeId) ?: FileCache.getTransientFile(fileId, token.scopeId)
    }

    override suspend fun load(fileId: String): File? {
        val token = session()?.takeIf(MediaSessionGate::isCurrent) ?: return null
        return gateway.download(fileId)
            ?.takeIf { FileCache.isValidOpenFile(fileId, it, token.scopeId, token) }
    }
}
