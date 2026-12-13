package com.barkfluff.client.chatlist

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.barkfluff.client.R
import com.barkfluff.client.data.FolderTabStyle
import com.google.android.material.color.MaterialColors

/**
 * Карточка варианта стиля в настройках: мини-образец полосы вкладок и подпись.
 * Тап выбирает стиль; выбранный вариант подсвечивается фоном, без обводки.
 */
internal fun folderTabStyleOption(
    context: Context,
    style: FolderTabStyle,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
): View {
    val density = context.resources.displayMetrics.density
    val pad = (10 * density).toInt()
    val labelColor = MaterialColors.getColor(
        context,
        if (selected) com.google.android.material.R.attr.colorOnPrimaryContainer
        else com.google.android.material.R.attr.colorOnSurface,
        0,
    )
    return LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(pad, pad, pad, pad)
        isClickable = true
        isFocusable = true
        setBackgroundResource(R.drawable.bg_folder_style_option)
        isSelected = selected
        setOnClickListener { onClick() }
        addView(
            folderTabStylePreview(context, style),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (56 * density).toInt()),
        )
        addView(
            TextView(context).apply {
                text = label
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(labelColor)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (8 * density).toInt()
            },
        )
    }
}

/** Образец полосы вкладок выбранного стиля: первая вкладка выбрана, вторая — обычная. */
internal fun folderTabStylePreview(context: Context, style: FolderTabStyle): View {
    val density = context.resources.displayMetrics.density
    val primary = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, 0)
    val muted = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant, 0)
    val tabs = listOf(
        Triple("all-chats", context.getString(R.string.folder_tab_style_preview_all), true),
        Triple("work", context.getString(R.string.folder_tab_style_preview_work), false),
    )
    return LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        tabs.forEachIndexed { index, (key, title, selected) ->
            val color = if (selected) primary else muted
            val cell = LinearLayout(context).apply {
                orientation = if (style == FolderTabStyle.TILES) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding((6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt(), (4 * density).toInt())
                if (style == FolderTabStyle.TILES && selected) {
                    setBackgroundResource(R.drawable.bg_folder_tab_selected)
                }
            }
            val icon = ImageView(context).apply {
                setImageResource(folderVectorResId(context, key))
                imageTintList = android.content.res.ColorStateList.valueOf(color)
                contentDescription = null
                isVisible = style != FolderTabStyle.UNDERLINE
            }
            cell.addView(icon, LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt()))
            val label = TextView(context).apply {
                text = title
                maxLines = 1
                textSize = 12f
                setTextColor(color)
                isVisible = style != FolderTabStyle.ICON_ONLY
            }
            cell.addView(
                label,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    val gap = (4 * density).toInt()
                    if (style == FolderTabStyle.TILES) marginStart = gap else topMargin = gap
                },
            )
            val indicator = View(context).apply {
                setBackgroundColor(if (selected) primary else 0x00000000)
                isVisible = style == FolderTabStyle.UNDERLINE
            }
            cell.addView(indicator, LinearLayout.LayoutParams((20 * density).toInt(), (3 * density).toInt()).apply {
                topMargin = (3 * density).toInt()
            })
            addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = (6 * density).toInt()
            })
        }
    }
}
