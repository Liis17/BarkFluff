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
            SecretChatInviteRules.incomingInviteIsStale(
                "invite", expiresAtSeconds = now, serverPendingIds = setOf("invite"), knownBeforeListing = setOf("invite"), nowSeconds = now,
            ),
        )
    }

    @Test
    fun inviteClosedElsewhereIsStaleWhenItWasKnownBeforeListing() {
        assertTrue(
            SecretChatInviteRules.incomingInviteIsStale(
                "invite", expiresAtSeconds = now + 60, serverPendingIds = setOf("other"), knownBeforeListing = setOf("invite"), nowSeconds = now,
            ),
        )
    }

    @Test
    fun inviteReceivedWhileListingIsRunningSurvivesReconcileWithStaleList() {
        assertFalse(
            SecretChatInviteRules.incomingInviteIsStale(
                "late", expiresAtSeconds = now + 60, serverPendingIds = setOf("other"), knownBeforeListing = setOf("invite"), nowSeconds = now,
            ),
        )
    }

    @Test
    fun pendingInviteStaysWhenServerListingIsUnknownAndNotExpired() {
        assertFalse(
            SecretChatInviteRules.incomingInviteIsStale(
                "invite", expiresAtSeconds = now + 60, serverPendingIds = null, knownBeforeListing = setOf("invite"), nowSeconds = now,
            ),
        )
    }

    @Test
    fun pendingInviteStaysWhenServerStillListsIt() {
        assertFalse(
            SecretChatInviteRules.incomingInviteIsStale(
                "invite", expiresAtSeconds = now + 60, serverPendingIds = setOf("invite"), knownBeforeListing = setOf("invite"), nowSeconds = now,
            ),
        )
    }

    @Test
    fun privacyRefusalIsTerminalWhateverStatusItCarries() {
        assertTrue(SecretChatInviteRules.isTerminalSendRefusal(privacyRestricted = true, statusCode = null))
    }

    @Test
    fun definitiveServerRefusalsAreTerminal() {
        assertTrue(SecretChatInviteRules.isTerminalSendRefusal(false, io.grpc.Status.Code.FAILED_PRECONDITION))
        assertTrue(SecretChatInviteRules.isTerminalSendRefusal(false, io.grpc.Status.Code.INVALID_ARGUMENT))
    }

    @Test
    fun networkAndUnknownFailuresStayRetryable() {
        assertFalse(SecretChatInviteRules.isTerminalSendRefusal(false, io.grpc.Status.Code.UNAVAILABLE))
        assertFalse(SecretChatInviteRules.isTerminalSendRefusal(false, io.grpc.Status.Code.DEADLINE_EXCEEDED))
        assertFalse(SecretChatInviteRules.isTerminalSendRefusal(false, null))
    }
}
