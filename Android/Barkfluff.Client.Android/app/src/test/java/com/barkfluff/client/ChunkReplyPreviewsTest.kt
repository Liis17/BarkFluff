package com.barkfluff.client

import barkfluff.shared.Shared
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkReplyPreviewsTest {

    private fun preview(id: Long, text: String, deleted: Boolean = false): Shared.ReplyInfo =
        Shared.ReplyInfo.newBuilder().setMessageId(id).setTextPreview(text).setIsDeleted(deleted).build()

    @Test
    fun deletedOriginalReplacesOldQuoteTextAfterRefresh() {
        val shown = mutableMapOf(7L to preview(3L, "старый текст"))

        val changed = shown.replaceChunkReplyPreviews(mapOf(7L to preview(3L, "", deleted = true)))

        assertTrue(changed)
        assertTrue(shown.getValue(7L).isDeleted)
        assertEquals("", shown.getValue(7L).textPreview)
    }

    @Test
    fun quotesOutsideFreshResultAreDropped() {
        val shown = mutableMapOf(7L to preview(3L, "a"), 8L to preview(4L, "b"))

        val changed = shown.replaceChunkReplyPreviews(mapOf(8L to preview(4L, "b")))

        assertTrue(changed)
        assertEquals(setOf(8L), shown.keys)
    }

    @Test
    fun identicalResultReportsNoChange() {
        val shown = mutableMapOf(7L to preview(3L, "a"))

        assertFalse(shown.replaceChunkReplyPreviews(mapOf(7L to preview(3L, "a"))))
        assertEquals(mapOf(7L to preview(3L, "a")), shown)
    }
}
