package com.barkfluff.client.domain.auth

import com.barkfluff.client.domain.model.AuthenticationCapabilities
import com.barkfluff.client.domain.model.AuthenticationFactor
import com.barkfluff.client.domain.model.AuthenticationLoginMode
import com.barkfluff.client.domain.model.SecuritySettings
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthenticationUiPolicyTest {
    @Test
    fun `telegram capability gates Telegram registration and login choices`() {
        val emailOnly = AuthenticationCapabilities(emailAvailable = true, telegramAvailable = false, telegramBotUsername = "")

        assertEquals(listOf(AuthenticationFactor.EMAIL), AuthenticationUiPolicy.registrationConfirmationMethods(emailOnly))
        assertEquals(
            listOf(AuthenticationLoginMode.PASSWORD, AuthenticationLoginMode.PASSWORD_SECOND_FACTOR),
            AuthenticationUiPolicy.signInModes(emailOnly),
        )
    }

    @Test
    fun `telegram registration permits telegram only and password plus factor`() {
        assertEquals(
            listOf(AuthenticationLoginMode.TELEGRAM_LOGIN, AuthenticationLoginMode.PASSWORD_SECOND_FACTOR),
            AuthenticationUiPolicy.registrationLoginModes(AuthenticationFactor.TELEGRAM),
        )
    }

    @Test
    fun `security update always preserves desktop FastAuth`() {
        val settings = SecuritySettings(
            loginMode = AuthenticationLoginMode.PASSWORD,
            preferredFactor = AuthenticationFactor.EMAIL,
            authenticatorEnabled = false,
            emailEnabled = true,
            telegramLinked = true,
            telegramEnabled = true,
            telegramOtpEnabled = false,
            fastAuthTelegramEnabled = true,
            telegramUsername = "barkfluff",
            verifiedEmail = "user@example.com",
            remainingRecoveryCodes = 8,
        )

        val update = AuthenticationSecurityPolicy.update(settings, telegramOtpEnabled = true)

        assertEquals(true, update.fastAuthTelegramEnabled)
        assertEquals(true, update.telegramOtpEnabled)
    }

    @Test
    fun `second factor mode is unavailable until a factor is enabled`() {
        assertEquals(null, AuthenticationSecurityPolicy.secondFactor(settings(preferredFactor = AuthenticationFactor.NONE)))
        assertEquals(
            AuthenticationFactor.AUTHENTICATOR,
            AuthenticationSecurityPolicy.secondFactor(
                settings(preferredFactor = AuthenticationFactor.EMAIL, authenticatorEnabled = true),
            ),
        )
    }

    @Test
    fun `turning off the last telegram factor falls back to password sign in`() {
        val telegramOnly = settings(
            loginMode = AuthenticationLoginMode.PASSWORD_SECOND_FACTOR,
            preferredFactor = AuthenticationFactor.TELEGRAM,
            telegramOtpEnabled = true,
        )

        val disabled = AuthenticationSecurityPolicy.telegramOtp(telegramOnly, enabled = false)
        assertEquals(AuthenticationLoginMode.PASSWORD, disabled.loginMode)
        assertEquals(false, disabled.telegramOtpEnabled)

        val withApp = AuthenticationSecurityPolicy.telegramOtp(telegramOnly.copy(authenticatorEnabled = true), enabled = false)
        assertEquals(AuthenticationLoginMode.PASSWORD_SECOND_FACTOR, withApp.loginMode)
        assertEquals(AuthenticationFactor.AUTHENTICATOR, withApp.preferredFactor)
    }

    @Test
    fun `turning on telegram codes makes them the factor when none was preferred`() {
        val update = AuthenticationSecurityPolicy.telegramOtp(settings(preferredFactor = AuthenticationFactor.NONE), enabled = true)

        assertEquals(AuthenticationFactor.TELEGRAM, update.preferredFactor)
        assertEquals(true, update.telegramOtpEnabled)
    }

    private fun settings(
        loginMode: AuthenticationLoginMode = AuthenticationLoginMode.PASSWORD,
        preferredFactor: AuthenticationFactor,
        authenticatorEnabled: Boolean = false,
        telegramOtpEnabled: Boolean = false,
    ) = SecuritySettings(
        loginMode = loginMode,
        preferredFactor = preferredFactor,
        authenticatorEnabled = authenticatorEnabled,
        emailEnabled = false,
        telegramLinked = true,
        telegramEnabled = true,
        telegramOtpEnabled = telegramOtpEnabled,
        fastAuthTelegramEnabled = false,
        telegramUsername = "barkfluff",
        verifiedEmail = "user@example.com",
        remainingRecoveryCodes = 8,
    )
}
