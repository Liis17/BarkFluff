package com.barkfluff.client.data

import java.util.UUID

/** CacheScope uses the same server/user pair. Device rotation also invalidates pending work. */
data class NotificationOwner(val scopeId: String, val userId: Long, val deviceId: String) {
    internal val registrationKey get() = "$scopeId|$deviceId"

    companion object {
        fun from(params: GlobalParam): NotificationOwner? {
            val server = params.socketBeacon.ifBlank { params.socketMessages }
            val user = params.userId
            if (server.isBlank() || user <= 0) return null
            return NotificationOwner("$server|$user", user, params.deviceId)
        }
    }
}

enum class PushTrust { ACCEPT, VERIFY, REJECT }

data class PushRegistration(
    val owner: NotificationOwner,
    val id: String,
    val verifyLegacy: Boolean,
) {
    fun trust(data: Map<String, String>): PushTrust {
        val recipient = data["recipient_user_id"]
        if (recipient != null && recipient.toLongOrNull() != owner.userId) return PushTrust.REJECT
        val registration = data["registration_id"]
        if (registration != null && registration != id) return PushTrust.REJECT
        if (registration != null || !verifyLegacy) return PushTrust.ACCEPT
        // Only regular messages have a server-side verification path for unsigned deliveries.
        return when (data["type"]) {
            "incoming_call", "dismiss_call", "private_chat_invite", "new_private_message", "new_secret_message" ->
                PushTrust.REJECT
            else -> PushTrust.VERIFY
        }
    }

    fun isCurrent(params: GlobalParam): Boolean =
        isCurrent(NotificationOwner.from(params), params.sharedPreferences.getString(ID, null))

    internal fun isCurrent(currentOwner: NotificationOwner?, registrationId: String?): Boolean =
        currentOwner == owner && registrationId == id

    companion object {
        private const val ID = "push_registration"
        private const val OWNER = "push_registration_owner"
        private const val REVOKED_DEVICE = "push_revoked_device"
        internal const val VERIFY_LEGACY = "push_verify_legacy"

        internal fun bind(
            owner: NotificationOwner, previousKey: String?, savedId: String?, verifyLegacy: Boolean,
        ): PushRegistration {
            val changed = previousKey != null && previousKey != owner.registrationKey
            val id = savedId?.takeIf { previousKey == owner.registrationKey && it.isNotBlank() }
                ?: UUID.randomUUID().toString()
            return PushRegistration(owner, id, verifyLegacy || changed)
        }

        /** Only an explicit signed-in startup may resume registration after a rejected session. */
        @Synchronized
        fun current(params: GlobalParam, signingIn: Boolean = false): PushRegistration? {
            val owner = NotificationOwner.from(params) ?: return null
            val prefs = params.sharedPreferences
            val revoked = prefs.getString(REVOKED_DEVICE, null)
            if (revoked != null && (!signingIn || revoked == owner.deviceId)) return null
            if (params.refreshToken.isNullOrBlank()) return null
            val saved = prefs.getString(ID, null)
            val registration = bind(owner, prefs.getString(OWNER, null), saved, prefs.getBoolean(VERIFY_LEGACY, false))
            if (registration.id == saved) return registration
            val stored = prefs.edit().putString(ID, registration.id).putString(OWNER, owner.registrationKey)
                .putBoolean(VERIFY_LEGACY, registration.verifyLegacy).remove(REVOKED_DEVICE).commit()
            return registration.takeIf { stored }
        }

        @Synchronized
        fun revoke(params: GlobalParam) {
            params.sharedPreferences.edit().remove(ID).remove(OWNER)
                .putString(REVOKED_DEVICE, params.deviceId).putBoolean(VERIFY_LEGACY, true).commit()
        }
    }
}
