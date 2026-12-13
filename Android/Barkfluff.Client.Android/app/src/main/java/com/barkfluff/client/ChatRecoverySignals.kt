package com.barkfluff.client

import barkfluff.shared.Shared
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.chat.messageChronologicalOrder
import com.barkfluff.client.notifications.isPushPreview

/** Recovery advances only from history confirmed by Messages, never from the realtime UI tail. */
internal class ChatRecoveryCursor {
    private var latest: Shared.Message? = null
    val messageId: Long get() = latest?.id ?: 0L

    fun recordHistory(messages: Iterable<Shared.Message>) {
        val next = messages.asSequence()
            .filter { it.id > 0L && !it.isPushPreview() }
            .maxWithOrNull(messageChronologicalOrder) ?: return
        val previous = latest
        if (previous == null || messageChronologicalOrder.compare(next, previous) > 0) latest = next
    }
}

internal fun confirmedHistoryRows(items: List<MessageItem>): List<MessageItem> = items.filter {
    (it.type == MessageType.MESSAGE || it.type == MessageType.SYSTEM) && it.messageId > 0L
}
