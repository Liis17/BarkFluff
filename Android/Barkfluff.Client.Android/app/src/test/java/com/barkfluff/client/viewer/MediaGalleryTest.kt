package com.barkfluff.client.viewer

import barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo
import barkfluff.shared.Shared
import barkfluff.shared.Shared.MessageAttachmentType
import com.barkfluff.client.chat.MessageRowUi
import com.barkfluff.client.adapter.forwardsWithVoiceOffsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaGalleryTest {

    @Test
    fun `photos gifs and videos keep message and album order`() {
        val rows = listOf(
            row(1, media("a", MessageAttachmentType.IMAGE), media("b", MessageAttachmentType.VIDEO)),
            MessageRowUi.createDateSeparator("today"),
            row(2, media("doc", MessageAttachmentType.DOCUMENT), media("c", MessageAttachmentType.GIF)),
            row(3, media("d", MessageAttachmentType.VIDEO), media("e", MessageAttachmentType.IMAGE)),
        )

        val gallery = open(rows, MediaCellAnchor(2, 0, 0), "c")

        assertEquals(listOf("a", "b", "c", "d", "e"), gallery.items.map { it.fileId })
        assertEquals(
            listOf(MediaKind.IMAGE, MediaKind.VIDEO, MediaKind.GIF, MediaKind.VIDEO, MediaKind.IMAGE),
            gallery.items.map { it.kind },
        )
        assertEquals(2, gallery.startIndex)
    }

    @Test
    fun `original file id is never used as a preview`() {
        assertNull(item("a").previewId)
        assertNull(item("a").copy(previewFileId = "a").previewId)
        assertEquals("small", item("a").copy(previewFileId = "small").previewId)
    }

    @Test
    fun `start is the tapped cell even when the same file repeats`() {
        val same = media("same", MessageAttachmentType.IMAGE)
        val rows = listOf(row(1, same, same), row(2, same, same))

        assertEquals(3, open(rows, MediaCellAnchor(2, 0, 1), "same").startIndex)
    }

    @Test
    fun `forwarded media follows own media and keeps both message ids`() {
        val rows = listOf(
            row(
                10,
                forwarded(original = 700, order = 2, media("second", MessageAttachmentType.VIDEO)),
                forwarded(original = 700, order = 1, media("first", MessageAttachmentType.IMAGE)),
                media("own", MessageAttachmentType.IMAGE),
            ),
        )

        val gallery = open(rows, MediaCellAnchor(10, 2, 0), "second")

        assertEquals(listOf("own", "first", "second"), gallery.items.map { it.fileId })
        assertEquals(listOf(10L, 10L, 10L), gallery.items.map { it.messageId })
        assertEquals(listOf(10L, 700L, 700L), gallery.items.map { it.sourceMessageId })
        assertEquals(2, gallery.startIndex)
    }

    @Test
    fun `forwarded media blocks include voice only forwards and are independent of voice offsets`() {
        val voice = media("voice", MessageAttachmentType.VOICE)
        val audio = media("audio", MessageAttachmentType.AUDIO)
        val row = row(
            10,
            forwarded(703, 3, media("video", MessageAttachmentType.VIDEO), voice, media("gif", MessageAttachmentType.GIF)),
            media("own", MessageAttachmentType.IMAGE), voice,
            forwarded(701, 1, voice, audio, voice, voice),
            forwarded(702, 2, audio, media("photo", MessageAttachmentType.IMAGE)),
        )

        val gallery = open(listOf(row), MediaCellAnchor(10, 3, 1), "gif")

        assertEquals(listOf(1, 4, 4), row.attachments.forwardsWithVoiceOffsets().map { it.second })
        assertEquals(listOf("own", "photo", "video", "gif"), gallery.items.map { it.fileId })
        assertEquals(3, gallery.startIndex)
        assertEquals(703L, gallery.items[gallery.startIndex].sourceMessageId)
    }

    @Test
    fun `media documents open alone without jump or forwarding and other files stay external`() {
        val doc = media("doc", MessageAttachmentType.DOCUMENT).toBuilder().setFileName("file").build()
        for ((mime, kind) in listOf("image/png" to MediaKind.IMAGE, "image/gif" to MediaKind.GIF, "video/mp4" to MediaKind.VIDEO)) {
            val gallery = MediaGallery.fromDocument(doc, mime)!!
            assertEquals(0, gallery.startIndex)
            assertEquals(MediaGalleryItem("doc", "", "file", kind, 0L, 0L), gallery.items.single())
        }
        assertNull(MediaGallery.fromDocument(doc, "application/pdf"))
        assertNull(MediaGallery.fromDocument(media("sticker", MessageAttachmentType.STICKER), "image/webp"))
    }

    @Test
    fun `unsent rows are skipped`() {
        val rows = listOf(
            row(1, media("sent", MessageAttachmentType.IMAGE)),
            row(-5, media("pending", MessageAttachmentType.IMAGE)),
        )

        assertEquals(listOf("sent"), open(rows, MediaCellAnchor(1, 0, 0), "sent").items.map { it.fileId })
    }

    @Test
    fun `changed row opens only the tapped media`() {
        val rows = listOf(row(1, media("new", MessageAttachmentType.IMAGE)))

        val gallery = open(rows, MediaCellAnchor(1, 0, 0), "old")

        assertEquals(listOf("old"), gallery.items.map { it.fileId })
        assertEquals(0, gallery.startIndex)
    }

    @Test
    fun `window keeps the selected item at both ends and in the middle`() {
        val items = (0 until 500).map { item("f$it") }
        for (start in listOf(0, 250, 499)) {
            val limited = MediaGallery(items, start).limited()

            assertEquals(MediaGallery.MAX_ITEMS, limited.items.size)
            assertEquals("f$start", limited.items[limited.startIndex].fileId)
        }
    }

    @Test
    fun `media tab keeps mixed album order with new messages first`() {
        val infos = listOf(
            info(message = 1, attachment = 11, seconds = 5, "old", MessageAttachmentType.IMAGE),
            info(message = 2, attachment = 23, seconds = 9, "photo3", MessageAttachmentType.IMAGE),
            info(message = 2, attachment = 21, seconds = 9, "photo1", MessageAttachmentType.IMAGE),
            info(message = 2, attachment = 22, seconds = 9, "video2", MessageAttachmentType.VIDEO),
            info(message = 3, attachment = 31, seconds = 9, "newer", MessageAttachmentType.GIF),
        ).sortedWith(mediaTabOrder)

        val gallery = MediaGallery.fromAttachments(infos, infos[2], canOpenMessage = true)

        assertEquals(listOf("newer", "photo1", "video2", "photo3", "old"), gallery.items.map { it.fileId })
        assertEquals("video2", gallery.items[gallery.startIndex].fileId)
        assertEquals(2L, gallery.items[gallery.startIndex].messageId)
    }

    @Test
    fun `media tab without a chat hides the jump but keeps forwarding`() {
        val info = info(message = 4, attachment = 41, seconds = 1, "f", MessageAttachmentType.IMAGE)

        val item = MediaGallery.fromAttachments(listOf(info), info, canOpenMessage = false).items.single()

        assertEquals(0L, item.messageId)
        assertEquals(4L, item.sourceMessageId)
    }

    @Test
    fun `only a video keeps its origin node`() {
        fun federated(fileId: String, type: MessageAttachmentType) =
            media(fileId, type).toBuilder().setOriginServer("node").build()

        val gallery = open(
            listOf(row(1, federated("v", MessageAttachmentType.VIDEO), federated("p", MessageAttachmentType.IMAGE))),
            MediaCellAnchor(1, 0, 0), "v",
        )

        assertEquals(listOf("node/v", "p"), gallery.items.map { it.cacheKey })
    }

    private fun open(rows: List<MessageRowUi>, anchor: MediaCellAnchor, fileId: String) =
        MediaGallery.fromRows(rows, anchor, item(fileId))

    private fun item(fileId: String) = MediaGalleryItem(fileId, "", "", MediaKind.IMAGE, 1L, 1L)

    private fun row(id: Long, vararg attachments: Shared.MessageAttachment) =
        MessageRowUi(messageId = id, senderId = 1, text = "", timestamp = 0, attachments = attachments.toList())

    private fun media(fileId: String, type: MessageAttachmentType): Shared.MessageAttachment =
        Shared.MessageAttachment.newBuilder().setFileId(fileId).setType(type).build()

    private fun forwarded(original: Long, order: Int, vararg media: Shared.MessageAttachment): Shared.MessageAttachment =
        Shared.MessageAttachment.newBuilder()
            .setType(MessageAttachmentType.FORWARDED_MESSAGE)
            .setForwardedMessage(
                Shared.ForwardedMessageAttachment.newBuilder()
                    .setOriginalMessageId(original)
                    .setOrder(order)
                    .addAllAttachments(media.toList())
            )
            .build()

    private fun info(message: Long, attachment: Long, seconds: Long, fileId: String, type: MessageAttachmentType) =
        ChatAttachmentInfo.newBuilder()
            .setMessageId(message)
            .setAttachmentId(attachment)
            .setAttachment(media(fileId, type))
            .setSentAt(com.google.protobuf.Timestamp.newBuilder().setSeconds(seconds))
            .build()
}
