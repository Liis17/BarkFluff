package com.barkfluff.client.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.grpc.MediaHttpTransport
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaCacheWriteToken
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.MediaSessionToken
import com.barkfluff.client.utils.VideoStreamDownloader
import com.barkfluff.client.utils.VideoStreamState
import com.barkfluff.client.utils.VideoStreamStorage
import java.io.Closeable
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * Потоковый источник одного видео: плеер читает его, пока файл догружается целиком и попадает
 * в [FileCache]. Загрузка начинается при создании и отменяется в [close]. Готовый файл в кеше
 * вызывающий ищет сам до создания источника. Не зависит от Activity и View.
 */
@OptIn(UnstableApi::class)
class VideoStreamSource private constructor(
    fileId: String,
    originServer: String,
    val sessionToken: MediaSessionToken,
    gateway: FileMediaGateway,
    transport: MediaHttpTransport,
) : Closeable {
    private val downloader = VideoStreamDownloader(
        storage = CacheStorage(FileCache.cacheKey(fileId, originServer), sessionToken.scopeId),
        downloadUrl = { gateway.downloadUrl(fileId, originServer).getOrNull() },
        openConnection = transport::openConnection,
        isSessionCurrent = { MediaSessionGate.isCurrent(sessionToken) },
    )

    val state: StateFlow<VideoStreamState> = downloader.state

    /** Источник для ExoPlayer; повторы делает загрузчик, плеер получает уже окончательную ошибку. */
    fun mediaSource(): MediaSource = ProgressiveMediaSource.Factory(DataSource.Factory { StreamDataSource(downloader.reader()) })
        .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long = C.TIME_UNSET
        })
        .createMediaSource(MediaItem.fromUri(Uri.EMPTY))

    /** Доля файла, до которой данные загружены без пропусков, начиная с места [from]. */
    fun downloadedFraction(from: Float = 0f): Float = downloader.downloadedFraction(from)

    /** Ждёт полного файла; null при ошибке загрузки или закрытии источника. */
    suspend fun awaitFile(): File? =
        (state.first { it != VideoStreamState.Streaming } as? VideoStreamState.Ready)?.file

    /** Продолжает загрузку после ошибки, в других состояниях ничего не делает. */
    fun retry() = downloader.retry()

    override fun close() = downloader.close()

    class Factory @Inject constructor(
        private val gateway: FileMediaGateway,
        private val transport: MediaHttpTransport,
    ) {
        fun create(fileId: String, originServer: String = "", sessionToken: MediaSessionToken): VideoStreamSource =
            VideoStreamSource(fileId, originServer, sessionToken, gateway, transport)
    }
}

private class CacheStorage(private val cacheKey: String, private val scopeId: String) : VideoStreamStorage {
    private var writeToken: MediaCacheWriteToken? = null

    override fun create(): File {
        val token = FileCache.captureWriteToken(cacheKey, scopeId) ?: throw IOException("Media session is closed")
        writeToken = token
        return FileCache.createStaging(token)
    }

    override fun publish(file: File): File = FileCache.publishStaging(file, requireNotNull(writeToken))

    override fun discard(file: File) = FileCache.discardStaging(file)
}

@OptIn(UnstableApi::class)
private class StreamDataSource(
    private val reader: VideoStreamDownloader.Reader,
) : BaseDataSource(/* isNetwork = */ true) {
    private var uri: Uri? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val available = reader.open(dataSpec.position)
        if (available < 0L) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else dataSpec.length
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = reader.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (count < 0) return C.RESULT_END_OF_INPUT
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        reader.close()
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
