package com.barkfluff.client.domain.auth

import com.barkfluff.client.domain.model.AuthenticationFactor
import com.barkfluff.client.domain.model.AuthenticationLoginMode
import com.barkfluff.client.domain.model.SecuritySettings
import com.barkfluff.client.domain.model.SecuritySettingsUpdate

/** Pure settings mapper: Android never exposes or changes the desktop FastAuth preference. */
object AuthenticationSecurityPolicy {
    fun update(
        settings: SecuritySettings,
        loginMode: AuthenticationLoginMode = settings.loginMode,
        preferredFactor: AuthenticationFactor = settings.preferredFactor,
        telegramEnabled: Boolean = settings.telegramEnabled,
        telegramOtpEnabled: Boolean = settings.telegramOtpEnabled,
    ): SecuritySettingsUpdate = SecuritySettingsUpdate(
        loginMode = loginMode,
        preferredFactor = preferredFactor,
        telegramEnabled = telegramEnabled,
        telegramOtpEnabled = telegramOtpEnabled,
        fastAuthTelegramEnabled = settings.fastAuthTelegramEnabled,
    )

    /**
     * The second factor Identity accepts for "password and second factor": the preferred factor while it
     * stays enabled, otherwise the first enabled one. Null means no factor is enabled yet.
     */
    fun secondFactor(
        settings: SecuritySettings,
        telegramOtpEnabled: Boolean = settings.telegramOtpEnabled,
    ): AuthenticationFactor? {
        val available = buildList {
            if (settings.authenticatorEnabled) add(AuthenticationFactor.AUTHENTICATOR)
            if (settings.emailEnabled && settings.verifiedEmail.isNotBlank()) add(AuthenticationFactor.EMAIL)
            if (settings.telegramLinked && settings.telegramEnabled && telegramOtpEnabled) add(AuthenticationFactor.TELEGRAM)
        }
        return settings.preferredFactor.takeIf { it in available } ?: available.firstOrNull()
    }

    /**
     * Toggles Telegram codes. The preferred factor follows the remaining enabled factors, and turning off
     * the last one falls back to password sign-in, since Identity rejects a second-factor mode without one.
     */
    fun telegramOtp(settings: SecuritySettings, enabled: Boolean): SecuritySettingsUpdate {
        val factor = secondFactor(settings, telegramOtpEnabled = enabled)
        val loginMode = if (settings.loginMode == AuthenticationLoginMode.PASSWORD_SECOND_FACTOR && factor == null) {
            AuthenticationLoginMode.PASSWORD
        } else {
            settings.loginMode
        }
        return update(
            settings,
            loginMode = loginMode,
            preferredFactor = factor ?: settings.preferredFactor,
            telegramOtpEnabled = enabled,
        )
    }
}
