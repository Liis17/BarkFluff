package com.barkfluff.client.repository

import android.util.Base64
import android.util.Log
import barkfluff.shared.Shared
import barkfluff.users.UsersApiOuterClass
import com.barkfluff.client.crypto.BarkFluffSignalStore
import com.barkfluff.client.crypto.CryptoOperation
import com.barkfluff.client.crypto.CryptoOperationInvalidatedException
import com.barkfluff.client.crypto.DurableCryptoCommitException
import com.barkfluff.client.crypto.InvalidPrekeyStateException
import com.barkfluff.client.crypto.PrekeyServerUpdateRequiredException
import com.barkfluff.client.grpc.GrpcApiTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.PreKeyBundle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class InvalidPrekeyBundleException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** Persistent PQXDH sessions, invite retries, chat metadata, and replay protection. */
class SecretChatRepository(
    private val grpc: GrpcApiTransport,
    private val signalStore: BarkFluffSignalStore,
    private val clearSecretDrafts: suspend () -> Unit = {},
    private val clearSecretDraft: suspend (String) -> Unit = {},
) {
    private val tag = "SecretChatRepo"
    private val peerLocks = ConcurrentHashMap<String, Mutex>()
    private val chatStates = ConcurrentHashMap<String, MutableStateFlow<SecretChat?>>()
    private val chatStatesLock = Any()
    private val historyMutex = Mutex()

    suspend fun createSecretChat(
        peerUserId: Long,
        peerDeviceId: String,
        initialPlaintext: String,
    ): Result<SecretChat> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        peerLock(peerUserId, peerDeviceId).withLock {
            try {
                signalStore.assertCurrent(operation)
                var existing = findByPeer(peerUserId, peerDeviceId)
                if (existing != null && !existing.accepted && existing.expiresAtSeconds == 0L) {
                    // Old metadata had no server expiry. Give it one conservative maximum
                    // invitation lifetime, persisted once, so it cannot remain stuck forever.
                    val recovered = existing.copy(expiresAtSeconds = System.currentTimeMillis() / 1000L + INVITE_TTL_SECONDS)
                    signalStore.transaction(operation) { saveMeta(recovered) }
                    existing = recovered
                }
                if (existing != null && (existing.accepted || !existing.invitationExpired)) {
                    if (existing.pendingSend && existing.initialEnvelope != null) {
                        return@withLock sendPendingInvite(existing, operation).fold(
                            onSuccess = { Result.success(it) },
                            onFailure = {
                                Log.w(tag, "Pending invite remains queued: ${it::class.java.simpleName}")
                                Result.success(existing)
                            },
                        )
                    }
                    return@withLock Result.success(existing)
                }

                val fetched = grpc.fetchPrekeyBundle(peerUserId, peerDeviceId).getOrElse {
                    return@withLock Result.failure(it)
                }
                signalStore.assertCurrent(operation)
                val protoBundle = fetched.bundle
                val bundle = protoBundle.toLibsignal(peerDeviceId)
                val address = addressFor(peerDeviceId)
                val chatId = existing?.id ?: UUID.randomUUID().toString()
                val chat = signalStore.transaction(operation) {
                    // An expired invitation is replaced: its undelivered initial plaintext must not
                    // reach history, while its invite ids still map a late acceptance to this chat.
                    existing?.let { scrubPendingInitial(it.id) }
                    SessionBuilder(signalStore, address).process(bundle)
                    val encrypted = SessionCipher(signalStore, address)
                        .encrypt(initialPlaintext.toByteArray(Charsets.UTF_8))
                    require(encrypted.type == CiphertextMessage.PREKEY_TYPE) {
                        "First secret-chat envelope was not a PreKeySignalMessage."
                    }
                    val envelope = encrypted.serialize()
                    val sessionBindingId = currentSessionBinding(peerUserId, peerDeviceId)
                    val created = SecretChat(
                        id = chatId,
                        peerUserId = peerUserId,
                        peerDeviceId = peerDeviceId,
                        inviteId = existing?.inviteId.orEmpty(),
                        role = SecretChatRole.INITIATOR,
                        accepted = false,
                        inviteIds = existing?.inviteIds.orEmpty(),
                        pendingAcceptInviteIds = existing?.pendingAcceptInviteIds.orEmpty(),
                        initialPlaintext = initialPlaintext,
                        initialEnvelope = envelope,
                        pendingSend = true,
                        initialEnvelopeHash = sha256(envelope),
                        sessionBindingId = sessionBindingId,
                        expiresAtSeconds = System.currentTimeMillis() / 1000L + INVITE_TTL_SECONDS,
                    )
                    saveMeta(created)
                    signalStore.recordReplay(
                        inviteReplayKey(operation.scope.userId, operation.scope.deviceId, envelope),
                        encodeReplay(ReplayRecord(chatId, initialPlaintext, "init:${sha256(envelope)}",
                            operation.scope.userId, operation.scope.deviceId, System.currentTimeMillis())),
                    )
                    created
                }
                publishChat(chat.id)
                signalStore.assertCurrent(operation)
                sendPendingInvite(chat, operation)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "createSecretChat failed: ${e::class.java.simpleName}")
                Result.failure(e)
            }
        }
    }

    /** Commits the decrypted initial message and chat before asking the server to accept it. */
    suspend fun acceptIncomingInvite(
        inviteId: String,
        senderUserId: Long,
        senderDeviceId: String,
        initialEnvelope: ByteArray,
    ): Result<Pair<SecretChat, String>> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        peerLock(senderUserId, senderDeviceId).withLock {
            try {
                signalStore.assertCurrent(operation)
                require(inviteId.isNotBlank() && senderUserId > 0 && senderDeviceId.isNotBlank() && initialEnvelope.isNotEmpty()) {
                    "Secret-chat invite is incomplete."
                }
                val replayKey = inviteReplayKey(senderUserId, senderDeviceId, initialEnvelope)
                val accepted = signalStore.transaction(operation) {
                    val duplicate = signalStore.readReplay(replayKey)
                    if (duplicate != null) {
                        val replay = decodeReplay(duplicate)
                        val existing = replay.chatId.takeIf(String::isNotBlank)?.let(::getChat)
                            ?: findByPeer(senderUserId, senderDeviceId)
                        // A prekey message can arrive before its invitation. Its ratchet was
                        // already consumed, so recover the pending plaintext instead of decrypting twice.
                        check(existing != null || replay.pending) { "Invite was already removed" }
                        val activeBinding = currentSessionBinding(senderUserId, senderDeviceId)
                        val createdFromReplay = existing == null
                        val updated = (existing ?: SecretChat(
                            UUID.randomUUID().toString(), senderUserId, senderDeviceId, "",
                            SecretChatRole.RECIPIENT, true,
                        )).withInvite(inviteId, accepted = true).copy(
                            initialEnvelopeHash = if (createdFromReplay) sha256(initialEnvelope) else existing?.initialEnvelopeHash,
                            sessionBindingId = activeBinding,
                        )
                        saveMeta(updated)
                        signalStore.updateReplay(replayKey, encodeReplay(replay.copy(chatId = updated.id)))
                        updated to replay.plaintext
                    } else {
                        val address = addressFor(senderDeviceId)
                        val cipher = SessionCipher(signalStore, address)
                        val plaintext = String(cipher.decrypt(PreKeySignalMessage(initialEnvelope)), Charsets.UTF_8)
                        val existing = findByPeer(senderUserId, senderDeviceId)
                        val sessionBindingId = currentSessionBinding(senderUserId, senderDeviceId)
                        val chat = if (existing == null) {
                            SecretChat(
                                id = UUID.randomUUID().toString(),
                                peerUserId = senderUserId,
                                peerDeviceId = senderDeviceId,
                                inviteId = inviteId,
                                role = SecretChatRole.RECIPIENT,
                                accepted = true,
                                inviteIds = setOf(inviteId),
                                pendingAcceptInviteIds = setOf(inviteId),
                                initialPlaintext = plaintext,
                                initialEnvelope = null,
                                pendingSend = false,
                                initialEnvelopeHash = sha256(initialEnvelope),
                                sessionBindingId = sessionBindingId,
                            )
                        } else {
                            existing.withInvite(inviteId, accepted = true).copy(
                                role = if (existing.role == SecretChatRole.INITIATOR) SecretChatRole.BOTH else existing.role,
                                initialPlaintext = existing.initialPlaintext.ifBlank { plaintext },
                                sessionBindingId = sessionBindingId,
                            )
                        }
                        saveMeta(chat)
                        signalStore.recordReplay(replayKey, encodeReplay(ReplayRecord(
                            chat.id, plaintext, "init:${sha256(initialEnvelope)}", senderUserId,
                            senderDeviceId, System.currentTimeMillis(), sessionBindingId = sessionBindingId,
                        )))
                        chat to plaintext
                    }
                }
                signalStore.assertCurrent(operation)
                val chat = accepted.first
                publishChat(chat.id)
                acceptPendingInvites(chat, operation)
                Result.success(chat to accepted.second)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "acceptIncomingInvite failed: ${e::class.java.simpleName}")
                Result.failure(e)
            }
        }
    }

    suspend fun rejectIncomingInvite(inviteId: String): Result<Unit> {
        val operation = signalStore.captureOperation()
        signalStore.assertCurrent(operation)
        val result = grpc.rejectSecretChatInvite(inviteId)
        signalStore.assertCurrent(operation)
        return result
    }

    /** Mark a server resolution against any invite id created by a retry or crossed invite. */
    fun markInviteResolution(inviteId: String, accepted: Boolean) {
        val operation = signalStore.captureOperation()
        var changedChatId: String? = null
        signalStore.transaction(operation) {
            val chat = findByInviteId(inviteId) ?: return@transaction
            changedChatId = chat.id
            if (accepted) {
                saveMeta(chat.copy(accepted = true, pendingSend = false))
            } else if (!chat.accepted) {
                val remaining = chat.inviteIds - inviteId
                if (remaining.isEmpty() && chat.pendingSend) {
                    // A replacement invitation is still queued; only the old id is resolved.
                    saveMeta(chat.copy(inviteId = "", inviteIds = emptySet()))
                } else if (remaining.isEmpty()) {
                    scrubPendingInitial(chat.id)
                    signalStore.writeMetadata(secretChatMetadataKey(chat.id), null)
                } else {
                    saveMeta(chat.copy(inviteId = remaining.first(), inviteIds = remaining))
                }
            }
        }
        changedChatId?.let(::publishChat)
    }

    fun markInitiatorChatAccepted(inviteId: String) = markInviteResolution(inviteId, accepted = true)

    suspend fun forgetChat(chatId: String) = withContext(Dispatchers.IO) {
        historyMutex.withLock {
            signalStore.transaction {
                scrubHistory(chatId)
                signalStore.writeMetadata(secretChatMetadataKey(chatId), null)
            }
            publishChat(chatId)
            clearSecretDraft(chatId)
        }
    }

    suspend fun sendMessage(
        chat: SecretChat,
        plaintext: String,
        expectedSessionBindingId: String? = null,
    ): Result<GrpcApiTransport.SecretMessageSent> =
        withContext(Dispatchers.IO) {
            val operation = signalStore.captureOperation()
            peerLock(chat.peerUserId, chat.peerDeviceId).withLock {
                try {
                    signalStore.assertCurrent(operation)
                    var bindingChanged = false
                    val envelope = signalStore.transaction(operation) {
                        val current = getChat(chat.id) ?: return@transaction null
                        if (current.peerUserId != chat.peerUserId || current.peerDeviceId != chat.peerDeviceId ||
                            !current.accepted || current.invitationExpired || current.pendingSend ||
                            !signalStore.containsSession(addressFor(current.peerDeviceId))) {
                            return@transaction null
                        }
                        val activeBinding = currentSessionBinding(current.peerUserId, current.peerDeviceId)
                        if (current.sessionBindingId != activeBinding) {
                            saveMeta(current.copy(sessionBindingId = activeBinding))
                            bindingChanged = true
                        }
                        if (expectedSessionBindingId != null && expectedSessionBindingId != activeBinding) {
                            return@transaction null
                        }
                        val encrypted = SessionCipher(signalStore, addressFor(current.peerDeviceId))
                            .encrypt(plaintext.toByteArray(Charsets.UTF_8))
                            .serialize()
                        val latest = getChat(current.id) ?: current
                        val bindingAfterEncrypt = currentSessionBinding(latest.peerUserId, latest.peerDeviceId)
                        if (latest.sessionBindingId != bindingAfterEncrypt) {
                            saveMeta(latest.copy(sessionBindingId = bindingAfterEncrypt))
                            bindingChanged = true
                        }
                        encrypted
                    }
                    if (bindingChanged) publishChat(chat.id)
                    if (envelope == null) {
                        return@withLock Result.failure(IllegalStateException("Secret-chat session is unavailable or changed."))
                    }
                    signalStore.assertCurrent(operation)
                    val result = grpc.sendSecretMessage(chat.peerUserId, chat.peerDeviceId, envelope)
                    result.getOrNull()?.let { sent ->
                        // The server already accepted the message, so a local record failure must
                        // not turn it into a send failure that invites a duplicate resend.
                        try {
                            signalStore.transaction(operation) {
                                signalStore.recordReplay("message:out:${sha256("${chat.id}|${sent.messageId}")}",
                                    encodeReplay(ReplayRecord(chat.id, plaintext, "out:${sent.messageId}",
                                        operation.scope.userId, operation.scope.deviceId, System.currentTimeMillis())))
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(tag, "Sent secret message was not recorded locally: ${e::class.java.simpleName}")
                        }
                    }
                    result
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(tag, "sendMessage failed for ${chat.id}: ${e::class.java.simpleName}")
                    Result.failure(e)
                }
            }
        }

    /** Persists plaintext and all Signal mutations before the caller acknowledges delivery. */
    suspend fun decryptIncoming(envelope: Shared.SecretEnvelope): Result<DecryptedSecret> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        val senderUserId = envelope.senderUserId
        val senderDeviceId = envelope.senderDeviceId
        peerLock(senderUserId, senderDeviceId).withLock {
            try {
                signalStore.assertCurrent(operation)
                applyPendingHistoryClear(operation)
                val raw = envelope.envelope.toByteArray()
                val replayKey = messageReplayKey(senderUserId, senderDeviceId, envelope.messageId)
                val prior = signalStore.transaction(operation) {
                    val existing = signalStore.readReplay(replayKey)
                    val encoded = existing ?: signalStore.readReplay(inviteReplayKey(senderUserId, senderDeviceId, raw))
                        ?: return@transaction null
                    var replay = decodeReplay(encoded)
                    if (replay.pending && (existing == null || replay.ackMessageId.isBlank())) {
                        replay = replay.copy(messageId = replay.messageId.ifBlank { "in:${envelope.messageId}" },
                            senderUserId = senderUserId, senderDeviceId = senderDeviceId,
                            sentAtMillis = replay.sentAtMillis.takeIf { it > 0 } ?: (envelope.sentAt.seconds * 1000L),
                            ackMessageId = envelope.messageId)
                    }
                    val updated = encodeReplay(replay)
                    if (existing == null) signalStore.recordReplay(replayKey, updated)
                    else if (existing != updated) signalStore.updateReplay(replayKey, updated)
                    replay
                }
                if (prior != null) {
                    val replay = prior
                    return@withLock Result.success(
                        DecryptedSecret(
                            envelope.messageId,
                            replay.chatId.takeIf(String::isNotBlank)?.let(::getChat),
                            senderUserId,
                            senderDeviceId,
                            replay.plaintext,
                            envelope.sentAt.seconds,
                            duplicate = true,
                            historyPending = replay.pending,
                        ),
                    )
                }

                val address = addressFor(senderDeviceId)
                fun decryptAndRecord(prekey: Boolean): DecryptedSecret = signalStore.transaction(operation) {
                    val cipher = SessionCipher(signalStore, address)
                    val plaintextBytes = if (prekey) {
                        cipher.decrypt(PreKeySignalMessage(raw))
                    } else {
                        cipher.decrypt(SignalMessage(raw))
                    }
                    val text = String(plaintextBytes, Charsets.UTF_8)
                    val existingChat = findByPeer(senderUserId, senderDeviceId)
                    val sessionBindingId = currentSessionBinding(senderUserId, senderDeviceId)
                    val chat = if (existingChat == null) null else existingChat.copy(sessionBindingId = sessionBindingId).also {
                        if (it.sessionBindingId != existingChat.sessionBindingId) saveMeta(it)
                    }
                    val record = ReplayRecord(chat?.id.orEmpty(), text, "in:${envelope.messageId}",
                        senderUserId, senderDeviceId, envelope.sentAt.seconds * 1000L, ackMessageId = envelope.messageId,
                        sessionBindingId = sessionBindingId)
                    signalStore.recordReplay(replayKey, encodeReplay(record))
                    if (prekey) {
                        signalStore.recordReplay(inviteReplayKey(senderUserId, senderDeviceId, raw), encodeReplay(record))
                    }
                    DecryptedSecret(
                        messageId = envelope.messageId,
                        chat = chat,
                        senderUserId = senderUserId,
                        senderDeviceId = senderDeviceId,
                        plaintext = text,
                        sentAtSeconds = envelope.sentAt.seconds,
                        isPrekeyMessage = prekey,
                    )
                }
                val decrypted = try {
                    decryptAndRecord(prekey = false)
                } catch (first: Exception) {
                    if (first is CancellationException || first is DurableCryptoCommitException || first is CryptoOperationInvalidatedException) throw first
                    decryptAndRecord(prekey = true)
                }
                signalStore.assertCurrent(operation)
                decrypted.chat?.let { publishChat(it.id) }
                Result.success(decrypted)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "decryptIncoming failed: ${e::class.java.simpleName}")
                Result.failure(e)
            }
        }
    }

    suspend fun ack(messageId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        signalStore.assertCurrent(operation)
        val result = grpc.ackSecretMessage(messageId)
        signalStore.assertCurrent(operation)
        result
    }

    /** Await the history store, then scrub plaintext. A crash between the two steps safely
     * repeats the same primary-key upsert. Failed/cancelled writes remain recoverable on open.
     * Returns delivery ids whose ack was attempted, so realtime callers do not send it twice. */
    suspend fun persistPendingHistory(chatId: String, persist: suspend (HistoryMessage) -> Unit): Set<String> =
        withContext(Dispatchers.IO) {
            val operation = signalStore.captureOperation()
            // Network acks run outside the history lock, so logout and clear never wait on them.
            val acks = historyMutex.withLock {
                applyPendingHistoryClear(operation)
                val chat = getChat(chatId) ?: return@withLock emptyList()
                migrateInitialHistory(chat, operation)
                val pending = signalStore.allReplay().mapValues { decodeReplay(it.value) }
                    .filterValues { it.pending && it.messageId.isNotBlank() &&
                        (it.chatId == chatId || (it.chatId.isBlank() && it.senderUserId == chat.peerUserId &&
                            it.senderDeviceId == chat.peerDeviceId)) }
                if (pending.isEmpty()) return@withLock emptyList()
                val messages = pending.values.distinctBy { it.messageId }
                for (record in messages) {
                    signalStore.assertCurrent(operation)
                    persist(HistoryMessage(record.messageId, record.senderUserId, record.plaintext, record.sentAtMillis))
                }
                signalStore.assertCurrent(operation)
                val deliveredIds = messages.map { it.messageId }.toSet()
                val acknowledged = signalStore.transaction(operation) {
                    val delivered = signalStore.allReplay().mapValues { decodeReplay(it.value) }
                        .filterValues { it.messageId in deliveredIds }
                    delivered.forEach { (key, record) ->
                        signalStore.updateReplay(key, encodeReplay(record.copy(chatId = chatId, plaintext = "", pending = false)))
                    }
                    getChat(chatId)?.takeIf { it.initialPlaintext.isNotEmpty() }?.let {
                        saveMeta(it.copy(initialPlaintext = ""))
                    }
                    delivered.values.map { it.ackMessageId }.filter(String::isNotBlank).distinct()
                }
                publishChat(chatId)
                acknowledged
            }
            // A missed ack is redelivered and resolved by the scrubbed replay record.
            acks.forEach { id ->
                try {
                    withTimeoutOrNull(ACK_TIMEOUT_MS) { ack(id) }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(tag, "Secret message ack remains pending: ${e::class.java.simpleName}")
                }
            }
            acks.toSet()
        }

    // Upgrade the initial metadata written by the previous snapshot format exactly once.
    private fun migrateInitialHistory(chat: SecretChat, operation: CryptoOperation) {
        if (chat.initialPlaintext.isEmpty()) return
        val hash = chat.initialEnvelopeHash ?: chat.initialEnvelope?.let(::sha256) ?: return
        val outgoing = chat.initialEnvelope != null
        val userId = if (outgoing) operation.scope.userId else chat.peerUserId
        val deviceId = if (outgoing) operation.scope.deviceId else chat.peerDeviceId
        val key = "invite:${sha256("$userId|$deviceId|$hash")}"
        signalStore.transaction(operation) {
            val existing = signalStore.readReplay(key)?.let(::decodeReplay)
            if (existing == null) {
                signalStore.recordReplay(key, encodeReplay(ReplayRecord(chat.id, chat.initialPlaintext,
                    "init:$hash", userId, deviceId, System.currentTimeMillis())))
            } else if (existing.pending && existing.messageId.isBlank()) {
                signalStore.updateReplay(key, encodeReplay(existing.copy(messageId = "init:$hash", senderUserId = userId,
                    senderDeviceId = deviceId, sentAtMillis = System.currentTimeMillis())))
            }
        }
    }

    /** Serialize user deletion with handoff; retain ratchet/replay security markers. */
    suspend fun clearHistory(clearCache: suspend () -> Unit) = withContext(Dispatchers.IO) {
        historyMutex.withLock {
            // The durable intent is written first; the cache is cleared even if the crypto scrub
            // fails, and a failed scrub is repeated before any pending plaintext is handed off.
            val failures = mutableListOf<Exception>()
            val scope = attempt(failures) { signalStore.markHistoryClearPending() }
            val scrubbed = attempt(failures) { signalStore.transaction { scrubHistory(null) } } != null
            if (scrubbed) listChats().forEach { publishChat(it.id) }
            attempt(failures) { clearCache() }
            if (scrubbed && scope != null) attempt(failures) { signalStore.completeHistoryClear(scope) }
            failures.firstOrNull()?.let { first ->
                failures.drop(1).forEach(first::addSuppressed)
                throw first
            }
        }
    }

    private inline fun <T> attempt(failures: MutableList<Exception>, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        failures += e
        null
    }

    private fun applyPendingHistoryClear(operation: CryptoOperation) {
        if (!signalStore.hasHistoryClearPending(operation.scope)) return
        signalStore.transaction(operation) { scrubHistory(null) }
        signalStore.completeHistoryClear(operation.scope)
    }

    /** Drops undelivered outgoing initial plaintext only; accepted history records stay intact. */
    private fun scrubPendingInitial(chatId: String) {
        signalStore.allReplay().forEach { (key, value) ->
            val record = decodeReplay(value)
            if (record.chatId == chatId && record.pending && (record.messageId.isBlank() || record.messageId.startsWith("init:"))) {
                signalStore.updateReplay(key, encodeReplay(record.copy(plaintext = "", pending = false)))
            }
        }
    }

    private fun scrubHistory(chatId: String?) {
        val chat = chatId?.let(::getChat)
        signalStore.allReplay().forEach { (key, value) ->
            val record = decodeReplay(value)
            if (chatId == null || record.chatId == chatId || (record.chatId.isBlank() &&
                    record.senderUserId == chat?.peerUserId && record.senderDeviceId == chat.peerDeviceId)) {
                signalStore.updateReplay(key, encodeReplay(record.copy(plaintext = "", pending = false)))
            }
        }
        listChats().filter { chatId == null || it.id == chatId }.forEach { saveMeta(it.copy(initialPlaintext = "")) }
    }

    data class HistoryMessage(val messageId: String, val senderUserId: Long, val plaintext: String, val sentAtMillis: Long)

    suspend fun awaitHistoryIdle() { historyMutex.withLock { } }

    /** Retries durable invite sends and accepts after process restart or a returned network. */
    suspend fun retryPendingOperations() = withContext(Dispatchers.IO) {
        val operation = runCatching { signalStore.captureOperation() }.getOrNull() ?: return@withContext
        val chats = runCatching { listChats() }.getOrNull() ?: return@withContext
        for (chat in chats) {
            runCatching {
                peerLock(chat.peerUserId, chat.peerDeviceId).withLock {
                    signalStore.assertCurrent(operation)
                    if (chat.pendingSend && !chat.invitationExpired && chat.initialEnvelope != null) sendPendingInvite(chat, operation)
                    val current = getChat(chat.id) ?: return@withLock
                    acceptPendingInvites(current, operation)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(tag, "Secret chat retry remains pending: ${it::class.java.simpleName}")
            }
        }
    }

    fun listChats(): List<SecretChat> = signalStore.allMetadata(SECRET_CHAT_NAMESPACE)
        .mapNotNull { (key, value) ->
            val id = key.removePrefix(SECRET_CHAT_NAMESPACE)
            if (id == key) null else decodeMeta(id, value)
        }

    fun getChat(chatId: String): SecretChat? =
        signalStore.readMetadata(secretChatMetadataKey(chatId))?.let { decodeMeta(chatId, it) }

    /** Chat access is limited to a live accepted chat and this store's Signal session. */
    fun hasActiveSession(chat: SecretChat): Boolean = try {
        val operation = signalStore.captureOperation()
        val available = signalStore.transaction(operation) {
            val current = getChat(chat.id) ?: return@transaction false
            current.peerUserId == chat.peerUserId && current.peerDeviceId == chat.peerDeviceId &&
                current.accepted && !current.invitationExpired && !current.pendingSend &&
                signalStore.containsSession(addressFor(current.peerDeviceId))
        }
        signalStore.assertCurrent(operation)
        available
    } catch (_: Exception) {
        false
    }

    fun hasActiveSession(chatId: String, sessionBindingId: String): Boolean =
        hasCurrentSessionBinding(chatId, sessionBindingId)

    /** Reconciles legacy/null metadata from the active public base key in the live SessionRecord. */
    suspend fun refreshActiveSessionBinding(chatId: String): SecretChat? = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        val current = signalStore.transaction(operation) {
            val chat = getChat(chatId) ?: return@transaction null
            val binding = currentSessionBinding(chat.peerUserId, chat.peerDeviceId)
            if (chat.sessionBindingId == binding) chat else chat.copy(sessionBindingId = binding).also(::saveMeta)
        }
        signalStore.assertCurrent(operation)
        current?.let { publishChat(it.id) }
        current
    }

    /** Strict draft/send check: metadata and the live active base key must agree. */
    fun hasCurrentSessionBinding(chatId: String, sessionBindingId: String): Boolean = try {
        val operation = signalStore.captureOperation()
        val available = signalStore.transaction(operation) {
            val current = getChat(chatId) ?: return@transaction false
            current.accepted && !current.invitationExpired && !current.pendingSend &&
                current.sessionBindingId == sessionBindingId &&
                currentSessionBinding(current.peerUserId, current.peerDeviceId) == sessionBindingId
        }
        signalStore.assertCurrent(operation)
        available
    } catch (_: Exception) {
        false
    }

    fun observeChat(chatId: String): StateFlow<SecretChat?> = synchronized(chatStatesLock) {
        chatStates.getOrPut(chatId) { MutableStateFlow(getChat(chatId)) }.asStateFlow()
    }

    fun findByPeer(peerUserId: Long, peerDeviceId: String): SecretChat? =
        listChats().firstOrNull { it.peerUserId == peerUserId && it.peerDeviceId == peerDeviceId }

    private fun publishChat(chatId: String) {
        synchronized(chatStatesLock) {
            chatStates[chatId]?.value = runCatching { getChat(chatId) }.getOrNull()
        }
    }

    private fun currentSessionBinding(peerUserId: Long, peerDeviceId: String): String? {
        val address = addressFor(peerDeviceId)
        if (!signalStore.containsSession(address)) return null
        val record = signalStore.loadSession(address)
        return activeSessionBindingId(record.serialize(), peerUserId, peerDeviceId)
    }

    fun findByInviteId(inviteId: String): SecretChat? =
        listChats().firstOrNull { inviteId == it.inviteId || inviteId in it.inviteIds }

    suspend fun forgetAll(): Unit = withContext(Dispatchers.IO) {
        historyMutex.withLock {
            val failures = mutableListOf<Exception>()
            attempt(failures) { clearSecretDrafts() }
            val removed = attempt(failures) {
                signalStore.transaction {
                    scrubHistory(null)
                    signalStore.forgetSecretChats()
                }
            }
            if (removed != null) synchronized(chatStatesLock) {
                chatStates.values.forEach { it.value = null }
            }
            failures.firstOrNull()?.let { first ->
                failures.drop(1).forEach(first::addSuppressed)
                throw first
            }
        }
    }

    private suspend fun sendPendingInvite(chat: SecretChat, operation: CryptoOperation): Result<SecretChat> {
        val envelope = chat.initialEnvelope
            ?: return Result.failure(InvalidPrekeyStateException("Pending secret-chat invite has no encrypted envelope."))
        signalStore.assertCurrent(operation)
        val sent = grpc.sendSecretChatInvite(chat.peerUserId, chat.peerDeviceId, envelope).getOrElse {
            return Result.failure(it)
        }
        signalStore.assertCurrent(operation)
        val updated = signalStore.transaction(operation) {
            val current = getChat(chat.id)
                ?: throw InvalidPrekeyStateException("Pending secret-chat metadata disappeared.")
            val inviteIds = current.inviteIds + sent.inviteId
            current.copy(
                inviteId = current.inviteId.ifBlank { sent.inviteId },
                inviteIds = inviteIds,
                pendingSend = false,
                expiresAtSeconds = sent.expiresAtSeconds.takeIf { it > 0 } ?: current.expiresAtSeconds,
            ).also(::saveMeta)
        }
        publishChat(updated.id)
        return Result.success(updated)
    }

    private suspend fun acceptPendingInvites(chat: SecretChat, operation: CryptoOperation) {
        for (inviteId in chat.pendingAcceptInviteIds) {
            signalStore.assertCurrent(operation)
            val result = grpc.acceptSecretChatInvite(inviteId)
            signalStore.assertCurrent(operation)
            if (result.isSuccess) {
                signalStore.transaction(operation) {
                    val current = getChat(chat.id) ?: return@transaction
                    saveMeta(current.copy(pendingAcceptInviteIds = current.pendingAcceptInviteIds - inviteId))
                }
                publishChat(chat.id)
            } else {
                Log.w(tag, "AcceptSecretChatInvite remains pending: ${result.exceptionOrNull()?.javaClass?.simpleName}")
            }
        }
    }

    private fun peerLock(userId: Long, deviceId: String): Mutex =
        peerLocks.getOrPut("$userId::$deviceId") { Mutex() }

    private fun addressFor(peerDeviceId: String): SignalProtocolAddress = SignalProtocolAddress(peerDeviceId, 1)

    private fun saveMeta(chat: SecretChat) {
        signalStore.writeMetadata(secretChatMetadataKey(chat.id), encodeChat(chat))
    }

    private fun decodeMeta(chatId: String, encoded: String): SecretChat? = try {
        if (encoded.contains('|')) decodeLegacyMeta(chatId, encoded) else decodeChat(chatId, encoded)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(tag, "Could not decode secret-chat metadata: ${e::class.java.simpleName}")
        null
    }

    private fun decodeLegacyMeta(chatId: String, encoded: String): SecretChat? {
        val parts = encoded.split('|')
        if (parts.size < 5) return null
        return SecretChat(
            id = chatId,
            peerUserId = parts[0].toLong(),
            peerDeviceId = parts[1],
            inviteId = parts[2],
            role = SecretChatRole.valueOf(parts[3]),
            accepted = parts[4] == "1",
            inviteIds = setOf(parts[2]).filter(String::isNotBlank).toSet(),
        )
    }

    private fun encodeChat(chat: SecretChat): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(CHAT_METADATA_VERSION)
            output.writeLong(chat.peerUserId)
            output.writeString(chat.peerDeviceId)
            output.writeString(chat.inviteId)
            output.writeString(chat.role.name)
            output.writeBoolean(chat.accepted)
            output.writeStrings(chat.inviteIds)
            output.writeStrings(chat.pendingAcceptInviteIds)
            output.writeString(chat.initialPlaintext)
            output.writeByteArray(chat.initialEnvelope)
            output.writeBoolean(chat.pendingSend)
            output.writeString(chat.initialEnvelopeHash.orEmpty())
            output.writeLong(chat.expiresAtSeconds)
            output.writeString(chat.sessionBindingId.orEmpty())
        }
        return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }

    private fun decodeChat(chatId: String, encoded: String): SecretChat {
        DataInputStream(ByteArrayInputStream(Base64.decode(encoded, Base64.NO_WRAP))).use { input ->
            val version = input.readInt()
            require(version in 2..CHAT_METADATA_VERSION) { "Unknown secret-chat metadata version" }
            return SecretChat(
                id = chatId,
                peerUserId = input.readLong(),
                peerDeviceId = input.readString(),
                inviteId = input.readString(),
                role = SecretChatRole.valueOf(input.readString()),
                accepted = input.readBoolean(),
                inviteIds = input.readStrings(),
                pendingAcceptInviteIds = input.readStrings(),
                initialPlaintext = input.readString(),
                initialEnvelope = input.readByteArray(),
                pendingSend = input.readBoolean(),
                initialEnvelopeHash = input.readString().ifBlank { null },
                expiresAtSeconds = if (version >= 3) input.readLong() else 0,
                sessionBindingId = if (version >= 4) input.readString().ifBlank { null } else null,
            )
        }
    }

    private fun SecretChat.withInvite(inviteId: String, accepted: Boolean): SecretChat {
        val ids = inviteIds + inviteId
        return copy(
            inviteId = this.inviteId.ifBlank { inviteId },
            inviteIds = ids,
            pendingAcceptInviteIds = if (inviteId in inviteIds) pendingAcceptInviteIds else pendingAcceptInviteIds + inviteId,
            accepted = this.accepted || accepted,
        )
    }

    private fun inviteReplayKey(senderUserId: Long, senderDeviceId: String, envelope: ByteArray): String =
        "invite:${sha256("$senderUserId|$senderDeviceId|${sha256(envelope)}")}"

    private fun messageReplayKey(senderUserId: Long, senderDeviceId: String, messageId: String): String =
        "message:${sha256("$senderUserId|$senderDeviceId|$messageId")}"

    private fun encodeReplay(record: ReplayRecord): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeString(record.chatId)
            it.writeString(record.plaintext)
            it.writeString(record.messageId)
            it.writeLong(record.senderUserId)
            it.writeString(record.senderDeviceId)
            it.writeLong(record.sentAtMillis)
            it.writeBoolean(record.pending)
            it.writeString(record.ackMessageId)
            it.writeString(record.sessionBindingId.orEmpty())
        }
        return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }

    private fun decodeReplay(encoded: String): ReplayRecord =
        DataInputStream(ByteArrayInputStream(Base64.decode(encoded, Base64.NO_WRAP))).use {
            val chatId = it.readString()
            val plaintext = it.readString()
            if (it.available() == 0) ReplayRecord(chatId, plaintext) else {
                val record = ReplayRecord(chatId, plaintext, it.readString(), it.readLong(), it.readString(), it.readLong(), it.readBoolean())
                val ackMessageId = if (it.available() > 0) it.readString() else ""
                record.copy(
                    ackMessageId = ackMessageId,
                    sessionBindingId = if (it.available() > 0) it.readString().ifBlank { null } else null,
                )
            }
        }

    private fun DataOutputStream.writeStrings(values: Set<String>) {
        writeInt(values.size)
        values.sorted().forEach { writeString(it) }
    }

    private fun DataInputStream.readStrings(): Set<String> {
        val size = readInt()
        require(size in 0..MAX_INVITE_IDS) { "Invalid invite id count" }
        return buildSet { repeat(size) { add(readString()) } }
    }

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readString(): String {
        val size = readInt()
        require(size in 0..MAX_METADATA_BYTES) { "Invalid secret-chat metadata field size" }
        return String(ByteArray(size).also(::readFully), StandardCharsets.UTF_8)
    }

    private fun DataOutputStream.writeByteArray(value: ByteArray?) {
        if (value == null) writeInt(-1) else {
            writeInt(value.size)
            write(value)
        }
    }

    private fun DataInputStream.readByteArray(): ByteArray? {
        val size = readInt()
        if (size == -1) return null
        require(size in 0..MAX_METADATA_BYTES) { "Invalid secret-chat envelope size" }
        return ByteArray(size).also(::readFully)
    }

    data class SecretChat(
        val id: String,
        val peerUserId: Long,
        val peerDeviceId: String,
        val inviteId: String,
        val role: SecretChatRole,
        val accepted: Boolean,
        val inviteIds: Set<String> = inviteId.takeIf(String::isNotBlank)?.let(::setOf).orEmpty(),
        val pendingAcceptInviteIds: Set<String> = emptySet(),
        val initialPlaintext: String = "",
        val initialEnvelope: ByteArray? = null,
        val pendingSend: Boolean = false,
        val initialEnvelopeHash: String? = null,
        val expiresAtSeconds: Long = 0,
        val sessionBindingId: String? = null,
    ) {
        val invitationExpired: Boolean get() = !accepted && expiresAtSeconds > 0 &&
            expiresAtSeconds <= System.currentTimeMillis() / 1000L
    }

    enum class SecretChatRole { INITIATOR, RECIPIENT, BOTH }

    data class DecryptedSecret(
        val messageId: String,
        val chat: SecretChat?,
        val senderUserId: Long,
        val senderDeviceId: String,
        val plaintext: String,
        val sentAtSeconds: Long,
        val duplicate: Boolean = false,
        val isPrekeyMessage: Boolean = false,
        val historyPending: Boolean = true,
    )

    private data class ReplayRecord(
        val chatId: String, val plaintext: String, val messageId: String = "",
        val senderUserId: Long = 0, val senderDeviceId: String = "", val sentAtMillis: Long = 0,
        val pending: Boolean = true,
        val ackMessageId: String = "",
        val sessionBindingId: String? = null,
    )

    companion object {
        private const val SECRET_CHAT_NAMESPACE = "secret_chat::"
        private const val CHAT_METADATA_VERSION = 4
        private const val INVITE_TTL_SECONDS = 24 * 60 * 60L
        private const val MAX_INVITE_IDS = 1000
        private const val MAX_METADATA_BYTES = 16 * 1024 * 1024
        private const val ACK_TIMEOUT_MS = 15_000L

        private fun secretChatMetadataKey(chatId: String) = "$SECRET_CHAT_NAMESPACE$chatId"


        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

        private fun sha256(value: String): String = sha256(value.toByteArray(StandardCharsets.UTF_8))
    }
}

