package com.barkfluff.client.notifications

import com.barkfluff.client.cache.NotificationCardEntity
import com.barkfluff.client.cache.NotificationIdEntity
import org.json.JSONArray
import org.json.JSONObject

internal const val MARKER_TTL = 28L * 24 * 60 * 60 * 1000
internal const val HISTORY_LIMIT = 25

internal data class NotificationLine(
    val input: RegularNotificationInput,
    val generation: Long,
    val operation: String = "",
    val status: String = "",
) {
    fun json() = input.json().put("generation", generation).put("operation", operation).put("status", status)
}

internal data class NotificationCard(
    val scopeId: String,
    val chatId: String,
    val generation: Long = 0,
    val cutoff: Long = 0,
    val lastAlert: Long = 0,
    val hiddenAt: Long = 0,
    val readThrough: Long = 0,
    val expiresAt: Long = 0,
    val ids: Map<Long, NotificationIdEntity> = emptyMap(),
    val history: List<NotificationLine> = emptyList(),
) {
    val visible get() = generation > 0
    val incomingCount get() = ids.size
    val attachment get() = history.lastOrNull {
        it.operation.isEmpty() && (it.input.fileId.isNotBlank() || it.input.previewFileId.isNotBlank())
    }

    fun accepts(input: RegularNotificationInput, now: Long) =
        input.scopeId == scopeId && input.chatId == chatId && input.messageId > 0 &&
            (expiresAt <= now || (input.messageId > readThrough && input.timestampMillis > hiddenAt))

    fun append(input: RegularNotificationInput, next: Long, now: Long, alert: Boolean): NotificationCard {
        if (input.messageId in ids) return update(input, false)
        val entry = NotificationIdEntity(scopeId, chatId, input.messageId, input.timestampMillis, next)
        return copy(
            generation = next,
            cutoff = maxOf(cutoff, input.messageId),
            ids = ids + (entry.messageId to entry),
            history = bounded(history + NotificationLine(input, next)),
            lastAlert = if (alert) now else lastAlert,
        )
    }

    fun update(input: RegularNotificationInput, edit: Boolean) = copy(history = history.map { line ->
        if (line.input.messageId != input.messageId || line.operation.isNotEmpty()) line
        else line.copy(input = line.input.merge(input, edit))
    })

    fun reply(operation: String, body: String, status: String?, onlyIfPresent: Boolean, now: Long): NotificationCard {
        val old = history.find { it.operation == operation }
        if (!visible || (old == null && (onlyIfPresent || status == null))) return this
        val other = history.filterNot { it.operation == operation }
        if (status == null) return retain(ids, other, now)
        val line = old ?: NotificationLine(
            RegularNotificationInput(scopeId, chatId, 0, 0, "", "", false, now, body.take(512)),
            generation, operation,
        )
        return copy(history = bounded(other + line.copy(status = status)))
    }

    fun remove(removed: Set<Long>, now: Long, removeReply: (NotificationLine) -> Boolean = { false }) =
        retain(ids - removed, history.filterNot {
            if (it.operation.isEmpty()) it.input.messageId in removed else removeReply(it)
        }, now)

    fun hideThrough(boundary: Long, now: Long): NotificationCard {
        if (expiresAt > now && boundary <= hiddenAt) return this
        val removed = ids.filterValues { it.sentAt <= boundary }.keys
        return remove(removed, now) { it.input.timestampMillis <= boundary }.copy(
            hiddenAt = boundary, expiresAt = now + MARKER_TTL,
            readThrough = if (expiresAt > now) readThrough else 0,
        )
    }

    fun dismiss(throughGeneration: Long, throughId: Long, now: Long): NotificationCard {
        if (throughGeneration <= 0) return this
        val removed = ids.values.filter { it.generation <= throughGeneration && it.messageId <= throughId }
        return remove(removed.mapTo(hashSetOf()) { it.messageId }, now) { it.generation <= throughGeneration }
    }

    private fun retain(remaining: Map<Long, NotificationIdEntity>, lines: List<NotificationLine>, now: Long) =
        if (remaining.isEmpty() && lines.isEmpty()) {
            copy(generation = 0, cutoff = 0, ids = emptyMap(), history = emptyList(),
                expiresAt = maxOf(expiresAt, now + MARKER_TTL))
        } else copy(ids = remaining, history = lines)

    fun entity() = NotificationCardEntity(
        scopeId, chatId, generation, cutoff, lastAlert, hiddenAt, readThrough, expiresAt,
        JSONArray().apply { history.forEach { put(it.json()) } }.toString(),
    )

    companion object {
        private fun bounded(lines: List<NotificationLine>) = lines.sortedWith(
            compareBy<NotificationLine> { it.input.timestampMillis }.thenBy { it.input.messageId }
        ).takeLast(HISTORY_LIMIT)

        fun restore(card: NotificationCardEntity, ids: List<NotificationIdEntity>): NotificationCard {
            val history = JSONArray(card.history)
            return NotificationCard(
                card.scopeId, card.chatId, card.generation, card.cutoff, card.lastAlert,
                card.hiddenAt, card.readThrough, card.expiresAt, ids.associateBy { it.messageId },
                List(history.length()) { index ->
                    val row = history.getJSONObject(index)
                    NotificationLine(row.input(card.scopeId, card.chatId), row.getLong("generation"),
                        row.optString("operation"), row.optString("status"))
                },
            )
        }
    }
}

