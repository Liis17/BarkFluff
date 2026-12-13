package com.barkfluff.client.domain.model

import com.barkfluff.client.grpc.ChatListErrorCodes
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatListErrorsTest {

    @Test
    fun `pin limit is recognized by its error code even under a generic precondition status`() {
        val error = statusError(Status.FAILED_PRECONDITION, ChatListErrorCodes.PIN_LIMIT_EXCEEDED)

        assertTrue(error.toChatListFailure(pinOperation = true) is PinnedChatLimitException)
    }

    @Test
    fun `another domain error under the same status keeps its identity instead of reading as pin limit`() {
        val error = statusError(Status.FAILED_PRECONDITION, NO_ACCESS_TO_CHAT_CODE)

        assertSame(error, error.toChatListFailure(pinOperation = true))
    }

    @Test
    fun `precondition without an error code is a generic failure`() {
        val error = Status.FAILED_PRECONDITION.asRuntimeException()

        assertSame(error, error.toChatListFailure(pinOperation = true))
    }

    @Test
    fun `pin limit code does not turn unpin or archive failures into the pin limit`() {
        val error = statusError(Status.FAILED_PRECONDITION, ChatListErrorCodes.PIN_LIMIT_EXCEEDED)

        assertSame(error, error.toChatListFailure(pinOperation = false))
    }

    @Test
    fun `unimplemented node is reported as unsupported chat list state`() {
        val error = Status.UNIMPLEMENTED.asRuntimeException()

        assertTrue(error.toChatListFailure(pinOperation = false) is ChatListActionUnsupportedException)
    }

    private fun statusError(status: Status, errorCode: String): StatusRuntimeException {
        val trailers = Metadata().apply {
            put(Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER), errorCode)
        }
        return StatusRuntimeException(status, trailers)
    }

    private companion object {
        const val NO_ACCESS_TO_CHAT_CODE = "604DD334-0484-4C6B-8113-354B9D2FDF2A"
    }
}
