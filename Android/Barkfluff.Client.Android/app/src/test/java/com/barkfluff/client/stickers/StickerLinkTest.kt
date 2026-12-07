package com.barkfluff.client.stickers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StickerLinkTest {

    @Test
    fun extractsShortNameFromAddStickersLink() {
        assertEquals("my_pack", StickerLink.parseShortName("https://node.example/addstickers/my_pack"))
    }

    @Test
    fun acceptsBareShortNameAndTrimsSpaces() {
        assertEquals("cats_2024", StickerLink.parseShortName("  cats_2024  "))
    }

    @Test
    fun keepsLetterCaseBecauseServerComparesNamesCaseInsensitively() {
        assertEquals("MyPack", StickerLink.parseShortName("https://node.example/addstickers/MyPack"))
    }

    @Test
    fun rejectsNamesOutsideShortNameRules() {
        assertNull(StickerLink.parseShortName("1pack"))
        assertNull(StickerLink.parseShortName("ab"))
        assertNull(StickerLink.parseShortName("bad name"))
        assertNull(StickerLink.parseShortName("https://node.example/addstickers/"))
        assertNull(StickerLink.parseShortName(""))
    }
}
