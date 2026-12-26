package com.barkfluff.client.send

import android.net.Uri
import barkfluff.files.FilesApiOuterClass.UploadFileType
import com.barkfluff.client.QuickMedia
import org.junit.Assert.assertEquals
import org.junit.Test

class QuickMediaPhotoTest {
    @Test
    fun sameWebpUriUsesPhotoOnlyWhenExplicitlyChosenAsPhoto() {
        val uri = Uri.parse("content://media/external/images/media/42")
        val job = QuickMedia.Photo(uri).job("chat", "Chat", null)
        val quick = job.attachments.single() as AttachmentSpec.RawImage
        val legacy = AttachmentSpec.RawImage(uri)

        assertEquals(uri, quick.uri)
        assertEquals(UploadFileType.MESSAGE_ATTACHMENT_IMAGE, rawImageUploadType("image/webp", job.sendAsFile, quick.webpAsPhoto))
        assertEquals(UploadFileType.MESSAGE_ATTACHMENT_STICKER, rawImageUploadType("image/webp", false, legacy.webpAsPhoto))
    }
}
