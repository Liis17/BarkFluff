package com.barkfluff.client.deeplink

import com.barkfluff.client.SettingsIndex
import com.barkfluff.client.searchTerms
import org.junit.Assert.assertEquals
import org.junit.Test

class DeepLinkHandlerTest {
    @Test
    fun settingsOnlyResolveKnownKeys() {
        assertEquals(DeepLinkCommand.OpenSetting("app_icon"), DeepLinkHandler.parseSetting("app_icon"))
        for (key in listOf("", "../account", "logout?confirm=true", "unknown", "app_icon/other")) {
            assertEquals(DeepLinkCommand.Unknown, DeepLinkHandler.parseSetting(key))
        }
    }

    @Test
    fun everySettingsKeyResolvesToOneDestination() {
        val keys = SettingsIndex.entries.map { it.key }
        assertEquals(keys.size, keys.distinct().size)
        keys.forEach { assertEquals(DeepLinkCommand.OpenSetting(it), DeepLinkHandler.parseSetting(it)) }
    }

    @Test
    fun localizedSearchNormalizesCaseSpacesAndKeys() {
        assertEquals(listOf("учетная", "запись"), "  УчЁтная   Запись ".searchTerms())
        assertEquals(listOf("app", "icon"), "APP_ICON".searchTerms())
        assertEquals(listOf("应用图标"), "应用图标".searchTerms())
    }

    @Test
    fun addStickersPathOpensPackByShortName() {
        assertEquals(
            DeepLinkCommand.OpenStickerPack("cats_pack"),
            DeepLinkHandler.parseStickerPack("cats_pack"),
        )
    }

    @Test
    fun invalidOrMissingShortNameIsUnknown() {
        assertEquals(DeepLinkCommand.Unknown, DeepLinkHandler.parseStickerPack(null))
        assertEquals(DeepLinkCommand.Unknown, DeepLinkHandler.parseStickerPack("1bad"))
        assertEquals(DeepLinkCommand.Unknown, DeepLinkHandler.parseStickerPack("ab"))
    }
}
