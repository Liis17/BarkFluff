package com.barkfluff.client.repository

import com.google.protobuf.CodedInputStream
import com.google.protobuf.WireFormat
import java.security.MessageDigest

/**
 * Extracts only the public active-session identity from libsignal 0.86.16's serialized record.
 * storage.proto pins RecordStructure.current_session to field 1 and
 * SessionStructure.alice_base_key to field 13. Archived sessions are never consulted.
 */
internal fun activeSessionBindingId(
    serializedRecord: ByteArray,
    peerUserId: Long,
    peerDeviceId: String,
): String? {
    val baseKey = activeSessionBaseKey(serializedRecord) ?: return null
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("barkfluff-secret-active-session-v1\u0000".toByteArray(Charsets.UTF_8))
    digest.update(peerUserId.toString().toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update(peerDeviceId.toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update(baseKey)
    return "signal-v1:" + digest.digest().joinToString("") { "%02x".format(it) }
}

/** Returns null for malformed or unsupported storage wire data. */
internal fun activeSessionBaseKey(serializedRecord: ByteArray): ByteArray? {
    return try {
        if (serializedRecord.isEmpty() || serializedRecord.size > MAX_SESSION_RECORD_BYTES) return null

        val recordInput = CodedInputStream.newInstance(serializedRecord)
        var currentSession: ByteArray? = null
        while (!recordInput.isAtEnd) {
            val tag = recordInput.readTag()
            if (tag == 0) break
            val field = WireFormat.getTagFieldNumber(tag)
            val wire = WireFormat.getTagWireType(tag)
            when (field) {
                RECORD_CURRENT_SESSION -> {
                    if (wire != WireFormat.WIRETYPE_LENGTH_DELIMITED || currentSession != null) return null
                    currentSession = recordInput.readByteArray()
                }
                RECORD_PREVIOUS_SESSION -> {
                    if (wire != WireFormat.WIRETYPE_LENGTH_DELIMITED) return null
                    recordInput.readByteArray()
                }
                else -> if (!skipUnknownField(recordInput, tag, wire)) return null
            }
        }
        if (!recordInput.isAtEnd) return null

        val sessionBytes = currentSession ?: return null
        if (sessionBytes.isEmpty() || sessionBytes.size > MAX_SESSION_RECORD_BYTES) return null
        val sessionInput = CodedInputStream.newInstance(sessionBytes)
        var baseKey: ByteArray? = null
        while (!sessionInput.isAtEnd) {
            val tag = sessionInput.readTag()
            if (tag == 0) break
            val field = WireFormat.getTagFieldNumber(tag)
            val wire = WireFormat.getTagWireType(tag)
            if (field == SESSION_ALICE_BASE_KEY) {
                if (wire != WireFormat.WIRETYPE_LENGTH_DELIMITED || baseKey != null) return null
                baseKey = sessionInput.readByteArray()
            } else if (!skipUnknownField(sessionInput, tag, wire)) {
                return null
            }
        }
        if (!sessionInput.isAtEnd) return null
        baseKey?.takeIf { it.size == CURVE_PUBLIC_KEY_BYTES || it.size == SERIALIZED_CURVE_PUBLIC_KEY_BYTES }
    } catch (_: Exception) {
        null
    }
}

private fun skipUnknownField(input: CodedInputStream, tag: Int, wire: Int): Boolean {
    if (wire == WireFormat.WIRETYPE_START_GROUP || wire == WireFormat.WIRETYPE_END_GROUP) return false
    return input.skipField(tag)
}

private const val RECORD_CURRENT_SESSION = 1
private const val RECORD_PREVIOUS_SESSION = 2
private const val SESSION_ALICE_BASE_KEY = 13
private const val CURVE_PUBLIC_KEY_BYTES = 32
private const val SERIALIZED_CURVE_PUBLIC_KEY_BYTES = 33
private const val MAX_SESSION_RECORD_BYTES = 16 * 1024 * 1024