internal fun UsersApiOuterClass.PrekeyBundle.toLibsignal(peerDeviceId: String): PreKeyBundle {
    if (!hasKyberPrekey()) {
        throw PrekeyServerUpdateRequiredException()
    }
    if (deviceId != peerDeviceId) {
        throw InvalidPrekeyBundleException("Users returned a prekey bundle for a different device.")
    }
    try {
        require(registrationId > 0) { "Missing registration id" }
        require(identityPubkey.size() > 0) { "Missing identity key" }
        require(hasSignedPrekey()) { "Missing signed EC prekey" }
        require(signedPrekey.prekeyId > 0 && signedPrekey.publicKey.size() > 0 && signedPrekey.signature.size() > 0) {
            "Incomplete signed EC prekey"
        }
        val hasOneTime = hasOneTimePrekey
        if (hasOneTime) {
            require(oneTimePrekey.prekeyId > 0 && oneTimePrekey.publicKey.size() > 0) { "Incomplete one-time EC prekey" }
        }
        val kyber = kyberPrekey
        require(kyber.prekeyId > 0 && kyber.publicKey.size() > 0 && kyber.signature.size() > 0) {
            "Incomplete Kyber prekey"
        }
        val identity = IdentityKey(identityPubkey.toByteArray())
        val ecPrekey = if (hasOneTime) ECPublicKey(oneTimePrekey.publicKey.toByteArray()) else null
        val signedEc = ECPublicKey(signedPrekey.publicKey.toByteArray())
        val kyberPublic = KEMPublicKey(kyber.publicKey.toByteArray())
        return PreKeyBundle(
            registrationId,
            1,
            if (hasOneTime) oneTimePrekey.prekeyId else PreKeyBundle.NULL_PRE_KEY_ID,
            ecPrekey,
            signedPrekey.prekeyId,
            signedEc,
            signedPrekey.signature.toByteArray(),
            identity,
            kyber.prekeyId,
            kyberPublic,
            kyber.signature.toByteArray(),
        )
    } catch (e: PrekeyServerUpdateRequiredException) {
        throw e
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        throw InvalidPrekeyBundleException("Users returned an invalid PQXDH prekey bundle.", e)
    }
}
