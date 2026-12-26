package com.barkfluff.client

import barkfluff.files.FilesApiOuterClass.StickerInfo
import barkfluff.files.FilesApiOuterClass.UploadFileType
import barkfluff.shared.Shared
import com.barkfluff.client.send.rawImageUploadType
import com.barkfluff.client.stickers.StickerPackSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickMediaTest {
    private fun sticker(id: String) = QuickMedia.Sticker(
        StickerInfo.newBuilder().setId(id).setFileId("file-$id").build()
    )

    @Test
    fun webpPhotosUseImagePreparationWithoutChangingLegacyStickerHandling() {
        assertEquals(UploadFileType.MESSAGE_ATTACHMENT_IMAGE, rawImageUploadType("image/webp", false, webpAsPhoto = true))
        assertEquals(UploadFileType.MESSAGE_ATTACHMENT_STICKER, rawImageUploadType("image/webp", false, webpAsPhoto = false))
    }

    @Test
    fun sendingAsFileOverridesWebpHandling() {
        for (asPhoto in listOf(true, false)) {
            assertEquals(UploadFileType.MESSAGE_ATTACHMENT_DOCUMENT, rawImageUploadType("image/webp", true, asPhoto))
        }
    }

    @Test
    fun onlyLastPreviewedItemCanBeSentOnce() {
        val selection = QuickMediaSelection()
        val first = sticker("a")
        val second = sticker("b")
        assertNull(selection.finish(first))
        selection.move(first)
        selection.move(second)
        assertEquals(second, selection.finish(second))
        assertNull(selection.finish(second))
        selection.move(first)
        assertNull(selection.finish(second))
    }

    @Test
    fun cancelOrLeavingTheStripDropsSelection() {
        val selection = QuickMediaSelection()
        val item = sticker("a")
        selection.move(item)
        assertNull(selection.finish(null))
        assertNull(selection.finish(item))
        selection.move(item)
        selection.move(null)
        assertNull(selection.finish(item))
    }

    @Test
    fun recentsRespectUserOrderAndSkipMissingOrUnavailableStickers() {
        val a = sticker("a")
        val b = sticker("b")
        val invalid = StickerInfo.newBuilder().setId("bad").build()
        val packs = listOf(StickerPackSection("pack", "Pack", "", listOf(a.info, b.info, invalid, sticker("other").info)))
        val ids = listOf("b", "bad", "removed", "b", "a")
        assertEquals(listOf(b, a), recentQuickStickers(ids, packs))
        assertTrue(recentQuickStickers(emptyList(), packs).isEmpty())
        assertTrue(recentQuickStickers(ids, emptyList()).isEmpty())
    }

    @Test
    fun replyKeepsQuoteAndQueuesOnlyTheSelectedSticker() {
        val quote = Shared.ReplyQuote.newBuilder().setText("quote").setOffset(2).build()
        val reply = PendingReply(42L, 1L, null, "a quote", emptyList(), quote)
        assertTrue(ComposerState(pendingReply = reply).allowsQuickMedia())
        val job = sticker("b").job("chat", "Chat", reply)
        assertEquals(42L, job.replyId)
        assertEquals(quote, job.replyQuote)
        assertEquals(listOf("file-b"), job.existingFileIds)
        assertTrue(job.text.isEmpty())
        assertTrue(job.attachments.isEmpty())
    }

    @Test
    fun draftEditAttachmentAndBusyComposerBlockQuickSend() {
        val empty = ComposerState()
        assertTrue(empty.allowsQuickMedia())
        listOf(
            empty.copy(text = "draft"),
            empty.copy(text = " "),
            empty.copy(pendingEdit = PendingEdit(1L, "", listOf("file"))),
            empty.copy(attachmentPaths = listOf("image")),
            empty.copy(voiceSourcePath = "voice"),
            empty.copy(isVoiceStaging = true),
            empty.copy(isSending = true),
            empty.copy(isRestoring = true),
            empty.copy(isRestoringAttachments = true),
        ).forEach { assertFalse(it.allowsQuickMedia()) }
    }
}
