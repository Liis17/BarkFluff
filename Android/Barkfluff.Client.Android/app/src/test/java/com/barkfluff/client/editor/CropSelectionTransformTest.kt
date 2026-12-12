package com.barkfluff.client.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class CropSelectionTransformTest {
    @Test
    fun sameImageCoordinatesMapToCropBoundsAfterViewportResize() {
        val angle = Math.toRadians(31.0).toFloat()
        val scale = 0.45f
        val imageMatrix = floatArrayOf(
            cos(angle) * scale, -sin(angle) * scale, 260f,
            sin(angle) * scale, cos(angle) * scale, 50f,
            0f, 0f, 1f,
        )
        val cropRect = floatArrayOf(120f, 100f, 640f, 460f)
        val snapshot = CropTransformSnapshot.capture(imageMatrix, cropRect)
        assertNotNull(snapshot)

        val wideBounds = floatArrayOf(10f, 30f, 790f, 570f)
        val resizedBounds = floatArrayOf(40f, 40f, 400f, 289.23077f)
        listOf(wideBounds, resizedBounds).forEach { targetBounds ->
            val restoredMatrix = snapshot!!.matrixFor(targetBounds)
            assertNotNull(restoredMatrix)
            val restoredCorners = mapCropSourceCorners(snapshot.sourceCorners, restoredMatrix!!)
            assertArrayEquals(targetCorners(targetBounds), restoredCorners, 0.01f)
        }
    }

    @Test
    fun rejectsAViewportCropRatioThatWouldChangeTheSelectedImageRegion() {
        val snapshot = CropTransformSnapshot.capture(
            floatArrayOf(1f, 0f, 10f, 0f, 1f, 20f, 0f, 0f, 1f),
            floatArrayOf(0f, 0f, 500f, 300f),
        )
        assertNotNull(snapshot)
        assertNull(snapshot!!.matrixFor(floatArrayOf(0f, 0f, 400f, 300f)))
        assertEquals(9, snapshot.originalImageMatrix.size)
    }

    @Test
    fun savedTransformRetainsImageSpaceSelectionAndOriginalMatrix() {
        val matrix = floatArrayOf(0.8f, -0.6f, 240f, 0.6f, 0.8f, -35f, 0f, 0f, 1f)
        val snapshot = CropTransformSnapshot.capture(matrix, floatArrayOf(80f, 50f, 480f, 350f))
        assertNotNull(snapshot)

        val restored = CropTransformSnapshot.fromStateValues(snapshot!!.toStateValues())
        assertNotNull(restored)
        assertArrayEquals(snapshot.sourceCorners, restored!!.sourceCorners, 0f)
        assertArrayEquals(matrix, restored.originalImageMatrix, 0f)
    }

    private fun mapCropSourceCorners(sourceCorners: FloatArray, matrix: FloatArray): FloatArray =
        FloatArray(sourceCorners.size).also { mapped ->
            for (index in sourceCorners.indices step 2) {
                val x = sourceCorners[index]
                val y = sourceCorners[index + 1]
                mapped[index] = matrix[0] * x + matrix[1] * y + matrix[2]
                mapped[index + 1] = matrix[3] * x + matrix[4] * y + matrix[5]
            }
        }

    private fun targetCorners(rect: FloatArray) = floatArrayOf(
        rect[0], rect[1], rect[2], rect[1], rect[2], rect[3], rect[0], rect[3],
    )

    private fun assertArrayEquals(expected: FloatArray, actual: FloatArray, delta: Float) {
        assertEquals(expected.size, actual.size)
        expected.indices.forEach { assertEquals(expected[it], actual[it], delta) }
    }
}
