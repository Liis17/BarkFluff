package com.barkfluff.client

import barkfluff.shared.Shared
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatSoundEventsTest {
    @Test
    fun playsOncePerMessageInOpenChatAndSkipsSystemEvents() {
        val outgoing = mutableListOf<Boolean>()
        val events = ChatSoundEvents("open", 7L) { outgoing.add(it) }
        val message = Shared.Message.newBuilder().setId(12L).setSenderId(7L).build()
        events.onMessage("other", message)
        events.onMessage("open", message)
        events.onMessage("open", message)
        events.onMessage("open", Shared.Message.getDefaultInstance())
        events.onMessage("open", message.toBuilder().setId(13L).setType(Shared.MessageContentType.SYSTEM).build())
        events.onMessage("open", 14L, 8L)
        events.onMessage("open", 14L, 8L)

        assertEquals(listOf(true, false), outgoing)
    }
}
