package com.barkfluff.client.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaViewerTransitionTest {
    @Test
    fun croppedAlbumCellStartsAtTappedBoundsIncludingViewerInsets() {
        val start = mediaOpeningTransform(
            floatArrayOf(610f, 1320f, 300f, 200f, 400f, 200f), 10, 20, 1000, 2000,
        )!!
        assertEquals(250f, start.dx, 0.01f)
        assertEquals(400f, start.dy, 0.01f)
        assertEquals(0.4f, start.scale, 0.001f)
        assertEquals(300f, (1000 - 2 * start.insetX) * start.scale, 0.01f)
        assertEquals(200f, (2000 - 2 * start.insetY) * start.scale, 0.01f)
    }

    @Test
    fun portraitUsesDrawnSizeWithoutStretchingToCellWidth() {
        val start = mediaOpeningTransform(
            floatArrayOf(100f, 200f, 600f, 600f, 300f, 600f), 0, 0, 1000, 2000,
        )!!
        assertEquals(0.3f, start.scale, 0.001f)
        assertEquals(0f, start.insetX, 0.01f)
        assertEquals(0f, start.insetY, 0.01f)
    }

    @Test
    fun swipeFadesBackdropInEitherDirectionAndRestoresOnReturn() {
        assertEquals(0.5f, mediaBackdropAlpha(500f, 2000f), 0f)
        assertEquals(0.5f, mediaBackdropAlpha(-500f, 2000f), 0f)
        assertEquals(0f, mediaBackdropAlpha(1800f, 2000f), 0f)
        assertEquals(1f, mediaBackdropAlpha(0f, 2000f), 0f)
    }
}
