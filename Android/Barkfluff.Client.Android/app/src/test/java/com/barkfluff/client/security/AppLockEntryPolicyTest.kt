package com.barkfluff.client.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockEntryPolicyTest {
    @Test
    fun `protected app entry points require unlock`() {
        listOf(
            AppLockEntryPoint.PROTECTED_SCREEN,
            AppLockEntryPoint.CHAT,
            AppLockEntryPoint.NOTIFICATION_OPEN,
            AppLockEntryPoint.NOTIFICATION_REPLY,
            AppLockEntryPoint.NOTIFICATION_MARK_AS_READ,
            AppLockEntryPoint.DEEP_LINK,
            AppLockEntryPoint.WIDGET,
            AppLockEntryPoint.SHARE,
        ).forEach { entry ->
            assertTrue("$entry must be gated", AppLockEntryPolicy.requiresUnlock(locked = true, entryPoint = entry))
            assertFalse("$entry must pass after auth", AppLockEntryPolicy.requiresUnlock(locked = false, entryPoint = entry))
        }
    }

    @Test
    fun `public flows and narrow call actions remain available while locked`() {
        listOf(
            AppLockEntryPoint.PUBLIC_SCREEN,
            AppLockEntryPoint.CALL_UI,
            AppLockEntryPoint.CALL_ACTION,
        ).forEach { entry ->
            assertFalse("$entry is an allowed locked entry", AppLockEntryPolicy.requiresUnlock(locked = true, entryPoint = entry))
        }
    }
}
