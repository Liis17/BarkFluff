package com.barkfluff.client.data

import org.junit.Assert.assertEquals
import org.junit.Test

class FolderTabStyleTest {

    @Test
    fun `legacy compact folders migrate to icon only, otherwise the default style`() {
        assertEquals(FolderTabStyle.ICON_ONLY, migrateFolderTabStyle(true))
        assertEquals(FolderTabStyle.DEFAULT, migrateFolderTabStyle(false))
        assertEquals(FolderTabStyle.DEFAULT, migrateFolderTabStyle(null))
    }

    @Test
    fun `unknown stored value falls back to the default style`() {
        assertEquals(FolderTabStyle.TILES, FolderTabStyle.fromStorage("tiles"))
        assertEquals(FolderTabStyle.DEFAULT, FolderTabStyle.fromStorage("removed_style"))
        assertEquals(FolderTabStyle.DEFAULT, FolderTabStyle.fromStorage(null))
    }
}
