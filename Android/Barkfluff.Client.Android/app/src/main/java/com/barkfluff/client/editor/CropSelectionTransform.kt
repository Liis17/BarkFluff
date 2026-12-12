package com.barkfluff.client.editor

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal data class CropTransformSnapshot(
    val cropAspectRatio: Float,
    val sourceCorners: FloatArray,
    val originalImageMatrix: FloatArray,
) {
    /** Builds a new view transform that maps the same source-image crop to the resized crop bounds. */
    fun matrixFor(targetRect: FloatArray): FloatArray? {
        if (sourceCorners.size != CORNER_VALUE_COUNT || targetRect.size != RECT_VALUE_COUNT) return null
        val targetWidth = targetRect[2] - targetRect[0]
        val targetHeight = targetRect[3] - targetRect[1]
        if (targetWidth <= 0f || targetHeight <= 0f) return null

        val sourceWidth = distance(sourceCorners[0], sourceCorners[1], sourceCorners[2], sourceCorners[3])
        val sourceHeight = distance(sourceCorners[0], sourceCorners[1], sourceCorners[6], sourceCorners[7])
        if (sourceWidth <= 0f || sourceHeight <= 0f) return null
        val xScale = targetWidth / sourceWidth
        val yScale = targetHeight / sourceHeight
        if (abs(xScale - yScale) > maxOf(xScale, yScale) * MAX_RELATIVE_SCALE_DIFFERENCE) return null

        val sourceTopRightX = sourceCorners[2] - sourceCorners[0]
        val sourceTopRightY = sourceCorners[3] - sourceCorners[1]
        val sourceAngle = atan2(sourceTopRightY, sourceTopRightX)
        val rotation = -sourceAngle
        val scale = (xScale + yScale) / 2f
        val scaleCos = cos(rotation) * scale
        val scaleSin = sin(rotation) * scale
        val a = scaleCos
        val b = scaleSin
        val c = -scaleSin
        val d = scaleCos
        val tx = targetRect[0] - a * sourceCorners[0] - c * sourceCorners[1]
        val ty = targetRect[1] - b * sourceCorners[0] - d * sourceCorners[1]
        val matrix = floatArrayOf(a, c, tx, b, d, ty, 0f, 0f, 1f)
        val mappedBottomLeftX = a * sourceCorners[6] + c * sourceCorners[7] + tx
        val mappedBottomLeftY = b * sourceCorners[6] + d * sourceCorners[7] + ty
        if (abs(mappedBottomLeftX - targetRect[0]) > GEOMETRY_TOLERANCE_PX ||
            abs(mappedBottomLeftY - targetRect[3]) > GEOMETRY_TOLERANCE_PX
        ) return null
        return matrix
    }

    fun toStateValues(): FloatArray = floatArrayOf(STATE_VERSION, cropAspectRatio) + sourceCorners + originalImageMatrix

    companion object {
        private const val CORNER_VALUE_COUNT = 8
        private const val RECT_VALUE_COUNT = 4
        private const val STATE_VERSION = 1f
        private const val STATE_VALUE_COUNT = 2 + CORNER_VALUE_COUNT + 9
        private const val MAX_RELATIVE_SCALE_DIFFERENCE = 0.01f
        private const val GEOMETRY_TOLERANCE_PX = 1f

        fun fromStateValues(values: FloatArray?): CropTransformSnapshot? {
            if (values == null || values.size != STATE_VALUE_COUNT || values[0] != STATE_VERSION) return null
            if (values.any { !it.isFinite() } || values[1] <= 0f) return null
            return CropTransformSnapshot(
                cropAspectRatio = values[1],
                sourceCorners = values.copyOfRange(2, 2 + CORNER_VALUE_COUNT),
                originalImageMatrix = values.copyOfRange(2 + CORNER_VALUE_COUNT, STATE_VALUE_COUNT),
            )
        }

        fun capture(imageMatrix: FloatArray, cropRect: FloatArray): CropTransformSnapshot? {
            if (imageMatrix.size != 9 || cropRect.size != RECT_VALUE_COUNT) return null
            if (imageMatrix.any { !it.isFinite() } || cropRect.any { !it.isFinite() }) return null
            val width = cropRect[2] - cropRect[0]
            val height = cropRect[3] - cropRect[1]
            if (width <= 0f || height <= 0f) return null

            val a = imageMatrix[0]
            val c = imageMatrix[1]
            val b = imageMatrix[3]
            val d = imageMatrix[4]
            val determinant = a * d - b * c
            if (abs(determinant) < MIN_DETERMINANT) return null
            val inverse = floatArrayOf(
                d / determinant,
                -c / determinant,
                (c * imageMatrix[5] - d * imageMatrix[2]) / determinant,
                -b / determinant,
                a / determinant,
                (b * imageMatrix[2] - a * imageMatrix[5]) / determinant,
                0f,
                0f,
                1f,
            )
            val viewCorners = floatArrayOf(
                cropRect[0], cropRect[1], cropRect[2], cropRect[1],
                cropRect[2], cropRect[3], cropRect[0], cropRect[3],
            )
            val sourceCorners = mapPoints(viewCorners, inverse)
            return CropTransformSnapshot(width / height, sourceCorners, imageMatrix.copyOf())
        }

        private fun mapPoints(points: FloatArray, matrix: FloatArray): FloatArray =
            FloatArray(points.size).also { mapped ->
                for (index in points.indices step 2) {
                    val x = points[index]
                    val y = points[index + 1]
                    mapped[index] = matrix[0] * x + matrix[1] * y + matrix[2]
                    mapped[index + 1] = matrix[3] * x + matrix[4] * y + matrix[5]
                }
            }

        private fun distance(x1: Float, y1: Float, x2: Float, y2: Float): Float =
            hypot(x2 - x1, y2 - y1)

        private const val MIN_DETERMINANT = 0.000001f
    }
}
