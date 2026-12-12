package com.barkfluff.client.crypto

import javax.crypto.AEADBadTagException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Test

class PrivateChatDraftCryptoTest {

    @Test
    fun draftCiphertextIsBoundToScopeDeviceChatAndDraftPurpose() {
        val key = ByteArray(PrivateChatCrypto.KEY_BYTES) { it.toByte() }
        val text = "private offline draft"
        val aad = PrivateChatCrypto.privateChatDraftAad("node|42", "device-a", "chat-a")
        val (ciphertext, nonce) = PrivateChatCrypto.encrypt(text.toByteArray(), key, aad)

        assertEquals(text, String(PrivateChatCrypto.decrypt(ciphertext, nonce, key, aad)))
        assertRejects(ciphertext, nonce, key, PrivateChatCrypto.privateChatDraftAad("node|99", "device-a", "chat-a"))
        assertRejects(ciphertext, nonce, key, PrivateChatCrypto.privateChatDraftAad("node|42", "device-b", "chat-a"))
        assertRejects(ciphertext, nonce, key, PrivateChatCrypto.privateChatDraftAad("node|42", "device-a", "chat-b"))
        assertRejects(ciphertext, nonce, key, PrivateChatCrypto.privateChatAad("chat-a"))
    }

    @Test
    fun draftAadUsesUnambiguousFieldBoundaries() {
        assertNotEquals(
            PrivateChatCrypto.privateChatDraftAad("a|b", "c", "d"),
            PrivateChatCrypto.privateChatDraftAad("a", "b|c", "d"),
        )
    }

    private fun assertRejects(ciphertext: ByteArray, nonce: ByteArray, key: ByteArray, aad: ByteArray) {
        try {
            PrivateChatCrypto.decrypt(ciphertext, nonce, key, aad)
            fail("AES-GCM accepted a draft under a different binding")
        } catch (_: AEADBadTagException) {
            // Expected: AAD mismatch must fail authentication.
        }
    }
}
