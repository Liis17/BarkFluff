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
        assertNull(MessageGestures().doubleTap(own, 1))
        val gestures = MessageGestures(incoming = MessageGesture.COPY, own = MessageGesture.EDIT)
        assertEquals(MessageGesture.EDIT, gestures.doubleTap(own, 1))
        assertEquals(MessageGesture.COPY, gestures.doubleTap(incoming, 1))
        assertNull(gestures.doubleTap(incoming.copy(text = " "), 1))
        assertNull(gestures.copy(incoming = MessageGesture.EDIT).doubleTap(incoming, 1))
        assertNull(gestures.doubleTap(own.copy(outgoingState = OutgoingMessageState.FAILED), 1))
        assertNull(gestures.doubleTap(MessageItem.createFooter(), 1))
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
