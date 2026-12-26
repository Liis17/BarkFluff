package com.barkfluff.client

import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.chat.MessageItem
import org.junit.Assert.*
import org.junit.Test

class MessageGesturesTest {
    private val incoming = MessageItem(21, 2, text = "test", timestamp = 0, attachments = emptyList())
    private val own = incoming.copy(senderId = 1)

    @Test fun swipeDefaultsToReplyAndCanBeCancelledOrDisabled() {
        val actions = MessageGestures().swipe
        assertEquals(MessageGesture.REPLY, swipeChoice(actions, 64f, 0f))
        assertNull(swipeChoice(actions, 63f, 90f))
        assertNull(swipeChoice(emptyList(), 96f, 0f))
    }

    @Test fun verticalChoiceUsesConfiguredOrderAndSkipsUnavailableActions() {
        val actions = listOf(MessageGesture.EDIT, MessageGesture.FORWARD, MessageGesture.COPY)
            .filter { it.available(incoming, 1) }
        assertEquals(MessageGesture.FORWARD, swipeChoice(actions, 70f, 10f))
        assertEquals(MessageGesture.COPY, swipeChoice(actions, 70f, -44f))
        assertEquals(MessageGesture.COPY, swipeChoice(actions, 70f, 300f))
    }

    @Test fun doubleTapRespectsOwnershipAndContent() {
        assertNull(MessageGestures().doubleTap(own, 1, canEdit = true))
        val gestures = MessageGestures(incoming = MessageGesture.COPY, own = MessageGesture.EDIT)
        assertEquals(MessageGesture.EDIT, gestures.doubleTap(own, 1, canEdit = true))
        assertEquals(MessageGesture.COPY, gestures.doubleTap(incoming, 1, canEdit = true))
        assertNull(gestures.doubleTap(incoming.copy(text = " "), 1, canEdit = true))
        assertNull(gestures.copy(incoming = MessageGesture.EDIT).doubleTap(incoming, 1, canEdit = true))
        assertNull(gestures.doubleTap(own.copy(outgoingState = OutgoingMessageState.FAILED), 1, canEdit = true))
        assertNull(gestures.doubleTap(MessageItem.createFooter(), 1, canEdit = true))
    }

    @Test fun busyComposerBlocksBothEditGesturesWithoutSubstitutingAnotherAction() {
        val gestures = MessageGestures(
            swipe = listOf(MessageGesture.EDIT, MessageGesture.FORWARD),
            own = MessageGesture.EDIT,
        )
        val idle = ComposerState()
        assertTrue(idle.allowsGestureEdit())
        val initial = gestures.swipeActions(own, 1, idle.allowsGestureEdit())
        assertEquals(MessageGesture.EDIT, swipeChoice(initial, 70f, 0f))
        for (busy in listOf(
            idle.copy(text = "draft"), idle.copy(text = " "),
            idle.copy(attachmentPaths = listOf("photo")),
            idle.copy(pendingReply = PendingReply(21, 2, null, "reply", emptyList())),
            idle.copy(pendingEdit = PendingEdit(21, "edit", emptyList())),
            idle.copy(isRestoring = true), idle.copy(isRestoringAttachments = true),
            idle.copy(voiceSourcePath = "voice"), idle.copy(isVoiceStaging = true),
            idle.copy(isSending = true),
        )) {
            val actions = gestures.swipeActions(own, 1, busy.allowsGestureEdit())
            assertNull(swipeChoice(actions, 70f, 0f))
            assertEquals(MessageGesture.FORWARD, swipeChoice(actions, 70f, 44f))
            assertFalse(MessageGesture.EDIT in actions)
            assertNull(gestures.doubleTap(own, 1, busy.allowsGestureEdit()))
        }
    }

    @Test fun tapsMustBeNearEachOtherOnTheSameMessageWithinTimeout() {
        val first = MessageTap(21, 12, 13, 100)
        val second = MessageTap(21, 15, 17, 300)
        assertTrue(second.matches(first, 300, 5))
        assertFalse(second.copy(id = 22).matches(first, 300, 5))
        assertFalse(second.copy(time = 401).matches(first, 300, 5))
        assertFalse(second.copy(x = 16).matches(first, 300, 5))
    }
}
