package com.barkfluff.client.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import com.barkfluff.client.data.ChatBackgroundCrop
import com.barkfluff.client.data.chatBackgroundPlacement

/**
 * Фон чата с локальным кадрированием [crop]. В разметке остаётся scaleType centerCrop: по нему Coil
 * выбирает размер декодирования, а кадрирование применяется только при отрисовке.
 */
class ChatBackgroundImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatImageView(context, attrs) {

    var crop: ChatBackgroundCrop = ChatBackgroundCrop.DEFAULT
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val cropMatrix = Matrix()

    override fun onDraw(canvas: Canvas) {
        val image = drawable
        if (crop == ChatBackgroundCrop.DEFAULT || image == null || scaleType != ScaleType.CENTER_CROP ||
            image.intrinsicWidth <= 0 || image.intrinsicHeight <= 0
        ) {
            super.onDraw(canvas)
            return
        }
        // При centerCrop ImageView выставляет границы drawable в его собственный размер, поэтому
        // достаточно своей матрицы вместо внутренней.
        val placement = chatBackgroundPlacement(
            width.toFloat(), height.toFloat(), image.intrinsicWidth.toFloat(), image.intrinsicHeight.toFloat(), crop,
        )
        cropMatrix.setScale(placement.scale, placement.scale)
        cropMatrix.postTranslate(placement.left, placement.top)
        val saved = canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.concat(cropMatrix)
        image.draw(canvas)
        canvas.restoreToCount(saved)
    }
}
