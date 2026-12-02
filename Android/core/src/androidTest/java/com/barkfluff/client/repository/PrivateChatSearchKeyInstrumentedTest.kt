package com.barkfluff.client.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.shared.Shared
import com.barkfluff.client.crypto.PrivateChatCrypto
import com.barkfluff.client.grpc.GrpcApiTransport
import com.google.protobuf.ByteString
import com.google.protobuf.Timestamp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PrivateChatSearchKeyInstrumentedTest {
    @Test
    fun rememberedKeyIsAvailableToSearchAfterRepositoryRestartAndForgetInvalidatesIt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val chatId = UUID.randomUUID().toString()
        val passphrase = "remembered-search-key"
        val salt = ByteArray(PrivateChatCrypto.SALT_BYTES) { (it + 1).toByte() }
        val key = PrivateChatCrypto.deriveKey(passphrase, salt)
        val verifier = PrivateChatCrypto.computeVerifier(key)

        val firstRepository = PrivateChatRepository(context, GrpcApiTransport(context))
        assertTrue(firstRepository.unlockExistingChat(chatId, salt, verifier, passphrase, rememberKey = true))

        val secondRepository = PrivateChatRepository(context, GrpcApiTransport(context))
        val epoch = secondRepository.activeSearchKeyEpoch(chatId)
        assertNotNull("remembered key should load before the private chat is opened", epoch)

        val text = "cached private phrase"
        val aad = PrivateChatCrypto.privateChatAad(chatId)
        val (ciphertext, nonce) = PrivateChatCrypto.encrypt(text.toByteArray(), key, aad)
        val message = Shared.EncryptedMessage.newBuilder()
            .setId(19)
            .setChatId(chatId)
            .setSenderId(7)
            .setSentAt(Timestamp.newBuilder().setSeconds(123))
            .setCiphertext(ByteString.copyFrom(ciphertext))
            .setNonce(ByteString.copyFrom(nonce))
            .setAssociatedData(ByteString.copyFrom(aad))
            .build()

        assertEquals(text, secondRepository.decryptSearchMessage(chatId, message, epoch!!))
        secondRepository.forgetKey(chatId)
        assertNull(secondRepository.decryptSearchMessage(chatId, message, epoch))
        assertFalse(secondRepository.isSearchKeyCurrent(chatId, epoch))

        assertTrue(secondRepository.unlockExistingChat(chatId, salt, verifier, passphrase, rememberKey = true))
        val restoredEpoch = secondRepository.activeSearchKeyEpoch(chatId)
        assertNotNull(restoredEpoch)
        secondRepository.forgetAll()
        assertNull(secondRepository.decryptSearchMessage(chatId, message, restoredEpoch!!))
        assertFalse(secondRepository.isSearchKeyCurrent(chatId, restoredEpoch))
    }
}
