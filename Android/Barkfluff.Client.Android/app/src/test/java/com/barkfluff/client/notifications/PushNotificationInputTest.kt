package com.barkfluff.client.notifications

import org.junit.Assert.*
import org.junit.Test

class PushNotificationInputTest {
    private val data = mapOf(
        "type" to "message_edited", "message_text" to "updated", "history_revision" to "8000000000",
        "edited_at" to "1700000000999", "sent_at" to "1700000000123",
        "content_type" to "1", "attachment_count" to "2", "attachment_size" to "5678912345",
        "file_id" to "full", "preview_file_id" to "small", "origin_server" to "other.example",
    )

    @Test fun editWithoutSenderPreservesVersionAndAttachmentMetadata() {
        val edit = data.notificationPreview("scope", "chat", 91, 123, "unknown")!!
        assertEquals(8_000_000_000, edit.historyRevision)
        assertEquals(1_700_000_000_999, edit.editedAtMillis)
        assertEquals(1_700_000_000_123, edit.timestampMillis)
        assertTrue(edit.senderNameIsFallback)
        assertFalse(edit.contentIsComplete)
        assertEquals("image", edit.attachmentKind)
        assertEquals(2, edit.attachmentCount)
        assertEquals("full", edit.fileId)
        assertEquals("small", edit.previewFileId)
        assertEquals(5_678_912_345, edit.attachmentSize)
        assertEquals("other.example", edit.originServer)
        assertNull((data - "history_revision" - "edited_at").notificationPreview("scope", "chat", 91, 123, "unknown"))
    }

    @Test fun pushCacheUsesOriginalMessageTimeAndContentRevision() {
        val text = data + mapOf("type" to "new_message", "attachment_count" to "0", "content_type" to "0",
            "sender_id" to "7", "message_id" to "91")
        val message = pushedMessageForCache(text, 9, 2000)!!
        assertEquals(1_700_000_000_123, message.sentAt.notificationMillis())
        assertEquals(1_700_000_000_999, message.editedAt.notificationMillis())
        assertTrue(message.isEdited)
        assertEquals(8_000_000_000, message.historyRevision)
        assertTrue(message.isPushPreview())
        assertEquals(1_700_000_000_000L, pushSentAtMillis(mapOf("sent_at" to "1700000000"), 2000))
        assertNull(pushedMessageForCache(text + ("sent_at" to "bad"), 9, 2000))
    }
}
