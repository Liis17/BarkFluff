package com.barkfluff.client.security

enum class AppLockTimeout(val storageKey: String, val durationMillis: Long?) {
    IMMEDIATELY("immediately", 0L),
    THIRTY_SECONDS("30_seconds", 30_000L),
    ONE_MINUTE("1_minute", 60_000L),
    FIVE_MINUTES("5_minutes", 300_000L),
    UNTIL_REBOOT("until_reboot", null);

    companion object {
        fun fromStorageKey(value: String?): AppLockTimeout =
            entries.firstOrNull { it.storageKey == value } ?: ONE_MINUTE
    }
}

data class AppLockSettings(
    val enabled: Boolean = false,
    val timeout: AppLockTimeout = AppLockTimeout.ONE_MINUTE,
    val hideMessageText: Boolean = false,
)

data class AppLockBinding(
    val scopeHash: String,
    val deviceHash: String,
    val sessionHash: String,
    val bootCount: Int?,
)

data class AppLockGrant(
    val scopeHash: String,
    val deviceHash: String,
    val sessionHash: String,
    val bootCount: Int,
)

data class AppLockPolicyState(
    val settings: AppLockSettings,
    val hasSession: Boolean,
    val processStartedCold: Boolean,
    val unlockedInProcess: Boolean,
    val backgroundSinceElapsedMillis: Long?,
    val nowElapsedMillis: Long,
    val currentBinding: AppLockBinding?,
    val persistedGrant: AppLockGrant?,
)

object AppLockPolicy {
    fun isLocked(state: AppLockPolicyState): Boolean {
        if (!state.settings.enabled || !state.hasSession) return false

        if (state.processStartedCold) {
            return state.settings.timeout != AppLockTimeout.UNTIL_REBOOT ||
                !grantMatches(state.currentBinding, state.persistedGrant)
        }

        if (!state.unlockedInProcess) return true
        if (state.settings.timeout == AppLockTimeout.UNTIL_REBOOT) return false

        val backgroundAt = state.backgroundSinceElapsedMillis ?: return false
        val timeout = state.settings.timeout.durationMillis ?: return false
        return state.nowElapsedMillis >= backgroundAt && state.nowElapsedMillis - backgroundAt >= timeout
    }

    fun grantMatches(binding: AppLockBinding?, grant: AppLockGrant?): Boolean {
        if (binding == null || grant == null) return false
        val bootCount = binding.bootCount ?: return false
        return binding.scopeHash.isNotBlank() &&
            binding.deviceHash.isNotBlank() &&
            binding.sessionHash.isNotBlank() &&
            grant.scopeHash == binding.scopeHash &&
            grant.deviceHash == binding.deviceHash &&
            grant.sessionHash == binding.sessionHash &&
            grant.bootCount == bootCount
    }

    fun requiresFreshAuthentication(current: AppLockSettings, requested: AppLockSettings): Boolean {
        if (current.enabled != requested.enabled) return true
        if (current.enabled && current.hideMessageText && !requested.hideMessageText) return true
        if (!requested.enabled || current.timeout == requested.timeout) return false
        return timeoutRelaxation(requested.timeout) > timeoutRelaxation(current.timeout)
    }

    private fun timeoutRelaxation(timeout: AppLockTimeout): Long = when (timeout) {
        AppLockTimeout.UNTIL_REBOOT -> Long.MAX_VALUE
        else -> timeout.durationMillis ?: Long.MAX_VALUE
    }
}

object AppLockNotificationPolicy {
    fun shouldHideMessageText(locked: Boolean, settings: AppLockSettings): Boolean =
        locked && settings.enabled && settings.hideMessageText
}
