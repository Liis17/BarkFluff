package com.barkfluff.client.repository

/** Правила входящих и исходящих инвайтов секретного чата без доступа к хранилищу. */
internal object SecretChatInviteRules {
    /** Срок инвайта на сервере; используется, если сервер не передал дату истечения. */
    const val INVITE_TTL_SECONDS = 24 * 60 * 60L

    /** Срок локального входящего приглашения: серверный, либо 24 часа от получения. */
    fun incomingExpiresAt(serverExpiresAtSeconds: Long, nowSeconds: Long): Long =
        serverExpiresAtSeconds.takeIf { it > 0 } ?: (nowSeconds + INVITE_TTL_SECONDS)

    /**
     * Локальное входящее приглашение больше не нужно, если истёк срок или сервер не отдаёт его
     * среди ожидающих ответа на этом устройстве. [serverPendingIds] = null — список не получен,
     * тогда проверяется только срок.
     */
    fun incomingInviteIsStale(
        inviteId: String,
        expiresAtSeconds: Long,
        serverPendingIds: Set<String>?,
        nowSeconds: Long,
    ): Boolean {
        val expired = expiresAtSeconds > 0 && expiresAtSeconds <= nowSeconds
        val closedOnServer = serverPendingIds != null && inviteId !in serverPendingIds
        return expired || closedOnServer
    }
}
