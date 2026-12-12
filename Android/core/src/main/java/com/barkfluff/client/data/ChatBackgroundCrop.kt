package com.barkfluff.client.data

import kotlin.math.max

/**
 * Кадрирование фона чата: масштаб относительно centerCrop и точка картинки (доли ширины и высоты),
 * которая стоит в центре экрана. Значения не зависят от размера экрана, поэтому одно кадрирование
 * подходит и для чата, и для маленьких превью.
 */
data class ChatBackgroundCrop(
    val scale: Float = 1f,
    val focusX: Float = 0.5f,
    val focusY: Float = 0.5f,
) {
    /** Строка для хранения: «scale;focusX;focusY». */
    fun encode(): String = "$scale;$focusX;$focusY"

    /** Сдвиг пальцем на [dxPx]/[dyPx]: картинка идёт за пальцем, фокус — в обратную сторону. */
    fun panned(dxPx: Float, dyPx: Float, viewW: Float, viewH: Float, imageW: Float, imageH: Float): ChatBackgroundCrop {
        val placement = chatBackgroundPlacement(viewW, viewH, imageW, imageH, this)
        val shownW = imageW * placement.scale
        val shownH = imageH * placement.scale
        if (shownW <= 0f || shownH <= 0f) return this
        return copy(focusX = focusX - dxPx / shownW, focusY = focusY - dyPx / shownH)
            .clampedFor(viewW, viewH, imageW, imageH)
    }

    /** Масштаб в пределах [1, MAX_SCALE] и фокус, при котором картинка закрывает весь экран. */
    fun clampedFor(viewW: Float, viewH: Float, imageW: Float, imageH: Float): ChatBackgroundCrop {
        val clampedScale = scale.coerceIn(1f, MAX_SCALE)
        if (viewW <= 0f || viewH <= 0f || imageW <= 0f || imageH <= 0f) return copy(scale = clampedScale)
        val shown = max(viewW / imageW, viewH / imageH) * clampedScale
        val halfX = viewW / (2f * imageW * shown)
        val halfY = viewH / (2f * imageH * shown)
        return ChatBackgroundCrop(
            scale = clampedScale,
            focusX = focusX.coerceIn(halfX, 1f - halfX),
            focusY = focusY.coerceIn(halfY, 1f - halfY),
        )
    }

    companion object {
        const val MAX_SCALE = 3f
        val DEFAULT = ChatBackgroundCrop()

        /** Разбирает сохранённую строку; повреждённое значение даёт кадрирование по умолчанию. */
        fun decode(value: String?): ChatBackgroundCrop {
            val parts = value?.split(';')?.mapNotNull { it.toFloatOrNull() } ?: return DEFAULT
            if (parts.size != 3 || parts.any { it.isNaN() || it.isInfinite() }) return DEFAULT
            return ChatBackgroundCrop(parts[0], parts[1], parts[2])
        }
    }
}

/** Масштаб картинки и её левый верхний угол в координатах view. */
data class ChatBackgroundPlacement(val scale: Float, val left: Float, val top: Float)

/**
 * Размещение картинки [imageW]×[imageH] во view [viewW]×[viewH]: centerCrop, умноженный на масштаб
 * кадрирования, точка фокуса в центре view, края картинки не заходят внутрь view.
 * Кадрирование по умолчанию даёт ровно centerCrop.
 */
fun chatBackgroundPlacement(
    viewW: Float,
    viewH: Float,
    imageW: Float,
    imageH: Float,
    crop: ChatBackgroundCrop,
): ChatBackgroundPlacement {
    if (viewW <= 0f || viewH <= 0f || imageW <= 0f || imageH <= 0f) return ChatBackgroundPlacement(1f, 0f, 0f)
    val scale = max(viewW / imageW, viewH / imageH) * crop.scale.coerceIn(1f, ChatBackgroundCrop.MAX_SCALE)
    val shownW = imageW * scale
    val shownH = imageH * scale
    return ChatBackgroundPlacement(
        scale = scale,
        left = (viewW / 2f - crop.focusX * shownW).coerceIn(viewW - shownW, 0f),
        top = (viewH / 2f - crop.focusY * shownH).coerceIn(viewH - shownH, 0f),
    )
}
