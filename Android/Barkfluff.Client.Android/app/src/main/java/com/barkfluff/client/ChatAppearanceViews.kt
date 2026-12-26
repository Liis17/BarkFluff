package com.barkfluff.client

import android.view.View
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.imageview.ShapeableImageView
import com.google.android.material.shape.CornerSize
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.R as MaterialR

internal fun AvatarShape.bind(image: ShapeableImageView, placeholder: TextView) {
    if (placeholder.getTag(R.id.appearance_avatar_shape) == this) return
    image.shapeAppearanceModel = image.shapeAppearanceModel.toBuilder()
        .setAllCornerSizes(CornerSize { it.height() * fraction }).build()
    placeholder.setTag(R.id.appearance_avatar_shape, this)
}

internal fun ChatAppearance.replyColor(view: View, sender: Long): Int {
    val attr = when {
        !coloredReplies || sender == 0L -> androidx.appcompat.R.attr.colorPrimary
        sender.mod(3) == 1 -> MaterialR.attr.colorTertiary
        sender.mod(3) == 2 -> MaterialR.attr.colorSecondary
        else -> androidx.appcompat.R.attr.colorPrimary
    }
    return MaterialColors.getColor(view, attr)
}

internal fun ChatAppearance.bindBubble(card: MaterialCardView, sent: Boolean, corners: FloatArray) {
    // Short messages may be smaller than the requested diameter.
    fun clamped(px: Float) = CornerSize { bounds -> minOf(px, bounds.height() / 2f, bounds.width() / 2f) }
    card.shapeAppearanceModel = ShapeAppearanceModel.builder()
        .setTopLeftCornerSize(clamped(corners[0]))
        .setTopRightCornerSize(clamped(corners[1]))
        .setBottomRightCornerSize(clamped(corners[2]))
        .setBottomLeftCornerSize(clamped(corners[3]))
        .build()
    val base = MaterialColors.getColor(card, if (sent) MaterialR.attr.colorPrimaryContainer else MaterialR.attr.colorSurfaceContainerHigh)
    val tint = when (palette) {
        ChatPalette.DEFAULT -> base
        ChatPalette.OCEAN -> 0xff3186d9.toInt()
        ChatPalette.FOREST -> 0xff209865.toInt()
        ChatPalette.BERRY -> 0xffc34a87.toInt()
    }
    card.setCardBackgroundColor(ColorUtils.blendARGB(base, tint, if (sent) .28f else .14f))
}
