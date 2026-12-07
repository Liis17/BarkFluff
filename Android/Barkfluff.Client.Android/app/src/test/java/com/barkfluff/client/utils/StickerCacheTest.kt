package com.barkfluff.client.utils

import barkfluff.files.FilesApiOuterClass.StickerInfo
import com.barkfluff.client.stickers.StickerPackSection
import org.junit.Assert.assertEquals
import org.junit.Test

class StickerCacheTest {

    @Test
    fun packsSurviveEncodeDecodeRoundTrip() {
        val packs = listOf(
            StickerPackSection(
                packId = "pack-a",
                name = "Pack A",
                coverStickerId = "s1",
                stickers = listOf(
                    sticker("s1", "pack-a", fileId = "file-1", emoji = "😀"),
                    sticker("s2", "pack-a", fileId = "file-2", emoji = ""),
                ),
            ),
            StickerPackSection(packId = "pack-b", name = "Empty", coverStickerId = "", stickers = emptyList()),
        )

        val decoded = StickerCache.decodePacks(StickerCache.encodePacks(packs))

        assertEquals(packs, decoded)
    }

    private fun sticker(id: String, packId: String, fileId: String, emoji: String): StickerInfo =
        StickerInfo.newBuilder()
            .setId(id)
            .setStickerPackId(packId)
            .setFileId(fileId)
            .setEmoji(emoji)
            .build()
}
