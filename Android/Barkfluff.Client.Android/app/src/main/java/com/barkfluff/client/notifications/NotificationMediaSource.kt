package com.barkfluff.client.notifications

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import barkfluff.shared.Shared.MessageAttachmentType
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.barkfluff.client.domain.media.AutoDownloadNetwork
import com.barkfluff.client.domain.media.AutoDownloadPolicy
import com.barkfluff.client.domain.media.AutoDownloadSettings
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.ImageLoadHelper
import com.barkfluff.client.utils.MediaSessionGate
import java.io.ByteArrayOutputStream
import java.io.File

internal class NotificationAttachment private constructor(
    private val type: MessageAttachmentType,
    private val fileId: String,
    private val previewId: String?,
    val origin: String,
    private val size: Long,
) {
    val remotePreviewId: String?
        get() = when (type) {
            MessageAttachmentType.IMAGE, MessageAttachmentType.GIF, MessageAttachmentType.VIDEO -> previewId
            else -> null
        }

    fun mayDownload(settings: AutoDownloadSettings, network: AutoDownloadNetwork): Boolean =
        remotePreviewId != null && AutoDownloadPolicy.mayStart(settings, type, size, network)

    @OptIn(ExperimentalCoilApi::class)
    fun cached(context: Context, scopeId: String): NotificationMediaData? {
        if (type == MessageAttachmentType.VOICE) {
            return FileCache.getFile(FileCache.cacheKey(fileId, origin), scopeId)?.let { localMedia(it, true) }
        }
        val loaders = listOf(AvatarLoader.getImageLoader(context), context.imageLoader).distinct()
        for (id in listOfNotNull(previewId, fileId)) {
            val key = FileCache.cacheKey(id, origin)
            val coilKey = MediaSessionGate.attachmentCacheKey(scopeId, key)
            for (loader in loaders) {
                ImageLoadHelper.peekMemory(loader, coilKey)?.let { bitmap ->
                    encodeThumbnail(bitmap)?.let { return it }
                }
            }
            val video = id == fileId && type == MessageAttachmentType.VIDEO
            FileCache.getFile(key, scopeId)?.let { file ->
                cachedThumbnail(file, video)?.let { return it }
            }
            for (loader in loaders) {
                loader.diskCache?.openSnapshot(coilKey)?.use { snapshot ->
                    cachedThumbnail(snapshot.data.toFile(), video)?.let { return it }
                }
            }
        }
        return null
    }

    companion object {
        // Files issues GUIDs. Require a canonical spelling to exclude URL/path inputs and ID aliases.
        private val guid = Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")

        fun from(input: RegularNotificationInput): NotificationAttachment? {
            if (input.scopeId.isBlank() || input.chatId.isBlank() || input.messageId <= 0 ||
                !guid.matches(input.fileId) || input.originServer.length > 255 ||
                input.originServer.any { it.isWhitespace() || it.isISOControl() || it in "/\\?#@" }
            ) return null
            val type = when (input.attachmentKind.lowercase()) {
                "image" -> MessageAttachmentType.IMAGE
                "gif" -> MessageAttachmentType.GIF
                "video" -> MessageAttachmentType.VIDEO
                "sticker" -> MessageAttachmentType.STICKER
                "voice" -> MessageAttachmentType.VOICE
                else -> return null
            }
            val preview = input.previewFileId.takeIf { guid.matches(it) && !it.equals(input.fileId, true) }
            return NotificationAttachment(type, input.fileId, preview, input.originServer, input.attachmentSize)
        }
    }
}

private fun cachedThumbnail(file: File, video: Boolean): NotificationMediaData? {
    if (video) return localMedia(file, false)
    val bytes = file.inputStream().use { readPreviewBytes(it, it.channel.size()) } ?: return null
    return decodeNotificationImage(bytes)
}

private fun localMedia(file: File, voice: Boolean): NotificationMediaData? = file.inputStream().use { input ->
    val length = input.channel.size()
    if (length !in 1..MAX_PREVIEW_BYTES.toLong()) return null
    MediaMetadataRetriever().use { metadata ->
        metadata.setDataSource(input.fd, 0, length)
        if (voice) {
            if (metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != "yes" ||
                metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            ) return null
            val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            val mime = when (val type = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)) {
                "application/ogg", "audio/ogg" -> "audio/ogg"
                "audio/mp4", "audio/mpeg", "audio/webm", "audio/opus", "audio/aac" -> type
                else -> return NotificationMediaData(ByteArray(0), null, duration)
            }
            input.channel.position(0)
            val bytes = readPreviewBytes(input, length) ?: return null
            return NotificationMediaData(bytes, mime, duration)
        }
        val width = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
        val height = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
        val sample = previewSampleSize(width, height) ?: return null
        val bitmap = metadata.getScaledFrameAtTime(
            0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            (width / sample).coerceAtLeast(1), (height / sample).coerceAtLeast(1),
        ) ?: return null
        return try { encodeThumbnail(bitmap) } finally { bitmap.recycle() }
    }
}

internal fun decodeNotificationImage(bytes: ByteArray): NotificationMediaData? {
    if (bytes.isEmpty() || bytes.size > MAX_PREVIEW_BYTES) return null
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    options.inSampleSize = previewSampleSize(options.outWidth, options.outHeight) ?: return null
    options.inJustDecodeBounds = false
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    return try { encodeThumbnail(bitmap) } finally { bitmap.recycle() }
}

// Always re-encode a single frame, including GIF and animated WebP. Coil owns its cached bitmaps.
private fun encodeThumbnail(bitmap: Bitmap): NotificationMediaData? {
    if (bitmap.isRecycled) return null
    val sample = previewSampleSize(bitmap.width, bitmap.height) ?: return null
    val scaled = if (sample == 1) bitmap else Bitmap.createScaledBitmap(
        bitmap, (bitmap.width / sample).coerceAtLeast(1), (bitmap.height / sample).coerceAtLeast(1), true,
    )
    return try {
        val output = ByteArrayOutputStream()
        if (!scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 82, output) || output.size() !in 1..MAX_PREVIEW_BYTES) null
        else NotificationMediaData(output.toByteArray(), "image/webp")
    } finally {
        if (scaled !== bitmap) scaled.recycle()
    }
}
