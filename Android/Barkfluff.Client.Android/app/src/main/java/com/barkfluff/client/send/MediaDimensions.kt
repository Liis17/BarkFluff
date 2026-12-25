package com.barkfluff.client.send

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import com.barkfluff.client.cache.OutgoingAttachmentKind
import java.io.File

data class MediaDimensions(val width: Int, val height: Int) {
    val isKnown: Boolean get() = width > 0 && height > 0

    companion object {
        val Unknown = MediaDimensions(0, 0)

        fun oriented(width: Int, height: Int, rotationDegrees: Int): MediaDimensions {
            if (width <= 0 || height <= 0) return Unknown
            return if (rotationDegrees.mod(360) in setOf(90, 270)) {
                MediaDimensions(height, width)
            } else {
                MediaDimensions(width, height)
            }
        }
    }
}

/** Reads dimensions once from staged media so progress snapshots never inspect files on the UI thread. */
internal object MediaDimensionsReader {
    fun read(path: String, kind: OutgoingAttachmentKind): MediaDimensions {
        val file = File(path)
        if (!file.isFile) return MediaDimensions.Unknown
        return when (kind) {
            OutgoingAttachmentKind.RAW_IMAGE,
            OutgoingAttachmentKind.EDITED_IMAGE -> readImage(file)
            OutgoingAttachmentKind.VIDEO -> readVideo(file)
            else -> MediaDimensions.Unknown
        }
    }

    private fun readImage(file: File): MediaDimensions {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return MediaDimensions.Unknown
        val rotation = runCatching { ExifInterface(file).getRotationDegrees() }.getOrDefault(0)
        return MediaDimensions.oriented(options.outWidth, options.outHeight, rotation)
    }

    private fun readVideo(file: File): MediaDimensions {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            MediaDimensions.oriented(width, height, rotation)
        } catch (_: Exception) {
            MediaDimensions.Unknown
        } finally {
            runCatching { retriever.release() }
        }
    }
}

internal fun applyKnownOutgoingMediaDimensions(
    attachments: List<barkfluff.shared.Shared.MessageAttachment>,
    dimensionsByFileId: Map<String, MediaDimensions>,
): List<barkfluff.shared.Shared.MessageAttachment> = attachments.map { attachment ->
    if (attachment.imageWidth > 0 && attachment.imageHeight > 0) return@map attachment
    val isMedia = attachment.type == barkfluff.shared.Shared.MessageAttachmentType.IMAGE ||
        attachment.type == barkfluff.shared.Shared.MessageAttachmentType.GIF ||
        attachment.type == barkfluff.shared.Shared.MessageAttachmentType.VIDEO
    val dimensions = if (isMedia) dimensionsByFileId[attachment.fileId] else null
    if (dimensions?.isKnown != true) attachment else attachment.toBuilder()
        .setImageWidth(dimensions.width)
        .setImageHeight(dimensions.height)
        .build()
}
