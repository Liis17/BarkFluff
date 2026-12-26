package com.barkfluff.client.chatlist

import barkfluff.shared.Shared
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageRowProjector
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.chat.messageChronologicalOrder
import com.barkfluff.client.history.ChatHistoryTimeline
import com.barkfluff.client.history.HistoryChatKey
import com.barkfluff.client.history.HistoryReplyPreviews
import com.barkfluff.client.history.HistorySyncPort
import com.barkfluff.client.history.HistoryTargetLookup
import com.barkfluff.client.history.HistoryValidationOutcome
import com.barkfluff.client.history.MessageHistoryStore
import com.barkfluff.client.history.RegularHistorySlots
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException

internal const val CHAT_PREVIEW_LIMIT = 30

/**
 * Сохранённые сообщения для предпросмотра чата. Работает только с локальными хранилищами: предпросмотр
 * не синхронизирует историю и не запрашивает прочтения.
 */
internal class ChatPreviewHistory(
    private val currentScope: () -> CacheScope?,
    private val historyStore: suspend (CacheScope) -> MessageHistoryStore?,
    private val latestMessages: suspend (CacheScope, String, Int) -> List<Shared.Message>,
) {
    /** Последние сообщения по возрастанию; null, если аккаунта нет или он сменился во время чтения. */
    suspend fun load(chatId: String): List<Shared.Message>? {
        val scope = currentScope() ?: return null
        val chat = HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_REGULAR)
        val store = localOrNull { historyStore(scope) }
        val slots = store?.let { localOrNull { cachedSlots(chat, it) } }.orEmpty()
        val saved = localOrNull { latestMessages(scope, chatId, CHAT_PREVIEW_LIMIT) }.orEmpty()
        val messages = mergePreviewMessages(slots, saved)
        val result = store?.let { localOrNull { withReplyPreviews(chat, it, messages) } } ?: messages
        return result.takeIf { currentScope() == scope }
    }

    private suspend fun cachedSlots(chat: HistoryChatKey, store: MessageHistoryStore): List<Shared.Message>? =
        ChatHistoryTimeline(chat, store, OfflineSync, offlineLookup, RegularHistorySlots).cached()?.messages

    /**
     * Чанки не хранят превью ответа: оно собирается из сохранённого оригинала. Встроенное превью полнее,
     * но могло устареть: если оригинал с тех пор удалён, его текст не показывается.
     */
    private suspend fun withReplyPreviews(
        chat: HistoryChatKey,
        store: MessageHistoryStore,
        messages: List<Shared.Message>,
    ): List<Shared.Message> {
        val previews = HistoryReplyPreviews(chat, store, offlineLookup)
        return messages.map { message ->
            val originalId = message.replyToMessageId.takeIf { it > 0L } ?: message.replyTo.messageId
            val local = previews.resolve(originalId)
            if (local == null || message.hasReplyTo() && !local.isDeleted) message
            else message.toBuilder().setReplyTo(local).build()
        }
    }

    private suspend fun <T> localOrNull(read: suspend () -> T?): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private val offlineLookup = HistoryTargetLookup<Shared.Message> {
        Result.failure(IllegalStateException("Chat preview is offline"))
    }

    private object OfflineSync : HistorySyncPort {
        override suspend fun await(chat: HistoryChatKey): Result<Unit> =
            Result.failure(IllegalStateException("Chat preview is offline"))

        override suspend fun validateChunk(chat: HistoryChatKey, chunkId: Long) = HistoryValidationOutcome.UNAVAILABLE
    }
}

/**
 * Окно чанков авторитетно в своих границах, поэтому из [saved] берутся только строки новее его хвоста
 * (например, сообщение из push). Удалённое в чанках сообщение не возвращается из [saved].
 */
internal fun mergePreviewMessages(
    slots: List<Shared.Message>,
    saved: List<Shared.Message>,
): List<Shared.Message> {
    // Новизну и лимит определяет ID, а не время: у сообщения из push время получения по часам устройства.
    val tailId = slots.maxOfOrNull { it.id }
    val newer = saved.filter { tailId == null || it.id > tailId }
    return (slots + newer)
        .filterNot { it.isDeleted }
        .sortedBy { it.id }
        .takeLast(CHAT_PREVIEW_LIMIT)
        .sortedWith(messageChronologicalOrder)
}

/** Строки предпросмотра. Прочтений в чанках нет, поэтому статус своих сообщений не показывается. */
internal fun chatPreviewRows(
    messages: List<Shared.Message>,
    dateText: (LocalDate) -> String,
    zone: ZoneId = ZoneId.systemDefault(),
): List<MessageItem> {
    val rows = mutableListOf<MessageItem>()
    var lastDate: LocalDate? = null
    messages.forEach { message ->
        val date = Instant.ofEpochSecond(message.sentAt.seconds).atZone(zone).toLocalDate()
        if (date != lastDate) {
            rows += MessageItem.createDateSeparator(dateText(date))
            lastDate = date
        }
        rows += MessageItem(
            messageId = message.id,
            senderId = message.senderId,
            senderUuid = message.senderUuid,
            text = message.content.text,
            timestamp = message.sentAt.seconds * 1000,
            attachments = message.content.attachmentsList.map { it.withoutPreviewUrl() },
            replyTo = if (message.hasReplyTo()) message.replyTo else null,
            replyQuote = if (message.hasReplyQuote()) message.replyQuote else null,
            type = if (message.type == Shared.MessageContentType.SYSTEM) MessageType.SYSTEM else MessageType.MESSAGE,
            isEdited = message.isEdited,
        )
    }
    return MessageRowProjector().project(rows, includeFooter = false)
}

/** Без ссылки адаптер берёт превью только из кеша; в пересланном сообщении вложения лежат глубже. */
private fun Shared.MessageAttachment.withoutPreviewUrl(): Shared.MessageAttachment {
    val builder = toBuilder().clearPreviewUrl()
    if (hasForwardedMessage()) {
        val nested = forwardedMessage.attachmentsList.map { it.withoutPreviewUrl() }
        builder.setForwardedMessage(forwardedMessage.toBuilder().clearAttachments().addAllAttachments(nested))
    }
    return builder.build()
}
