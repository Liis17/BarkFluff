package com.barkfluff.client.data

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatBackgroundCropTest {

    @Test
    fun `default crop matches centerCrop`() {
        // Картинка 1000×1000 в view 400×800: centerCrop масштабирует до 800×800 и центрирует по ширине.
        val placement = chatBackgroundPlacement(400f, 800f, 1000f, 1000f, ChatBackgroundCrop.DEFAULT)
        assertEquals(0.8f, placement.scale, 1e-4f)
        assertEquals(-200f, placement.left, 1e-3f)
        assertEquals(0f, placement.top, 1e-3f)
    }

    @Test
    fun `placement keeps image covering the view at extreme focus`() {
        val placement = chatBackgroundPlacement(400f, 800f, 1000f, 1000f, ChatBackgroundCrop(1f, 0f, 1f))
        assertEquals(0f, placement.left, 1e-3f)
        assertEquals(0f, placement.top, 1e-3f)
        val right = chatBackgroundPlacement(400f, 800f, 1000f, 1000f, ChatBackgroundCrop(1f, 1f, 0.5f))
        assertEquals(-400f, right.left, 1e-3f)
    }

    @Test
    fun `scale is limited to range`() {
        val small = chatBackgroundPlacement(400f, 800f, 1000f, 1000f, ChatBackgroundCrop(0.2f))
        assertEquals(0.8f, small.scale, 1e-4f)
        val big = chatBackgroundPlacement(400f, 800f, 1000f, 1000f, ChatBackgroundCrop(10f))
        assertEquals(0.8f * ChatBackgroundCrop.MAX_SCALE, big.scale, 1e-4f)
    }

    @Test
    fun `pan moves focus opposite to finger and stays clamped`() {
        val crop = ChatBackgroundCrop(2f, 0.5f, 0.5f)
        // Показанная картинка 1600×1600: сдвиг пальца на 160px вправо уводит фокус на 0.1 влево.
        val panned = crop.panned(160f, 0f, 400f, 800f, 1000f, 1000f)
        assertEquals(0.4f, panned.focusX, 1e-4f)
        assertEquals(0.5f, panned.focusY, 1e-4f)
        val far = crop.panned(100_000f, 0f, 400f, 800f, 1000f, 1000f)
        assertEquals(0.125f, far.focusX, 1e-4f)
    }

    @Test
    fun `encode and decode round trip, corrupted value falls back to default`() {
        val crop = ChatBackgroundCrop(1.5f, 0.3f, 0.7f)
        assertEquals(crop, ChatBackgroundCrop.decode(crop.encode()))
        assertEquals(ChatBackgroundCrop.DEFAULT, ChatBackgroundCrop.decode("bad"))
        assertEquals(ChatBackgroundCrop.DEFAULT, ChatBackgroundCrop.decode(null))
    }
}
