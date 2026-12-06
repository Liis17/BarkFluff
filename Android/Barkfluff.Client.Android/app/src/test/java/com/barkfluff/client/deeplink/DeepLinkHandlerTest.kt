package com.barkfluff.client.deeplink

import org.junit.Assert.assertEquals
import org.junit.Test

class DeepLinkHandlerTest {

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
