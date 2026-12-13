package com.barkfluff.client.stickers

import barkfluff.files.FilesApiOuterClass.StickerInfo
import com.barkfluff.client.adapter.StickerPanelItem

/** Добавленный набор вместе со стикерами, как он приходит из ListMyStickerPacks. */
data class StickerPackSection(
    val packId: String,
    val name: String,
    val coverStickerId: String,
    val stickers: List<StickerInfo>,
)

/**
 * Сборка ленты панели стикеров: раздел «Недавние», затем добавленные наборы.
 * Поиск по названию набора или emoji фильтрует стикеры, разделы без совпадений не попадают в ленту.
 */
object StickerPanelLayout {
    const val RECENT_SECTION_ID = "__recent__"
    const val RECENT_LIMIT = 32

    fun build(
        packs: List<StickerPackSection>,
        recentStickerIds: List<String>,
        query: String,
        recentTitle: String,
    ): List<StickerPanelItem> {
        val byId = LinkedHashMap<String, StickerInfo>()
        packs.forEach { pack -> pack.stickers.forEach { byId.putIfAbsent(it.id, it) } }

        val recent = recentStickerIds
            .take(RECENT_LIMIT)
            .mapNotNull(byId::get)

        val sections = buildList {
            if (recent.isNotEmpty()) {
                add(Section(RECENT_SECTION_ID, recentTitle, packId = null, stickers = recent, coverStickerId = recent.first().id))
            }
            packs.forEach { pack ->
                add(Section(pack.packId, pack.name, packId = pack.packId, stickers = pack.stickers, coverStickerId = pack.coverStickerId))
            }
        }

        return buildList {
            for (section in sections) {
                val visible = if (section.packId != null && section.title.contains(query.trim(), ignoreCase = true)) {
                    section.stickers
                } else section.stickers.filter { matches(it, query) }
                if (visible.isEmpty()) continue
                val cover = visible.firstOrNull { it.id == section.coverStickerId } ?: visible.first()
                add(
                    StickerPanelItem.SectionHeader(
                        sectionId = section.sectionId,
                        title = section.title,
                        packId = section.packId,
                        stickerCount = visible.size,
                        coverFileId = cover.fileId,
                    )
                )
                visible.forEach { add(StickerPanelItem.Sticker(it, section.sectionId)) }
            }
        }
    }

    fun matches(sticker: StickerInfo, query: String): Boolean {
        val trimmed = query.trim()
        return trimmed.isEmpty() || sticker.emoji.contains(trimmed)
    }

    private class Section(
        val sectionId: String,
        val title: String,
        val packId: String?,
        val stickers: List<StickerInfo>,
        val coverStickerId: String,
    )
}
