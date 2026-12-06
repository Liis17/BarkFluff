package com.barkfluff.client.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretChatInviteRulesTest {

    private val now = 1_800_000_000L

    @Test
    fun incomingInviteUsesServerExpiryWhenProvided() {
        assertEquals(now + 60, SecretChatInviteRules.incomingExpiresAt(now + 60, now))
    }

    @Test
    fun incomingInviteFallsBackToTwentyFourHoursWithoutServerExpiry() {
        assertEquals(now + 24 * 60 * 60, SecretChatInviteRules.incomingExpiresAt(0, now))
    }

    @Test
    fun expiredInviteIsStaleEvenWhenServerStillListsIt() {
        assertTrue(
            SecretChatInviteRules.incomingInviteIsStale("invite", expiresAtSeconds = now, serverPendingIds = setOf("invite"), nowSeconds = now),
        )
    }

    @Test
    fun inviteClosedElsewhereIsStaleWhileServerListIsKnown() {
        assertTrue(
            SecretChatInviteRules.incomingInviteIsStale("invite", expiresAtSeconds = now + 60, serverPendingIds = setOf("other"), nowSeconds = now),
        )
    }

    @Test
    fun pendingInviteStaysWhenServerListingIsUnknownAndNotExpired() {
        assertFalse(
            SecretChatInviteRules.incomingInviteIsStale("invite", expiresAtSeconds = now + 60, serverPendingIds = null, nowSeconds = now),
        )
    }

    @Test
    fun pendingInviteStaysWhenServerStillListsIt() {
        assertFalse(
            SecretChatInviteRules.incomingInviteIsStale("invite", expiresAtSeconds = now + 60, serverPendingIds = setOf("invite"), nowSeconds = now),
        )
    }
}
