package com.barkfluff.client.drafts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtectedChatDraftEditorStateTest {

    @Test
    fun restoreDoesNotReplaceTextEditedWhileLocalReadWasInFlight() {
        val state = ProtectedChatDraftEditorState(initialGeneration = 7)
        val restoreRevision = state.snapshotInputRevision()

        state.edited("new text")
        state.includeStoredGeneration(storedGeneration = 7, changedSinceRead = true)

        assertFalse(state.canRestore(restoreRevision, "new text"))
        assertEquals(9L, state.generation)
        assertEquals("new text", state.lastUserText)
    }

    @Test
    fun successfulSendCanOnlyClearItsCapturedGeneration() {
        val state = ProtectedChatDraftEditorState()
        state.edited("sent")
        val send = state.captureForSend("sent")!!
        state.edited("newer")

        assertFalse(state.isCurrent(send))
        assertEquals("newer", state.lastUserText)
    }

    @Test
    fun sendSnapshotRetainsTheExactTextAndGenerationUntilAcknowledged() {
        val state = ProtectedChatDraftEditorState()
        state.edited("  retry text  ")

        val send = state.captureForSend("  retry text  ")!!

        assertEquals("retry text", send.text)
        assertEquals("  retry text  ", send.composerText)
        assertTrue(state.isCurrent(send))
    }

    @Test
    fun acknowledgementCannotClearAnEditMadeWhileRequestWasPending() {
        val state = ProtectedChatDraftEditorState()
        state.edited("sent")
        val send = state.captureForSend("sent")!!
        state.edited("newer")

        assertFalse(state.isCurrent(send))
        assertEquals("newer", state.lastUserText)
    }

    @Test
    fun secretDraftBindingUsesSessionIdentityAndNotHistoryEnvelopeHash() {
        val chat = com.barkfluff.client.repository.SecretChatRepository.SecretChat(
            id = "chat",
            peerUserId = 42,
            peerDeviceId = "peer-device",
            inviteId = "invite-a",
            role = com.barkfluff.client.repository.SecretChatRepository.SecretChatRole.BOTH,
            accepted = true,
            initialEnvelopeHash = "history-envelope",
            sessionBindingId = "session-a",
        )

        assertNotEquals(
            secretChatDraftBindingId(chat),
            secretChatDraftBindingId(chat.copy(sessionBindingId = "session-b")),
        )
        assertEquals(secretChatDraftBindingId(chat), secretChatDraftBindingId(chat.copy(initialEnvelopeHash = "history-envelope-v2")))
    }
}
