package com.barkfluff.client

import com.barkfluff.client.domain.model.PinErrorException
import io.grpc.Status
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageActionNetworkFailureTest {
    @Test
    fun onlyNoneBlocksAnActionBeforeAnRpc() {
        assertTrue(messageActionRequiresNetwork(NetworkAvailability.NONE))
        assertFalse(messageActionRequiresNetwork(NetworkAvailability.LOCAL))
        assertFalse(messageActionRequiresNetwork(NetworkAvailability.INTERNET))
    }

    @Test
    fun transientGrpcFailuresNeedNetworkEvenIfAvailabilityIsNotNone() {
        assertTrue(
            messageActionRequiresNetwork(
                NetworkAvailability.LOCAL,
                Status.UNAVAILABLE.asRuntimeException(),
            )
        )
        assertTrue(
            messageActionRequiresNetwork(
                NetworkAvailability.INTERNET,
                Status.DEADLINE_EXCEEDED.asException(),
            )
        )
    }

    @Test
    fun explicitServerErrorsAreNotReportedAsNetworkFailures() {
        assertFalse(
            messageActionRequiresNetwork(
                NetworkAvailability.NONE,
                Status.UNAUTHENTICATED.asException(),
            )
        )
        assertFalse(
            messageActionRequiresNetwork(
                NetworkAvailability.NONE,
                IllegalStateException("invalid message", Status.INVALID_ARGUMENT.asRuntimeException()),
            )
        )
    }

    @Test
    fun pinLimitIsNotRewrittenAsANetworkFailure() {
        val failure = PinErrorException(
            PinErrorException.ERROR_TOO_MANY_PINNED,
            Status.UNAVAILABLE.asException(),
        )

        assertFalse(messageActionRequiresNetwork(NetworkAvailability.NONE, failure))
    }

    @Test
    fun anUnclassifiedFailureUsesTheObservedAvailabilityAfterTheRpc() {
        val failure = IllegalStateException("transport failed")

        assertTrue(messageActionRequiresNetwork(NetworkAvailability.NONE, failure))
        assertFalse(messageActionRequiresNetwork(NetworkAvailability.LOCAL, failure))
        assertTrue(
            messageActionRequiresNetwork(
                NetworkAvailability.NONE,
                Status.INTERNAL.asException(),
            )
        )
    }
}
