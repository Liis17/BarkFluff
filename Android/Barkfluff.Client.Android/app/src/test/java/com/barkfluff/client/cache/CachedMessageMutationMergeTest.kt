package com.barkfluff.client.cache

import barkfluff.shared.Shared
import com.google.protobuf.ByteString
import com.google.protobuf.Timestamp
import org.junit.Assert.assertEquals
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
