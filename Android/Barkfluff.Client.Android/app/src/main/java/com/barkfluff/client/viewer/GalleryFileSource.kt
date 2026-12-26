package com.barkfluff.client.viewer

import androidx.media3.exoplayer.source.MediaSource
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.media.VideoStreamSource
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.MediaSessionToken
import com.barkfluff.client.utils.VideoStreamState
import java.io.Closeable
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

/** Единственная точка, через которую просмотрщик получает файлы для показа и воспроизведения. */
interface GalleryFileSource {
    fun cached(item: MediaGalleryItem): File?

    /** Скачивает GIF целиком. null — файл недоступен. Отмена корутины прерывает загрузку. */
    suspend fun load(item: MediaGalleryItem): File?

    /** Начинает загрузку видео. null — сессия просмотрщика закрыта. */
    fun openStream(item: MediaGalleryItem): GalleryVideoStream?
}

/** Видео, которое воспроизводится во время загрузки. [close] отменяет незавершённую загрузку. */
interface GalleryVideoStream : Closeable {
    val state: StateFlow<VideoStreamState>
    fun mediaSource(): MediaSource
    fun downloadedFraction(from: Float): Float
    suspend fun awaitFile(): File?
    fun retry()
}

/** Результат принимается только в сессии, для которой открыт просмотрщик. */
class SessionGalleryFileSource @Inject constructor(
    private val gateway: FileMediaGateway,
    private val streams: VideoStreamSource.Factory,
) : GalleryFileSource {
    private var session: MediaSessionToken? = null

    private fun session(): MediaSessionToken? =
        (session ?: MediaSessionGate.capture(FileCache.currentScopeId())?.also { session = it })
            ?.takeIf(MediaSessionGate::isCurrent)

    override fun cached(item: MediaGalleryItem): File? {
        val token = session() ?: return null
        return FileCache.getFile(item.cacheKey, token.scopeId) ?: FileCache.getTransientFile(item.cacheKey, token.scopeId)
    }

    override suspend fun load(item: MediaGalleryItem): File? {
        val token = session() ?: return null
        return gateway.download(item.fileId)
            ?.takeIf { FileCache.isValidOpenFile(item.cacheKey, it, token.scopeId, token) }
    }

    override fun openStream(item: MediaGalleryItem): GalleryVideoStream? =
        session()?.let { Stream(streams.create(item.fileId, item.originServer, it)) }

    private class Stream(private val source: VideoStreamSource) : GalleryVideoStream {
        override val state get() = source.state
        override fun mediaSource() = source.mediaSource()
        override fun downloadedFraction(from: Float) = source.downloadedFraction(from)
        override suspend fun awaitFile() = source.awaitFile()
        override fun retry() = source.retry()
        override fun close() = source.close()
    }
}
