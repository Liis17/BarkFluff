package com.barkfluff.client.repository

import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ActiveSessionBindingTest {

    @Test
    fun usesOnlyTheCurrentSessionBaseKeyAndIsStableForRepeatedPrekey() {
        val sessionA = session(bytes(1))
        val sessionB = session(bytes(2))
        val recordWithAActive = record(sessionA, sessionB)
        val recordWithBActive = record(sessionB, sessionA)

        assertArrayEquals(bytes(1), activeSessionBaseKey(recordWithAActive))
        assertEquals(
            activeSessionBindingId(recordWithAActive, 42, "peer-device"),
            activeSessionBindingId(recordWithAActive, 42, "peer-device"),
        )
        assertNotEquals(
            activeSessionBindingId(recordWithAActive, 42, "peer-device"),
            activeSessionBindingId(recordWithBActive, 42, "peer-device"),
        )
    }

    @Test
    fun unknownFieldsAreSkippedButAmbiguousOrMalformedActiveFieldsFailClosed() {
        val validSession = session(bytes(3))
        val sessionWithDuplicateBaseKey = message {
            bytesField(13, bytes(3))
            bytesField(13, bytes(4))
        }
        val sessionWithWrongBaseWireType = message { uint32Field(13, 1) }
        val recordWithDuplicateCurrentSession = message {
            bytesField(1, validSession)
            bytesField(1, validSession)
        }
        val truncatedRecord = byteArrayOf(0x0a, 0x7f)

        assertArrayEquals(bytes(3), activeSessionBaseKey(record(validSession)))
        assertNull(activeSessionBaseKey(record(sessionWithDuplicateBaseKey)))
        assertNull(activeSessionBaseKey(record(sessionWithWrongBaseWireType)))
        assertNull(activeSessionBaseKey(recordWithDuplicateCurrentSession))
        assertNull(activeSessionBaseKey(truncatedRecord))
    }

    private fun session(baseKey: ByteArray) = message {
        uint32Field(1, 3) // session_version
        bytesField(13, baseKey) // alice_base_key
        bytesField(97, byteArrayOf(8, 1)) // unknown future field
    }

    private fun record(current: ByteArray, vararg previous: ByteArray) = message {
        bytesField(1, current) // current_session
        previous.forEach { bytesField(2, it) }
        uint32Field(90, 1) // unknown future field
    }

    private fun message(write: MessageWriter.() -> Unit): ByteArray {
        val output = ByteArrayOutputStream()
        val writer = MessageWriter(CodedOutputStream.newInstance(output))
        writer.write()
        writer.output.flush()
        return output.toByteArray()
    }

    private fun bytes(value: Int) = ByteArray(32) { value.toByte() }

    private class MessageWriter(val output: CodedOutputStream) {
        fun bytesField(field: Int, bytes: ByteArray) = output.writeByteArray(field, bytes)
        fun uint32Field(field: Int, value: Int) = output.writeUInt32(field, value)
    }
}
