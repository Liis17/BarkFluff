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
import com.barkfluff.client.grpc.SecretChatErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode
import com.barkfluff.client.grpc.grpcStatusCode
import com.barkfluff.client.grpc.isPrivacyRestricted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class InvalidPrekeyBundleException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** Инвайт уже закрыт (принят или отклонён на другом устройстве), истёк или не найден на сервере. */
class SecretInviteUnavailableException : IllegalStateException("Secret-chat invite is no longer available.")

/** У собеседника нет устройств с PQXDH prekey-bundle. */
class SecretChatNoDevicesException : IllegalStateException("Secret-chat recipient has no devices with PQXDH prekeys.")

/**
 * Секретные чаты поверх PQXDH-сессий: исходящая группа инвайтов на все устройства собеседника,
 * входящие приглашения с расшифрованным приветствием, привязка чата к устройству-победителю,
 * replay-защита и журнал истории.
 */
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
    private val revision = MutableStateFlow(0L)

    /** Меняется при любом изменении секретных чатов; экран списка пересобирает свои строки. */
    val chatsRevision: StateFlow<Long> = revision.asStateFlow()

    /**
     * Создаёт исходящий секретный чат с пользователем: PQXDH-сессия и envelope с приветствием
     * на каждое устройство собеседника с prekey-bundle, один запрос на сервер.
     * Если уже есть принятый чат с пользователем или неистёкший исходящий инвайт, возвращает его.
     */
    suspend fun createSecretChat(peerUserId: Long, greeting: String): Result<SecretChat> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        peerLock(peerUserId, GROUP_LOCK).withLock {
            try {
                signalStore.assertCurrent(operation)
                require(peerUserId > 0 && peerUserId != operation.scope.userId) { "Secret-chat peer is invalid." }
                val chats = listChats().filter { it.peerUserId == peerUserId }
                chats.firstOrNull { it.accepted }?.let { return@withLock Result.success(it) }
                val expired = chats.filter { it.role != SecretChatRole.RECIPIENT && !it.accepted && it.invitationExpired }
                if (expired.isNotEmpty()) {
                    signalStore.transaction(operation) { expired.forEach(::removeChatLocked) }
                    expired.forEach { publishChat(it.id) }
                }
                chats.firstOrNull { it.role != SecretChatRole.RECIPIENT && !it.accepted && !it.invitationExpired }?.let { pending ->
                    return@withLock if (pending.pendingSend) sendPendingInvite(pending, operation) else Result.success(pending)
                }

                val devices = grpc.listPeerDevices(peerUserId).getOrElse { return@withLock Result.failure(it) }
                    .filter { it.hasBundle && it.supportsPqxdh && it.deviceId != operation.scope.deviceId }
                    .map { it.deviceId }
                    .distinct()
                    .take(MAX_INVITE_DEVICES)
                if (devices.isEmpty()) return@withLock Result.failure(SecretChatNoDevicesException())

                val bundles = LinkedHashMap<String, PreKeyBundle>()
                for (deviceId in devices) {
                    val fetched = grpc.fetchPrekeyBundle(peerUserId, deviceId).getOrElse { return@withLock Result.failure(it) }
                    signalStore.assertCurrent(operation)
                    bundles[deviceId] = fetched.bundle.toLibsignal(deviceId)
                }

                val chatId = UUID.randomUUID().toString()
                val pendingEnvelopes = signalStore.transaction(operation) {
                    bundles.mapValues { (deviceId, bundle) ->
                        val address = addressFor(deviceId)
                        SessionBuilder(signalStore, address).process(bundle)
                        val encrypted = SessionCipher(signalStore, address)
                            .encrypt(greeting.toByteArray(Charsets.UTF_8))
                        require(encrypted.type == CiphertextMessage.PREKEY_TYPE) {
                            "First secret-chat envelope was not a PreKeySignalMessage."
                        }
                        encrypted.serialize()
                    }
                }
                val chat = SecretChat(
                    id = chatId,
                    peerUserId = peerUserId,
                    peerDeviceId = "",
                    inviteId = "",
                    role = SecretChatRole.INITIATOR,
                    accepted = false,
                    initialPlaintext = greeting,
                    pendingSend = true,
                    initialEnvelopeHash = secretChatSha256(chatId),
                    expiresAtSeconds = nowSeconds() + SecretChatInviteRules.INVITE_TTL_SECONDS,
                    pendingEnvelopes = pendingEnvelopes,
                )
                signalStore.transaction(operation) { saveMeta(chat) }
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

    /**
     * Сохраняет входящий инвайт: расшифровывает PreKeySignalMessage сразу при получении, чтобы показать
     * приветствие до принятия. Повторная доставка того же envelope не расшифровывает его второй раз.
     * Возвращает null, если чат с этим инвайтом уже закрыт локально.
     */
    suspend fun receiveIncomingInvite(
        inviteId: String,
        inviteGroupId: String,
        senderUserId: Long,
        senderDeviceId: String,
        initialEnvelope: ByteArray,
        serverExpiresAtSeconds: Long,
    ): Result<IncomingInvite?> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        peerLock(senderUserId, senderDeviceId).withLock {
            try {
                signalStore.assertCurrent(operation)
                require(inviteId.isNotBlank() && senderUserId > 0 && senderDeviceId.isNotBlank() && initialEnvelope.isNotEmpty()) {
                    "Secret-chat invite is incomplete."
                }
                val now = nowSeconds()
                val replayKey = inviteReplayKey(senderUserId, senderDeviceId, initialEnvelope)
                val received = signalStore.transaction(operation) {
                    val duplicate = signalStore.readReplay(replayKey)
                    if (duplicate != null) {
                        val replay = decodeReplay(duplicate)
                        val existing = replay.chatId.takeIf(String::isNotBlank)?.let(::getChat)
                        return@transaction existing?.let { IncomingInvite(it, isNew = false) }
                    }
                    val plaintext = String(
                        SessionCipher(signalStore, addressFor(senderDeviceId)).decrypt(PreKeySignalMessage(initialEnvelope)),
                        Charsets.UTF_8,
                    )
                    val binding = currentSessionBinding(senderUserId, senderDeviceId)
                    val expiresAt = SecretChatInviteRules.incomingExpiresAt(serverExpiresAtSeconds, now)
                    val envelopeHash = secretChatSha256(initialEnvelope)
                    // A chat that is already accepted keeps its history; the new invite only replaces its session.
                    val existing = findByPeer(senderUserId, senderDeviceId)?.takeIf { it.role == SecretChatRole.RECIPIENT || it.accepted }
                    val chat = when {
                        existing == null -> SecretChat(
                            id = UUID.randomUUID().toString(),
                            peerUserId = senderUserId,
                            peerDeviceId = senderDeviceId,
                            inviteId = inviteId,
                            role = SecretChatRole.RECIPIENT,
                            accepted = false,
                            inviteIds = setOf(inviteId),
                            initialPlaintext = plaintext,
                            initialEnvelopeHash = envelopeHash,
                            expiresAtSeconds = expiresAt,
                            sessionBindingId = binding,
                            inviteGroupId = inviteGroupId,
                        )
                        existing.accepted -> existing.copy(
                            inviteIds = existing.inviteIds + inviteId,
                            sessionBindingId = binding,
                        )
                        else -> existing.copy(
                            inviteId = inviteId,
                            inviteIds = existing.inviteIds + inviteId,
                            initialPlaintext = plaintext,
                            initialEnvelopeHash = envelopeHash,
                            expiresAtSeconds = expiresAt,
                            sessionBindingId = binding,
                            inviteGroupId = inviteGroupId,
                        )
                    }
                    saveMeta(chat)
                    signalStore.recordReplay(
                        replayKey,
                        encodeReplay(
                            ReplayRecord(
                                chatId = chat.id,
                                plaintext = plaintext,
                                messageId = "init:$envelopeHash",
                                senderUserId = senderUserId,
                                senderDeviceId = senderDeviceId,
                                sentAtMillis = now * 1000L,
                                sessionBindingId = binding,
                            ),
                        ),
                    )
                    IncomingInvite(chat, isNew = !chat.accepted)
                }
                signalStore.assertCurrent(operation)
                received?.chat?.let { publishChat(it.id) }
                if (received?.chat?.accepted == true) {
                    // The chat already exists; accept the new invite best-effort so the sender can bind its session.
                    signalStore.assertCurrent(operation)
                    grpc.acceptSecretChatInvite(inviteId)
                }
                Result.success(received)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "receiveIncomingInvite failed: ${e::class.java.simpleName}")
                Result.failure(e)
            }
        }
    }

    /**
     * Принимает входящий инвайт. Чат становится принятым локально сразу, серверный accept повторяется
     * при сбое. Если сервер ответил «инвайт не найден», приглашение и чат удаляются.
     */
    suspend fun acceptIncomingInvite(inviteId: String): Result<SecretChat> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        val candidate = findIncomingInvite(inviteId) ?: return@withContext Result.failure(SecretInviteUnavailableException())
        peerLock(candidate.peerUserId, candidate.peerDeviceId).withLock {
            try {
                signalStore.assertCurrent(operation)
                val accepted = signalStore.transaction(operation) {
                    val current = findIncomingInvite(inviteId) ?: return@transaction null
                    current.copy(accepted = true, pendingAcceptInviteIds = current.pendingAcceptInviteIds + inviteId)
                        .also(::saveMeta)
                } ?: return@withLock Result.failure(SecretInviteUnavailableException())
                publishChat(accepted.id)
                when (flushPendingAccept(accepted.id, inviteId, operation)) {
                    AcceptOutcome.REMOVED -> Result.failure(SecretInviteUnavailableException())
                    // resolved_elsewhere can remove the chat concurrently (it does not take the peer lock).
                    AcceptOutcome.DONE, AcceptOutcome.PENDING -> getChat(accepted.id)?.let { Result.success(it) }
                        ?: Result.failure(SecretInviteUnavailableException())
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "acceptIncomingInvite failed: ${e::class.java.simpleName}")
                Result.failure(e)
            }
        }
    }

    /** Отклоняет входящий инвайт на сервере и удаляет чат и сессию локально. */
    suspend fun rejectIncomingInvite(inviteId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        signalStore.assertCurrent(operation)
        val result = grpc.rejectSecretChatInvite(inviteId)
        signalStore.assertCurrent(operation)
        val closedOnServer = result.isSuccess || result.exceptionOrNull()?.grpcErrorCode() == SecretChatErrorCodes.INVITE_NOT_FOUND
        if (!closedOnServer) return@withContext result
        dropIncomingInvite(operation, inviteId)
        Result.success(Unit)
    }

    /**
     * Инвайт принят или отклонён на другом устройстве этого пользователя: локальная копия удаляется.
     * Если собственный accept ещё не подтверждён сервером, он проиграл гонку, и чат тоже удаляется.
     */
    fun markInvitedElsewhere(inviteId: String) {
        dropIncomingInvite(signalStore.captureOperation(), inviteId)
    }

    /**
     * Резолюция исходящей группы инвайтов. Принятие привязывает чат к устройству [recipientDeviceId]
     * и удаляет сессии остальных кандидатов; отклонение закрывает чат целиком.
     * Возвращает true, если локальный ожидающий чат изменился (для уведомления инициатора).
     */
    fun markInviteResolution(inviteId: String, accepted: Boolean, recipientDeviceId: String = ""): Boolean {
        val operation = signalStore.captureOperation()
        val changed = signalStore.transaction(operation) {
            val chat = findByInviteId(inviteId) ?: return@transaction null
            if (chat.role == SecretChatRole.RECIPIENT || chat.accepted) return@transaction null
            if (accepted) {
                val winner = recipientDeviceId.ifBlank {
                    chat.candidates.entries.firstOrNull { it.value == inviteId }?.key.orEmpty()
                }
                if (winner.isBlank()) return@transaction null
                bindWinnerLocked(chat, winner)
            } else {
                removeChatLocked(chat)
            }
            chat.id
        }
        changed?.let(::publishChat)
        return changed != null
    }

    /**
     * Отмена исходящего ожидающего приглашения на этом устройстве: чат и сессии кандидатов удаляются.
     * Отзыва на сервере нет: инвайт остаётся у собеседника до истечения срока.
     */
    suspend fun cancelOutgoingInvite(chatId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val operation = signalStore.captureOperation()
        val pending = getChat(chatId)?.takeIf { it.isOutgoingPending() } ?: return@withContext Result.success(Unit)
        peerLock(pending.peerUserId, GROUP_LOCK).withLock {
            try {
                signalStore.assertCurrent(operation)
                val removed = signalStore.transaction(operation) {
                    getChat(chatId)?.takeIf { it.isOutgoingPending() }?.let {
                        removeChatLocked(it)
                        true
                    } ?: false
                }
                if (removed) publishChat(chatId)
                Result.success(Unit)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(tag, "cancelOutgoingInvite failed: ${e::class.java.simpleName}")
                Result.failure(e)
            }
        }
    }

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
                                signalStore.recordReplay("message:out:${secretChatSha256("${chat.id}|${sent.messageId}")}",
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
                    // A message from a candidate device means that device accepted; bind the chat to it.
                    val existingChat = findByPeer(senderUserId, senderDeviceId) ?: findCandidateChat(senderUserId, senderDeviceId)?.also {
                        bindWinnerLocked(it, senderDeviceId)
                    }?.let { getChat(it.id) }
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
                    // An empty greeting is only the invite line: nothing enters history, but the marker still closes delivery.
                    if (record.plaintext.isEmpty()) continue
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

    /** Приветствие чата переносится в историю один раз: ключ совпадает с replay-ключом инвайта. */
    private fun migrateInitialHistory(chat: SecretChat, operation: CryptoOperation) {
        if (chat.initialPlaintext.isEmpty()) return
        val hash = chat.initialEnvelopeHash ?: return
        val outgoing = chat.role != SecretChatRole.RECIPIENT
        val userId = if (outgoing) operation.scope.userId else chat.peerUserId
        val deviceId = if (outgoing) operation.scope.deviceId else chat.peerDeviceId
        val key = "invite:${secretChatSha256("$userId|$deviceId|$hash")}"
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

    /**
     * Повторяет отложенные отправки групп инвайтов и серверные accept после перезапуска или возврата сети.
     */
    suspend fun retryPendingOperations() = withContext(Dispatchers.IO) {
        val operation = runCatching { signalStore.captureOperation() }.getOrNull() ?: return@withContext
        val chats = runCatching { listChats() }.getOrNull() ?: return@withContext
        for (chat in chats) {
            runCatching {
                peerLock(chat.peerUserId, GROUP_LOCK).withLock {
                    signalStore.assertCurrent(operation)
                    val current = getChat(chat.id) ?: return@withLock
                    if (current.pendingSend && !current.invitationExpired && current.pendingEnvelopes.isNotEmpty()) {
                        sendPendingInvite(current, operation)
                    }
                }
                val latest = getChat(chat.id) ?: return@runCatching
                for (inviteId in latest.pendingAcceptInviteIds) {
                    flushPendingAccept(latest.id, inviteId, operation)
                }
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(tag, "Secret chat retry remains pending: ${it::class.java.simpleName}")
            }
        }
    }

    /** ID непринятых входящих приглашений на этом устройстве; снимок для [reconcileIncomingInvites] до запроса списка. */
    fun incomingInviteIds(): Set<String> =
        listChats().filter { it.role == SecretChatRole.RECIPIENT && !it.accepted }.mapTo(mutableSetOf()) { it.inviteId }

    /**
     * Сверяет локальные входящие приглашения с сервером и удаляет закрытые или истёкшие. [knownBeforeListing] —
     * [incomingInviteIds], снятые до запроса ожидающих: приглашения, появившиеся позже, не удаляются.
     * Исходящие инвайты с истёкшим сроком тоже удаляются; исходящим без срока (старый формат) срок
     * назначается один раз, от первого обнаружения. Возвращает ID входящих приглашений, которые были удалены.
     */
    suspend fun reconcileIncomingInvites(serverPendingIds: Set<String>?, knownBeforeListing: Set<String>): List<String> =
        withContext(Dispatchers.IO) {
            val operation = signalStore.captureOperation()
            val now = nowSeconds()
            val (staleIncoming, expiredOutgoing) = signalStore.transaction(operation) {
                val chats = listChats().map { chat ->
                    if (chat.isOutgoingPending() && chat.expiresAtSeconds <= 0) {
                        chat.copy(expiresAtSeconds = now + SecretChatInviteRules.INVITE_TTL_SECONDS).also(::saveMeta)
                    } else {
                        chat
                    }
                }
                val staleIncoming = chats.filter {
                    it.role == SecretChatRole.RECIPIENT && !it.accepted &&
                        SecretChatInviteRules.incomingInviteIsStale(
                            it.inviteId, it.expiresAtSeconds, serverPendingIds, knownBeforeListing, now,
                        )
                }
                val expiredOutgoing = chats.filter { it.isOutgoingPending() && it.invitationExpired }
                (staleIncoming + expiredOutgoing).forEach(::removeChatLocked)
                staleIncoming to expiredOutgoing
            }
            (staleIncoming + expiredOutgoing).forEach { publishChat(it.id) }
            staleIncoming.map { it.inviteId }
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

    /** Принятый или связанный чат с этим устройством собеседника. Пустое устройство не совпадает ни с чем. */
    fun findByPeer(peerUserId: Long, peerDeviceId: String): SecretChat? =
        if (peerDeviceId.isBlank()) null
        else listChats().firstOrNull { it.peerUserId == peerUserId && it.peerDeviceId == peerDeviceId }

    /** Исходящая группа инвайтов, в которой устройство [deviceId] указано кандидатом. */
    private fun findCandidateChat(peerUserId: Long, deviceId: String): SecretChat? =
        listChats().firstOrNull {
            it.peerUserId == peerUserId && it.role != SecretChatRole.RECIPIENT && !it.accepted && deviceId in it.candidates
        }

    private fun publishChat(chatId: String) {
        synchronized(chatStatesLock) {
            chatStates[chatId]?.value = runCatching { getChat(chatId) }.getOrNull()
        }
        revision.update { it + 1 }
    }

    private fun currentSessionBinding(peerUserId: Long, peerDeviceId: String): String? {
        if (peerDeviceId.isBlank()) return null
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
            if (removed != null) {
                synchronized(chatStatesLock) {
                    chatStates.values.forEach { it.value = null }
                }
                revision.update { it + 1 }
            }
            failures.firstOrNull()?.let { first ->
                failures.drop(1).forEach(first::addSuppressed)
                throw first
            }
        }
    }

    private fun findIncomingInvite(inviteId: String): SecretChat? =
        listChats().firstOrNull {
            it.role == SecretChatRole.RECIPIENT && !it.accepted && (inviteId == it.inviteId || inviteId in it.inviteIds)
        }

    /** Входящее приглашение, которое закрывается локально: непринятое либо принятое с неподтверждённым accept. */
    private fun findClosableIncomingInvite(inviteId: String): SecretChat? =
        findIncomingInvite(inviteId)
            ?: listChats().firstOrNull {
                it.role == SecretChatRole.RECIPIENT && it.accepted && inviteId in it.pendingAcceptInviteIds
            }

    /** Удаляет входящее приглашение локально; replay-маркеры сохраняются. */
    private fun dropIncomingInvite(operation: CryptoOperation, inviteId: String) {
        val removed = signalStore.transaction(operation) {
            val chat = findClosableIncomingInvite(inviteId) ?: return@transaction null
            removeChatLocked(chat)
            chat.id
        }
        removed?.let(::publishChat)
    }

    /**
     * Удаляет чат и его недоставленный plaintext; сессии устройств удаляются, если на них не ссылается
     * другой чат. Вызывается внутри транзакции.
     */
    private fun removeChatLocked(chat: SecretChat) {
        scrubPendingInitial(chat.id)
        signalStore.writeMetadata(secretChatMetadataKey(chat.id), null)
        // Pending envelopes hold sessions of devices that were never sent to; they go with the chat.
        deleteSessionsIfUnused(
            (setOf(chat.peerDeviceId) + chat.candidates.keys + chat.pendingEnvelopes.keys).filter(String::isNotBlank),
            chat.id,
        )
    }

    /** Исходящая группа становится чатом с [winner]; сессии остальных кандидатов удаляются. */
    private fun bindWinnerLocked(chat: SecretChat, winner: String) {
        val winnerInviteId = chat.candidates[winner] ?: chat.inviteId
        saveMeta(
            chat.copy(
                peerDeviceId = winner,
                inviteId = winnerInviteId,
                accepted = true,
                pendingSend = false,
                candidates = emptyMap(),
                pendingEnvelopes = emptyMap(),
            ),
        )
        deleteSessionsIfUnused(chat.candidates.keys - winner, chat.id)
    }

    private fun deleteSessionsIfUnused(devices: Collection<String>, excludingChatId: String) {
        if (devices.isEmpty()) return
        val others = listChats().filter { it.id != excludingChatId }
        devices.distinct()
            .filter { device -> others.none { other -> other.peerDeviceId == device || device in other.candidates.keys } }
            .forEach { signalStore.deleteSession(addressFor(it)) }
    }

    private enum class AcceptOutcome { DONE, PENDING, REMOVED }

    /** Серверный accept входящего инвайта. «Не найден» означает, что приглашение закрыто — чат удаляется. */
    private suspend fun flushPendingAccept(chatId: String, inviteId: String, operation: CryptoOperation): AcceptOutcome {
        signalStore.assertCurrent(operation)
        val result = grpc.acceptSecretChatInvite(inviteId)
        signalStore.assertCurrent(operation)
        if (result.isSuccess) {
            signalStore.transaction(operation) {
                getChat(chatId)?.let { saveMeta(it.copy(pendingAcceptInviteIds = it.pendingAcceptInviteIds - inviteId)) }
            }
            publishChat(chatId)
            return AcceptOutcome.DONE
        }
        if (result.exceptionOrNull()?.grpcErrorCode() == SecretChatErrorCodes.INVITE_NOT_FOUND) {
            signalStore.transaction(operation) { getChat(chatId)?.let(::removeChatLocked) }
            publishChat(chatId)
            return AcceptOutcome.REMOVED
        }
        Log.w(tag, "AcceptSecretChatInvite remains pending: ${result.exceptionOrNull()?.javaClass?.simpleName}")
        return AcceptOutcome.PENDING
    }

    /** Отправляет группу инвайтов одним запросом; при успехе сохраняет ID групп и кандидатов. */
    private suspend fun sendPendingInvite(chat: SecretChat, operation: CryptoOperation): Result<SecretChat> {
        if (chat.pendingEnvelopes.isEmpty()) {
            return Result.failure(InvalidPrekeyStateException("Pending secret-chat invite has no encrypted envelopes."))
        }
        signalStore.assertCurrent(operation)
        val sent = grpc.sendSecretChatUserInvite(chat.peerUserId, chat.pendingEnvelopes.map { it.key to it.value })
            .getOrElse { error ->
                // A refusal that would repeat on every retry closes the local pending chat; other failures stay for retry.
                if (SecretChatInviteRules.isTerminalSendRefusal(error.isPrivacyRestricted(), error.grpcStatusCode())) {
                    discardPendingInvite(chat, operation)
                }
                return Result.failure(error)
            }
        signalStore.assertCurrent(operation)
        val updated = signalStore.transaction(operation) {
            val current = getChat(chat.id)
                ?: throw InvalidPrekeyStateException("Pending secret-chat metadata disappeared.")
            current.copy(
                inviteGroupId = sent.inviteGroupId,
                inviteIds = sent.invites.values.toSet(),
                candidates = sent.invites,
                pendingEnvelopes = emptyMap(),
                pendingSend = false,
                expiresAtSeconds = sent.expiresAtSeconds.takeIf { it > 0 } ?: current.expiresAtSeconds,
            ).also(::saveMeta)
        }
        publishChat(updated.id)
        return Result.success(updated)
    }

    /** Исходящая группа инвайтов, ещё не закрытая ответом собеседника. */
    private fun SecretChat.isOutgoingPending(): Boolean = role != SecretChatRole.RECIPIENT && !accepted

    /** Удаляет ожидающий исходящий чат после отказа, который не пройдёт при повторе. */
    private fun discardPendingInvite(chat: SecretChat, operation: CryptoOperation) {
        signalStore.transaction(operation) {
            getChat(chat.id)?.takeIf { it.pendingSend }?.let(::removeChatLocked)
        }
        publishChat(chat.id)
    }

    private fun peerLock(userId: Long, deviceId: String): Mutex =
        peerLocks.getOrPut("$userId::$deviceId") { Mutex() }

    private fun addressFor(peerDeviceId: String): SignalProtocolAddress = SignalProtocolAddress(peerDeviceId, 1)

    private fun saveMeta(chat: SecretChat) {
        signalStore.writeMetadata(secretChatMetadataKey(chat.id), SecretChatMetadataCodec.encode(chat))
    }

    private fun decodeMeta(chatId: String, encoded: String): SecretChat? = try {
        SecretChatMetadataCodec.decode(chatId, encoded)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(tag, "Could not decode secret-chat metadata: ${e::class.java.simpleName}")
        null
    }

    private fun inviteReplayKey(senderUserId: Long, senderDeviceId: String, envelope: ByteArray): String =
        "invite:${secretChatSha256("$senderUserId|$senderDeviceId|${secretChatSha256(envelope)}")}"

    private fun messageReplayKey(senderUserId: Long, senderDeviceId: String, messageId: String): String =
        "message:${secretChatSha256("$senderUserId|$senderDeviceId|$messageId")}"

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

    data class SecretChat(
        val id: String,
        val peerUserId: Long,
        /** Устройство собеседника, к которому привязан чат; пусто, пока исходящая группа инвайтов открыта. */
        val peerDeviceId: String,
        val inviteId: String,
        val role: SecretChatRole,
        val accepted: Boolean,
        val inviteIds: Set<String> = inviteId.takeIf(String::isNotBlank)?.let(::setOf).orEmpty(),
        val pendingAcceptInviteIds: Set<String> = emptySet(),
        /** Приветствие, которое ещё не перенесено в историю чата. */
        val initialPlaintext: String = "",
        val pendingSend: Boolean = false,
        val initialEnvelopeHash: String? = null,
        val expiresAtSeconds: Long = 0,
        val sessionBindingId: String? = null,
        /** ID группы инвайтов исходящего чата или входящего приглашения. */
        val inviteGroupId: String = "",
        /** Исходящая группа: устройство собеседника → ID его инвайта, пока чат не привязан. */
        val candidates: Map<String, String> = emptyMap(),
        /** Исходящая группа: устройство собеседника → PreKeySignalMessage, ещё не отправленный на сервер. */
        val pendingEnvelopes: Map<String, ByteArray> = emptyMap(),
    ) {
        val invitationExpired: Boolean get() = !accepted && expiresAtSeconds > 0 &&
            expiresAtSeconds <= nowSeconds()
    }

    enum class SecretChatRole { INITIATOR, RECIPIENT, BOTH }

    /** Входящее приглашение, сохранённое локально. [isNew] — оно должно появиться в списке и уведомлении. */
    data class IncomingInvite(val chat: SecretChat, val isNew: Boolean)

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
        private const val MAX_INVITE_DEVICES = 20
        private const val MAX_METADATA_BYTES = 16 * 1024 * 1024
        private const val ACK_TIMEOUT_MS = 15_000L
        /** Ключ блокировки исходящих инвайтов собеседника (все его устройства сразу). */
        private const val GROUP_LOCK = "*"

        private fun secretChatMetadataKey(chatId: String) = "$SECRET_CHAT_NAMESPACE$chatId"

        private fun nowSeconds(): Long = System.currentTimeMillis() / 1000L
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
