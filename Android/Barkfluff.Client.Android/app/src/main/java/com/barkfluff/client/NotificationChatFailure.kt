package com.barkfluff.client

import com.barkfluff.client.grpc.AccountRestrictionErrorCodes
import com.barkfluff.client.grpc.MessageErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode
import com.barkfluff.client.grpc.grpcStatusCode
import io.grpc.Status

internal fun Throwable.isMissingOpeningMessage(): Boolean =
    grpcErrorCode().equals(MessageErrorCodes.MESSAGE_NOT_FOUND, ignoreCase = true)

internal fun Throwable.isPermanentNotificationChatFailure(): Boolean {
    if (isMissingOpeningMessage()) return false
    return this is NoSuchElementException || grpcErrorCode()?.uppercase() in setOf(
        "604DD334-0484-4C6B-8113-354B9D2FDF2A", // NoAccessToChat
        "7506386A-8940-4F3B-87B8-315DD0A7AB08", // ChatNotFound
        "D0AC27C0-3381-401D-8EF4-E35610C372AB", // ChatTypeMismatch
        AccountRestrictionErrorCodes.USER_UNAVAILABLE,
        AccountRestrictionErrorCodes.ACCOUNT_BLOCKED,
        AccountRestrictionErrorCodes.ACCOUNT_PENDING_DELETION,
    ) || grpcStatusCode() in setOf(
        Status.Code.NOT_FOUND, Status.Code.PERMISSION_DENIED, Status.Code.INVALID_ARGUMENT,
        Status.Code.UNAUTHENTICATED,
    )
}
