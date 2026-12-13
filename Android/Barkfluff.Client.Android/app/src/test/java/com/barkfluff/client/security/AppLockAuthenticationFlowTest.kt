package com.barkfluff.client.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockAuthenticationFlowTest {
    @Test
    fun `one prompt can be in flight and its completion is accepted once`() {
        val flow = AppLockAuthenticationFlow()
        val attempt = flow.begin()

        assertNotNull(attempt)
        assertNull(flow.begin())
        assertFalse(flow.finish(attempt!! + 1))
        assertTrue(flow.finish(attempt))
        assertFalse(flow.finish(attempt))

        val nextAttempt = flow.begin()
        assertNotNull(nextAttempt)
        assertEquals(attempt + 1, nextAttempt)
    }

    @Test
    fun `failed or cancelled prompt releases prompt gate without accepting stale completion`() {
        val flow = AppLockAuthenticationFlow()
        val cancelledAttempt = flow.begin()!!
        assertTrue(flow.finish(cancelledAttempt))
        val retry = flow.begin()!!

        assertFalse(flow.finish(cancelledAttempt))
        assertTrue(flow.isRunning)
        assertTrue(flow.finish(retry))
        assertFalse(flow.isRunning)
    }
}
