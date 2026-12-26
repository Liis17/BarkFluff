package com.barkfluff.client.notifications

import android.Manifest
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.data.GlobalParam
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Run each step in a separate instrumentation process, offline so WorkManager leaves the reply queued. */
@RunWith(AndroidJUnit4::class)
class ColdNotificationScenarioTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val application get() = context.applicationContext as BarkFluffApplication
    private val global get() = GlobalParam(context)
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val fixture get() = context.getSharedPreferences("cold_notification_test", Context.MODE_PRIVATE)
    private fun scope() = requireNotNull(CacheScope.from(global))
    private fun step(name: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("cold_start_step") == name)
        if (name != "seed" && name != "language") {
            val beacon = requireNotNull(fixture.getString("testBeacon", null))
            check(beacon.startsWith("cold-notification-") && beacon.endsWith(".invalid"))
            assertEquals("$beacon|$TEST_USER", scope().id)
        }
    }

    private fun notifications(scopeId: String) = manager.activeNotifications.filter {
        it.notification.extras.getString(NotificationHelper.EXTRA_SCOPE_ID) == scopeId
    }

    @Test
    fun language() {
        step("language")
        global.appLanguage = InstrumentationRegistry.getArguments().getString("language") ?: "system"
        assertTrue(global.sharedPreferences.edit().commit())
    }

    @Test
    fun seed() = runBlocking {
        step("seed")
        check(!fixture.contains("testBeacon")) { "Run cleanup before starting another cold scenario" }
        val beacon = "cold-notification-${UUID.randomUUID()}.invalid"
        assertTrue(fixture.edit().putString("testBeacon", beacon)
            .putString("beacon", global.socketBeacon).putLong("user", global.userId)
            .putBoolean("enabled", global.notificationsEnabled).commit())
        global.socketBeacon = beacon
        global.userId = TEST_USER
        global.notificationsEnabled = true
        assertTrue(global.sharedPreferences.edit().commit())
        val scopeId = scope().id
        assertEquals("$beacon|$TEST_USER", scopeId)
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        NotificationHelper.showMessageNotification(context, "Cold reply", "Reply while the process is stopped", null, CHAT, 1001)
        NotificationHelper.showEncryptedMessageNotification(context, NotificationHelper.KIND_PRIVATE, "cold-private", "1001")
        NotificationHelper.showEncryptedMessageNotification(context, NotificationHelper.KIND_SECRET,
            "7:aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", UUID.randomUUID().toString())
        withTimeout(5_000) { while (notifications(scopeId).size != 3) delay(25) }
    }

    @Test
    fun verifyReply() = runBlocking {
        step("verifyReply")
        val operations = application.chatCacheRepository.outgoingOperationIds(scope())
        assertEquals(1, operations.size)
        val record = application.chatCacheRepository.outgoing(scope(), operations.single())!!
        assertEquals("cold_reply", record.text)
        assertEquals(OutgoingMessageState.QUEUED, record.state)
        assertEquals(0L, record.replyToMessageId)
        assertNull(record.draftGeneration)
        assertEquals(1001L, record.notificationReadMessageId)
        assertEquals(1001L, application.chatCacheRepository
            .readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().upToMessageId)
        val card = manager.activeNotifications.single {
            it.tag == "regular:${CacheScope.from(GlobalParam(context))?.id}:$CHAT" && it.id == 0
        }.notification
        val ownReply = androidx.core.app.NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(card)!!.messages
            .single { it.extras.getString(NotificationHelper.EXTRA_OPERATION_ID) == operations.single() }
        assertTrue(androidx.core.app.NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(card)!!.messages.any {
                it.extras.getLong(NotificationHelper.EXTRA_SERVER_MESSAGE_ID) == 1001L
            })
        assertEquals("cold_reply", ownReply.extras.getString(NotificationHelper.EXTRA_REPLY_BODY))
        assertTrue(ownReply.extras.getString(NotificationHelper.EXTRA_REPLY_STATUS) in setOf("queued", "sent", "failed"))
        assertTrue(card.actions.any { it.remoteInputs?.any { remote ->
            remote.resultKey == NotificationHelper.REPLY_INPUT_KEY
        } == true })
    }

    @Test
    fun sendReply() = runBlocking {
        step("sendReply")
        val notification = manager.activeNotifications.single {
            it.tag == "regular:${scope().id}:$CHAT" && it.id == 0
        }.notification
        val action = notification.actions.single { candidate ->
            candidate.remoteInputs?.any { it.resultKey == NotificationHelper.REPLY_INPUT_KEY } == true
        }
        val fillIn = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, fillIn, Bundle().apply {
            putCharSequence(NotificationHelper.REPLY_INPUT_KEY, "cold_reply")
        })
        action.actionIntent.send(context, 0, fillIn)

        withTimeout(10_000) {
            while (manager.activeNotifications.none { active ->
                    active.tag == "regular:${scope().id}:$CHAT" &&
                        androidx.core.app.NotificationCompat.MessagingStyle
                            .extractMessagingStyleFromNotification(active.notification)?.messages?.any { message ->
                                message.extras.getString(NotificationHelper.EXTRA_REPLY_BODY) == "cold_reply"
                            } == true
                }) delay(25)
        }
    }

    @Test
    fun verifyHide() {
        step("verifyHide")
        assertFalse(notifications(scope().id).any {
            it.notification.extras.getString(NotificationHelper.EXTRA_KIND) in
                listOf(NotificationHelper.KIND_PRIVATE, NotificationHelper.KIND_SECRET)
        })
    }

    @Test
    fun sendHide() = runBlocking {
        step("sendHide")
        val encrypted = manager.activeNotifications.filter { active ->
            active.notification.extras.getString(NotificationHelper.EXTRA_SCOPE_ID) == scope().id &&
                active.notification.extras.getString(NotificationHelper.EXTRA_KIND) in
                listOf(NotificationHelper.KIND_PRIVATE, NotificationHelper.KIND_SECRET)
        }
        assertEquals(setOf(NotificationHelper.KIND_PRIVATE, NotificationHelper.KIND_SECRET),
            encrypted.map { it.notification.extras.getString(NotificationHelper.EXTRA_KIND) }.toSet())
        encrypted.forEach { active ->
            val hide = active.notification.actions.single()
            hide.actionIntent.send(context, 0, null)
        }
        withTimeout(5_000) {
            while (manager.activeNotifications.any { active ->
                    active.notification.extras.getString(NotificationHelper.EXTRA_SCOPE_ID) == scope().id &&
                        active.notification.extras.getString(NotificationHelper.EXTRA_KIND) in
                        listOf(NotificationHelper.KIND_PRIVATE, NotificationHelper.KIND_SECRET)
                }) delay(25)
        }
    }

    @Test
    fun verifyIndependentReadRetry() = runBlocking {
        step("verifyIndependentReadRetry")
        val operationId = application.chatCacheRepository.outgoingOperationIds(scope()).single()
        val before = application.chatCacheRepository.outgoing(scope(), operationId)
        application.outgoingMessageQueue.drainPendingChatReadRanges(
            scope(), Long.MAX_VALUE,
            markRange = { _, _ ->
            Result.failure(IOException("offline"))
            },
        )
        assertTrue(application.chatCacheRepository
            .readyPendingChatReadRanges(scope(), Long.MAX_VALUE).single().attemptCount > 0)
        application.outgoingMessageQueue.drainPendingChatReadRanges(
            scope(), Long.MAX_VALUE,
            markRange = { chatId, cutoff ->
                assertEquals(CHAT, chatId)
                assertEquals(1001L, cutoff)
                Result.success(false)
            },
        )
        assertTrue(application.chatCacheRepository.readyPendingChatReadRanges(scope(), Long.MAX_VALUE).isEmpty())
        assertEquals(before, application.chatCacheRepository.outgoing(scope(), operationId))
        assertEquals(setOf(operationId), application.chatCacheRepository.outgoingOperationIds(scope()).toSet())
    }

    @Test
    fun cleanup() = runBlocking {
        step("cleanup")
        val scopeId = scope().id
        application.outgoingMessageQueue.cancelAllForCurrentScope()
        NotificationHelper.dismissAllForScope(context, scopeId)
        withTimeout(5_000) { while (notifications(scopeId).isNotEmpty()) delay(25) }
        NotificationCoordinator.flush(context, scopeId)
        application.chatCacheRepository.notificationTransaction {
            assertTrue(cards(scopeId).isEmpty())
            assertTrue(active(scopeId).isEmpty())
            assertNull(marker(scopeId, CHAT, 1001L, System.currentTimeMillis()))
        }
        // Encrypted markers still use the shared legacy preferences.
        val events = context.getSharedPreferences("message_notification_events", Context.MODE_PRIVATE)
        val keep = events.getStringSet("shown", emptySet()).orEmpty().filterNot {
            Uri.parse(it).pathSegments.firstOrNull() == scopeId
        }.toSet()
        assertTrue(events.edit().putStringSet("shown", keep).commit())
        global.socketBeacon = fixture.getString("beacon", "").orEmpty()
        global.userId = fixture.getLong("user", 0)
        global.notificationsEnabled = fixture.getBoolean("enabled", true)
        assertTrue(global.sharedPreferences.edit().commit())
        assertTrue(fixture.edit().clear().commit())
    }

    companion object {
        private const val CHAT = "cold-notification-chat"
        private const val TEST_USER = Long.MAX_VALUE - 11
    }
}
