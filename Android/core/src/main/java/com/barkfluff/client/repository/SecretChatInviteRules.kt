package com.barkfluff.client.repository

import com.barkfluff.client.grpc.grpcStatusCode
import com.barkfluff.client.grpc.isPrivacyRestricted
import io.grpc.Status

/** Правила входящих и исходящих инвайтов секретного чата без доступа к хранилищу. */
internal object SecretChatInviteRules {
    /** Срок инвайта на сервере; используется, если сервер не передал дату истечения. */
    const val INVITE_TTL_SECONDS = 24 * 60 * 60L

    /** Отказы сервера, которые повторятся при каждой отправке: инвайт не появится у собеседника. */
    private val TERMINAL_SEND_CODES = setOf(
        Status.Code.INVALID_ARGUMENT,
        Status.Code.FAILED_PRECONDITION,
        Status.Code.NOT_FOUND,
        Status.Code.UNIMPLEMENTED,
    )

    /** Срок локального входящего приглашения: серверный, либо 24 часа от получения. */
    fun incomingExpiresAt(serverExpiresAtSeconds: Long, nowSeconds: Long): Long =
        serverExpiresAtSeconds.takeIf { it > 0 } ?: (nowSeconds + INVITE_TTL_SECONDS)

    /**
     * Локальное входящее приглашение больше не нужно, если истёк срок или оно закрыто на сервере.
     * Закрытым считается только приглашение из [knownBeforeListing], то есть уже известное до запроса
     * ожидающих: приглашение, пришедшее во время запроса, сверка не трогает. [serverPendingIds] = null —
     * список не получен, тогда проверяется только срок.
     */
    fun incomingInviteIsStale(
        inviteId: String,
        expiresAtSeconds: Long,
        serverPendingIds: Set<String>?,
        knownBeforeListing: Set<String>,
        nowSeconds: Long,
    ): Boolean {
        val expired = expiresAtSeconds > 0 && expiresAtSeconds <= nowSeconds
        val closedOnServer = serverPendingIds != null && inviteId in knownBeforeListing && inviteId !in serverPendingIds
        return expired || closedOnServer
    }

    /**
     * Ошибка отправки группы инвайтов, которую нельзя повторить: собеседник запретил приватностью или
     * запрос отвергнут по содержанию. Сетевые сбои, отмены и внутренние ошибки повторяются.
     */
    fun isTerminalSendRefusal(privacyRestricted: Boolean, statusCode: Status.Code?): Boolean =
        privacyRestricted || statusCode in TERMINAL_SEND_CODES
}

/** Сервер окончательно отказал в группе инвайтов секретного чата: повтор того же запроса бесполезен, чат не создан. */
fun Throwable.isTerminalSecretInviteRefusal(): Boolean =
    SecretChatInviteRules.isTerminalSendRefusal(isPrivacyRestricted(), grpcStatusCode())
