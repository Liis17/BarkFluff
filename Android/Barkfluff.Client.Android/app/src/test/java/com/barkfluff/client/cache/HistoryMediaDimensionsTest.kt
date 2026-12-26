package com.barkfluff.client.cache

import barkfluff.shared.Shared
import com.barkfluff.client.history.HistoryChunk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryMediaDimensionsTest {
    @Test
    fun firstWindowRestoresPortraitAndAlbumByFileIdWithoutReplacingChunkContent() = runBlocking {
        val portrait = message(1, photo("p"))
        val album = message(2, photo("a"), photo("b", 1200, 800), photo("c"))
        val chunk = HistoryChunk(0, 1, 3, "", listOf(portrait, album, message(3, photo("d", 10, 10))))
        val restored = listOf(chunk).withCachedMediaDimensions { ids ->
            assertEquals(listOf(1L, 2L), ids)
            listOf(
                message(1, photo("p", 600, 1200)),
                message(2, photo("b", 100, 100), photo("a", 400, 900), photo("old", 500, 500)),
            ).map { it.toCachedMessageEntity("scope", "chat") }
        }.single()

        assertEquals(chunk.copy(messages = listOf(
            message(1, photo("p", 600, 1200)),
            message(2, photo("a", 400, 900), photo("b", 1200, 800), photo("c")),
            chunk.messages.last(),
        )), restored)
    }

    private fun message(id: Long, vararg photos: Shared.MessageAttachment) = Shared.Message.newBuilder()
        .setId(id)
        .setContent(Shared.MessageContent.newBuilder().addAllAttachments(photos.toList()))
        .build()

    private fun photo(id: String, width: Int = 0, height: Int = 0) = Shared.MessageAttachment.newBuilder()
        .setType(Shared.MessageAttachmentType.IMAGE)
        .setFileId(id)
        .setImageWidth(width)
        .setImageHeight(height)
        .build()
}
