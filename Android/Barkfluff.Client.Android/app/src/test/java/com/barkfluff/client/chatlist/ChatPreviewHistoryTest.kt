package com.barkfluff.client.chatlist

import barkfluff.shared.Shared
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.adapter.ReadStatus
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.history.HistoryAnchor
import com.barkfluff.client.history.HistoryChatKey
import com.barkfluff.client.history.HistoryChunk
import com.barkfluff.client.history.HistoryPageCommit
import com.barkfluff.client.history.MessageHistoryStore
import com.google.protobuf.Timestamp
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPreviewHistoryTest {
    private val scope = CacheScope("node|1")

    @Test
    fun `cached window is extended only by newer saved messages`() {
        val store = FakeStore(listOf(message(1), message(2, text = "из чанка"), message(3)))
        // Push пришёл с отстающих часов: время меньше хвоста, но ID новее.
        val saved = listOf(message(2, text = "старая копия"), message(4, seconds = 1))

        val result = load(store, saved)!!

        assertEquals(setOf(1L, 2L, 3L, 4L), result.map { it.id }.toSet())
        assertEquals("из чанка", result.single { it.id == 2L }.content.text)
    }

    @Test
    fun `message deleted in the cached window does not come back from saved messages`() {
        val store = FakeStore(listOf(message(1), message(2, deleted = true)))

        assertEquals(listOf(1L), load(store, listOf(message(1), message(2, text = "удалено")))!!.map { it.id })
    }

    @Test
    fun `without a usable window saved messages are shown`() {
        val saved = listOf(message(2), message(1), message(3, deleted = true))

        assertEquals(listOf(1L, 2L), load(null, saved)!!.map { it.id })
        assertEquals(listOf(1L, 2L), load(FakeStore(null), saved)!!.map { it.id })
        assertEquals(listOf(1L, 2L), load(FakeStore(null, failure = IllegalStateException("db")), saved)!!.map { it.id })
    }

    @Test
    fun `only the latest messages are shown in chronological order`() {
        val store = FakeStore((1L..40L).map { message(it) })

        assertEquals((13L..42L).toList(), load(store, listOf(message(42), message(41)))!!.map { it.id })
    }

    @Test
    fun `new push message with a late device clock is not pushed out by the limit`() {
        val store = FakeStore((1L..30L).map { message(it) })

        val result = load(store, listOf(message(31, seconds = 1)))!!

        assertEquals((2L..31L).toSet(), result.map { it.id }.toSet())
        assertEquals(31L, result.first().id)
    }

    @Test
    fun `nothing is returned without an account or after it changes during reading`() {
        assertNull(runBlocking { ChatPreviewHistory({ null }, { null }, { _, _, _ -> listOf(message(1)) }).load(CHAT) })

        var current = scope
        val history = ChatPreviewHistory({ current }, { null }, { _, _, _ ->
            current = CacheScope("node|2")
            listOf(message(1))
        })
        assertNull(runBlocking { history.load(CHAT) })
    }

    @Test
    fun `cancellation is not treated as a missing cache`() {
        assertThrows(CancellationException::class.java) {
            load(FakeStore(null, failure = CancellationException("closed")), listOf(message(1)))
        }
    }

    @Test
    fun `reply quote is built from the saved original and never from the network`() {
        val store = FakeStore(listOf(
            message(1, text = "оригинал"),
            message(2, deleted = true),
            message(3, replyTo = 1),
            message(4, replyTo = 2),
            message(5, replyTo = 99),
        ))

        val result = load(store, emptyList())!!.associateBy { it.id }

        assertEquals("оригинал", result.getValue(3).replyTo.textPreview)
        assertTrue(result.getValue(4).replyTo.isDeleted)
        assertFalse(result.getValue(5).hasReplyTo())
    }

    @Test
    fun `embedded quote is kept unless its original is deleted locally`() {
        fun embedded(id: Long, original: Long) = message(id, replyTo = original).toBuilder()
            .setReplyTo(Shared.ReplyInfo.newBuilder().setMessageId(original).setSenderName("Аня").setTextPreview("текст"))
            .build()
        val store = FakeStore(listOf(message(1), message(2, deleted = true)))

        val result = load(store, listOf(embedded(3, 1), embedded(4, 2), embedded(5, 99)))!!.associateBy { it.id }

        assertEquals("Аня", result.getValue(3).replyTo.senderName)
        assertTrue(result.getValue(4).replyTo.isDeleted)
        assertEquals("", result.getValue(4).replyTo.textPreview)
        assertEquals("", result.getValue(4).replyTo.senderName)
        assertEquals("текст", result.getValue(5).replyTo.textPreview)
    }

    @Test
    fun `rows are split by date and keep system and edited messages`() {
        val day = 86_400L
        val rows = rows(
            message(1, seconds = 10, sender = 7),
            message(2, seconds = 20, sender = 7).toBuilder().setIsEdited(true).setSenderUuid("uuid").build(),
            message(3, seconds = day + 5).toBuilder().setType(Shared.MessageContentType.SYSTEM).build(),
        )

        assertEquals(
            listOf(MessageType.DATE_SEPARATOR, MessageType.MESSAGE, MessageType.MESSAGE,
                MessageType.DATE_SEPARATOR, MessageType.SYSTEM),
            rows.map { it.type },
        )
        assertEquals(listOf("1970-01-01", "1970-01-02"), rows.map { it.dateText }.filter { it.isNotEmpty() })
        assertTrue(rows[2].isEdited)
        assertTrue(rows[2].continuesSenderGroup)
        assertEquals("uuid", rows[2].senderUuid)
    }

    @Test
    fun `delivery status is not shown because the cache does not know reads`() {
        assertEquals(ReadStatus.NONE, rows(message(1, sender = 1)).last().readStatus)
    }

    @Test
    fun `preview links are removed at every forwarding level`() {
        val image = Shared.MessageAttachment.newBuilder()
            .setType(Shared.MessageAttachmentType.IMAGE).setFileId("f").setPreviewUrl("https://node/p").build()
        val forwarded = forward(image, forward(image))
        val content = Shared.MessageContent.newBuilder().addAttachments(image).addAttachments(forwarded)

        val attachments = rows(message(1).toBuilder().setContent(content).build()).last().attachments

        fun flatten(items: List<Shared.MessageAttachment>): List<Shared.MessageAttachment> =
            items.flatMap { listOf(it) + flatten(it.forwardedMessage.attachmentsList) }
        val images = flatten(attachments).filter { it.type == Shared.MessageAttachmentType.IMAGE }
        assertEquals(listOf("f", "f", "f"), images.map { it.fileId })
        assertTrue(images.all { it.previewUrl.isEmpty() })
    }

    private fun load(store: MessageHistoryStore?, saved: List<Shared.Message>) =
        runBlocking { ChatPreviewHistory({ scope }, { store }, { _, _, _ -> saved }).load(CHAT) }

    private fun rows(vararg messages: Shared.Message): List<MessageItem> =
        chatPreviewRows(messages.toList(), { it.toString() }, ZoneOffset.UTC)

    private fun forward(vararg nested: Shared.MessageAttachment): Shared.MessageAttachment =
        Shared.MessageAttachment.newBuilder()
            .setType(Shared.MessageAttachmentType.FORWARDED_MESSAGE)
            .setForwardedMessage(Shared.ForwardedMessageAttachment.newBuilder().addAllAttachments(nested.toList()))
            .build()

    private fun message(
        id: Long,
        text: String = "m$id",
        seconds: Long = 1_000 + id,
        sender: Long = 2,
        deleted: Boolean = false,
        replyTo: Long = 0,
    ): Shared.Message = Shared.Message.newBuilder()
        .setId(id)
        .setServerSequence(id)
        .setSenderId(sender)
        .setSentAt(Timestamp.newBuilder().setSeconds(seconds))
        .setContent(Shared.MessageContent.newBuilder().setText(if (deleted) "" else text))
        .setIsDeleted(deleted)
        .setReplyToMessageId(replyTo)
        .build()

    /** Хранилище, где вся история лежит в хвосте; null — чат не сохранён. */
    private class FakeStore(
        private val tail: List<Shared.Message>?,
        private val failure: Exception? = null,
    ) : MessageHistoryStore {
        override suspend fun anchor(chat: HistoryChatKey): HistoryAnchor? {
            failure?.let { throw it }
            return tail?.let { HistoryAnchor("S", 0, "", 1, it.size.toLong()) }
        }

        override suspend fun chunks(chat: HistoryChatKey, chunkIds: Collection<Long>) =
            listOf(HistoryChunk(0, 1, tail!!.size.toLong(), "h", tail))

        override suspend fun findMessage(chat: HistoryChatKey, messageId: Long) = tail?.firstOrNull { it.id == messageId }
        override suspend fun chunkHash(chat: HistoryChatKey, chunkId: Long): String? = error("not used")
        override suspend fun findPrivateMessage(chat: HistoryChatKey, messageId: Long): Shared.EncryptedMessage? = error("not used")
        override suspend fun commit(chat: HistoryChatKey, commit: HistoryPageCommit) = error("not used")
        override suspend fun purgeChat(chat: HistoryChatKey) = error("not used")
        override suspend fun purgeAll() = error("not used")
    }

    private companion object {
        const val CHAT = "chat"
    }
}
