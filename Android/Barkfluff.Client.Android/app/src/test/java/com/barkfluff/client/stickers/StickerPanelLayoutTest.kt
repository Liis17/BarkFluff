package com.barkfluff.client.stickers

import barkfluff.files.FilesApiOuterClass.StickerInfo
import com.barkfluff.client.adapter.StickerPanelItem
import org.junit.Assert.assertEquals
import org.junit.Test

class StickerPanelLayoutTest {

    @Test
    fun packSearchIgnoresCaseAndWhitespace() {
        val items = StickerPanelLayout.build(
            listOf(pack("Cats", sticker("a", "Cats", "🐱")), pack("Dogs", sticker("b", "Dogs", "🐶"))),
            emptyList(), " CAT ", RECENT,
        )
        assertEquals(listOf("Cats"), items.filterIsInstance<StickerPanelItem.SectionHeader>().map { it.sectionId })
    }

    @Test
    fun emojiSearchKeepsOnlyMatchingStickersAndDropsEmptySections() {
        val packs = listOf(
            pack("cats", sticker("c1", "cats", "🐱"), sticker("c2", "cats", "😺")),
            pack("dogs", sticker("d1", "dogs", "🐶")),
        )

        val items = StickerPanelLayout.build(packs, recentStickerIds = emptyList(), query = "🐱", recentTitle = RECENT)

        assertEquals(
            listOf(
                StickerPanelItem.SectionHeader("cats", "cats", "cats", 1, "file-c1"),
                StickerPanelItem.Sticker(sticker("c1", "cats", "🐱"), "cats"),
            ),
            items,
        )
    }

    @Test
    fun blankSearchShowsEverything() {
        val packs = listOf(pack("cats", sticker("c1", "cats", "🐱")))

        val items = StickerPanelLayout.build(packs, emptyList(), query = "   ", recentTitle = RECENT)

        assertEquals(2, items.size)
    }

    @Test
    fun recentSectionIsLimitedAndKeepsRecentOrder() {
        val stickers = (1..40).map { sticker("s$it", "pack", "🙂") }
        val packs = listOf(pack("pack", *stickers.toTypedArray()))

        val items = StickerPanelLayout.build(
            packs,
            recentStickerIds = stickers.map { it.id }.reversed(),
            query = "",
            recentTitle = RECENT,
        )

        val recentHeader = items.first() as StickerPanelItem.SectionHeader
        assertEquals(StickerPanelLayout.RECENT_SECTION_ID, recentHeader.sectionId)
        assertEquals(StickerPanelLayout.RECENT_LIMIT, recentHeader.stickerCount)
        val recentIds = items.drop(1).take(StickerPanelLayout.RECENT_LIMIT).map { (it as StickerPanelItem.Sticker).stickerInfo.id }
        assertEquals(stickers.map { it.id }.reversed().take(StickerPanelLayout.RECENT_LIMIT), recentIds)
    }

    @Test
    fun recentStickersAreDroppedWhenTheirPackIsNotAdded() {
        val packs = listOf(pack("cats", sticker("c1", "cats", "🐱")))

        val items = StickerPanelLayout.build(packs, recentStickerIds = listOf("gone"), query = "", recentTitle = RECENT)

        assertEquals(
            listOf("cats"),
            items.filterIsInstance<StickerPanelItem.SectionHeader>().map { it.sectionId },
        )
        assertEquals(0, items.count { it is StickerPanelItem.Sticker && it.sectionId == StickerPanelLayout.RECENT_SECTION_ID })
    }

    private fun pack(id: String, vararg stickers: StickerInfo) = StickerPackSection(
        packId = id,
        name = id,
        coverStickerId = "",
        stickers = stickers.toList(),
    )

    private fun sticker(id: String, packId: String, emoji: String) = StickerInfo.newBuilder()
        .setId(id)
        .setStickerPackId(packId)
        .setFileId("file-$id")
        .setEmoji(emoji)
        .build()

    private companion object {
        const val RECENT = "Recent"
    }
}
