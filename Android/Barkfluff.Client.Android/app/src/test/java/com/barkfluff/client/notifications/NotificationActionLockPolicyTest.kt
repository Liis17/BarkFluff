package com.barkfluff.client.notifications

import com.barkfluff.client.security.NotificationActionRoute
import com.barkfluff.client.security.NotificationActionRoutingPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationActionLockPolicyTest {
    @Test
    fun `locked actions are persisted for confirmation and never executed by receivers`() {
        assertEquals(NotificationActionRoute.STORE_FOR_UNLOCK_CONFIRMATION,
            NotificationActionRoutingPolicy.route(locked = true, validTarget = true))
        assertEquals(NotificationActionRoute.REJECT,
            NotificationActionRoutingPolicy.route(locked = true, validTarget = false))
    }

    @Test
    fun `unlocked direct notification actions keep existing immediate behavior`() {
        assertEquals(NotificationActionRoute.EXECUTE,
            NotificationActionRoutingPolicy.route(locked = false, validTarget = true))
        assertEquals(NotificationActionRoute.REJECT,
            NotificationActionRoutingPolicy.route(locked = false, validTarget = false))
    }
}
