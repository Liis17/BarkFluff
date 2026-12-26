package com.barkfluff.client.send

import com.barkfluff.client.cache.OutgoingFailureCategory
import com.barkfluff.client.grpc.AccountRestrictionErrorCodes
import com.barkfluff.client.grpc.MessageErrorCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GrpcOutgoingFailureTest {
    @Test
    fun userUnavailableIsPermanentAccessFailure() {
        assertEquals(
            OutgoingFailureCategory.ACCESS,
            permanentOutgoingFailureCategory(AccountRestrictionErrorCodes.USER_UNAVAILABLE)
        )
    }

    @Test
    fun deletedOriginalAndInvalidQuoteArePermanent() {
        for (code in listOf(MessageErrorCodes.MESSAGE_NOT_FOUND, MessageErrorCodes.REPLY_QUOTE_NOT_VALID)) {
            assertEquals(OutgoingFailureCategory.VALIDATION, permanentOutgoingFailureCategory(code))
            assertEquals(OutgoingFailureCategory.VALIDATION, permanentOutgoingFailureCategory(code.lowercase()))
        }
    }

    @Test
    fun unrelatedRpcErrorsRemainRetryable() {
        assertNull(permanentOutgoingFailureCategory("other-error"))
        assertNull(permanentOutgoingFailureCategory(null))
    }
}