internal fun RegularNotificationInput.merge(other: RegularNotificationInput, edit: Boolean): RegularNotificationInput {
    val version = compareValuesBy(other, this, { it.historyRevision }, { it.editedAtMillis })
    val replace = version > 0 || (version == 0 && when {
        !contentIsComplete && other.contentIsComplete -> true
        edit -> historyRevision == 0L && editedAtMillis == 0L
        !contentIsComplete -> other.text.length > text.length
        else -> false
    })
    val sender = if ((senderNameIsFallback || senderName.isBlank()) && !other.senderNameIsFallback) other else this
    val chat = if ((chatTitleIsFallback || chatTitle.isBlank()) && !other.chatTitleIsFallback) other else this
    val content = if (replace) other else this
    val fillFiles = version == 0 && !edit && content.fileId.isBlank() && other.fileId.isNotBlank()
    return content.copy(
        senderId = senderId.takeIf { it > 0 } ?: other.senderId,
        senderName = sender.senderName, senderNameIsFallback = sender.senderNameIsFallback,
        chatTitle = chat.chatTitle, chatTitleIsFallback = chat.chatTitleIsFallback, isGroupChat = chat.isGroupChat,
        timestampMillis = timestampMillis,
        fileId = if (fillFiles) other.fileId else content.fileId,
        previewFileId = if (fillFiles) other.previewFileId else content.previewFileId,
        originServer = if (fillFiles) other.originServer else content.originServer,
        attachmentSize = if (fillFiles) other.attachmentSize else content.attachmentSize,
    )
}

internal fun RegularNotificationInput.json() = JSONObject()
    .put("id", messageId).put("sender", senderId).put("name", senderName).put("title", chatTitle)
    .put("group", isGroupChat).put("sent", timestampMillis).put("text", text)
    .put("kind", attachmentKind).put("count", attachmentCount).put("fallback", senderNameIsFallback)
    .put("fallbackTitle", chatTitleIsFallback).put("complete", contentIsComplete)
    .put("revision", historyRevision).put("edited", editedAtMillis).put("file", fileId)
    .put("preview", previewFileId).put("origin", originServer).put("size", attachmentSize)

internal fun JSONObject.input(scope: String, chat: String) = RegularNotificationInput(
    scope, chat, getLong("id"), optLong("sender"), optString("name"), optString("title"),
    optBoolean("group"), getLong("sent"), optString("text"), optString("kind"), optInt("count", 1),
    optBoolean("fallback"), optBoolean("fallbackTitle"), optBoolean("complete", true),
    optLong("revision"), optLong("edited"), optString("file"), optString("preview"),
    optString("origin"), optLong("size"),
)

internal fun shouldAlert(lastAlert: Long, now: Long) = lastAlert == 0L || now < lastAlert || now - lastAlert >= 5_000

internal data class NotificationGroup(val count: Int, val chats: Int, val generation: Long) {
    val grouped get() = chats >= 2

    companion object {
        fun from(cards: Collection<NotificationCard>): NotificationGroup {
            val incoming = cards.filter { it.visible && it.incomingCount > 0 }
            return NotificationGroup(incoming.sumOf { it.incomingCount }, incoming.size,
                incoming.maxOfOrNull { it.generation } ?: 0)
        }
    }
}
