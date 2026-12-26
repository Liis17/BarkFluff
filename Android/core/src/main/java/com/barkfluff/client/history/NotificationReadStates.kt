package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.shared.Shared
import io.grpc.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Only IDs in a validated snapshot have authoritative read/deletion state. */
data class NotificationReadStates(
    val read: Set<Long> = emptySet(),
    val missing: Set<Long> = emptySet(),
    val unread: Set<Long> = emptySet(),
    val unavailable: Boolean = false,
)

/** A failed sub-batch has no effect on other IDs. Older servers can confirm individual
 * reads through ListMessages, but absence from a history page never proves deletion. */
suspend fun notificationReadStates(
    chatId: String,
    ids: Set<Long>,
    userId: Long,
    current: () -> Boolean,
    fetch: suspend (HistoryChatKey, List<Long>) -> GetMessageReadStatesResponse,
): NotificationReadStates {
    val chat = HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_REGULAR)
    val read = mutableSetOf<Long>()
    val missing = mutableSetOf<Long>()
    val unread = mutableSetOf<Long>()
    var unavailable = false

    suspend fun batch(requested: List<Long>) {
        if (unavailable || !current()) return
        val response = try {
            withTimeoutOrNull(4_000) { fetch(chat, requested) } ?: return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (unsupported: MessageHistoryUnsupportedException) {
            throw unsupported
        } catch (error: Exception) {
            if (Status.fromThrowable(error).code == Status.Code.RESOURCE_EXHAUSTED && requested.size > 1) {
                val half = requested.size / 2
                batch(requested.take(half))
                batch(requested.drop(half))
            }
            return
        }
        if (!current() || !response.chatId.equals(chatId, ignoreCase = true) || response.chatType != chat.chatType) return
        when (response.result) {
            MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNAVAILABLE -> unavailable = true
            MessageHistoryResult.MESSAGE_HISTORY_RESULT_SNAPSHOT -> {
                val absent = requested.toMutableSet()
                if (response.readStatesList.any { !absent.remove(it.messageId) }) return
                missing += absent
                for (state in response.readStatesList) {
                    if (userId in state.readByList) read += state.messageId else unread += state.messageId
                }
            }
            else -> Unit
        }
    }

    for (part in ids.filter { it > 0 }.chunked(HistoryLimits.MAX_READ_STATE_IDS)) batch(part)
    return when {
        !current() -> NotificationReadStates()
        unavailable -> NotificationReadStates(unavailable = true)
        else -> NotificationReadStates(read, missing, unread)
    }
}
