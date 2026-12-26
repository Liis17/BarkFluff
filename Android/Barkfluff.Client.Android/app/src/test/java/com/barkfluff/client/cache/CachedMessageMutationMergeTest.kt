package com.barkfluff.client.cache

import barkfluff.shared.Shared
import com.barkfluff.client.notifications.asPushPreview
import com.google.protobuf.ByteString
import com.google.protobuf.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CachedMessageMutationMergeTest {
    @Test
    fun olderNewMessageKeepsEditedRegularPayloadAndOptimisticReadBy() {
        val original = regularMessage(5, "original")
        val edited = original.toBuilder()
            .setContent(Shared.MessageContent.newBuilder().setText("edited"))
            .setIsEdited(true)
            .setEditedAt(timestamp(30, 7))
            .addReadBy(99)
            .build()

        val merged = mergeCachedMessageVersions(edited, original)

        assertEquals("edited", merged.content.text)
        assertTrue(merged.isEdited)
        assertEquals(listOf(99L), merged.readByList)
    }

    @Test
    fun onlyNewerEditedTimestampReplacesEditedRegularPayload() {
        val existing = regularMessage(6, "newer")
            .toBuilder().setIsEdited(true).setEditedAt(timestamp(30, 7)).build()
        val olderEdit = regularMessage(6, "older edit")
            .toBuilder().setIsEdited(true).setEditedAt(timestamp(29, 999_999_999)).build()
        val newerEdit = regularMessage(6, "new edit")
            .toBuilder().setIsEdited(true).setEditedAt(timestamp(30, 8)).build()

        assertEquals("newer", mergeCachedMessageVersions(existing, olderEdit).content.text)
        assertEquals("new edit", mergeCachedMessageVersions(existing, newerEdit).content.text)
    }

    @Test
    fun serverCopyWithoutQuoteRemovesItEvenFromAnEditedReply() {
        val quoted = quotedReply(10).toBuilder().setIsEdited(true).setEditedAt(timestamp(30, 7)).build()
        val erased = quoted.toBuilder().clearReplyQuote().build()
        val older = quotedReply(10).toBuilder().clearReplyQuote().build()

        assertFalse(mergeCachedMessageVersions(quoted, erased).hasReplyQuote())
        assertFalse(mergeCachedMessageVersions(quoted, older).hasReplyQuote())
        assertTrue(mergeCachedMessageVersions(quoted, quoted).hasReplyQuote())
        assertTrue(mergeCachedMessageVersions(quoted, erased.asPushPreview()).hasReplyQuote())
    }

    @Test
    fun deletedOriginalLeavesNeitherQuoteNorPreview() {
        val erased = quotedReply(10).withDeletedOriginal()

        assertFalse(erased.hasReplyQuote())
        assertEquals(5L, erased.replyToMessageId)
        assertEquals(5L, erased.replyTo.messageId)
        assertTrue(erased.replyTo.isDeleted)
        assertEquals("", erased.replyTo.textPreview)
        assertEquals("message", erased.content.text)
    }

    private fun quotedReply(id: Long) = regularMessage(id, "message").toBuilder()
        .setReplyToMessageId(5)
        .setReplyTo(Shared.ReplyInfo.newBuilder().setMessageId(5).setTextPreview("original"))
        .setReplyQuote(Shared.ReplyQuote.newBuilder().setText("orig").setOffset(0))
        .build()

    @Test
    fun stalePrivateNewMessageKeepsEditedCiphertext() {
        val original = privateMessage(7, byteArrayOf(1))
        val edited = original.toBuilder()
            .setCiphertext(ByteString.copyFrom(byteArrayOf(2)))
            .setIsEdited(true)
            .setEditedAt(timestamp(30, 7))
            .build()

        val merged = mergeCachedEncryptedMessageVersions(edited, original)

        assertTrue(merged.isEdited)
        assertEquals(listOf<Byte>(2), merged.ciphertext.toByteArray().toList())
    }

    @Test
    fun durableEditVersionRejectsOldPayloadAndKeepsNewestDuplicateInBatch() {
        val original = regularMessage(8, "original")
        val knownEdit = CachedMessageEditVersionEntity(
            scopeId = "scope",
            chatId = "chat",
            isPrivateChat = false,
            messageId = original.id,
            editedAtSeconds = 30,
            editedAtNanos = 7,
        )
        val staleEdit = original.toBuilder()
            .setContent(Shared.MessageContent.newBuilder().setText("stale edit"))
            .setIsEdited(true)
            .setEditedAt(timestamp(30, 6))
            .build()
        val equalEdit = original.toBuilder()
            .setContent(Shared.MessageContent.newBuilder().setText("equal edit"))
            .setIsEdited(true)
            .setEditedAt(timestamp(30, 7))
            .build()
        val newerEdit = original.toBuilder()
            .setContent(Shared.MessageContent.newBuilder().setText("newer edit"))
            .setIsEdited(true)
            .setEditedAt(timestamp(30, 8))
            .build()

        assertEquals(null, mergeCachedMessageVersionsWithKnownEdit(null, original, knownEdit))
        assertEquals(null, mergeCachedMessageVersionsWithKnownEdit(null, staleEdit, knownEdit))
        val equalRestored = mergeCachedMessageVersionsWithKnownEdit(null, equalEdit, knownEdit)!!
        val newest = mergeCachedMessageVersionsWithKnownEdit(equalRestored, newerEdit, knownEdit)!!
        val repeatedOlder = mergeCachedMessageVersionsWithKnownEdit(newest, equalEdit, knownEdit.copy(
            editedAtSeconds = 30,
            editedAtNanos = 8,
        ))!!

        assertEquals("newer edit", repeatedOlder.content.text)
    }

    @Test
    fun regularAndPrivateEditVersionsUseIndependentKindsForSameId() {
        val regular = regularMessage(9, "regular")
        val private = privateMessage(9, byteArrayOf(1))
        val regularVersion = CachedMessageEditVersionEntity("scope", "chat", false, 9, 30, 1)
        val privateVersion = CachedMessageEditVersionEntity("scope", "chat", true, 9, 40, 1)
        val regularEdit = regular.toBuilder().setIsEdited(true).setEditedAt(timestamp(30, 1)).build()
        val privateEdit = private.toBuilder().setIsEdited(true).setEditedAt(timestamp(30, 1)).build()

        assertEquals("regular", mergeCachedMessageVersionsWithKnownEdit(null, regularEdit, regularVersion)!!.content.text)
        assertEquals(null, mergeCachedEncryptedMessageVersionsWithKnownEdit(null, privateEdit, privateVersion))
    }

    private fun regularMessage(id: Long, text: String) = Shared.Message.newBuilder()
        .setId(id)
        .setSenderId(1)
        .setSentAt(timestamp(10))
        .setContent(Shared.MessageContent.newBuilder().setText(text))
        .build()

    private fun privateMessage(id: Long, ciphertext: ByteArray) = Shared.EncryptedMessage.newBuilder()
        .setId(id)
        .setChatId("chat")
        .setSenderId(1)
        .setSentAt(timestamp(10))
        .setCiphertext(ByteString.copyFrom(ciphertext))
        .build()

    private fun timestamp(seconds: Long, nanos: Int = 0) = Timestamp.newBuilder()
        .setSeconds(seconds)
        .setNanos(nanos)
        .build()
}
