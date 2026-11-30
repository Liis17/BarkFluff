package com.barkfluff.client

import barkfluff.shared.Shared
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageType
import com.google.protobuf.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRecoverySignalsTest {
    @Test
    fun recoveryCursorAdvancesFromConfirmedHistoryAndIgnoresNonpositiveIds() {
        val cursor = ChatRecoveryCursor()
        cursor.recordHistory(listOf(message(100), message(-10)))

        assertEquals(100L, cursor.messageId)
        cursor.recordHistory(listOf(message(101), message(102)))
        assertEquals(102L, cursor.messageId)
        cursor.recordHistory(listOf(message(80), message(90)))
        assertEquals(102L, cursor.messageId)
    }

    @Test
    fun recoveryCursorUsesTimestampsAndSkipsPushPreviews() {
        val cursor = ChatRecoveryCursor()
        cursor.recordHistory(listOf(message(100, seconds = 100)))
        cursor.recordHistory(listOf(
            message(90, seconds = 101),
            message(101, seconds = 102).toBuilder().setClientOperationId("push-preview").build(),
        ))

        assertEquals(90L, cursor.messageId)
    }

    @Test
    fun syncCandidatesExcludePendingRowsAndKeepConfirmedSystemRows() {
        val rows = listOf(row(100), row(-10), row(101, MessageType.SYSTEM), row(0, MessageType.DATE_SEPARATOR))

        val confirmed = confirmedHistoryRows(rows)

        assertEquals(listOf(100L, 101L), confirmed.map { it.messageId })
        assertTrue(confirmed.all { it.messageId > 0L })
    }

    private fun message(id: Long, seconds: Long = 0L) = Shared.Message.newBuilder()
        .setId(id)
        .setSentAt(Timestamp.newBuilder().setSeconds(seconds))
        .build()

    private fun row(id: Long, type: MessageType = MessageType.MESSAGE) = MessageItem(
        messageId = id,
        senderId = 7L,
        text = "m$id",
        timestamp = id,
        attachments = emptyList(),
        type = type,
    )
}
