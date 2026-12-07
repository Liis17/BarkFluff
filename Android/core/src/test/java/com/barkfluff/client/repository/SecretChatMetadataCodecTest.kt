package com.barkfluff.client.repository

import com.barkfluff.client.repository.SecretChatRepository.SecretChat
import com.barkfluff.client.repository.SecretChatRepository.SecretChatRole
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretChatMetadataCodecTest {

    @Test
    fun roundTripKeepsInviteGroupCandidatesAndUndeliveredEnvelopes() {
        val chat = SecretChat(
            id = "chat-1",
            peerUserId = 202,
            peerDeviceId = "",
            inviteId = "",
            role = SecretChatRole.INITIATOR,
            accepted = false,
            inviteIds = setOf("invite-a", "invite-b"),
            initialPlaintext = "hello",
            pendingSend = true,
            initialEnvelopeHash = "hash",
            expiresAtSeconds = 1_900_000_000L,
            sessionBindingId = "binding",
            inviteGroupId = "group-1",
            candidates = mapOf("device-a" to "invite-a", "device-b" to "invite-b"),
            pendingEnvelopes = mapOf("device-c" to byteArrayOf(1, 2, 3)),
        )

        val decoded = SecretChatMetadataCodec.decode("chat-1", SecretChatMetadataCodec.encode(chat))!!

        assertEquals(chat.copy(pendingEnvelopes = emptyMap()), decoded.copy(pendingEnvelopes = emptyMap()))
        assertArrayEquals(byteArrayOf(1, 2, 3), decoded.pendingEnvelopes.getValue("device-c"))
    }

    @Test
    fun legacyOutgoingPendingInviteBecomesSingleDevicePendingEnvelope() {
        val envelope = byteArrayOf(9, 8, 7)
        val encoded = legacyV4(
            peerDeviceId = "device-a",
            inviteId = "",
            role = "INITIATOR",
            accepted = false,
            initialEnvelope = envelope,
            pendingSend = true,
        )

        val decoded = SecretChatMetadataCodec.decode("chat-legacy", encoded)!!

        assertEquals(setOf("device-a"), decoded.pendingEnvelopes.keys)
        assertArrayEquals(envelope, decoded.pendingEnvelopes.getValue("device-a"))
        assertTrue(decoded.candidates.isEmpty())
    }

    @Test
    fun legacySentOutgoingInviteBecomesSingleDeviceCandidate() {
        val encoded = legacyV4(
            peerDeviceId = "device-a",
            inviteId = "invite-a",
            role = "INITIATOR",
            accepted = false,
            initialEnvelope = byteArrayOf(4),
            pendingSend = false,
        )

        val decoded = SecretChatMetadataCodec.decode("chat-legacy", encoded)!!

        assertEquals(mapOf("device-a" to "invite-a"), decoded.candidates)
        assertTrue(decoded.pendingEnvelopes.isEmpty())
    }

    @Test
    fun legacyPipeFormatIsReadAsSingleInvite() {
        val decoded = SecretChatMetadataCodec.decode("chat-v1", "303|device-z|invite-z|RECIPIENT|1")!!

        assertEquals(303L, decoded.peerUserId)
        assertEquals("device-z", decoded.peerDeviceId)
        assertEquals(SecretChatRole.RECIPIENT, decoded.role)
        assertTrue(decoded.accepted)
        assertEquals(setOf("invite-z"), decoded.inviteIds)
    }

    @Test
    fun unknownVersionIsRejected() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.writeInt(SecretChatMetadataCodec.VERSION + 1) }
        val encoded = Base64.getEncoder().encodeToString(bytes.toByteArray())

        assertThrows(IllegalArgumentException::class.java) {
            SecretChatMetadataCodec.decode("chat-future", encoded)
        }
    }

    @Test
    fun truncatedPipeRecordIsIgnored() {
        assertNull(SecretChatMetadataCodec.decode("chat-short", "1|2"))
    }

    /** Layout of version 4 records, written the way the app did before the invite-group format. */
    private fun legacyV4(
        peerDeviceId: String,
        inviteId: String,
        role: String,
        accepted: Boolean,
        initialEnvelope: ByteArray?,
        pendingSend: Boolean,
    ): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(4)
            out.writeLong(202L)
            out.writeLegacyString(peerDeviceId)
            out.writeLegacyString(inviteId)
            out.writeLegacyString(role)
            out.writeBoolean(accepted)
            out.writeInt(if (inviteId.isBlank()) 0 else 1)
            if (inviteId.isNotBlank()) out.writeLegacyString(inviteId)
            out.writeInt(0)
            out.writeLegacyString("")
            if (initialEnvelope == null) out.writeInt(-1) else {
                out.writeInt(initialEnvelope.size)
                out.write(initialEnvelope)
            }
            out.writeBoolean(pendingSend)
            out.writeLegacyString("")
            out.writeLong(1_900_000_000L)
            out.writeLegacyString("")
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    private fun DataOutputStream.writeLegacyString(value: String) {
        val raw = value.toByteArray(Charsets.UTF_8)
        writeInt(raw.size)
        write(raw)
    }
}
