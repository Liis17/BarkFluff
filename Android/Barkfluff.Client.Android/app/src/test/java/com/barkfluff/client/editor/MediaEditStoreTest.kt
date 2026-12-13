package com.barkfluff.client.editor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaEditStoreTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun editedImageSurvivesStoreRecreationWithoutSavingBytesInInstanceState() {
        val directory = temporaryFolder.newFolder("media-edits")
        val original = MediaEditCache.EditedImage(
            bytes = byteArrayOf(4, 8, 15, 16, 23, 42),
            wasCropped = true,
            wasRotated = false,
            wasFlipped = true,
            wasDrawn = true,
        )

        MediaEditStore(directory).put("content://media/image/7", original)

        val restored = MediaEditStore(directory).get("content://media/image/7")
        assertTrue(MediaEditStore(directory).has("content://media/image/7"))
        assertArrayEquals(original.bytes, restored?.bytes)
        assertEquals(original.wasCropped, restored?.wasCropped)
        assertEquals(original.wasRotated, restored?.wasRotated)
        assertEquals(original.wasFlipped, restored?.wasFlipped)
        assertEquals(original.wasDrawn, restored?.wasDrawn)

        MediaEditStore(directory).clearAll()
        assertFalse(directory.exists())
    }
}
