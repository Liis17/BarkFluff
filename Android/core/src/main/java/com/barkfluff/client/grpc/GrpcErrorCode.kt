package com.barkfluff.client.grpc

import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException

object AccountRestrictionErrorCodes {
    const val ACCOUNT_BLOCKED = "F34D8C22-C075-4E9C-92AD-C893F192D8FA"
    const val ACCOUNT_PENDING_DELETION = "8E6F0F30-98AF-4F96-A63B-20D52AEEFB6A"
    const val USER_UNAVAILABLE = "6BC0E7A1-5117-4910-9717-1784E6921F6F"
}

object MessageErrorCodes {
    const val MESSAGE_NOT_FOUND = "C0EEF1D9-BE99-4645-9EBD-95FF36A2BF45"
    /** ReplyQuoteNotValidException: цитата пустая, слишком длинная или без ответа. */
    const val REPLY_QUOTE_NOT_VALID = "5B7E1C94-3A2D-4F68-8C01-D9E4A6F27B35"
}

object SecretChatErrorCodes {
    /** SecretInviteNotFoundException: инвайт закрыт на другом устройстве или истёк. */
    const val INVITE_NOT_FOUND = "B12F7A45-3D8E-4B27-AE33-1C5E0F4F2A8E"
}

object UserErrorCodes {
    /** UserPrivacyRestrictedException: собеседник запретил действие настройками приватности. */
    const val PRIVACY_RESTRICTED = "1EEF29E4-CEF2-4106-8A68-F1E684617A56"
}

fun Throwable.isPrivacyRestricted(): Boolean = grpcErrorCode() == UserErrorCodes.PRIVACY_RESTRICTED

object ChatListErrorCodes {
    /** ChatPinLimitExceededException: лимит закреплённых чатов. */
    const val PIN_LIMIT_EXCEEDED = "3C6ED80C-CB4A-4C00-98E6-F787DB08A8E7"
}

fun Throwable.grpcErrorCode(): String? {
    val key = Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER)
    return generateSequence(this) { it.cause }.firstNotNullOfOrNull { error ->
        when (error) {
            is StatusException -> error.trailers?.get(key)
            is StatusRuntimeException -> error.trailers?.get(key)
            else -> null
        }
    }
}

/** Код статуса gRPC из цепочки причин; null, если исключение не несёт статус gRPC. */
fun Throwable.grpcStatusCode(): Status.Code? =
    generateSequence(this) { it.cause }.firstNotNullOfOrNull { error ->
        when (error) {
            is StatusException -> error.status.code
            is StatusRuntimeException -> error.status.code
            else -> null
        }
    }
