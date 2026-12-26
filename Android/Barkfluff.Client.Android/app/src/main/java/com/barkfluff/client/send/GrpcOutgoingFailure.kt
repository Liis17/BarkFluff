package com.barkfluff.client.send

import com.barkfluff.client.cache.OutgoingFailureCategory
import com.barkfluff.client.grpc.AccountRestrictionErrorCodes
import com.barkfluff.client.grpc.MessageErrorCodes

internal fun permanentOutgoingFailureCategory(errorCode: String?): OutgoingFailureCategory? =
    when (errorCode?.uppercase()) {
        AccountRestrictionErrorCodes.USER_UNAVAILABLE -> OutgoingFailureCategory.ACCESS
        // Оригинал ответа удалён или цитата не принята: повтор той же отправки не пройдёт.
        MessageErrorCodes.MESSAGE_NOT_FOUND,
        MessageErrorCodes.REPLY_QUOTE_NOT_VALID -> OutgoingFailureCategory.VALIDATION
        else -> null
    }
