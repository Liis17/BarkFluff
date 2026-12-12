package com.barkfluff.client.send

import com.barkfluff.client.cache.OutgoingMessageState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutgoingMessagesPolicyTest {
    @Test
    fun listContainsOnlyPendingAndFailedStates() {
        assertEquals(
            setOf(
                OutgoingMessageState.QUEUED,
                OutgoingMessageState.PREPARING,
                OutgoingMessageState.UPLOADING,
                OutgoingMessageState.SENDING,
                OutgoingMessageState.FAILED,
            ),
            outgoingListStates,
        )
        assertFalse(OutgoingMessageState.STAGING in outgoingListStates)
        assertFalse(OutgoingMessageState.SENT in outgoingListStates)
        assertFalse(OutgoingMessageState.CANCEL_REQUESTED in outgoingListStates)
    }

    @Test
    fun actionsRequireTheCurrentScopeAndAStillApplicableState() {
        assertTrue(canApplyOutgoingMessageAction(
            OutgoingMessageAction.RETRY,
            OutgoingMessageState.FAILED,
            expectedScopeId = "node-a|account-1",
            currentScopeId = "node-a|account-1",
        ))
        assertFalse(canApplyOutgoingMessageAction(
            OutgoingMessageAction.RETRY,
            OutgoingMessageState.QUEUED,
            expectedScopeId = "node-a|account-1",
            currentScopeId = "node-a|account-1",
        ))
        assertTrue(canApplyOutgoingMessageAction(
            OutgoingMessageAction.REMOVE,
            OutgoingMessageState.SENDING,
            expectedScopeId = "node-a|account-1",
            currentScopeId = "node-a|account-1",
        ))
        assertFalse(canApplyOutgoingMessageAction(
            OutgoingMessageAction.REMOVE,
            OutgoingMessageState.SENT,
            expectedScopeId = "node-a|account-1",
            currentScopeId = "node-a|account-1",
        ))
        assertFalse(canApplyOutgoingMessageAction(
            OutgoingMessageAction.REMOVE,
            OutgoingMessageState.QUEUED,
            expectedScopeId = "node-a|account-1",
            currentScopeId = "node-b|account-1",
        ))
        assertFalse(canApplyOutgoingMessageAction(
            OutgoingMessageAction.REMOVE,
            OutgoingMessageState.QUEUED,
            expectedScopeId = "node-a|account-1",
            currentScopeId = null,
        ))
    }
}
