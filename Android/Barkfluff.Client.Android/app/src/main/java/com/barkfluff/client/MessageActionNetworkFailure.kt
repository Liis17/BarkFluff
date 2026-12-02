package com.barkfluff.client

import com.barkfluff.client.domain.model.PinErrorException
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException

internal fun messageActionRequiresNetwork(
    availability: NetworkAvailability,
    error: Throwable? = null,
): Boolean {
    if (error == null) return availability == NetworkAvailability.NONE

    val causes = generateSequence(error) { it.cause }
    if (causes.any { it is PinErrorException && it.isTooManyPinned }) return false

    val hasGrpcStatus = generateSequence(error) { it.cause }
        .any { it is StatusException || it is StatusRuntimeException }
    if (hasGrpcStatus) {
        when (Status.fromThrowable(error).code) {
            Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED -> return true
            Status.Code.UNAUTHENTICATED,
            Status.Code.PERMISSION_DENIED,
            Status.Code.INVALID_ARGUMENT,
            Status.Code.FAILED_PRECONDITION,
            Status.Code.NOT_FOUND,
            Status.Code.ALREADY_EXISTS,
            Status.Code.OUT_OF_RANGE,
            Status.Code.RESOURCE_EXHAUSTED -> return false
            else -> Unit
        }
    }

    return availability == NetworkAvailability.NONE
}
