package com.barkfluff.client.data

/** Вид вкладок папок в списке чатов. Хранится по [storageValue]. */
enum class FolderTabStyle(val storageValue: String) {
    /** Текст и счётчик, полоса-индикатор под активной вкладкой. */
    UNDERLINE("underline"),

    /** Иконка над названием. */
    ICON_ABOVE("icon_above"),

    /** Только иконки. */
    ICON_ONLY("icon_only"),

    /** Плитки с иконкой и названием. */
    TILES("tiles");

    companion object {
        val DEFAULT: FolderTabStyle = UNDERLINE

        fun fromStorage(value: String?): FolderTabStyle =
            entries.firstOrNull { it.storageValue == value } ?: DEFAULT
    }
}

/**
 * Стиль при первом запуске после обновления: старый переключатель «компактные папки» (true)
 * становится «Только иконки», во всех остальных случаях действует стиль по умолчанию.
 */
fun migrateFolderTabStyle(legacyCompactFolders: Boolean?): FolderTabStyle =
    if (legacyCompactFolders == true) FolderTabStyle.ICON_ONLY else FolderTabStyle.DEFAULT
