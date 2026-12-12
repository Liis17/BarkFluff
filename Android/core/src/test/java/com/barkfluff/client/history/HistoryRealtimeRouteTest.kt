package com.barkfluff.client.history

import barkfluff.shared.Shared
import barkfluff.updates.UpdatesApiOuterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryRealtimeRouteTest {

    private fun regularMessage(revision: Long) = Shared.Message.newBuilder().setHistoryRevision(revision).build()
    private fun encryptedMessage(revision: Long) = Shared.EncryptedMessage.newBuilder().setHistoryRevision(revision).build()

    @Test
    fun regularEventsRouteToRegularChatTypeOnly() {
        val created = UpdatesApiOuterClass.NewMessageEvent.newBuilder()
            .setChatId("chat-1")
            .setMessage(regularMessage(revision = 7))
            .build()
        val edited = UpdatesApiOuterClass.MessageEditedEvent.newBuilder()
            .setChatId("chat-1")
            .setMessage(regularMessage(revision = 8))
            .build()

        assertEquals(HistoryInvalidation(HistoryChatKey("chat-1", Shared.ChatType.CHAT_TYPE_REGULAR), 7), created.historyInvalidation())
        assertEquals(HistoryInvalidation(HistoryChatKey("chat-1", Shared.ChatType.CHAT_TYPE_REGULAR), 8), edited.historyInvalidation())
    }

    @Test
    fun privateEventsRouteToPrivateChatTypeAndNeverToRegular() {
        val created = UpdatesApiOuterClass.NewEncryptedMessageEvent.newBuilder()
            .setChatId("private-1")
            .setMessage(encryptedMessage(revision = 3))
            .build()
        val edited = UpdatesApiOuterClass.EncryptedMessageEditedEvent.newBuilder()
            .setChatId("private-1")
            .setMessage(encryptedMessage(revision = 4))
            .build()

        assertEquals(HistoryInvalidation(HistoryChatKey("private-1", Shared.ChatType.CHAT_TYPE_PRIVATE), 3), created.historyInvalidation())
        assertEquals(HistoryInvalidation(HistoryChatKey("private-1", Shared.ChatType.CHAT_TYPE_PRIVATE), 4), edited.historyInvalidation())
    }

    @Test
    fun deletionsCarryNoRevisionSoResyncIsUnconditional() {
        val regularDelete = UpdatesApiOuterClass.MessageDeletedEvent.newBuilder().setChatId("chat-1").setMessageId(5).build()
        val privateDelete = UpdatesApiOuterClass.EncryptedMessageDeletedEvent.newBuilder().setChatId("private-1").setMessageId(5).build()

        assertEquals(0L, regularDelete.historyInvalidation().revision)
        assertEquals(HistoryChatKey("private-1", Shared.ChatType.CHAT_TYPE_PRIVATE), privateDelete.historyInvalidation().chat)
        assertEquals(0L, privateDelete.historyInvalidation().revision)
    }

    @Test
    fun eventAlreadyObservedByCacheDoesNotRequireSync() {
        assertFalse(historyEventNeedsSync(observedRevision = 10, eventRevision = 10))
        assertFalse(historyEventNeedsSync(observedRevision = 12, eventRevision = 10))
    }

    @Test
    fun newerOrUnknownRevisionRequiresSync() {
        assertTrue(historyEventNeedsSync(observedRevision = 10, eventRevision = 11))
        assertTrue("удаление без ревизии всегда пересверяется", historyEventNeedsSync(observedRevision = 10, eventRevision = 0))
        assertTrue("без наблюдаемой ревизии кеш не знает, что отражено", historyEventNeedsSync(observedRevision = null, eventRevision = 3))
    }
}
