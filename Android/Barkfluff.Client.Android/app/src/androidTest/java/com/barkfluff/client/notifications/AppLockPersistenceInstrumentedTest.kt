package com.barkfluff.client.notifications

import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.security.AppLockGrant
import com.barkfluff.client.security.AppLockStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AppLockPersistenceInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scopeId = "app-lock-instrumented-${UUID.randomUUID()}"
    private val chatId = "chat-${UUID.randomUUID()}"

    @After
    fun cleanUp() {
        AppLockStore(context).clearGrant(scopeId)
        LockedNotificationSnapshotStore.remove(context, scopeId, chatId)
    }

    @Test
    fun rebootGrantIsEncryptedAndMalformedValuesFailClosed() {
        val store = AppLockStore(context)
        val grant = AppLockGrant("scope-hash", "device-hash", "session-hash", 24)
        assertTrue(store.saveGrant(scopeId, grant))
        assertEquals(grant, store.grant(scopeId))

        val key = "grant_${AppLockStore.sha256(scopeId)}"
        GlobalParam(context).appLockSecurePreferences.edit().putString(key, "broken").commit()
        assertNull(store.grant(scopeId))
    }

    @Test
    fun lockedNotificationSnapshotKeepsOnlyRequiredMessageAndCutoffState() {
        val message = NotificationCompat.MessagingStyle.Message(
            "private message text", 1_700_000_000_000L,
            Person.Builder().setName("Alice").setKey("sender-3").build(),
        ).apply {
            extras.putLong(NotificationHelper.EXTRA_SERVER_MESSAGE_ID, 42L)
            extras.putLong(NotificationHelper.EXTRA_MESSAGE_GENERATION, 8L)
        }
        assertTrue(LockedNotificationSnapshotStore.save(context, scopeId, chatId, 8L, listOf(message)))

        val snapshot = LockedNotificationSnapshotStore.read(context, scopeId, chatId)
        assertNotNull(snapshot)
        assertEquals("private message text", snapshot!!.messages.single().text)
        assertEquals("Alice", snapshot.messages.single().person?.name)
        assertEquals(42L, snapshot.messages.single().extras.getLong(NotificationHelper.EXTRA_SERVER_MESSAGE_ID))
        assertEquals(8L, snapshot.generation)
    }

    @Test
    fun notificationRedactionRemovesMessageHistoryActionsAndPublicText() {
        val secret = "sensitive notification content"
        val message = NotificationCompat.MessagingStyle.Message(secret, 100L,
            Person.Builder().setName("Alice").build())
        val extras = Bundle().apply {
            putString("android.remoteInputHistory", secret)
            putString("android.summaryText", secret)
            putParcelableArrayList(NotificationHelper.EXTRA_MESSAGING_HISTORY, arrayListOf(
                Bundle().apply { putCharSequence("text", secret) },
            ))
        }
        val source = NotificationCompat.Builder(context, "app-lock-test")
            .setContentTitle("Private chat name")
            .setContentText(secret)
            .setStyle(NotificationCompat.MessagingStyle(Person.Builder().setName("Me").build()).addMessage(message))
            .setPublicVersion(NotificationCompat.Builder(context, "app-lock-test")
                .setContentTitle("Private chat name")
                .setContentText(secret)
                .build())
            .addExtras(extras)
            .addAction(0, "Reply", null)
            .build()

        val redacted = NotificationHelper.redactMessageNotification(context, source)
        assertFalse(redacted.extras.toString().contains(secret))
        assertFalse(redacted.extras.containsKey(NotificationHelper.EXTRA_MESSAGING_HISTORY))
        assertFalse(redacted.extras.containsKey("android.remoteInputHistory"))
        assertFalse(redacted.extras.containsKey("android.summaryText"))
        assertTrue(redacted.actions.isEmpty())
        assertNotNull(redacted.publicVersion)
        assertFalse(redacted.publicVersion!!.extras.toString().contains(secret))
    }
}
