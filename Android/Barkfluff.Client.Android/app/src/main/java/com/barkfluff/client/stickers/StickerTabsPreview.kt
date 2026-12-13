package com.barkfluff.client.stickers

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.barkfluff.client.data.StickerTabsLayout
import com.google.android.material.color.MaterialColors

/** Статичный скелетон панели: сетка стикеров и выбранное расположение вкладок наборов. */
class StickerTabsPreview @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    var layout: StickerTabsLayout = StickerTabsLayout.BOTTOM
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val surface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh)
    private val placeholder = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
    private val selected = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val saved = canvas.save()
        canvas.scale(width / 280f, height / 180f)
        fun block(left: Float, top: Float, right: Float, bottom: Float, color: Int, radius: Float = 8f) {
            paint.color = color
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint)
        }
        block(0f, 0f, 280f, 180f, surface, 16f)
        val side = layout == StickerTabsLayout.SIDE
        val contentLeft = if (side) 48f else 12f
        val offset = if (layout == StickerTabsLayout.TOP) 40f else 0f
        block(contentLeft, 12f + offset, 268f, 28f + offset, placeholder)
        val cellWidth = (268f - contentLeft) / 4f
        repeat(8) { index ->
            val left = contentLeft + (index % 4) * cellWidth
            val top = offset + 40f + (index / 4) * 48f
            block(left + 4f, top, left + cellWidth - 8f, top + 36f, placeholder)
        }
        repeat(4) { index ->
            val left = if (side) 12f else 12f + index * 40f
            val top = if (side) 12f + index * 40f else if (offset > 0f) 12f else 140f
            block(left, top, left + 28f, top + 28f, if (index == 0) selected else placeholder)
        }
        canvas.restoreToCount(saved)
    }
}
