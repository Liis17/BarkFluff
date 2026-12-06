package com.barkfluff.client.adapter

import barkfluff.files.FilesApiOuterClass.StickerInfo

sealed class StickerPanelItem {
    /**
     * Заголовок раздела ленты: «Недавние» (packId == null) или добавленный набор.
     * coverFileId — файл обложки раздела для вкладки и заголовка.
     */
    data class SectionHeader(
        val sectionId: String,
        val title: String,
        val packId: String?,
        val stickerCount: Int,
        val coverFileId: String,
    ) : StickerPanelItem()

    /** Стикер внутри раздела. Один стикер может быть и в «Недавних», и в своём наборе. */
    data class Sticker(
        val stickerInfo: StickerInfo,
        val sectionId: String,
    ) : StickerPanelItem()

    data object Loading : StickerPanelItem()

    /** Нет добавленных наборов: подсказка и кнопка «Добавить по ссылке». */
    data object Empty : StickerPanelItem()

    /** Поиск по emoji ничего не нашёл. */
    data object NoMatches : StickerPanelItem()

    data object Error : StickerPanelItem()
}
