package com.barkfluff.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutgoingQueueButtonPolicyTest {
    @Test
    fun buttonRequiresPendingMessagesAndEitherOfflineStateOrFailure() {
        assertTrue(shouldShowOutgoingMessagesButton(NetworkAvailability.INTERNET, null, 1, hasFailures = true))
        assertFalse(shouldShowOutgoingMessagesButton(NetworkAvailability.INTERNET, null, 1))
        assertFalse(shouldShowOutgoingMessagesButton(NetworkAvailability.NONE, null, 0))
        assertFalse(shouldShowOutgoingMessagesButton(NetworkAvailability.LOCAL, null, 0))
        assertTrue(shouldShowOutgoingMessagesButton(NetworkAvailability.NONE, null, 1))
        assertTrue(shouldShowOutgoingMessagesButton(NetworkAvailability.LOCAL, ChatsSyncStatus.UPDATING, 1))
        assertTrue(shouldShowOutgoingMessagesButton(NetworkAvailability.INTERNET, ChatsSyncStatus.OFFLINE, 1))
    }
}
