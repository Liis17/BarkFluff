package com.barkfluff.client.repository

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import barkfluff.messages.MessagesApiOuterClass
import barkfluff.shared.Shared
import com.barkfluff.client.crypto.PrivateChatCrypto
import com.barkfluff.client.grpc.GrpcApiTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Репозиторий приватных чатов: связывает RPC transport и [PrivateChatCrypto].
 *
 * Ключ AES-256 каждого чата выводится из passphrase + Chat.kdf_salt через Argon2id;
 * хранится локально в EncryptedSharedPreferences (один раз после ввода passphrase).
 * Сервер ключ не видит — только шифротекст.
 */
class PrivateChatRepository(
    context: Context,
    private val grpc: GrpcApiTransport,
    private val clearDraftForChat: suspend (String) -> Unit = {},
    private val clearAllPrivateDrafts: suspend () -> Unit = {},
) {
    private val tag = "PrivateChatRepo"
    // Created at app start via DI, but keys are needed only for private chats: defer the Keystore work.
    private val keyPrefs: SharedPreferences by lazy {
        val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        EncryptedSharedPreferences.create(
            "barkfluff_private_chat_keys",
            masterKeyAlias,
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }
    private val keyLock = Any()
    private val keyCache = HashMap<String, ByteArray>()
    private val keyBlocked = HashSet<String>()
    private val keyEpochs = HashMap<String, MutableStateFlow<Long>>()

    /** Есть ли сохранённый ключ для этого приватного чата (passphrase введён ранее). */
    fun hasKey(chatId: String): Boolean = synchronized(keyLock) {
        chatId !in keyBlocked && (keyCache.containsKey(chatId) || keyPrefs.contains(chatId))
    }

    /** Captures the currently unlocked/remembered key generation for protected-draft access. */
    fun activeDraftKeyEpoch(chatId: String): Long? = synchronized(keyLock) {
        if (loadKeyLocked(chatId) == null) null else keyEpochLocked(chatId).value
    }

    fun isDraftKeyCurrent(chatId: String, expectedEpoch: Long): Boolean = synchronized(keyLock) {
        keyEpochLocked(chatId).value == expectedEpoch && loadKeyLocked(chatId) != null
    }

    fun observeDraftKeyEpoch(chatId: String): StateFlow<Long> = synchronized(keyLock) {
        keyEpochLocked(chatId).asStateFlow()
    }

    /** Loads a remembered key, if present, and returns the generation used to guard local search. */
    fun activeSearchKeyEpoch(chatId: String): Long? = synchronized(keyLock) {
        if (loadKeyLocked(chatId) == null) null else keyEpochLocked(chatId).value
    }

    fun isSearchKeyCurrent(chatId: String, expectedEpoch: Long): Boolean = synchronized(keyLock) {
        keyEpochLocked(chatId).value == expectedEpoch && loadKeyLocked(chatId) != null
    }

    /** Decrypts one cached message without persisting or logging its plaintext. */
    fun decryptSearchMessage(
        chatId: String,
        message: Shared.EncryptedMessage,
        expectedEpoch: Long,
    ): String? {
        if (message.isDeleted) return null
        val key = synchronized(keyLock) {
            if (keyEpochLocked(chatId).value != expectedEpoch) return@synchronized null
            loadKeyLocked(chatId)?.copyOf()
        } ?: return null
        val plaintext = try {
            val aad = if (message.associatedData.isEmpty) PrivateChatCrypto.privateChatAad(chatId)
                else message.associatedData.toByteArray()
            val plaintextBytes = PrivateChatCrypto.decrypt(
                message.ciphertext.toByteArray(), message.nonce.toByteArray(), key, aad,
            )
            try {
                String(plaintextBytes, Charsets.UTF_8)
            } finally {
                plaintextBytes.fill(0)
            }
        } catch (_: Exception) {
            null
        } finally {
            key.fill(0)
        } ?: return null
        return synchronized(keyLock) {
            if (keyEpochLocked(chatId).value == expectedEpoch && loadKeyLocked(chatId) != null) plaintext else null
        }
    }

    /** Забыть сохранённый ключ (например, при logout или Forget). */
    suspend fun forgetKey(chatId: String) {
        synchronized(keyLock) {
            keyCache.remove(chatId)
            keyBlocked += chatId
            advanceKeyEpochLocked(chatId)
        }
        clearKeyAndDraft(
            clearKey = { keyPrefs.edit().remove(chatId).apply() },
            clearDraft = { clearDraftForChat(chatId) },
        )
    }

    suspend fun forgetAll() {
        synchronized(keyLock) {
            val knownChats = keyCache.keys + keyEpochs.keys + runCatching { keyPrefs.all.keys }.getOrDefault(emptySet())
            keyBlocked.addAll(knownChats)
            keyCache.clear()
            knownChats.forEach(::advanceKeyEpochLocked)
        }
        clearKeyAndDraft(
            clearKey = { keyPrefs.edit().clear().apply() },
            clearDraft = clearAllPrivateDrafts,
        )
    }

    private suspend fun clearKeyAndDraft(clearKey: () -> Unit, clearDraft: suspend () -> Unit) {
        val keyFailure = try {
            clearKey()
            null
        } catch (e: Exception) {
            e
        }
        try {
            clearDraft()
        } catch (e: Exception) {
            if (keyFailure == null) throw e
            keyFailure.addSuppressed(e)
        }
        if (keyFailure != null) throw keyFailure
    }

    /** Encrypt text for the local private-chat draft journal with the currently unlocked key. */
    fun encryptDraft(chatId: String, scopeId: String, deviceId: String, text: String): EncryptedPrivateChatDraft? {
        val key = loadKey(chatId) ?: return null
        val (ciphertext, nonce) = PrivateChatCrypto.encrypt(
            text.toByteArray(Charsets.UTF_8),
            key,
            PrivateChatCrypto.privateChatDraftAad(scopeId, deviceId, chatId),
        )
        return EncryptedPrivateChatDraft(ciphertext, nonce)
    }

    /** Draft bytes are not read until the caller has opened the chat through the unlock path. */
    fun decryptDraft(
        chatId: String,
        scopeId: String,
        deviceId: String,
        draft: EncryptedPrivateChatDraft,
    ): String? {
        val key = loadKey(chatId) ?: return null
        return runCatching {
            val plaintext = PrivateChatCrypto.decrypt(
                draft.ciphertext,
                draft.nonce,
                key,
                PrivateChatCrypto.privateChatDraftAad(scopeId, deviceId, chatId),
            )
            String(plaintext, Charsets.UTF_8)
        }.getOrNull()
    }

    /**
     * Создать приватный чат: сгенерировать salt, вывести ключ из [passphrase],
     * посчитать verifier и отправить на сервер. Ключ остаётся локально.
     */
    suspend fun createPrivateChat(
        peerUserId: Long,
        passphrase: String,
        rememberKey: Boolean = false
    ): Result<GrpcApiTransport.PrivateChatCreateResult> =
        withContext(Dispatchers.Default) {
            try {
                val salt = PrivateChatCrypto.generateSalt()
                val key = PrivateChatCrypto.deriveKey(passphrase, salt)
                val verifier = PrivateChatCrypto.computeVerifier(key)
                val result = grpc.createPrivateChat(peerUserId, salt, verifier)
                result.onSuccess { created ->
                    if (created.created) rememberKey(created.chat.id, key, rememberKey)
                }
                result
            } catch (e: Exception) {
                Log.e(tag, "createPrivateChat failed", e)
                Result.failure(e)
            }
        }

    /**
     * Проверить passphrase против verifier из инвайта. Если совпало — присоединиться к чату
     * через gRPC и запомнить ключ.
     */
    suspend fun acceptPrivateChatInvite(
        chatId: String,
        passphrase: String,
        kdfSalt: ByteArray,
        passphraseVerifier: ByteArray,
        rememberKey: Boolean = false
    ): Result<MessagesApiOuterClass.Chat> = withContext(Dispatchers.Default) {
        try {
            val key = PrivateChatCrypto.deriveKey(passphrase, kdfSalt)
            if (!PrivateChatCrypto.validateVerifier(key, passphraseVerifier)) {
                return@withContext Result.failure(InvalidPassphraseException(chatId))
            }
            val result = grpc.acceptPrivateChat(chatId)
            result.onSuccess { chat -> rememberKey(chat.id, key, rememberKey) }
            result
        } catch (e: InvalidPassphraseException) {
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(tag, "acceptPrivateChatInvite failed for $chatId", e)
            Result.failure(e)
        }
    }

    /**
     * Регистрация пользовательского passphrase для уже существующего чата (например, после
     * перезахода в приложение). Используется когда у клиента есть Chat (с salt+verifier) от сервера,
     * но локально ключ не сохранён.
     */
    fun unlockExistingChat(chat: MessagesApiOuterClass.Chat, passphrase: String, rememberKey: Boolean = false): Boolean {
        return unlockExistingChat(
            chatId = chat.id,
            kdfSalt = chat.kdfSalt.toByteArray(),
            passphraseVerifier = chat.passphraseVerifier.toByteArray(),
            passphrase = passphrase,
            rememberKey = rememberKey,
        )
    }

    /** Domain-friendly unlock seam; wire protobufs do not leak into controllers. */
    fun unlockExistingChat(
        chatId: String,
        kdfSalt: ByteArray,
        passphraseVerifier: ByteArray,
        passphrase: String,
        rememberKey: Boolean = false,
    ): Boolean {
        val key = PrivateChatCrypto.deriveKey(passphrase, kdfSalt)
        if (!PrivateChatCrypto.validateVerifier(key, passphraseVerifier)) return false
        rememberKey(chatId, key, rememberKey)
        return true
    }

    suspend fun rejectPrivateChat(chatId: String): Result<Unit> = grpc.rejectPrivateChat(chatId)

    /** Зашифровать text и отправить через gRPC. Возвращает сохранённый EncryptedMessage от сервера. */
    suspend fun sendText(chatId: String, plaintext: String): Result<DecryptedPrivateMessage> =
        withContext(Dispatchers.Default) {
            val key = loadKey(chatId) ?: return@withContext Result.failure(KeyNotAvailableException(chatId))
            try {
                val aad = PrivateChatCrypto.privateChatAad(chatId)
                val (ciphertext, nonce) = PrivateChatCrypto.encrypt(plaintext.toByteArray(Charsets.UTF_8), key, aad)
                val sent = grpc.sendPrivateMessage(chatId, ciphertext, nonce, aad).getOrElse {
                    return@withContext Result.failure(it)
                }
                Result.success(decryptMessage(chatId, sent, key) ?: DecryptedPrivateMessage(sent, plaintext))
            } catch (e: Exception) {
                Log.e(tag, "sendText failed for $chatId", e)
                Result.failure(e)
            }
        }

    suspend fun editText(chatId: String, messageId: Long, plaintext: String): Result<DecryptedPrivateMessage> =
        withContext(Dispatchers.Default) {
            val key = loadKey(chatId) ?: return@withContext Result.failure(KeyNotAvailableException(chatId))
            try {
                val aad = PrivateChatCrypto.privateChatAad(chatId)
                val (ciphertext, nonce) = PrivateChatCrypto.encrypt(plaintext.toByteArray(Charsets.UTF_8), key, aad)
                val edited = grpc.editPrivateMessage(messageId, ciphertext, nonce, aad).getOrElse {
                    return@withContext Result.failure(it)
                }
                Result.success(decryptMessage(chatId, edited, key) ?: DecryptedPrivateMessage(edited, plaintext))
            } catch (e: Exception) {
                Log.e(tag, "editText failed for $chatId/$messageId", e)
                Result.failure(e)
            }
        }

    suspend fun deleteMessage(chatId: String, messageId: Long): Result<Unit> = grpc.deletePrivateMessage(messageId)

    /** Получить страницу шифротекстов и расшифровать сразу. */
    suspend fun listMessages(
        chatId: String,
        fromMessageId: Long = 0,
        offsetBefore: Int = 50,
        offsetAfter: Int = 0
    ): Result<List<DecryptedPrivateMessage>> = withContext(Dispatchers.Default) {
        val key = loadKey(chatId) ?: return@withContext Result.failure(KeyNotAvailableException(chatId))
        val raw = grpc.listPrivateMessages(chatId, fromMessageId, offsetBefore, offsetAfter).getOrElse {
            return@withContext Result.failure(it)
        }
        val decrypted = raw.mapNotNull { decryptMessage(chatId, it, key) }
        Result.success(decrypted)
    }

    /** Страница шифротекстов без расшифровки и без ключа: нужна только серверным позициям (lookup цели истории). */
    suspend fun listEncryptedMessages(
        chatId: String,
        fromMessageId: Long,
        offsetBefore: Int,
        offsetAfter: Int,
    ): Result<List<Shared.EncryptedMessage>> = grpc.listPrivateMessages(chatId, fromMessageId, offsetBefore, offsetAfter)

    suspend fun markMessagesRead(chatId: String, lastReadMessageId: Long): Result<Unit> =
        grpc.markPrivateMessagesAsRead(chatId, lastReadMessageId)

    /** Расшифровать одно входящее сообщение (например из realtime-стрима). */
    fun decryptIncoming(chatId: String, message: Shared.EncryptedMessage): DecryptedPrivateMessage? {
        val key = loadKey(chatId) ?: return null
        return decryptMessage(chatId, message, key)
    }

    private fun decryptMessage(
        chatId: String,
        message: Shared.EncryptedMessage,
        key: ByteArray
    ): DecryptedPrivateMessage? {
        if (message.isDeleted) return DecryptedPrivateMessage(message, plaintext = null)
        return try {
            val aad = if (message.associatedData.isEmpty) PrivateChatCrypto.privateChatAad(chatId) else message.associatedData.toByteArray()
            val plaintextBytes = PrivateChatCrypto.decrypt(
                ciphertext = message.ciphertext.toByteArray(),
                nonce = message.nonce.toByteArray(),
                key = key,
                aad = aad
            )
            DecryptedPrivateMessage(message, String(plaintextBytes, Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(tag, "Failed to decrypt private message ${message.id} in $chatId: ${e.javaClass.simpleName}")
            DecryptedPrivateMessage(message, plaintext = null)
        }
    }

    private fun rememberKey(chatId: String, key: ByteArray, persist: Boolean) {
        synchronized(keyLock) {
            val wasBlocked = keyBlocked.remove(chatId)
            val previous = keyCache[chatId]
            keyCache[chatId] = key
            if (wasBlocked || previous == null || !previous.contentEquals(key)) advanceKeyEpochLocked(chatId)
            if (persist) {
                keyPrefs.edit().putString(chatId, Base64.encodeToString(key, Base64.NO_WRAP)).apply()
            } else {
                keyPrefs.edit().remove(chatId).apply()
            }
        }
    }

    private fun loadKey(chatId: String): ByteArray? = synchronized(keyLock) { loadKeyLocked(chatId) }

    private fun loadKeyLocked(chatId: String): ByteArray? {
        if (chatId in keyBlocked) return null
        keyCache[chatId]?.let { return it }
        val encoded = keyPrefs.getString(chatId, null) ?: return null
        val key = Base64.decode(encoded, Base64.NO_WRAP)
        keyCache[chatId] = key
        advanceKeyEpochLocked(chatId)
        return key
    }

    private fun keyEpochLocked(chatId: String): MutableStateFlow<Long> =
        keyEpochs.getOrPut(chatId) { MutableStateFlow(0L) }

    private fun advanceKeyEpochLocked(chatId: String) {
        val epoch = keyEpochLocked(chatId)
        epoch.value += 1L
    }

    data class DecryptedPrivateMessage(
        val raw: Shared.EncryptedMessage,
        /** Расшифрованный текст или null, если расшифровка не удалась / сообщение удалено. */
        val plaintext: String?
    ) {
        val isDecrypted: Boolean get() = plaintext != null
    }

    data class EncryptedPrivateChatDraft(val ciphertext: ByteArray, val nonce: ByteArray)

    class InvalidPassphraseException(chatId: String) : Exception("Неверный passphrase для приватного чата $chatId")
    class KeyNotAvailableException(chatId: String) : Exception("Приватный чат $chatId заблокирован — введите passphrase")
}
