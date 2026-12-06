package com.barkfluff.client.domain.model

import com.barkfluff.client.grpc.ChatListErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode
import io.grpc.Status

/** Нода не знает RPC состояния чата в списке (архив, закрепление, отметка «непрочитанный»). */
class ChatListActionUnsupportedException : IllegalStateException("Действие со списком чатов не поддерживается нодой")

/** Сервер отказал в закреплении: достигнут лимит закреплённых чатов. */
class PinnedChatLimitException : IllegalStateException("Закреплено максимум чатов")

/**
 * Переводит gRPC-ошибку операции над состоянием чата в понятное доменное исключение. Лимит закрепления
 * узнаётся по x-error-code: доменные ошибки ноды приходят под одним статусом FAILED_PRECONDITION.
 */
internal fun Throwable.toChatListFailure(pinOperation: Boolean): Throwable = when {
    Status.fromThrowable(this).code == Status.Code.UNIMPLEMENTED -> ChatListActionUnsupportedException()
    pinOperation && grpcErrorCode() == ChatListErrorCodes.PIN_LIMIT_EXCEEDED -> PinnedChatLimitException()
    else -> this
}
