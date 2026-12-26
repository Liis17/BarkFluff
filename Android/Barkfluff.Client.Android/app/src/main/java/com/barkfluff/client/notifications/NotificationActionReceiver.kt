package com.barkfluff.client.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.core.app.RemoteInput
import com.barkfluff.client.R
import com.barkfluff.client.di.OutgoingQueueEntryPoint
import com.barkfluff.client.send.NotificationReplyMetadata
import com.barkfluff.client.send.SendJob
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.AppLockEntryPoint
import com.barkfluff.client.security.NotificationActionRoute
import com.barkfluff.client.security.NotificationActionRoutingPolicy
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class MessageNotificationTarget(
    val scopeId: String,
    val kind: String,
    val chatId: String,
    val eventId: String,
    val threadId: String = chatId,
    val generation: Long = 0,
)

data class RegularNotificationInput(
    val scopeId: String,
    val chatId: String,
    val messageId: Long,
    val senderId: Long,
    val senderName: String,
    val chatTitle: String,
    val isGroupChat: Boolean,
    val timestampMillis: Long,
    val text: String,
    val attachmentKind: String = "",
    val attachmentCount: Int = 1,
    val senderNameIsFallback: Boolean = false,
    val chatTitleIsFallback: Boolean = false,
    val contentIsComplete: Boolean = true,
    val historyRevision: Long = 0,
    val editedAtMillis: Long = 0,
    val fileId: String = "",
    val previewFileId: String = "",
    val originServer: String = "",
    val attachmentSize: Long = 0,
)

/** Only accepts text into the durable outbox; all network work belongs to the worker. */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val target = NotificationHelper.currentTarget(context, intent) ?: return
        when (intent.action) {
            NotificationHelper.ACTION_HIDE -> NotificationHelper.hideEncryptedNotification(context, target)
            NotificationHelper.ACTION_DISMISSED -> {
                if (target.kind !in setOf(NotificationHelper.KIND_REGULAR, NotificationHelper.KIND_SUMMARY)) return
                val result = goAsync()
                NotificationCoordinator.dismiss(context, target) { result?.finish() }
            }
            NotificationHelper.ACTION_REPLY -> {
                if (target.kind != NotificationHelper.KIND_REGULAR ||
                    (target.eventId.toLongOrNull() ?: 0) <= 0 || replyText(intent).isNullOrBlank()) return
                when (NotificationActionRoutingPolicy.route(
                    locked = AppLockGate.blocksSensitiveAction(context, AppLockEntryPoint.NOTIFICATION_REPLY),
                    validTarget = true,
                )) {
                    NotificationActionRoute.REJECT -> return
                    NotificationActionRoute.STORE_FOR_UNLOCK_CONFIRMATION -> {
                        val pendingId = PendingNotificationActionStore.save(
                            context, target, NotificationHelper.ACTION_REPLY, replyText(intent),
                        ) ?: return
                        NotificationHelper.showPendingUnlockAction(context, pendingId)
                        return
                    }
                    NotificationActionRoute.EXECUTE -> Unit
                }
                val pendingResult = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        acceptReply(context.applicationContext, intent, deferIfLocked = true)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    internal suspend fun acceptReply(
        context: Context,
        intent: Intent,
        deferIfLocked: Boolean = false,
        enqueue: suspend (SendJob) -> List<String> = { request ->
            EntryPointAccessors.fromApplication(context.applicationContext, OutgoingQueueEntryPoint::class.java)
                .outgoingMessageQueue().enqueue(request)
        }
    ): Boolean {
        val target = NotificationHelper.currentTarget(context, intent) ?: return false
        if (target.kind != NotificationHelper.KIND_REGULAR) return false
        val messageId = target.eventId.toLongOrNull()?.takeIf { it > 0 } ?: return false
        val text = replyText(intent)?.takeIf(String::isNotBlank) ?: return false
        if (AppLockGate.blocksSensitiveAction(context, AppLockEntryPoint.NOTIFICATION_REPLY)) {
            if (!deferIfLocked) return false
            val pendingId = PendingNotificationActionStore.save(
                context, target, NotificationHelper.ACTION_REPLY, text,
            ) ?: return false
            NotificationHelper.showPendingUnlockAction(context, pendingId)
            return true
        }
        val pendingActionId = intent.getStringExtra(NotificationActionActivity.EXTRA_PENDING_ACTION_ID)
        val operationId = pendingActionId?.let {
            PendingNotificationActionStore.matchingReplyId(context, it, target, text) ?: return false
        }
        try {
            enqueue(SendJob(target.chatId, target.chatId, text, emptyList(),
                replyId = 0, draftGeneration = null,
                notificationReply = NotificationReplyMetadata(target.scopeId, messageId, operationId)))
            withContext(Dispatchers.IO) { NotificationCoordinator.flush(context, target.scopeId) }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("NotificationReply", "Unable to accept reply: ${e::class.java.simpleName}")
            if (NotificationHelper.currentTarget(context, intent) != null) {
                withContext(Dispatchers.Main) {
                    NotificationHelper.showReplyError(context, target)
                    val strings = NotificationHelper.localizedContext(context)
                    Toast.makeText(strings, strings.getString(R.string.notification_reply_failed), Toast.LENGTH_LONG).show()
                }
            }
            return false
        }
    }

    internal fun replyText(intent: Intent) = intent.getStringExtra(NotificationActionActivity.EXTRA_REPLY_TEXT)
        ?: RemoteInput.getResultsFromIntent(intent)?.getCharSequence(NotificationHelper.REPLY_INPUT_KEY)?.toString()
}
