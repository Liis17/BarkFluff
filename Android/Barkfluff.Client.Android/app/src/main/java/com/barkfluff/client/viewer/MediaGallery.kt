package com.barkfluff.client.viewer

import android.content.Intent
import barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo
import barkfluff.shared.Shared
import com.barkfluff.client.chat.MessageRowUi
import com.barkfluff.client.chat.MessageType
import com.barkfluff.client.chat.orderedForwards
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.FileSaveUtils

enum class MediaKind { IMAGE, GIF, VIDEO }

/**
 * Страница просмотрщика. [messageId] — сообщение, в котором медиа показано, к нему ведёт переход.
 * [sourceMessageId] — сообщение, которое пересылается: у вложенного медиа это оригинал, возможно
 * из другого чата. 0 означает, что действие недоступно. [originServer] заполнен только у видео
 * с другой ноды.
 */
data class MediaGalleryItem(
    val fileId: String,
    val previewFileId: String,
    val fileName: String,
    val kind: MediaKind,
    val messageId: Long,
    val sourceMessageId: Long,
    val originServer: String = "",
) {
    /** Ключ файла в кеше: одинаковые fileId разных нод не смешиваются. */
    val cacheKey: String get() = FileCache.cacheKey(fileId, originServer)

    val previewId: String? get() = previewFileId.takeIf { it.isNotBlank() && it != fileId }
}

/** Место нажатой ячейки в строке чата: блок 0 — свои вложения, дальше пересланные по порядку. */
data class MediaCellAnchor(val messageId: Long, val block: Int, val position: Int)

data class MediaGallery(val items: List<MediaGalleryItem>, val startIndex: Int) {

    /** Ограничивает размер Intent, оставляя выбранный элемент внутри окна. */
    fun limited(limit: Int = MAX_ITEMS): MediaGallery {
        if (items.size <= limit) return this
        val from = (startIndex - limit / 2).coerceIn(0, items.size - limit)
        return MediaGallery(items.subList(from, from + limit), startIndex - from)
    }

    fun writeTo(intent: Intent) {
        intent.putStringArrayListExtra(EXTRA_FILE_IDS, ArrayList(items.map { it.fileId }))
        intent.putStringArrayListExtra(EXTRA_PREVIEW_IDS, ArrayList(items.map { it.previewFileId }))
        intent.putStringArrayListExtra(EXTRA_FILE_NAMES, ArrayList(items.map { it.fileName }))
        intent.putExtra(EXTRA_KINDS, items.map { it.kind.ordinal }.toIntArray())
        intent.putExtra(EXTRA_MESSAGE_IDS, items.map { it.messageId }.toLongArray())
        intent.putExtra(EXTRA_SOURCE_MESSAGE_IDS, items.map { it.sourceMessageId }.toLongArray())
        intent.putStringArrayListExtra(EXTRA_ORIGIN_SERVERS, ArrayList(items.map { it.originServer }))
        intent.putExtra(EXTRA_START_INDEX, startIndex)
    }

