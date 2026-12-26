package com.barkfluff.client.data

import java.util.concurrent.atomic.AtomicReference

/** Only a focused, resumed screen owns visibility. The predicate must be safe on push threads. */
object OpenChatManager {
    private class VisibleChat(val owner: Any, val chatId: String, val stillVisible: () -> Boolean)

    private val current = AtomicReference<VisibleChat?>()

    fun setOpenChat(owner: Any, chatId: String, stillVisible: () -> Boolean) {
        current.set(VisibleChat(owner, chatId, stillVisible))
    }

    fun closeChat(owner: Any) {
        val visible = current.get() ?: return
        if (visible.owner === owner) current.compareAndSet(visible, null)
    }

    fun closeChat() = current.set(null)

    fun isOpen(chatId: String): Boolean {
        val visible = current.get() ?: return false
        return visible.chatId == chatId && visible.stillVisible() && current.get() === visible
    }

    fun getCurrentChatId(): String? = current.get()?.chatId?.takeIf(::isOpen)
}
