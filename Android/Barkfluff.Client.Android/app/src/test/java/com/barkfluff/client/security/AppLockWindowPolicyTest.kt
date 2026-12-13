package com.barkfluff.client.security

import com.barkfluff.client.AppLockActivity
import com.barkfluff.client.ChatActivity
import com.barkfluff.client.LoginActivity
import com.barkfluff.client.SplashActivity
import com.barkfluff.client.calls.CallActivity
import com.barkfluff.client.calls.IncomingCallActivity
import com.barkfluff.client.notifications.NotificationActionActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockWindowPolicyTest {
    @Test
    fun `notification confirmation is protected while call and public windows remain exempt`() {
        assertTrue(AppLockWindowPolicy.isProtected(NotificationActionActivity::class.java))
        assertTrue(AppLockWindowPolicy.isProtected(ChatActivity::class.java))
        assertFalse(AppLockWindowPolicy.isProtected(AppLockActivity::class.java))
        assertFalse(AppLockWindowPolicy.isProtected(CallActivity::class.java))
        assertFalse(AppLockWindowPolicy.isProtected(IncomingCallActivity::class.java))
        assertFalse(AppLockWindowPolicy.isProtected(SplashActivity::class.java))
        assertFalse(AppLockWindowPolicy.isProtected(LoginActivity::class.java))
    }
}