    companion object {
        const val MAX_ITEMS = 200
        private const val EXTRA_FILE_IDS = "gallery_file_ids"
        private const val EXTRA_PREVIEW_IDS = "gallery_preview_ids"
        private const val EXTRA_FILE_NAMES = "gallery_file_names"
        private const val EXTRA_KINDS = "gallery_kinds"
        private const val EXTRA_MESSAGE_IDS = "gallery_message_ids"
        private const val EXTRA_SOURCE_MESSAGE_IDS = "gallery_source_message_ids"
        private const val EXTRA_ORIGIN_SERVERS = "gallery_origin_servers"
        private const val EXTRA_START_INDEX = "gallery_start_index"

        fun readFrom(intent: Intent): MediaGallery {
            val fileIds = intent.getStringArrayListExtra(EXTRA_FILE_IDS).orEmpty()
            val previewIds = intent.getStringArrayListExtra(EXTRA_PREVIEW_IDS).orEmpty()
            val fileNames = intent.getStringArrayListExtra(EXTRA_FILE_NAMES).orEmpty()
            val kinds = intent.getIntArrayExtra(EXTRA_KINDS) ?: IntArray(0)
            val messageIds = intent.getLongArrayExtra(EXTRA_MESSAGE_IDS) ?: LongArray(0)
            val sourceIds = intent.getLongArrayExtra(EXTRA_SOURCE_MESSAGE_IDS) ?: LongArray(0)
            val originServers = intent.getStringArrayListExtra(EXTRA_ORIGIN_SERVERS).orEmpty()
            val items = fileIds.mapIndexed { index, fileId ->
                MediaGalleryItem(
                    fileId, previewIds[index], fileNames[index], MediaKind.entries[kinds[index]],
                    messageIds[index], sourceIds[index], originServers[index],
                )
            }
            return MediaGallery(
                items,
                intent.getIntExtra(EXTRA_START_INDEX, 0).coerceIn(0, items.lastIndex.coerceAtLeast(0)),
            )
        }

        fun single(item: MediaGalleryItem) = MediaGallery(listOf(item), 0)

        fun fromDocument(
            attachment: Shared.MessageAttachment,
            mimeType: String = FileSaveUtils.getMimeType(attachment.fileName),
        ): MediaGallery? {
            if (attachment.type != Shared.MessageAttachmentType.DOCUMENT) return null
            val kind = when {
                mimeType == "image/gif" -> MediaKind.GIF
                mimeType.startsWith("image/") -> MediaKind.IMAGE
                mimeType.startsWith("video/") -> MediaKind.VIDEO
                else -> return null
            }
            return single(MediaGalleryItem(attachment.fileId, "", attachment.fileName, kind, 0L, 0L))
        }

        /**
         * Медиа загруженных сообщений в порядке показа. Если строка уже исчезла или изменилась,
         * открывается только [clicked].
         */
        fun fromRows(
            rows: List<MessageRowUi>,
            anchor: MediaCellAnchor,
            clicked: MediaGalleryItem,
        ): MediaGallery {
            val items = ArrayList<MediaGalleryItem>()
            var start = -1
            for (row in rows) {
                if (row.type != MessageType.MESSAGE || row.messageId <= 0L) continue
                mediaBlocks(row).forEachIndexed { block, media ->
                    if (row.messageId == anchor.messageId && block == anchor.block &&
                        media.getOrNull(anchor.position)?.fileId == clicked.fileId
                    ) start = items.size + anchor.position
                    items += media
                }
            }
            return if (start < 0) single(clicked) else MediaGallery(items, start).limited()
        }

        fun fromAttachments(infos: List<ChatAttachmentInfo>, clicked: ChatAttachmentInfo, canOpenMessage: Boolean): MediaGallery {
            val media = infos.mapNotNull { info ->
                info.attachment.toGalleryItem(if (canOpenMessage) info.messageId else 0L, info.messageId)?.let { info to it }
            }
            return MediaGallery(
                media.map { it.second },
                media.indexOfFirst { it.first == clicked }.coerceAtLeast(0),
            ).limited()
        }

        private fun mediaBlocks(row: MessageRowUi): List<List<MediaGalleryItem>> {
            val own = row.attachments.mapNotNull { it.toGalleryItem(row.messageId, row.messageId) }
            val forwarded = row.attachments.orderedForwards()
                .map { data -> data.attachmentsList.mapNotNull { it.toGalleryItem(row.messageId, data.originalMessageId) } }
            return listOf(own) + forwarded
        }
    }
}

/** null, если вложение не показывается в просмотрщике. */
fun Shared.MessageAttachment.toGalleryItem(messageId: Long, sourceMessageId: Long): MediaGalleryItem? {
    val kind = when (type) {
        Shared.MessageAttachmentType.IMAGE -> MediaKind.IMAGE
        Shared.MessageAttachmentType.GIF -> MediaKind.GIF
        Shared.MessageAttachmentType.VIDEO -> MediaKind.VIDEO
        else -> return null
    }
    return MediaGalleryItem(
        fileId, previewFileId, fileName, kind, messageId, sourceMessageId,
        originServer = if (kind == MediaKind.VIDEO) originServer else "",
    )
}

/** Новые сообщения первыми, вложения одного сообщения в исходном порядке. */
val mediaTabOrder: Comparator<ChatAttachmentInfo> =
    compareByDescending<ChatAttachmentInfo> { it.sentAt.seconds }
        .thenByDescending { it.sentAt.nanos }
        .thenByDescending { it.messageId }
        .thenBy { it.attachmentId }
