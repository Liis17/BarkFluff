package com.barkfluff.client

import com.barkfluff.client.data.FolderTabStyle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAppearanceTest {
    @Test
    fun navigationChangesDoNotRebindChatOrMessageRows() {
        val style = ChatAppearance()
        for (changed in listOf(style.copy(menuOrder = "210"), style.copy(alternateIcons = true))) {
            assertTrue(style.sameChatListStyle(changed))
            assertTrue(style.sameMessageStyle(changed))
        }
    }

    @Test
    fun bubbleReplyAndGroupSettingsOnlyRefreshMessages() {
        val style = ChatAppearance()
        for (changed in listOf(
            style.copy(tails = false), style.copy(coloredReplies = true),
            style.copy(groupAvatars = false), style.copy(palette = ChatPalette.OCEAN)
        )) {
            assertTrue(style.sameChatListStyle(changed))
            assertFalse(style.sameMessageStyle(changed))
        }
    }

    @Test
    fun sharedAppearanceChangesRefreshBothLists() {
        val style = ChatAppearance()
        for (changed in listOf(
            style.copy(avatar = AvatarShape.SQUARE), style.copy(compact = true), style.copy(seconds = true)
        )) {
            assertFalse(style.sameChatListStyle(changed))
            assertFalse(style.sameMessageStyle(changed))
        }
    }

    @Test
    fun defaultsPreserveMessageGeometryAndNavigation() {
        val preset = AppearancePreset()
        assertEquals(28, preset.radius)
        assertEquals(160, preset.sticker)
        assertEquals("HH:mm", preset.style.timePattern)
        assertEquals(listOf(0, 2), preset.style.visibleTabs(preset.calls))
        assertArrayEquals(floatArrayOf(56f, 56f, 16f, 56f),
            preset.style.corners(28f, 2f, true, true, true), 0f)
        assertArrayEquals(floatArrayOf(14f, 28f, 28f, 8f),
            preset.style.corners(28f, 1f, false, true, false), 0f)
    }

    @Test
    fun disablingTailsKeepsInnerCornersGrouped() {
        val style = ChatAppearance(tails = false, seconds = true)
        assertEquals("HH:mm:ss", style.timePattern)
        assertArrayEquals(floatArrayOf(12f, 6f, 6f, 12f),
            style.corners(12f, 1f, false, false, true), 0f)
        assertArrayEquals(FloatArray(4) { 12f }, style.corners(12f, 1f, true, true, false), 0f)
        assertArrayEquals(FloatArray(4), style.corners(0f, 2f, true, true, true), 0f)
    }

    @Test
    fun hidingCallsPreservesOrderOfRequiredTabs() {
        val style = ChatAppearance(menuOrder = "210")
        assertEquals(listOf(2, 0), style.visibleTabs(false))
        assertEquals(listOf(2, 1, 0), style.visibleTabs(true))
    }

    @Test
    fun transferRoundTripsOnlyPortableAppearance() {
        for (folder in FolderTabStyle.entries) {
            val style = ChatAppearance(AvatarShape.ROUNDED, false, true, false, true, true, "201", true)
            val preset = AppearancePreset(style, 0, 240, folder, true)
            val local = preset.copy(style = style.copy(palette = ChatPalette.FOREST))
            assertEquals(preset.encode(), local.encode())
            assertEquals(preset, AppearancePreset.decode(local.encode()))
        }
    }

    @Test
    fun rejectUnknownFieldsInvalidFlagsRangesAndTabOrders() {
        val valid = "BF1-CIRCLE-1010000-012-28-160-underline"
        assertEquals(AppearancePreset(), AppearancePreset.decode(valid))
        listOf(valid + "-token", valid.repeat(3), "", valid.replace("BF1", "BF2"),
            valid.replace("CIRCLE", "OTHER"), valid.replace("1010000", "1010002"),
            valid.replace("012", "002"), valid.replace("28", "31"), valid.replace("160", "95"),
            valid.replace("160", "241"), valid.replace("underline", "unknown")
        ).forEach { assertNull(it, AppearancePreset.decode(it)) }
    }
}
