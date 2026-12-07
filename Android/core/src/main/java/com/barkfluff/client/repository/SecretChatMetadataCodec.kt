package com.barkfluff.client.repository

import com.barkfluff.client.repository.SecretChatRepository.SecretChat
import com.barkfluff.client.repository.SecretChatRepository.SecretChatRole
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * Кодек метаданных секретного чата в зашифрованном хранилище Signal.
 *
 * Версия 5 хранит группу инвайтов исходящего чата: ID группы, инвайт каждого устройства получателя
 * и envelope, который ещё не отправлен. Версии 2–4 читаются и переводятся в группу из одного
 * устройства; старый envelope без отправки становится pending-envelope этого устройства.
 * Работает без android.util, поэтому покрыт JVM-тестами.
 */
internal object SecretChatMetadataCodec {
    const val VERSION = 5
    private const val MIN_READABLE_VERSION = 2
    private const val MAX_FIELD_BYTES = 16 * 1024 * 1024
    private const val MAX_IDS = 1000

    fun encode(chat: SecretChat): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(VERSION)
            output.writeLong(chat.peerUserId)
            output.writeString(chat.peerDeviceId)
            output.writeString(chat.inviteId)
            output.writeString(chat.role.name)
            output.writeBoolean(chat.accepted)
            output.writeStrings(chat.inviteIds)
            output.writeStrings(chat.pendingAcceptInviteIds)
            output.writeString(chat.initialPlaintext)
            output.writeBoolean(chat.pendingSend)
            output.writeString(chat.initialEnvelopeHash.orEmpty())
            output.writeLong(chat.expiresAtSeconds)
            output.writeString(chat.sessionBindingId.orEmpty())
            output.writeString(chat.inviteGroupId)
            output.writeInt(chat.candidates.size)
            chat.candidates.toSortedMap().forEach { (deviceId, inviteId) ->
                output.writeString(deviceId)
                output.writeString(inviteId)
            }
            output.writeInt(chat.pendingEnvelopes.size)
            chat.pendingEnvelopes.toSortedMap().forEach { (deviceId, envelope) ->
                output.writeString(deviceId)
                output.writeByteArray(envelope)
            }
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    /** Возвращает null для пустых или нераспознанных записей. Ошибки формата пробрасываются. */
    fun decode(chatId: String, encoded: String): SecretChat? {
        if (encoded.contains('|')) return decodeV1(chatId, encoded)
        DataInputStream(ByteArrayInputStream(Base64.getDecoder().decode(encoded))).use { input ->
            val version = input.readInt()
            require(version in MIN_READABLE_VERSION..VERSION) { "Unknown secret-chat metadata version" }
            return if (version == VERSION) decodeV5(chatId, input) else decodeLegacy(chatId, version, input)
        }
    }

    private fun decodeV5(chatId: String, input: DataInputStream): SecretChat {
        val common = readCommon(chatId, input)
        val inviteGroupId = input.readString()
        val candidates = buildMap {
            repeat(input.readCount()) { put(input.readString(), input.readString()) }
        }
        val pendingEnvelopes = buildMap {
            repeat(input.readCount()) { put(input.readString(), input.readByteArrayRequired()) }
        }
        return common.copy(
            inviteGroupId = inviteGroupId,
            candidates = candidates,
            pendingEnvelopes = pendingEnvelopes,
        )
    }

    /**
     * Версии 2–4: одиночный инвайт на устройство [SecretChat.peerDeviceId]. Исходящий чат
     * (есть initialEnvelope) получает ту же группу из одного устройства.
     */
    private fun decodeLegacy(chatId: String, version: Int, input: DataInputStream): SecretChat {
        val peerUserId = input.readLong()
        val peerDeviceId = input.readString()
        val inviteId = input.readString()
        val role = SecretChatRole.valueOf(input.readString())
        val accepted = input.readBoolean()
        val inviteIds = input.readStrings()
        val pendingAcceptInviteIds = input.readStrings()
        val initialPlaintext = input.readString()
        val initialEnvelope = input.readByteArray()
        val pendingSend = input.readBoolean()
        val initialEnvelopeHash = input.readString().ifBlank { null }
        val expiresAtSeconds = if (version >= 3) input.readLong() else 0L
        val sessionBindingId = if (version >= 4) input.readString().ifBlank { null } else null
        val outgoing = initialEnvelope != null
        val pendingEnvelopes = if (initialEnvelope != null && pendingSend && peerDeviceId.isNotBlank()) {
            mapOf(peerDeviceId to initialEnvelope)
        } else {
            emptyMap()
        }
        val candidates = if (outgoing && !accepted && !pendingSend && inviteId.isNotBlank() && peerDeviceId.isNotBlank()) {
            mapOf(peerDeviceId to inviteId)
        } else {
            emptyMap()
        }
        return SecretChat(
            id = chatId,
            peerUserId = peerUserId,
            peerDeviceId = peerDeviceId,
            inviteId = inviteId,
            role = role,
            accepted = accepted,
            inviteIds = inviteIds,
            pendingAcceptInviteIds = pendingAcceptInviteIds,
            initialPlaintext = initialPlaintext,
            pendingSend = pendingSend,
            initialEnvelopeHash = initialEnvelopeHash ?: initialEnvelope?.let { secretChatSha256(it) },
            expiresAtSeconds = expiresAtSeconds,
            sessionBindingId = sessionBindingId,
            candidates = candidates,
            pendingEnvelopes = pendingEnvelopes,
        )
    }

    private fun readCommon(chatId: String, input: DataInputStream): SecretChat {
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
            pendingSend = input.readBoolean(),
            initialEnvelopeHash = input.readString().ifBlank { null },
            expiresAtSeconds = input.readLong(),
            sessionBindingId = input.readString().ifBlank { null },
        )
    }

    /** Формат до версии 2: поля через разделитель, без инвайт-групп. */
    private fun decodeV1(chatId: String, encoded: String): SecretChat? {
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

    private fun DataOutputStream.writeStrings(values: Set<String>) {
        writeInt(values.size)
        values.sorted().forEach { writeString(it) }
    }

    private fun DataInputStream.readStrings(): Set<String> {
        val size = readCount()
        return buildSet { repeat(size) { add(readString()) } }
    }

    private fun DataInputStream.readCount(): Int {
        val size = readInt()
        require(size in 0..MAX_IDS) { "Invalid secret-chat metadata item count" }
        return size
    }

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readString(): String {
        val size = readInt()
        require(size in 0..MAX_FIELD_BYTES) { "Invalid secret-chat metadata field size" }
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
        require(size in 0..MAX_FIELD_BYTES) { "Invalid secret-chat envelope size" }
        return ByteArray(size).also(::readFully)
    }

    private fun DataInputStream.readByteArrayRequired(): ByteArray =
        requireNotNull(readByteArray()) { "Secret-chat envelope is missing" }
}

internal fun secretChatSha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes)
    .joinToString("") { "%02x".format(it) }

internal fun secretChatSha256(value: String): String = secretChatSha256(value.toByteArray(StandardCharsets.UTF_8))
