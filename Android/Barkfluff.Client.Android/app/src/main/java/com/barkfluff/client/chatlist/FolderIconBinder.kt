package com.barkfluff.client.chatlist

import android.content.Context
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible

/** Кеш id векторных иконок: ресурсы сборки не меняются, а поиск по имени не нужен на каждой привязке. Только главный поток. */
private val vectorResIds = HashMap<String, Int>()

/** Числовой id векторной иконки пака или 0, если такой иконки в сборке нет. */
internal fun folderVectorResId(context: Context, key: String): Int =
    vectorResIds.getOrPut(key) {
        context.resources.getIdentifier(FolderIconCatalog.drawableName(key), "drawable", context.packageName)
    }

/**
 * Показывает иконку папки: векторную из пака, emoji старого клиента или нейтральную folder.
 * Неиспользуемое представление скрывается.
 */
internal fun bindFolderIcon(image: ImageView, emoji: TextView, iconKey: String, legacyIcon: String) {
    val context = image.context
    val keyResId = if (iconKey.isBlank()) 0 else folderVectorResId(context, iconKey)
    when (val presentation = folderIconPresentation(iconKey, legacyIcon) { keyResId != 0 }) {
        is FolderIconPresentation.Vector -> showVector(image, emoji, keyResId)
        is FolderIconPresentation.Emoji -> {
            emoji.text = presentation.text
            emoji.isVisible = true
            image.isVisible = false
        }
        FolderIconPresentation.Neutral -> showVector(image, emoji, folderVectorResId(context, FolderIconCatalog.NEUTRAL_KEY))
    }
}

private fun showVector(image: ImageView, emoji: TextView, resId: Int) {
    image.setImageResource(resId)
    image.isVisible = true
    emoji.isVisible = false
}
