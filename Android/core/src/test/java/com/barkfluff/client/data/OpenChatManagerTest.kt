package com.barkfluff.client.data

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenChatManagerTest {
    @After fun reset() = OpenChatManager.closeChat()

    @Test fun oldActivityCannotClearReopenedChat() {
        val first = Any()
        val second = Any()
        OpenChatManager.setOpenChat(first, "chat") { true }
        OpenChatManager.setOpenChat(second, "chat") { true }
        OpenChatManager.closeChat(first)
        assertTrue(OpenChatManager.isOpen("chat"))
        OpenChatManager.closeChat(second)
        assertFalse(OpenChatManager.isOpen("chat"))
    }

    @Test fun visibilityIsRecheckedEvenWithoutALifecycleCallback() {
        var visible = true
        OpenChatManager.setOpenChat(Any(), "chat") { visible }
        visible = false
        assertNull(OpenChatManager.getCurrentChatId())
        assertFalse(OpenChatManager.isOpen("chat"))
    }

    @Test fun pauseDuringVisibilityCheckWins() {
        val owner = Any()
        OpenChatManager.setOpenChat(owner, "chat") {
            OpenChatManager.closeChat(owner)
            true
        }
        assertFalse(OpenChatManager.isOpen("chat"))
    }
}
