package com.barkfluff.client.notifications

import android.content.Context
import android.util.Log
import barkfluff.shared.Shared
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.PushRegistration
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.grpc.TokenCoordinator
import com.barkfluff.client.grpc.TokenValidity
import com.barkfluff.client.history.MessageHistoryRemote
import com.barkfluff.client.history.MessageHistoryUnsupportedException
import com.barkfluff.client.history.NotificationReconciliation
import com.barkfluff.client.history.notificationReadStates
import com.barkfluff.client.history.reconcileNotificationContent
import com.barkfluff.client.repository.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One consumer for FCM loss and all Updates subscriptions. While an RPC is in progress,
 * an arbitrary number of reconnects schedules at most one more pass. */
class NotificationSync(
    private val context: Context,
    applicationScope: CoroutineScope,
    private val tokens: TokenCoordinator,
    private val remote: MessageHistoryRemote,
    private val chats: ChatRepository,
    private val directory: ChatDirectoryGateway,
) {
    private val params = GlobalParam(context)
    private val reconciliation = NotificationReconciliation({ PushRegistration.current(params) }, ::scan)
    private val requests = Channel<Unit>(Channel.CONFLATED)

    init {
        applicationScope.launch(Dispatchers.IO) {
            for (ignored in requests) {
                delay(350)
                requests.tryReceive()
                reconcile()
            }
        }
    }

    fun request() {
        requests.trySend(Unit)
    }

    /** A worker from a previous login must not act on the new owner's notifications. */
    internal suspend fun reconcile(expectedId: String? = null): Boolean =
        reconciliation.runForOwner(expectedId) { PushRegistration.current(params) }

    private suspend fun scan(registration: PushRegistration): Boolean {
        val scope = registration.owner.scopeId
        val active = NotificationCoordinator.reconciliationTargets(context, scope) { registration.isCurrent(params) }
        if (active.isEmpty() || !registration.isCurrent(params)) return true
        when (withTimeoutOrNull(4_000) { tokens.validity() }) {
            TokenValidity.VALID -> Unit
            TokenValidity.UNAVAILABLE, null -> return false
            else -> return true
        }
        var complete = true
        for ((chatId, targets) in active) {
            if (!registration.isCurrent(params)) return true
            if (!reconcileChat(registration, chatId, targets)) complete = false
        }
        return complete
    }

    private suspend fun reconcileChat(
        registration: PushRegistration, chatId: String, targets: Map<Long, Long?>,
    ): Boolean {
        val ids = targets.keys
        val owner = registration.owner
        fun current() = registration.isCurrent(params)
        val states = try {
            notificationReadStates(chatId, ids, owner.userId, ::current, remote::readStates)
        } catch (_: MessageHistoryUnsupportedException) {
            null
        }
        if (!current()) return true
        if (states?.unavailable == true) {
            // Only retire IDs from this request. A newer message may already have restored access.
            NotificationCoordinator.applyReconciliation(context, owner.scopeId, chatId, ::current, ids)
            return true
        }
        if (states != null) {
            // Apply receipts before fetching text, while realtime timers may still be pending.
            NotificationCoordinator.applyReconciliation(
                context, owner.scopeId, chatId, ::current, states.read + states.missing, states.hiddenAtMillis,
            )
        }
        val removed = mutableSetOf<Long>()
        val edits = mutableListOf<RegularNotificationInput>()
        val complete = reconcileNotificationContent(targets, states, ::current, { anchor, before ->
            chats.loadMessages(chatId, anchor, offsetBefore = before).getOrNull()
        }) { message ->
            when {
                message.isDeleted || owner.userId in message.readByList -> removed += message.id
                states != null && states.hiddenAtMillis > 0 && message.sentAt.notificationMillis() <= states.hiddenAtMillis -> Unit
                message.isEdited || message.hasEditedAt() || message.historyRevision > 0 ->
                    edits += message.notificationInput(context, owner.scopeId, chatId)
            }
        }
        NotificationCoordinator.applyReconciliation(context, owner.scopeId, chatId, ::current, removed, edits = edits)
        return complete && (states == null || states.read.size + states.missing.size + states.unread.size == ids.size)
    }

    /** Never reuse names, URLs or text from an unsigned legacy delivery across account changes. */
    suspend fun verifyLegacy(
        registration: PushRegistration, chatId: String, messageId: Long, senderId: Long,
    ): Shared.Message? = withTimeoutOrNull(5_000) {
        val owner = registration.owner
        fun current() = registration.isCurrent(params)
        if (!current() || !tokens.ensureValid() || !current()) return@withTimeoutOrNull null
        val states = try {
            notificationReadStates(chatId, setOf(messageId), owner.userId, ::current, remote::readStates)
        } catch (_: MessageHistoryUnsupportedException) {
            if (!current() || directory.chat(chatId).getOrNull()?.chatType != Shared.ChatType.CHAT_TYPE_REGULAR) {
                return@withTimeoutOrNull null
            }
            null
        }
        if (!current() || (states != null && messageId !in states.unread)) return@withTimeoutOrNull null
        chats.loadMessages(chatId, messageId, offsetBefore = 1).getOrNull()?.singleOrNull {
            it.id == messageId && it.senderId == senderId && !it.isDeleted &&
                (states == null || states.hiddenAtMillis == 0L || it.sentAt.notificationMillis() > states.hiddenAtMillis) &&
                owner.userId !in it.readByList && it.senderId != owner.userId && current()
        }
    }
}

/** A timeout or exception can bypass the normal ownership check at the end of a scan. */
internal suspend fun NotificationReconciliation.runForOwner(
    expectedId: String?, current: () -> PushRegistration?,
): Boolean {
    val complete = try {
        run(expectedId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("NotificationSync", "Reconciliation failed: ${error.javaClass.simpleName}")
        false
    }
    if (complete || expectedId == null) return complete
    return try {
        current()?.id != expectedId
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false // Ownership could not be verified. Let the worker check again.
    }
}
