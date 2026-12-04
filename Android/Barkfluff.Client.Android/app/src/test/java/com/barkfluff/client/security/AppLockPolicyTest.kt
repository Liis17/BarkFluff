package com.barkfluff.client.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockPolicyTest {

    @Test
    fun `disabled is default and uses one minute timeout`() {
        assertEquals(AppLockSettings(), AppLockSettings())
        assertEquals(60_000L, AppLockSettings().timeout.durationMillis)
        assertFalse(AppLockPolicy.isLocked(state(settings = AppLockSettings(), hasSession = true)))
    }

    @Test
    fun `enabled ordinary timeout starts locked after a cold process start`() {
        assertTrue(AppLockPolicy.isLocked(
            state(settings = AppLockSettings(enabled = true), hasSession = true, cold = true, unlocked = true),
        ))
    }

    @Test
    fun `reboot grant survives a process start only on the matching boot and scope`() {
        val settings = AppLockSettings(enabled = true, timeout = AppLockTimeout.UNTIL_REBOOT)
        val matchingGrant = AppLockGrant("scope", "device", "session", 12)
        assertFalse(AppLockPolicy.isLocked(
            state(settings, hasSession = true, cold = true, binding = binding(12), grant = matchingGrant),
        ))
        assertTrue(AppLockPolicy.isLocked(
            state(settings, hasSession = true, cold = true, binding = binding(13), grant = matchingGrant),
        ))
        assertTrue(AppLockPolicy.isLocked(
            state(settings, hasSession = true, cold = true, binding = binding(null), grant = matchingGrant),
        ))
        assertTrue(AppLockPolicy.isLocked(
            state(settings, hasSession = true, cold = true, binding = binding(12, scope = "other"), grant = matchingGrant),
        ))
    }

    @Test
    fun `background timeout uses elapsed time while internal navigation does not start it`() {
        val settings = AppLockSettings(enabled = true, timeout = AppLockTimeout.ONE_MINUTE)
        val scope = binding(12)
        assertFalse(AppLockPolicy.isLocked(state(settings, hasSession = true, unlocked = true, binding = scope)))
        assertFalse(AppLockPolicy.isLocked(state(
            settings, hasSession = true, unlocked = true, backgroundAt = 10_000L, now = 69_999L, binding = scope,
        )))
        assertTrue(AppLockPolicy.isLocked(state(
            settings, hasSession = true, unlocked = true, backgroundAt = 10_000L, now = 70_000L, binding = scope,
        )))
    }

    @Test
    fun `changing accounts devices or sessions invalidates reboot grants`() {
        val grant = AppLockGrant("scope", "device", "session", 12)
        assertTrue(AppLockPolicy.grantMatches(binding(12), grant))
        assertFalse(AppLockPolicy.grantMatches(binding(12, scope = "other"), grant))
        assertFalse(AppLockPolicy.grantMatches(binding(12, device = "other"), grant))
        assertFalse(AppLockPolicy.grantMatches(binding(12, session = "other"), grant))
        assertFalse(AppLockPolicy.grantMatches(binding(null), grant))
    }

    @Test
    fun `enabling disabling and weakening settings require fresh authentication`() {
        val off = AppLockSettings()
        val oneMinute = AppLockSettings(enabled = true)
        assertTrue(AppLockPolicy.requiresFreshAuthentication(off, oneMinute))
        assertTrue(AppLockPolicy.requiresFreshAuthentication(oneMinute, off))
        assertFalse(AppLockPolicy.requiresFreshAuthentication(oneMinute,
            oneMinute.copy(timeout = AppLockTimeout.THIRTY_SECONDS)))
        assertTrue(AppLockPolicy.requiresFreshAuthentication(oneMinute,
            oneMinute.copy(timeout = AppLockTimeout.FIVE_MINUTES)))
        assertTrue(AppLockPolicy.requiresFreshAuthentication(oneMinute,
            oneMinute.copy(timeout = AppLockTimeout.UNTIL_REBOOT)))

        val hiddenMessages = oneMinute.copy(hideMessageText = true)
        assertTrue(AppLockPolicy.requiresFreshAuthentication(hiddenMessages,
            hiddenMessages.copy(hideMessageText = false)))
        assertFalse(AppLockPolicy.requiresFreshAuthentication(oneMinute,
            oneMinute.copy(hideMessageText = true)))
        assertFalse(AppLockPolicy.requiresFreshAuthentication(AppLockSettings(),
            AppLockSettings(hideMessageText = true)))
    }

    @Test
    fun `immediate and preset timeouts use their elapsed deadlines`() {
        val binding = binding(12)
        listOf(
            AppLockTimeout.IMMEDIATELY to 0L,
            AppLockTimeout.THIRTY_SECONDS to 30_000L,
            AppLockTimeout.ONE_MINUTE to 60_000L,
            AppLockTimeout.FIVE_MINUTES to 300_000L,
        ).forEach { (timeout, duration) ->
            val settings = AppLockSettings(enabled = true, timeout = timeout)
            assertEquals(duration, timeout.durationMillis)
            assertFalse(AppLockPolicy.isLocked(state(
                settings, hasSession = true, unlocked = true, backgroundAt = 100L,
                now = 99L + duration, binding = binding,
            )))
            assertTrue(AppLockPolicy.isLocked(state(
                settings, hasSession = true, unlocked = true, backgroundAt = 100L,
                now = 100L + duration, binding = binding,
            )))
        }
    }

    @Test
    fun `missing session never unlocks content even when a setting is enabled`() {
        assertFalse(AppLockPolicy.isLocked(state(
            AppLockSettings(enabled = true), hasSession = false,
        )))
    }

    @Test
    fun `message text is hidden only while locked and when the option is enabled`() {
        val enabled = AppLockSettings(enabled = true, hideMessageText = true)
        assertTrue(AppLockNotificationPolicy.shouldHideMessageText(locked = true, settings = enabled))
        assertFalse(AppLockNotificationPolicy.shouldHideMessageText(locked = false, settings = enabled))
        assertFalse(AppLockNotificationPolicy.shouldHideMessageText(
            locked = true, settings = enabled.copy(hideMessageText = false),
        ))
        assertFalse(AppLockNotificationPolicy.shouldHideMessageText(
            locked = true, settings = enabled.copy(enabled = false),
        ))
    }

    private fun state(
        settings: AppLockSettings,
        hasSession: Boolean,
        cold: Boolean = false,
        unlocked: Boolean = false,
        backgroundAt: Long? = null,
        now: Long = 0L,
        binding: AppLockBinding? = binding(12),
        grant: AppLockGrant? = null,
    ) = AppLockPolicyState(settings, hasSession, cold, unlocked, backgroundAt, now, binding, grant)

    private fun binding(
        boot: Int?,
        scope: String = "scope",
        device: String = "device",
        session: String = "session",
    ) = AppLockBinding(scope, device, session, boot)
}
