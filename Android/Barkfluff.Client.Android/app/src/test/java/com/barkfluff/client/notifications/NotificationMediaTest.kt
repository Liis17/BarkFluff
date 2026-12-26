package com.barkfluff.client.notifications

import barkfluff.shared.Shared.MessageAttachmentType
import com.barkfluff.client.domain.media.AutoDownloadMode
import com.barkfluff.client.domain.media.AutoDownloadNetwork
import com.barkfluff.client.domain.media.AutoDownloadSettings
import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationMediaTest {
    private val input = RegularNotificationInput(
        "account", "chat", 1, 2, "", "", false, 1, "", "image",
        fileId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
        previewFileId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb",
        originServer = "remote.example",
    )
    private var now = 0L
    private val store = NotificationMediaStore { now }
    private val data = NotificationMediaData(byteArrayOf(1), "image/webp")

    @Test
    fun onlyDistinctPreviewIdsOnTheOwningNodeAreNetworkCandidates() {
        for (kind in listOf("image", "video", "gif")) {
            val media = requireNotNull(NotificationAttachment.from(input.copy(attachmentKind = kind)))
            assertEquals(input.previewFileId, media.remotePreviewId)
            assertEquals(input.originServer, media.origin)
        }
        for (unsafe in listOf("", input.fileId.uppercase(), "https://remote.example/file", "../file")) {
            assertNull(NotificationAttachment.from(input.copy(previewFileId = unsafe))?.remotePreviewId)
        }
        assertNull(NotificationAttachment.from(input.copy(originServer = "remote/file")))
        assertNull(NotificationAttachment.from(input.copy(fileId = "")))
        assertNull(NotificationAttachment.from(input.copy(scopeId = "")))
        assertNull(NotificationAttachment.from(input.copy(chatId = "")))
    }

    @Test
    fun autoDownloadUsesTheAttachmentTypeAndRequiresKnownAllowedSize() {
        val settings = AutoDownloadSettings()
        val video = input.copy(attachmentKind = "video", attachmentSize = 1024)
        val media = requireNotNull(NotificationAttachment.from(video))
        assertTrue(media.mayDownload(settings, AutoDownloadNetwork.WIFI))
        assertFalse(media.mayDownload(settings, AutoDownloadNetwork.OTHER))
        assertFalse(media.mayDownload(settings, AutoDownloadNetwork.UNAVAILABLE))
        val manual = AutoDownloadSettings(mapOf(MessageAttachmentType.VIDEO to AutoDownloadMode.MANUAL))
        assertFalse(media.mayDownload(manual, AutoDownloadNetwork.WIFI))
        for (size in listOf(0L, settings.maxBytes + 1)) {
            val blocked = requireNotNull(NotificationAttachment.from(video.copy(attachmentSize = size)))
            assertFalse(blocked.mayDownload(settings, AutoDownloadNetwork.WIFI))
        }
    }

    @Test
    fun stickersAndVoiceAreLocalOnlyAndUnsupportedKindsFallBackToText() {
        for (kind in listOf("sticker", "voice")) {
            val media = requireNotNull(NotificationAttachment.from(input.copy(attachmentKind = kind)))
            assertNull(media.remotePreviewId)
        }
        for (kind in listOf("audio", "document", "", "unknown")) {
            assertNull(NotificationAttachment.from(input.copy(attachmentKind = kind)))
        }
    }

    @Test
    fun byteLimitAppliesEvenWithoutAContentLengthAndRejectsTruncation() {
        val content = ByteArray(MAX_PREVIEW_BYTES + 1)
        val unknown = ByteArrayInputStream(content)
        assertNull(readPreviewBytes(unknown, -1))
        assertEquals(1, unknown.available())
        val declared = ByteArrayInputStream(content)
        assertNull(readPreviewBytes(declared, content.size.toLong()))
        assertEquals(content.size, declared.available())
        val exact = content.copyOf(MAX_PREVIEW_BYTES)
        assertArrayEquals(exact, readPreviewBytes(exact.inputStream(), exact.size.toLong()))
        val small = byteArrayOf(1, 2, 3)
        assertArrayEquals(small, readPreviewBytes(small.inputStream(), -1))
        assertNull(readPreviewBytes(small.inputStream(), 4))
        assertNull(readPreviewBytes(small.inputStream(), 2))
        assertNull(readPreviewBytes(ByteArray(0).inputStream(), -1))
    }

    @Test
    fun boundsRejectInvalidOrExcessiveImagesBeforeAllocatingPixels() {
        assertNull(previewSampleSize(0, 1024))
        assertNull(previewSampleSize(Int.MAX_VALUE, Int.MAX_VALUE))
        assertNull(previewSampleSize(8192, 8192))
        assertEquals(1, previewSampleSize(512, 1))
        assertEquals(2, previewSampleSize(300, 513))
        assertEquals(8, previewSampleSize(4096, 4096))
    }

    @Test
    fun revokeInvalidatesQueuedWorkAndKeepsUnrelatedChatsAndAccounts() {
        store.begin("pending", "a", "chat")
        store.begin("other", "a", "other")
        store.begin("second", "b", "chat")
        store.publish("other", data) { true }
        store.publish("second", data) { true }
        assertTrue(store.pending("pending"))
        assertTrue(store.revoke("a", "chat").isEmpty())
        assertFalse(store.pending("pending"))
        store.publish("pending", data) { true }
        assertNull(store.get("pending"))
        assertSame(data, store.get("other"))
        assertEquals(listOf("other"), store.revoke("a", null))
        assertNull(store.get("other"))
        assertSame(data, store.get("second"))
    }

    @Test
    fun revocationDuringSessionCheckCannotReturnPreviouslySelectedBytes() {
        store.begin("uri", "a", "chat")
        store.publish("uri", data) {
            store.revoke("a", "chat")
            true
        }
        assertNull(store.get("uri"))
    }

    @Test
    fun everyReadChecksExactUriLockAndExpiry() {
        var locked = false
        store.begin("uri", "a", "chat")
        store.publish("uri", data) { !locked }
        assertSame(data, store.get("uri"))
        assertNull(store.get("uri/other"))
        assertNull(store.get("uri?key=value"))
        locked = true
        assertNull(store.get("uri"))
        locked = false
        now = NotificationMediaStore.LIFETIME_MILLIS
        assertNull(store.get("uri"))
    }

    @Test
    fun boundedStoreReturnsEvictedGrantForCleanup() {
        for (id in 1..17) {
            store.begin(id.toString(), "a", "chat")
            val evicted = store.publish(id.toString(), data) { true }
            if (id == 17) assertEquals("1", evicted) else assertNull(evicted)
        }
        assertNull(store.get("1"))
        assertSame(data, store.get("17"))
    }
}
