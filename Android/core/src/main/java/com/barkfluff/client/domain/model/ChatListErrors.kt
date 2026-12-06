package com.barkfluff.client.domain.model

import io.grpc.Status

/** Нода не знает RPC состояния чата в списке (архив, закрепление, отметка «непрочитанный»). */
class ChatListActionUnsupportedException : IllegalStateException("Действие со списком чатов не поддерживается нодой")

/** Сервер отказал в закреплении: достигнут лимит закреплённых чатов. */
class PinnedChatLimitException : IllegalStateException("Закреплено максимум чатов")

/** Переводит gRPC-ошибку операции над состоянием чата в понятное доменное исключение. */
internal fun Throwable.toChatListFailure(pinOperation: Boolean): Throwable {
    val code = Status.fromThrowable(this).code
    return when {
        code == Status.Code.UNIMPLEMENTED -> ChatListActionUnsupportedException()
        pinOperation && (code == Status.Code.FAILED_PRECONDITION || code == Status.Code.RESOURCE_EXHAUSTED) ->
            PinnedChatLimitException()
        else -> this
    }
}
