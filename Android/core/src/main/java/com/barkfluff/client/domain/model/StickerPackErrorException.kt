package com.barkfluff.client.domain.model

/** Ошибка операции с набором стикеров; [errorCode] — значение x-error-code trailer от ноды. */
class StickerPackErrorException(val errorCode: String?, cause: Throwable) : Exception(cause) {
    companion object {
        const val ERROR_PACK_NOT_FOUND = "498358C2-D22B-4A96-B4E8-0EEC4ECBD1D7"
        const val ERROR_LIMIT_EXCEEDED = "4722AB66-DECD-430A-BCF5-B2D3787E687E"
    }

    val isNotFound: Boolean get() = errorCode.equals(ERROR_PACK_NOT_FOUND, ignoreCase = true)
    val isLimitExceeded: Boolean get() = errorCode.equals(ERROR_LIMIT_EXCEEDED, ignoreCase = true)
}
