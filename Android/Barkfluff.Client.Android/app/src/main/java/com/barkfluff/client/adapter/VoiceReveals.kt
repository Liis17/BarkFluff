package com.barkfluff.client.adapter

import com.barkfluff.client.view.VOICE_REVEAL_MS

/** The send effect owns the clock. Neither a row bind nor reconciliation can start it. */
internal class VoiceReveals {
    private val starts = mutableMapOf<String, Long>()

    fun accepted(operationId: String, now: Long) {
        starts.entries.removeAll { now - it.value >= VOICE_REVEAL_MS }
        starts.putIfAbsent(operationId, now)
    }

    fun start(item: MessageItem, now: Long): Long? {
        val start = starts[item.localId] ?: starts[item.clientOperationId] ?: return null
        return start.takeIf { now - it < VOICE_REVEAL_MS }
    }
}
