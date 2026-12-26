package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.shared.Shared
import com.google.protobuf.Timestamp
import io.grpc.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Missing legacy timestamps cannot be replaced by local delivery time on a replay. */
fun Timestamp.notificationHiddenAt(): Long? {
    if (seconds !in 0..253402300799L || nanos !in 0..999_999_999) return null
    return (seconds * 1_000 + nanos / 1_000_000).takeIf { it > 0 }
}

/** Only IDs in a validated snapshot have authoritative read/deletion state. */
data class NotificationReadStates(
    val read: Set<Long> = emptySet(),
    val missing: Set<Long> = emptySet(),
    val unread: Set<Long> = emptySet(),
    val unavailable: Boolean = false,
    val hiddenAtMillis: Long = 0,
    val revisions: Map<Long, Long> = emptyMap(),
    val edited: Set<Long> = emptySet(),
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
    var hiddenAtMillis = 0L
    val revisions = mutableMapOf<Long, Long>()
    val edited = mutableSetOf<Long>()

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
                hiddenAtMillis = maxOf(hiddenAtMillis, response.hiddenAt.notificationHiddenAt() ?: 0L)
                missing += absent
                for (state in response.readStatesList) {
                    val id = state.messageId
                    if (userId in state.readByList) {
                        read += id
                    } else {
                        unread += id
                        if (state.hasHistoryRevision()) revisions[id] = state.historyRevision
                        if (state.isEdited) edited += id
                    }
                }
            }
            else -> Unit
        }
    }

    for (part in ids.filter { it > 0 }.chunked(HistoryLimits.MAX_READ_STATE_IDS)) batch(part)
    return when {
        !current() -> NotificationReadStates()
        unavailable -> NotificationReadStates(unavailable = true)
        else -> NotificationReadStates(read, missing, unread, hiddenAtMillis = hiddenAtMillis, revisions = revisions, edited = edited)
    }
}

/**
 * Fetch only displayed or pending rows with newer content. A page may cover several edits.
 * Legacy nodes lack version hints, so probe a single window and never infer deletion from it.
 */
suspend fun reconcileNotificationContent(
    targets: Map<Long, Long?>,
    states: NotificationReadStates?,
    current: () -> Boolean,
    fetch: suspend (anchor: Long, offsetBefore: Int) -> List<Shared.Message>?,
    apply: (Shared.Message) -> Unit,
): Boolean {
    val changed = mutableSetOf<Long>()
    val legacy = mutableSetOf<Long>()
    for ((id, local) in targets) {
        if (states != null && id !in states.unread) continue
        val revision = states?.revisions?.get(id)
        when {
            states == null -> legacy += id // No read-state RPC. Also check read_by for older rows.
            local == null -> continue
            revision == null -> legacy += id
            revision > local || (local == 0L && id in states.edited) -> changed += id
        }
    }

    var complete = true
    // The card stores 25 text rows. Bound the work even with a burst of additional pending IDs.
    repeat(25) {
        val anchor = changed.maxOrNull() ?: legacy.maxOrNull() ?: return complete
        if (!current()) return false
        val before = if (changed.size + legacy.size > 1) 24 else 1
        val page = withTimeoutOrNull(4_000) { fetch(anchor, before) }
        if (!current()) return false
        if (page == null) complete = false
        for (message in page.orEmpty()) {
            if (!changed.remove(message.id) && !legacy.remove(message.id)) continue
            if (!current()) return false
            apply(message)
        }
        if (changed.remove(anchor)) complete = false
        legacy.clear()
        if (page == null) return false
    }
    return complete && changed.isEmpty()
}
