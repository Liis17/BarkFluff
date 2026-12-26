package com.barkfluff.client.notifications

import android.content.Context
import android.util.Log
import barkfluff.shared.Shared
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.PushRegistration
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.grpc.TokenCoordinator
import com.barkfluff.client.history.MessageHistoryRemote
import com.barkfluff.client.history.MessageHistoryUnsupportedException
import com.barkfluff.client.history.notificationReadStates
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
    private val requests = Channel<Unit>(Channel.CONFLATED)

    init {
        applicationScope.launch(Dispatchers.IO) {
            for (ignored in requests) {
                delay(350)
                requests.tryReceive()
                try {
                    val registration = PushRegistration.current(params) ?: continue
                    val active = NotificationCoordinator.activeIds(context, registration.owner.scopeId)
                    if (active.isEmpty() || withTimeoutOrNull(4_000) { tokens.ensureValid() } != true) continue
                    for ((chatId, ids) in active) {
                        if (!registration.isCurrent(params)) break
                        reconcileChat(registration, chatId, ids)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("NotificationSync", "Reconciliation failed: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    fun request() {
        requests.trySend(Unit)
    }

    private suspend fun reconcileChat(registration: PushRegistration, chatId: String, ids: Set<Long>) {
        val owner = registration.owner
        fun current() = registration.isCurrent(params)
        val states = try {
            notificationReadStates(chatId, ids, owner.userId, ::current, remote::readStates)
        } catch (_: MessageHistoryUnsupportedException) {
            null
        }
        if (!current()) return
        if (states?.unavailable == true) {
            // Only retire IDs from this request. A newer message may already have restored access.
            NotificationCoordinator.read(context, owner.scopeId, chatId, ids)
            return
        }
        if (states != null) {
            if (states.read.isNotEmpty()) NotificationCoordinator.read(context, owner.scopeId, chatId, states.read)
            for (id in states.missing) {
                if (!current()) return
                NotificationCoordinator.deleted(context, owner.scopeId, chatId, id)
            }
        }
        // The read-state RPC contains no content revision. Fetch one bounded window around
        // the latest surviving notification, including on nodes without the read-state RPC.
        val candidates = states?.unread ?: ids
        val anchor = candidates.maxOrNull() ?: return
        if (!current()) return
        val messages = withTimeoutOrNull(4_000) {
            chats.loadMessages(chatId, anchor, offsetBefore = (candidates.size - 1).coerceIn(1, 49)).getOrNull()
        } ?: return
        val read = mutableSetOf<Long>()
        for (message in messages) {
            if (message.id !in candidates) continue
            if (!current()) return
            when {
                message.isDeleted -> NotificationCoordinator.deleted(context, owner.scopeId, chatId, message.id)
                owner.userId in message.readByList -> read += message.id
                message.isEdited || message.hasEditedAt() || message.historyRevision > 0 ->
                    NotificationCoordinator.edited(context, message.notificationInput(context, owner.scopeId, chatId))
            }
        }
        if (read.isNotEmpty() && current()) NotificationCoordinator.read(context, owner.scopeId, chatId, read)
    }

    /** Never reuse names, URLs or text from an unsigned legacy delivery across account changes. */
    suspend fun verifyLegacy(
        registration: PushRegistration, chatId: String, messageId: Long, senderId: Long,
    ): Shared.Message? = withTimeoutOrNull(5_000) {
        val owner = registration.owner
        fun current() = registration.isCurrent(params)
        if (!current() || !tokens.ensureValid() || !current()) return@withTimeoutOrNull null
        val visible = try {
            messageId in notificationReadStates(chatId, setOf(messageId), owner.userId, ::current, remote::readStates).unread
        } catch (_: MessageHistoryUnsupportedException) {
            current() && directory.chat(chatId).getOrNull()?.chatType == Shared.ChatType.CHAT_TYPE_REGULAR
        }
        if (!visible || !current()) return@withTimeoutOrNull null
        chats.loadMessages(chatId, messageId, offsetBefore = 1).getOrNull()?.singleOrNull {
            it.id == messageId && it.senderId == senderId && !it.isDeleted &&
                owner.userId !in it.readByList && it.senderId != owner.userId && current()
        }
    }
}
