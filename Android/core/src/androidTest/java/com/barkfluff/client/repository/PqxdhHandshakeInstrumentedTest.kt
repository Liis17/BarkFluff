package com.barkfluff.client.repository

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.users.UsersApiOuterClass
import com.barkfluff.client.crypto.BarkFluffSignalStore
import com.barkfluff.client.crypto.CryptoStoreScope
import com.barkfluff.client.crypto.PrekeyServerUpdateRequiredException
import com.barkfluff.client.grpc.GrpcApiTransport
import com.barkfluff.client.grpc.UserErrorCodes
import com.barkfluff.client.grpc.isPrivacyRestricted
import com.google.protobuf.ByteString
import com.google.protobuf.Timestamp
import barkfluff.shared.Shared
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ReusedBaseKeyException
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PqxdhHandshakeInstrumentedTest {

    @Test
    fun pqxdhWithEcOneTimeKeyPersistsSessionAndConsumesBothOneTimeKeys() {
        verifyHandshake(includeEcOneTimePrekey = true, useLastResortKyber = false)
    }

    @Test
    fun pqxdhWithoutEcOneTimeKeyUsesKyberOneTimeKey() {
        verifyHandshake(includeEcOneTimePrekey = false, useLastResortKyber = false)
    }

    @Test
    fun pqxdhWithoutEcOneTimeKeyUsesLastResortAndPersistsReplayTuple() {
        verifyHandshake(includeEcOneTimePrekey = false, useLastResortKyber = true)
    }

    @Test
    fun missingPqBundleRequiresServerUpdateAndTransactionFailureRollsBack() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val scope = newScope("missing-pq")
        val store = newStore(context, scope)
        try {
            val identity = IdentityKeyPair.generate()
            assertThrows(PrekeyServerUpdateRequiredException::class.java) {
                UsersApiOuterClass.PrekeyBundle.getDefaultInstance().toLibsignal("peer-device")
            }

            assertThrows(IllegalArgumentException::class.java) {
                store.transaction {
                    store.initialize(identity, 71)
                    throw IllegalArgumentException("simulated libsignal operation failure")
                }
            }
            assertFalse(BarkFluffSignalStore(context) { scope }.isInitialized())
        } finally {
            deleteScope(context, scope)
        }
    }

    @Test
    fun invalidKyberSignatureAndMalformedRequiredFieldsAreRejected() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val aliceScope = newScope("invalid-signature-alice")
        val alice = newStore(context, aliceScope)
        try {
            val bobIdentity = IdentityKeyPair.generate()
            val signedPair = ECKeyPair.generate()
            val signed = SignedPreKeyRecord(
                21,
                System.currentTimeMillis(),
                signedPair,
                bobIdentity.privateKey.calculateSignature(signedPair.publicKey.serialize()),
            )
            val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
            val kyber = KyberPreKeyRecord(
                22,
                System.currentTimeMillis(),
                kyberPair,
                bobIdentity.privateKey.calculateSignature(kyberPair.publicKey.serialize()),
            )
            val bundle = createBundle("bob-device", bobIdentity, signed, null, kyber, lastResort = false)
            val corruptedSignature = bundle.kyberPrekey.signature.toByteArray().also {
                it[it.lastIndex] = (it.last().toInt() xor 1).toByte()
            }
            val invalidSignatureBundle = bundle.toBuilder()
                .setKyberPrekey(bundle.kyberPrekey.toBuilder().setSignature(ByteString.copyFrom(corruptedSignature)))
                .build()
            val address = SignalProtocolAddress("bob-device", 1)

            alice.transaction { alice.initialize(IdentityKeyPair.generate(), 303) }
            assertThrows(Exception::class.java) {
                alice.transaction { SessionBuilder(alice, address).process(invalidSignatureBundle.toLibsignal("bob-device")) }
            }
            assertFalse(alice.containsSession(address))
            assertThrows(InvalidPrekeyBundleException::class.java) {
                bundle.toBuilder().clearSignedPrekey().build().toLibsignal("bob-device")
            }
            assertThrows(InvalidPrekeyBundleException::class.java) {
                bundle.toBuilder()
                    .setKyberPrekey(bundle.kyberPrekey.toBuilder().setPublicKey(ByteString.copyFrom(byteArrayOf(1, 2, 3))))
                    .build()
                    .toLibsignal("bob-device")
            }
        } finally {
            deleteScope(context, aliceScope)
        }
    }

    private companion object {
        const val BOB_USER_ID = 2002L
    }

    /**
     * Инвайт собеседнику уходит одной группой на все его устройства. Первое устройство, принявшее приглашение,
     * закрывает группу: сессии остальных кандидатов удаляются, их приглашения становятся закрытыми.
     */
    @Test
    fun groupInviteReachesEveryRecipientDeviceAndWinnerClosesTheRest() = runBlocking {
        val scenario = SecretScenario(InstrumentationRegistry.getInstrumentation().context, "group", listOf("bob-1", "bob-2"))
        try {
            val pending = scenario.aliceRepository.createSecretChat(BOB_USER_ID, "hello").getOrThrow()
            assertFalse(pending.pendingSend)
            assertEquals(setOf("bob-1", "bob-2"), pending.candidates.keys)
            assertEquals(1, scenario.aliceTransport.sentBatches.size)

            val bob1 = scenario.receive("bob-1", pending)
            val bob2 = scenario.receive("bob-2", pending)
            assertTrue(bob1.isNew)
            assertEquals("hello", bob1.chat.initialPlaintext)

            // A duplicate delivery of the same envelope is recognised by its replay marker: no second chat.
            val replayed = scenario.receive("bob-1", pending)
            assertFalse(replayed.isNew)
            assertEquals(bob1.chat.id, replayed.chat.id)
            assertEquals(1, scenario.bobRepositories.getValue("bob-1").listChats().size)

            val bob1Repository = scenario.bobRepositories.getValue("bob-1")
            assertTrue(bob1Repository.acceptIncomingInvite(bob1.chat.inviteId).isSuccess)
            val history = mutableListOf<SecretChatRepository.HistoryMessage>()
            bob1Repository.persistPendingHistory(bob1.chat.id) { history += it }
            assertEquals(listOf("hello"), history.map { it.plaintext })
            bob1Repository.persistPendingHistory(bob1.chat.id) { history += it }
            assertEquals("delivered greeting is not written twice", 1, history.size)

            // The winning device answers; the sender binds the chat to it and drops the other candidate's session.
            val winnerInvite = pending.candidates.getValue("bob-1")
            assertTrue(scenario.aliceRepository.markInviteResolution(winnerInvite, accepted = true, recipientDeviceId = "bob-1"))
            val bound = scenario.aliceRepository.getChat(pending.id)!!
            assertEquals("bob-1", bound.peerDeviceId)
            assertTrue(bound.accepted)
            assertTrue(bound.candidates.isEmpty())
            assertTrue(scenario.alice.containsSession(SignalProtocolAddress("bob-1", 1)))
            assertFalse(scenario.alice.containsSession(SignalProtocolAddress("bob-2", 1)))
            assertFalse(scenario.aliceRepository.markInviteResolution(winnerInvite, accepted = true, recipientDeviceId = "bob-1"))

            // The second device learns about the resolution from its other device and forgets the invite.
            scenario.bobRepositories.getValue("bob-2").markInvitedElsewhere(bob2.chat.inviteId)
            assertNull(scenario.bobRepositories.getValue("bob-2").getChat(bob2.chat.id))
        } finally {
            scenario.close()
        }
    }

    /** Пустое приветствие — только строка приглашения, без пустого пузыря в истории получателя. */
    @Test
    fun emptyGreetingLeavesNoHistoryEntryForRecipient() = runBlocking {
        val scenario = SecretScenario(InstrumentationRegistry.getInstrumentation().context, "empty-greeting", listOf("bob-1"))
        try {
            val pending = scenario.aliceRepository.createSecretChat(BOB_USER_ID, "").getOrThrow()
            val bob = scenario.receive("bob-1", pending)
            assertEquals("", bob.chat.initialPlaintext)
            val bobRepository = scenario.bobRepositories.getValue("bob-1")
            assertTrue(bobRepository.acceptIncomingInvite(bob.chat.inviteId).isSuccess)

            val received = mutableListOf<SecretChatRepository.HistoryMessage>()
            bobRepository.persistPendingHistory(bob.chat.id) { received += it }
            assertTrue("empty greeting must not appear in history", received.isEmpty())
        } finally {
            scenario.close()
        }
    }

    /** Отказ приватностью окончателен: ожидающий чат и сессии кандидатов удаляются, повтор создаёт новый чат. */
    @Test
    fun privacyRefusalRemovesPendingChatAndItsSessionsThenRetryStartsFresh() = runBlocking {
        val scenario = SecretScenario(InstrumentationRegistry.getInstrumentation().context, "privacy", listOf("bob-1", "bob-2"))
        try {
            scenario.aliceTransport.sendFailure = statusFailure(Status.Code.FAILED_PRECONDITION, UserErrorCodes.PRIVACY_RESTRICTED)
            val refused = scenario.aliceRepository.createSecretChat(BOB_USER_ID, "hi")
            assertTrue(refused.isFailure)
            assertTrue(refused.exceptionOrNull()!!.isPrivacyRestricted())
            assertTrue(scenario.aliceRepository.listChats().isEmpty())
            assertFalse(scenario.alice.containsSession(SignalProtocolAddress("bob-1", 1)))
            assertFalse(scenario.alice.containsSession(SignalProtocolAddress("bob-2", 1)))

            scenario.aliceTransport.sendFailure = null
            val retried = scenario.aliceRepository.createSecretChat(BOB_USER_ID, "hi again").getOrThrow()
            assertEquals(setOf("bob-1", "bob-2"), retried.candidates.keys)
            assertEquals(1, scenario.aliceRepository.listChats().size)
        } finally {
            scenario.close()
        }
    }

    /** Сетевой сбой не отменяет приглашение: чат ждёт подтверждения, а повтор отправляет ту же группу. */
    @Test
    fun networkFailureKeepsPendingInviteAndRetryCompletesTheSameGroup() = runBlocking {
        val scenario = SecretScenario(InstrumentationRegistry.getInstrumentation().context, "network", listOf("bob-1", "bob-2"))
        try {
            scenario.aliceTransport.sendFailure = statusFailure(Status.Code.UNAVAILABLE)
            assertTrue(scenario.aliceRepository.createSecretChat(BOB_USER_ID, "hi").isFailure)
            val waiting = scenario.aliceRepository.listChats().single()
            assertTrue(waiting.pendingSend)
            assertEquals(setOf("bob-1", "bob-2"), waiting.pendingEnvelopes.keys)

            scenario.aliceTransport.sendFailure = null
            scenario.aliceRepository.retryPendingOperations()
            val sent = scenario.aliceRepository.listChats().single()
            assertFalse(sent.pendingSend)
            assertEquals(setOf("bob-1", "bob-2"), sent.candidates.keys)
            assertEquals(1, scenario.aliceTransport.sentBatches.size)
        } finally {
            scenario.close()
        }
    }

    /** Отмена собственного ожидающего приглашения удаляет чат и сессии кандидатов локально, без отзыва на сервере. */
    @Test
    fun cancelOutgoingInviteRemovesPendingChatAndItsSessions() = runBlocking {
        val scenario = SecretScenario(InstrumentationRegistry.getInstrumentation().context, "cancel", listOf("bob-1", "bob-2"))
        try {
            scenario.aliceTransport.sendFailure = statusFailure(Status.Code.UNAVAILABLE)
            assertTrue(scenario.aliceRepository.createSecretChat(BOB_USER_ID, "hi").isFailure)
            val waiting = scenario.aliceRepository.listChats().single()

            assertTrue(scenario.aliceRepository.cancelOutgoingInvite(waiting.id).isSuccess)
            assertTrue(scenario.aliceRepository.listChats().isEmpty())
            assertFalse(scenario.alice.containsSession(SignalProtocolAddress("bob-1", 1)))
            assertFalse(scenario.alice.containsSession(SignalProtocolAddress("bob-2", 1)))
            assertTrue(scenario.aliceTransport.sentBatches.isEmpty())
        } finally {
            scenario.close()
        }
    }

    /** Приглашение, пришедшее во время запроса ожидающих, сверка не удаляет; известное до запроса — удаляет, если сервер его закрыл. */
    @Test
    fun reconcileKeepsInviteThatArrivedWhileListingAndDropsClosedKnownInvite() = runBlocking {
        val scenario = SecretScenario(InstrumentationRegistry.getInstrumentation().context, "reconcile", listOf("bob-1"))
        try {
            val pending = scenario.aliceRepository.createSecretChat(BOB_USER_ID, "hi").getOrThrow()
            val bobRepository = scenario.bobRepositories.getValue("bob-1")

            val knownBeforeListing = bobRepository.incomingInviteIds()
            val arrived = scenario.receive("bob-1", pending)
            assertTrue(bobRepository.reconcileIncomingInvites(serverPendingIds = emptySet(), knownBeforeListing = knownBeforeListing).isEmpty())
            assertNotNull(bobRepository.getChat(arrived.chat.id))

            val known = bobRepository.incomingInviteIds()
            assertEquals(listOf(arrived.chat.inviteId), bobRepository.reconcileIncomingInvites(serverPendingIds = emptySet(), knownBeforeListing = known))
            assertNull(bobRepository.getChat(arrived.chat.id))
        } finally {
            scenario.close()
        }
    }

    /** Собственный accept без ответа сервера проиграл гонку другому устройству: локальный чат тоже удаляется. */
    @Test
    fun invitedElsewhereRemovesChatWhoseAcceptIsStillUnconfirmed() = runBlocking {
        val scenario = SecretScenario(InstrumentationRegistry.getInstrumentation().context, "elsewhere", listOf("bob-1"))
        try {
            val pending = scenario.aliceRepository.createSecretChat(BOB_USER_ID, "hi").getOrThrow()
            val bobRepository = scenario.bobRepositories.getValue("bob-1")
            val arrived = scenario.receive("bob-1", pending)

            scenario.bobTransports.getValue("bob-1").acceptFailure = IllegalStateException("accept RPC unavailable")
            assertTrue(bobRepository.acceptIncomingInvite(arrived.chat.inviteId).getOrThrow().accepted)

            bobRepository.markInvitedElsewhere(arrived.chat.inviteId)
            assertNull(bobRepository.getChat(arrived.chat.id))
        } finally {
            scenario.close()
        }
    }

    /** PQXDH обязателен: без Kyber-ключа приглашение не создаётся и ничего не отправляется. */
    @Test
    fun bundleWithoutPostQuantumKeyRefusesInviteWithoutSending() = runBlocking {
        val scenario = SecretScenario(
            InstrumentationRegistry.getInstrumentation().context,
            "no-pq",
            listOf("bob-1"),
            stripKyber = true,
        )
        try {
            val result = scenario.aliceRepository.createSecretChat(BOB_USER_ID, "hi")
            assertTrue(result.exceptionOrNull() is PrekeyServerUpdateRequiredException)
            assertTrue(scenario.aliceTransport.sentBatches.isEmpty())
            assertTrue(scenario.aliceRepository.listChats().isEmpty())
        } finally {
            scenario.close()
        }
    }

    /** Logout во время выборки prekey-bundle не сохраняет чат и не публикует приглашение. */
    @Test
    fun logoutDuringBundleFetchCannotPersistChatOrPublishInvite() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().context
        val scenario = SecretScenario(context, "logout", listOf("bob-1"))
        try {
            scenario.aliceTransport.fetchStarted = CompletableDeferred()
            scenario.aliceTransport.fetchGate = CompletableDeferred()
            val create = async { scenario.aliceRepository.createSecretChat(BOB_USER_ID, "must never publish") }
            scenario.aliceTransport.fetchStarted!!.await()
            scenario.alice.reset()
            scenario.aliceTransport.fetchGate!!.complete(Unit)

            assertTrue(create.await().isFailure)
            assertTrue(scenario.aliceTransport.sentBatches.isEmpty())
            val afterLogout = newStore(context, scenario.aliceScope)
            assertTrue(SecretChatRepository(scenario.aliceTransport, afterLogout).listChats().isEmpty())
            assertFalse(afterLogout.isInitialized())
        } finally {
            scenario.close()
        }
    }

    /**
     * Алиса и устройства собеседника с PQXDH-ключами. Группа инвайтов уходит на все устройства собеседника;
     * каждое устройство получает свой envelope и принимает приглашение своим хранилищем.
     */
    private inner class SecretScenario(
        private val context: Context,
        label: String,
        bobDeviceIds: List<String>,
        stripKyber: Boolean = false,
    ) {
        val aliceScope: CryptoStoreScope = newScope("$label-alice")
        val alice: BarkFluffSignalStore = newStore(context, aliceScope).also {
            initializeDevice(it, registrationId = 101, keyIdBase = 11)
        }
        val bobScopes: Map<String, CryptoStoreScope> = bobDeviceIds.associateWith { newScope("$label-$it") }
        val bobStores: Map<String, BarkFluffSignalStore>
        private val bobBundles: Map<String, UsersApiOuterClass.PrekeyBundle>
        val bobKeys: Map<String, DeviceKeys>

        init {
            val stores = LinkedHashMap<String, BarkFluffSignalStore>()
            val bundles = LinkedHashMap<String, UsersApiOuterClass.PrekeyBundle>()
            val deviceKeys = LinkedHashMap<String, DeviceKeys>()
            bobDeviceIds.forEachIndexed { index, deviceId ->
                val store = newStore(context, bobScopes.getValue(deviceId))
                val keys = initializeDevice(store, registrationId = 202, keyIdBase = 21 + index * 10)
                val bundle = createBundle(deviceId, keys.identity, keys.signed, keys.ec, keys.kyber, lastResort = true)
                stores[deviceId] = store
                deviceKeys[deviceId] = keys
                bundles[deviceId] = if (stripKyber) bundle.toBuilder().clearKyberPrekey().build() else bundle
            }
            bobStores = stores
            bobKeys = deviceKeys
            bobBundles = bundles
        }

        val aliceTransport = FakeSecretChatTransport(context, bobBundles)
        val aliceRepository = SecretChatRepository(aliceTransport, alice)
        val bobTransports: Map<String, FakeSecretChatTransport> =
            bobDeviceIds.associateWith { FakeSecretChatTransport(context, emptyMap()) }
        val bobRepositories: Map<String, SecretChatRepository> =
            bobDeviceIds.associateWith { SecretChatRepository(bobTransports.getValue(it), bobStores.getValue(it)) }

        /** Устройство собеседника принимает своё приглашение из последней группы Алисы. */
        suspend fun receive(deviceId: String, sent: SecretChatRepository.SecretChat): SecretChatRepository.IncomingInvite =
            bobRepositories.getValue(deviceId).receiveIncomingInvite(
                inviteId = sent.candidates.getValue(deviceId),
                inviteGroupId = sent.inviteGroupId,
                senderUserId = aliceScope.userId,
                senderDeviceId = aliceScope.deviceId,
                initialEnvelope = aliceTransport.sentBatches.last().getValue(deviceId),
                serverExpiresAtSeconds = 0L,
            ).getOrThrow()!!

        fun close() {
            alice.completeHistoryClear(aliceScope)
            bobStores.forEach { (deviceId, store) -> store.completeHistoryClear(bobScopes.getValue(deviceId)) }
            (listOf(aliceScope) + bobScopes.values).forEach { deleteScope(context, it) }
        }
    }

    @Test
    fun incomingPrekeyBeforeInviteRotatesOnlySessionBindingAndReplayKeepsIt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().context
        val scenario = SecretScenario(context, "binding", listOf("bob-1"))
        val alice = scenario.alice
        val bob = scenario.bobStores.getValue("bob-1")
        val bobKeys = scenario.bobKeys.getValue("bob-1")
        val aliceRepository = scenario.aliceRepository
        val bobRepository = scenario.bobRepositories.getValue("bob-1")
        val bobTransport = scenario.bobTransports.getValue("bob-1")
        try {
            val aliceChat = aliceRepository.createSecretChat(BOB_USER_ID, "original initial").getOrThrow()
            val received = scenario.receive("bob-1", aliceChat)
            val accepted = bobRepository.acceptIncomingInvite(received.chat.inviteId).getOrThrow()
            aliceRepository.markInviteResolution(aliceChat.candidates.getValue("bob-1"), true, "bob-1")
            val originalHash = accepted.initialEnvelopeHash
            val originalBinding = accepted.sessionBindingId
            bobRepository.persistPendingHistory(accepted.id) { }

            val rotatedKeys = rotateFixtureKeys(bob, bobKeys.identity, 61)
            val rotatedBundle = createBundle("bob-1", rotatedKeys.identity, rotatedKeys.signed, rotatedKeys.ec, rotatedKeys.kyber, false)
            val newPrekeyEnvelope = alice.transaction {
                val address = SignalProtocolAddress("bob-1", 1)
                SessionBuilder(alice, address).process(rotatedBundle.toLibsignal("bob-1"))
                SessionCipher(alice, address).encrypt("replacement handshake".toByteArray(StandardCharsets.UTF_8)).serialize()
            }
            val earlyMessage = Shared.SecretEnvelope.newBuilder().setMessageId("replacement-prekey")
                .setSenderUserId(scenario.aliceScope.userId).setSenderDeviceId(scenario.aliceScope.deviceId)
                .setEnvelope(ByteString.copyFrom(newPrekeyEnvelope))
                .setSentAt(Timestamp.newBuilder().setSeconds(321)).build()

            val decrypted = bobRepository.decryptIncoming(earlyMessage).getOrThrow()
            assertTrue(decrypted.isPrekeyMessage)
            val rotatedChat = bobRepository.getChat(accepted.id)!!
            assertNotEquals(originalBinding, rotatedChat.sessionBindingId)
            assertEquals(originalHash, rotatedChat.initialEnvelopeHash)
            assertFalse(bobRepository.hasCurrentSessionBinding(accepted.id, checkNotNull(originalBinding)))
            assertTrue(bobRepository.hasActiveSession(rotatedChat))
            assertTrue(bobRepository.hasCurrentSessionBinding(rotatedChat.id, checkNotNull(rotatedChat.sessionBindingId)))

            val duplicate = bobRepository.decryptIncoming(earlyMessage).getOrThrow()
            assertTrue(duplicate.duplicate)
            assertEquals(rotatedChat.sessionBindingId, duplicate.chat?.sessionBindingId)
            val redeliveredPrekey = earlyMessage.toBuilder().setMessageId("replacement-prekey-redelivered").build()
            assertTrue(bobRepository.decryptIncoming(redeliveredPrekey).getOrThrow().duplicate)
            assertEquals(rotatedChat.sessionBindingId, bobRepository.getChat(accepted.id)?.sessionBindingId)
            val replayAccepted = bobRepository.receiveIncomingInvite(
                "replacement-invite", "replacement-group", scenario.aliceScope.userId,
                scenario.aliceScope.deviceId, newPrekeyEnvelope, 0L,
            ).getOrThrow()!!.chat
            assertEquals(rotatedChat.sessionBindingId, replayAccepted.sessionBindingId)
            assertEquals(originalHash, replayAccepted.initialEnvelopeHash)

            val bobReply = bob.transaction {
                val encrypted = SessionCipher(bob, SignalProtocolAddress(scenario.aliceScope.deviceId, 1))
                    .encrypt("encrypted response".toByteArray(StandardCharsets.UTF_8))
                assertEquals(CiphertextMessage.WHISPER_TYPE, encrypted.type)
                encrypted.serialize()
            }
            val redeliveredAfterResponse = earlyMessage.toBuilder()
                .setMessageId("replacement-prekey-after-response")
                .build()
            assertTrue(bobRepository.decryptIncoming(redeliveredAfterResponse).getOrThrow().duplicate)
            assertEquals(rotatedChat.sessionBindingId, bobRepository.getChat(accepted.id)?.sessionBindingId)
            aliceRepository.decryptIncoming(secretEnvelope("encrypted-response", BOB_USER_ID, "bob-1", bobReply)).getOrThrow()
            val ordinaryAfterResponse = alice.transaction {
                val encrypted = SessionCipher(alice, SignalProtocolAddress("bob-1", 1))
                    .encrypt("ordinary follow-up".toByteArray(StandardCharsets.UTF_8))
                assertEquals(CiphertextMessage.WHISPER_TYPE, encrypted.type)
                encrypted.serialize()
            }
            val ordinaryResult = bobRepository.decryptIncoming(
                secretEnvelope("ordinary-follow-up", scenario.aliceScope.userId, scenario.aliceScope.deviceId, ordinaryAfterResponse),
            ).getOrThrow()
            assertFalse(ordinaryResult.isPrekeyMessage)
            assertEquals(rotatedChat.sessionBindingId, ordinaryResult.chat?.sessionBindingId)

            val restartedRepository = SecretChatRepository(bobTransport, newStore(context, scenario.bobScopes.getValue("bob-1")))
            val restartedChat = restartedRepository.getChat(accepted.id)!!
            assertEquals(replayAccepted.sessionBindingId, restartedChat.sessionBindingId)
            assertTrue(restartedRepository.hasActiveSession(restartedChat))
            val recovered = mutableListOf<SecretChatRepository.HistoryMessage>()
            restartedRepository.persistPendingHistory(accepted.id) { recovered += it }
            assertEquals(setOf("replacement handshake", "ordinary follow-up"), recovered.map { it.plaintext }.toSet())
        } finally {
            scenario.close()
        }
    }

    @Test
    fun ordinaryMessagePromotesAnArchivedSessionAndRestoresItsBinding() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().context
        val scenario = SecretScenario(context, "archived", listOf("bob-1"))
        val alice = scenario.alice
        val bob = scenario.bobStores.getValue("bob-1")
        val bobKeys = scenario.bobKeys.getValue("bob-1")
        val aliceRepository = scenario.aliceRepository
        val bobRepository = scenario.bobRepositories.getValue("bob-1")
        try {
            val aliceChat = aliceRepository.createSecretChat(BOB_USER_ID, "original initial").getOrThrow()
            val received = scenario.receive("bob-1", aliceChat)
            val accepted = bobRepository.acceptIncomingInvite(received.chat.inviteId).getOrThrow()
            aliceRepository.markInviteResolution(aliceChat.candidates.getValue("bob-1"), true, "bob-1")
            val bobChat = accepted
            val aliceAddress = SignalProtocolAddress("bob-1", 1)
            val bobReply = bob.transaction {
                SessionCipher(bob, SignalProtocolAddress(scenario.aliceScope.deviceId, 1))
                    .encrypt("reply on session A".toByteArray(StandardCharsets.UTF_8)).serialize()
            }
            aliceRepository.decryptIncoming(
                secretEnvelope("reply-session-a", BOB_USER_ID, "bob-1", bobReply),
            ).getOrThrow()
            val aliceSessionA = alice.loadSession(aliceAddress).serialize()
            val bobBindingA = bobRepository.getChat(bobChat.id)!!.sessionBindingId
            assertFalse(aliceRepository.getChat(aliceChat.id)?.sessionBindingId.isNullOrBlank())

            val rotatedBobKeys = rotateFixtureKeys(bob, bobKeys.identity, 61)
            val rotatedBundle = createBundle(
                "bob-1", rotatedBobKeys.identity, rotatedBobKeys.signed, null, rotatedBobKeys.kyber, false,
            )
            val sessionBHandshake = alice.transaction {
                SessionBuilder(alice, aliceAddress).process(rotatedBundle.toLibsignal("bob-1"))
                SessionCipher(alice, aliceAddress).encrypt("session B handshake".toByteArray(StandardCharsets.UTF_8)).serialize()
            }
            bobRepository.decryptIncoming(
                secretEnvelope("session-b-handshake", scenario.aliceScope.userId, scenario.aliceScope.deviceId, sessionBHandshake),
            ).getOrThrow()
            val bobBindingB = bobRepository.getChat(bobChat.id)!!.sessionBindingId
            assertNotEquals(bobBindingA, bobBindingB)

            val archivedSessionMessage = alice.transaction {
                alice.storeSession(aliceAddress, SessionRecord(aliceSessionA))
                val encrypted = SessionCipher(alice, aliceAddress)
                    .encrypt("message from archived A".toByteArray(StandardCharsets.UTF_8))
                assertEquals(CiphertextMessage.WHISPER_TYPE, encrypted.type)
                encrypted.serialize()
            }
            val promoted = bobRepository.decryptIncoming(
                secretEnvelope("archived-a-message", scenario.aliceScope.userId, scenario.aliceScope.deviceId, archivedSessionMessage),
            ).getOrThrow()

            assertEquals("message from archived A", promoted.plaintext)
            assertEquals(bobBindingA, promoted.chat?.sessionBindingId)
            assertEquals(bobBindingA, bobRepository.getChat(bobChat.id)?.sessionBindingId)
            assertTrue(bobRepository.hasCurrentSessionBinding(bobChat.id, checkNotNull(bobBindingA)))
        } finally {
            scenario.close()
        }
    }

    private fun secretEnvelope(messageId: String, senderUserId: Long, senderDeviceId: String, serialized: ByteArray) =
        Shared.SecretEnvelope.newBuilder()
            .setMessageId(messageId)
            .setSenderUserId(senderUserId)
            .setSenderDeviceId(senderDeviceId)
            .setEnvelope(ByteString.copyFrom(serialized))
            .setSentAt(Timestamp.newBuilder().setSeconds(789))
            .build()

    private fun rotateFixtureKeys(store: BarkFluffSignalStore, identity: IdentityKeyPair, keyIdBase: Int): DeviceKeys {
        val signedPair = ECKeyPair.generate()
        val signed = SignedPreKeyRecord(
            keyIdBase,
            System.currentTimeMillis(),
            signedPair,
            identity.privateKey.calculateSignature(signedPair.publicKey.serialize()),
        )
        val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val kyber = KyberPreKeyRecord(
            keyIdBase + 1,
            System.currentTimeMillis(),
            kyberPair,
            identity.privateKey.calculateSignature(kyberPair.publicKey.serialize()),
        )
        store.transaction {
            store.storeSignedPreKey(signed.id, signed)
            store.storeKyberPreKey(kyber.id, kyber)
            store.addLastResortKyberPreKeyId(kyber.id)
        }
        return DeviceKeys(identity, signed, null, kyber)
    }

    @Test
    fun failedHistoryHandoffRecoversAfterRestartWithoutResurrectingClearedText() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().context
        val scenario = SecretScenario(context, "history-restart", listOf("bob-1"))
        try {
            val pending = scenario.aliceRepository.createSecretChat(BOB_USER_ID, "durable first text").getOrThrow()
            val received = scenario.receive("bob-1", pending)
            val transport = scenario.bobTransports.getValue("bob-1")
            val repository = scenario.bobRepositories.getValue("bob-1")
            transport.acceptFailure = IllegalStateException("accept RPC unavailable")
            assertTrue(repository.acceptIncomingInvite(received.chat.inviteId).getOrThrow().pendingAcceptInviteIds.isNotEmpty())

            val reopened = SecretChatRepository(transport, newStore(context, scenario.bobScopes.getValue("bob-1")))
            transport.acceptFailure = null
            reopened.retryPendingOperations()
            assertTrue(reopened.getChat(received.chat.id)!!.pendingAcceptInviteIds.isEmpty())
            assertEquals(listOf(received.chat.inviteId), transport.acceptedInviteIds)
            scenario.aliceRepository.markInviteResolution(pending.candidates.getValue("bob-1"), true, "bob-1")
            val raw = scenario.alice.transaction {
                SessionCipher(scenario.alice, SignalProtocolAddress("bob-1", 1))
                    .encrypt("message after invitation".toByteArray(StandardCharsets.UTF_8)).serialize()
            }
            val envelope = secretEnvelope("history-message", scenario.aliceScope.userId, scenario.aliceScope.deviceId, raw)
            assertEquals("message after invitation", reopened.decryptIncoming(envelope).getOrThrow().plaintext)

            val rows = linkedMapOf<String, SecretChatRepository.HistoryMessage>()
            assertTrue(runCatching {
                reopened.persistPendingHistory(received.chat.id) {
                    rows[it.messageId] = it
                    error("process interrupted after cache upsert, before crypto marker commit")
                }
            }.isFailure)
            assertTrue(transport.ackedMessageIds.isEmpty())
            val recovered = SecretChatRepository(transport, newStore(context, scenario.bobScopes.getValue("bob-1")))
            recovered.persistPendingHistory(received.chat.id) { rows[it.messageId] = it }
            assertEquals(2, rows.size)
            assertEquals(setOf("durable first text", "message after invitation"), rows.values.map { it.plaintext }.toSet())
            assertEquals(789000L, rows.getValue("in:history-message").sentAtMillis)
            assertEquals(listOf("history-message"), transport.ackedMessageIds)
            val delivered = recovered.decryptIncoming(envelope).getOrThrow()
            assertTrue(delivered.duplicate)
            assertFalse(delivered.historyPending)
            assertEquals("", delivered.plaintext)
            recovered.persistPendingHistory(received.chat.id) { error("delivered message must not be handed off again") }
            recovered.clearHistory { rows.clear() }
            assertTrue(recovered.decryptIncoming(envelope).getOrThrow().duplicate)
            recovered.persistPendingHistory(received.chat.id) { error("cleared history must not resurrect") }
            assertTrue(rows.isEmpty())
            assertTrue(scenario.bobStores.getValue("bob-1").containsSession(SignalProtocolAddress(scenario.aliceScope.deviceId, 1)))

            val ownRows = mutableListOf<SecretChatRepository.HistoryMessage>()
            scenario.aliceRepository.persistPendingHistory(pending.id) { ownRows += it }
            assertEquals(scenario.aliceScope.userId, ownRows.single().senderUserId)
            assertEquals("durable first text", ownRows.single().plaintext)
            val bound = scenario.aliceRepository.getChat(pending.id)!!
            scenario.aliceRepository.sendMessage(bound, "sent before UI closed").getOrThrow()
            val sentRows = mutableListOf<SecretChatRepository.HistoryMessage>()
            SecretChatRepository(scenario.aliceTransport, newStore(context, scenario.aliceScope))
                .persistPendingHistory(bound.id) { sentRows += it }
            assertEquals("out:sent-1", sentRows.single().messageId)
            assertEquals("sent before UI closed", sentRows.single().plaintext)
        } finally {
            scenario.close()
        }
    }

    @Test
    fun blockedAckDoesNotHoldHistoryLockForClearOrLogout() = runBlocking {
        val scenario = SecretScenario(InstrumentationRegistry.getInstrumentation().context, "blocked-ack", listOf("bob-1"))
        val transport = scenario.bobTransports.getValue("bob-1")
        try {
            val chatId = scenario.preparePendingMessage("blocked-ack")
            val repository = scenario.bobRepositories.getValue("bob-1")
            transport.ackStarted = CompletableDeferred()
            transport.ackGate = CompletableDeferred()
            val handoff = async { repository.persistPendingHistory(chatId) { } }
            withTimeout(5_000) { transport.ackStarted!!.await() }
            withTimeout(5_000) {
                repository.awaitHistoryIdle()
                repository.clearHistory { }
            }
            transport.ackGate!!.complete(Unit)
            assertEquals(setOf("blocked-ack"), handoff.await())
            repository.persistPendingHistory(chatId) { error("cleared history must not resurrect") }
            withTimeout(5_000) { repository.awaitHistoryIdle() }
        } finally {
            transport.ackGate?.complete(Unit)
            scenario.close()
        }
    }

    @Test
    fun failedHistoryScrubStillClearsCacheAndRecoveryScrubsBeforeHandoff() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().context
        val scenario = SecretScenario(context, "failed-scrub", listOf("bob-1"))
        try {
            val chatId = scenario.preparePendingMessage("failed-scrub")
            val store = scenario.bobStores.getValue("bob-1")
            val scope = scenario.bobScopes.getValue("bob-1")
            var cacheCleared = false
            store.invalidateForLogout()
            assertTrue(runCatching {
                scenario.bobRepositories.getValue("bob-1").clearHistory { cacheCleared = true }
            }.isFailure)
            assertTrue(cacheCleared)
            assertTrue(store.hasHistoryClearPending(scope))
            val restarted = newStore(context, scope)
            SecretChatRepository(scenario.bobTransports.getValue("bob-1"), restarted)
                .persistPendingHistory(chatId) { error("cleared history must not resurrect after recovery") }
            assertFalse(restarted.hasHistoryClearPending(scope))
            assertFalse(replayContains(restarted, "pending text"))
        } finally {
            scenario.close()
        }
    }

    private suspend fun SecretScenario.preparePendingMessage(messageId: String): String {
        val pending = aliceRepository.createSecretChat(BOB_USER_ID, "first greeting").getOrThrow()
        val received = receive("bob-1", pending)
        val repository = bobRepositories.getValue("bob-1")
        repository.acceptIncomingInvite(received.chat.inviteId).getOrThrow()
        repository.persistPendingHistory(received.chat.id) { }
        aliceRepository.markInviteResolution(pending.candidates.getValue("bob-1"), true, "bob-1")
        val raw = alice.transaction {
            SessionCipher(alice, SignalProtocolAddress("bob-1", 1))
                .encrypt("pending text".toByteArray(StandardCharsets.UTF_8)).serialize()
        }
        val envelope = secretEnvelope(messageId, aliceScope.userId, aliceScope.deviceId, raw)
        assertEquals("pending text", repository.decryptIncoming(envelope).getOrThrow().plaintext)
        bobTransports.getValue("bob-1").ackedMessageIds.clear()
        return received.chat.id
    }

    private fun replayContains(store: BarkFluffSignalStore, text: String): Boolean =
        store.allReplay().values.any {
            String(android.util.Base64.decode(it, android.util.Base64.NO_WRAP), StandardCharsets.ISO_8859_1).contains(text)
        }

    private fun verifyHandshake(includeEcOneTimePrekey: Boolean, useLastResortKyber: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().context
        val aliceScope = newScope("alice")
        val bobScope = newScope("bob")
        val alice = newStore(context, aliceScope)
        val bob = newStore(context, bobScope)
        val peerDeviceId = "bob-device"
        val aliceAddress = SignalProtocolAddress(peerDeviceId, 1)
        val bobAddress = SignalProtocolAddress("alice-device", 1)

        try {
            val aliceIdentity = IdentityKeyPair.generate()
            val bobIdentity = IdentityKeyPair.generate()
            val signedPrekeyPair = ECKeyPair.generate()
            val signedPrekey = SignedPreKeyRecord(
                11,
                System.currentTimeMillis(),
                signedPrekeyPair,
                bobIdentity.privateKey.calculateSignature(signedPrekeyPair.publicKey.serialize()),
            )
            val ecOneTimePrekey = PreKeyRecord(12, ECKeyPair.generate())
            val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
            val kyberSignature = bobIdentity.privateKey.calculateSignature(kyberPair.publicKey.serialize())
            val kyberPrekey = KyberPreKeyRecord(13, System.currentTimeMillis(), kyberPair, kyberSignature)

            alice.transaction { alice.initialize(aliceIdentity, 101) }
            bob.transaction {
                bob.initialize(bobIdentity, 202)
                bob.storeSignedPreKey(signedPrekey.id, signedPrekey)
                bob.storeKyberPreKey(kyberPrekey.id, kyberPrekey)
                if (useLastResortKyber) bob.addLastResortKyberPreKeyId(kyberPrekey.id)
                if (includeEcOneTimePrekey) bob.storePreKey(ecOneTimePrekey.id, ecOneTimePrekey)
            }

            val protoBundle = createBundle(
                peerDeviceId = peerDeviceId,
                identity = bobIdentity,
                signedPrekey = signedPrekey,
                ecOneTimePrekey = ecOneTimePrekey.takeIf { includeEcOneTimePrekey },
                kyberPrekey = kyberPrekey,
                lastResort = useLastResortKyber,
            )
            val firstCiphertext = alice.transaction {
                SessionBuilder(alice, aliceAddress).process(protoBundle.toLibsignal(peerDeviceId))
                SessionCipher(alice, aliceAddress).encrypt("hello PQXDH".toByteArray(StandardCharsets.UTF_8))
            }
            assertEquals(CiphertextMessage.PREKEY_TYPE, firstCiphertext.type)

            val corrupted = firstCiphertext.serialize().clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            assertThrows(Exception::class.java) {
                bob.transaction {
                    SessionCipher(bob, bobAddress).decrypt(PreKeySignalMessage(corrupted))
                }
            }
            assertTrue(bob.containsKyberPreKey(kyberPrekey.id))
            assertEquals(includeEcOneTimePrekey, bob.containsPreKey(ecOneTimePrekey.id))
            assertFalse(bob.containsSession(bobAddress))

            val bobAfterRestart = newStore(context, bobScope)
            val received = bobAfterRestart.transaction {
                SessionCipher(bobAfterRestart, bobAddress).decrypt(PreKeySignalMessage(firstCiphertext.serialize()))
            }
            assertArrayEquals("hello PQXDH".toByteArray(StandardCharsets.UTF_8), received)
            assertEquals(includeEcOneTimePrekey, bobAfterRestart.containsPreKey(ecOneTimePrekey.id))
            assertEquals(useLastResortKyber, bobAfterRestart.containsKyberPreKey(kyberPrekey.id))

            if (useLastResortKyber) {
                val secondAliceScope = newScope("alice-second-sender")
                try {
                    val secondAlice = newStore(context, secondAliceScope)
                    val secondAliceDeviceId = "alice-two-device"
                    val secondAliceIdentity = IdentityKeyPair.generate()
                    secondAlice.transaction { secondAlice.initialize(secondAliceIdentity, 404) }
                    val secondAliceAddress = SignalProtocolAddress(peerDeviceId, 1)
                    val secondBobAddress = SignalProtocolAddress(secondAliceDeviceId, 1)
                    val secondCiphertext = secondAlice.transaction {
                        SessionBuilder(secondAlice, secondAliceAddress).process(protoBundle.toLibsignal(peerDeviceId))
                        SessionCipher(secondAlice, secondAliceAddress).encrypt(
                            "second sender".toByteArray(StandardCharsets.UTF_8),
                        )
                    }
                    assertEquals(CiphertextMessage.PREKEY_TYPE, secondCiphertext.type)
                    val secondReceived = bobAfterRestart.transaction {
                        SessionCipher(bobAfterRestart, secondBobAddress)
                            .decrypt(PreKeySignalMessage(secondCiphertext.serialize()))
                    }
                    assertArrayEquals("second sender".toByteArray(StandardCharsets.UTF_8), secondReceived)
                    assertTrue(bobAfterRestart.containsKyberPreKey(kyberPrekey.id))
                } finally {
                    deleteScope(context, secondAliceScope)
                }

                val baseKey = ECKeyPair.generate().publicKey
                bobAfterRestart.transaction {
                    bobAfterRestart.markKyberPreKeyUsed(kyberPrekey.id, signedPrekey.id, baseKey)
                }
                assertThrows(ReusedBaseKeyException::class.java) {
                    bobAfterRestart.transaction {
                        bobAfterRestart.markKyberPreKeyUsed(kyberPrekey.id, signedPrekey.id, baseKey)
                    }
                }
                bobAfterRestart.forgetSecretChats()
                assertThrows(ReusedBaseKeyException::class.java) {
                    bobAfterRestart.transaction {
                        bobAfterRestart.markKyberPreKeyUsed(kyberPrekey.id, signedPrekey.id, baseKey)
                    }
                }
            }

            val reply = bobAfterRestart.transaction {
                SessionCipher(bobAfterRestart, bobAddress).encrypt("reply".toByteArray(StandardCharsets.UTF_8))
            }
            assertEquals(CiphertextMessage.WHISPER_TYPE, reply.type)
            val aliceAfterRestart = newStore(context, aliceScope)
            val replyPlaintext = aliceAfterRestart.transaction {
                SessionCipher(aliceAfterRestart, aliceAddress).decrypt(SignalMessage(reply.serialize()))
            }
            assertArrayEquals("reply".toByteArray(StandardCharsets.UTF_8), replyPlaintext)
        } finally {
            deleteScope(context, aliceScope)
            deleteScope(context, bobScope)
        }
    }

    private fun createBundle(
        peerDeviceId: String,
        identity: IdentityKeyPair,
        signedPrekey: SignedPreKeyRecord,
        ecOneTimePrekey: PreKeyRecord?,
        kyberPrekey: KyberPreKeyRecord,
        lastResort: Boolean,
    ): UsersApiOuterClass.PrekeyBundle {
        val signed = UsersApiOuterClass.SignedPreKey.newBuilder()
            .setPrekeyId(signedPrekey.id)
            .setPublicKey(ByteString.copyFrom(signedPrekey.keyPair.publicKey.serialize()))
            .setSignature(ByteString.copyFrom(signedPrekey.signature))
            .build()
        val kyber = UsersApiOuterClass.SignedKyberPreKey.newBuilder()
            .setPrekeyId(kyberPrekey.id)
            .setPublicKey(ByteString.copyFrom(kyberPrekey.keyPair.publicKey.serialize()))
            .setSignature(ByteString.copyFrom(kyberPrekey.signature))
            .build()
        val builder = UsersApiOuterClass.PrekeyBundle.newBuilder()
            .setDeviceId(peerDeviceId)
            .setRegistrationId(202)
            .setIdentityPubkey(ByteString.copyFrom(identity.publicKey.serialize()))
            .setSignedPrekey(signed)
            .setKyberPrekey(kyber)
            .setKyberPrekeyIsLastResort(lastResort)
        if (ecOneTimePrekey != null) {
            builder.setHasOneTimePrekey(true)
                .setOneTimePrekey(
                    UsersApiOuterClass.OneTimePreKey.newBuilder()
                        .setPrekeyId(ecOneTimePrekey.id)
                        .setPublicKey(ByteString.copyFrom(ecOneTimePrekey.keyPair.publicKey.serialize()))
                        .build(),
                )
        }
        return builder.build()
    }

    private fun initializeDevice(
        store: BarkFluffSignalStore,
        registrationId: Int,
        keyIdBase: Int,
    ): DeviceKeys {
        val identity = IdentityKeyPair.generate()
        val signedPair = ECKeyPair.generate()
        val signed = SignedPreKeyRecord(
            keyIdBase,
            System.currentTimeMillis(),
            signedPair,
            identity.privateKey.calculateSignature(signedPair.publicKey.serialize()),
        )
        val ec = PreKeyRecord(keyIdBase + 1, ECKeyPair.generate())
        val kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val kyber = KyberPreKeyRecord(
            keyIdBase + 2,
            System.currentTimeMillis(),
            kyberPair,
            identity.privateKey.calculateSignature(kyberPair.publicKey.serialize()),
        )
        store.transaction {
            store.initialize(identity, registrationId)
            store.storeSignedPreKey(signed.id, signed)
            store.storePreKey(ec.id, ec)
            store.storeKyberPreKey(kyber.id, kyber)
            store.addLastResortKyberPreKeyId(kyber.id)
        }
        return DeviceKeys(identity, signed, ec, kyber)
    }

    private fun newStore(context: Context, scope: CryptoStoreScope) = BarkFluffSignalStore(context) { scope }

    private data class DeviceKeys(
        val identity: IdentityKeyPair,
        val signed: SignedPreKeyRecord,
        val ec: PreKeyRecord?,
        val kyber: KyberPreKeyRecord,
    )

    /**
     * Транспорт без сети: устройства собеседника, запись отправленных групп инвайтов и управляемые сбои
     * отправки и accept.
     */
    private class FakeSecretChatTransport(
        context: Context,
        private val bundles: Map<String, UsersApiOuterClass.PrekeyBundle>,
    ) : GrpcApiTransport(context) {
        /** Успешно отправленные группы: устройство собеседника → envelope. */
        val sentBatches = mutableListOf<Map<String, ByteArray>>()
        val acceptedInviteIds = mutableListOf<String>()
        val ackedMessageIds = mutableListOf<String>()
        var ackStarted: CompletableDeferred<Unit>? = null
        var ackGate: CompletableDeferred<Unit>? = null
        private var sentCount = 0
        var sendFailure: Throwable? = null
        var acceptFailure: Throwable? = null
        var fetchStarted: CompletableDeferred<Unit>? = null
        var fetchGate: CompletableDeferred<Unit>? = null

        // Устройство без Kyber-ключа тоже объявлено поддерживающим PQXDH: ошибку должен дать сам bundle.
        override suspend fun listPeerDevices(userId: Long): Result<List<UsersApiOuterClass.PeerDeviceInfo>> =
            Result.success(
                bundles.keys.map { deviceId ->
                    UsersApiOuterClass.PeerDeviceInfo.newBuilder()
                        .setDeviceId(deviceId)
                        .setHasBundle(true)
                        .setSupportsPqxdh(true)
                        .build()
                },
            )

        override suspend fun fetchPrekeyBundle(
            userId: Long,
            deviceId: String,
        ): Result<UsersApiOuterClass.FetchPrekeyBundleResponse> {
            fetchStarted?.complete(Unit)
            fetchGate?.await()
            val bundle = bundles[deviceId] ?: return Result.failure(IllegalStateException("No bundle for $deviceId"))
            return Result.success(UsersApiOuterClass.FetchPrekeyBundleResponse.newBuilder().setBundle(bundle).build())
        }

        override suspend fun sendSecretChatUserInvite(
            recipientUserId: Long,
            envelopes: List<Pair<String, ByteArray>>,
        ): Result<GrpcApiTransport.SecretGroupInviteSent> {
            sendFailure?.let { return Result.failure(it) }
            sentBatches += envelopes.toMap()
            return Result.success(
                GrpcApiTransport.SecretGroupInviteSent(
                    inviteGroupId = "group-${UUID.randomUUID()}",
                    invites = envelopes.associate { (deviceId, _) -> deviceId to "invite-${UUID.randomUUID()}" },
                    expiresAtSeconds = System.currentTimeMillis() / 1000L + 3600L,
                ),
            )
        }

        override suspend fun ackSecretMessage(messageId: String): Result<Unit> {
            ackStarted?.complete(Unit)
            ackGate?.await()
            ackedMessageIds += messageId
            return Result.success(Unit)
        }

        override suspend fun sendSecretMessage(
            recipientUserId: Long, recipientDeviceId: String, envelope: ByteArray,
        ): Result<GrpcApiTransport.SecretMessageSent> =
            Result.success(GrpcApiTransport.SecretMessageSent("sent-${++sentCount}", 0))

        override suspend fun acceptSecretChatInvite(inviteId: String, responseEnvelope: ByteArray): Result<Unit> {
            acceptFailure?.let { return Result.failure(it) }
            acceptedInviteIds += inviteId
            return Result.success(Unit)
        }
    }

    /** Ошибка gRPC с необязательным кодом `x-error-code` в трейлерах, как у сервера. */
    private fun statusFailure(code: Status.Code, errorCode: String? = null): Throwable {
        val trailers = Metadata()
        if (errorCode != null) {
            trailers.put(Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER), errorCode)
        }
        return StatusRuntimeException(Status.fromCode(code), trailers)
    }

    private fun newScope(label: String) = CryptoStoreScope(
        server = "instrumentation://$label",
        userId = UUID.randomUUID().mostSignificantBits.ushr(1).coerceAtLeast(1),
        deviceId = UUID.randomUUID().toString(),
    )

    private fun deleteScope(context: Context, scope: CryptoStoreScope) {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(scope.scopeId.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        context.deleteSharedPreferences("barkfluff_crypto_$hash")
    }
}
