package com.barkfluff.client.history

import barkfluff.shared.Shared
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Превью ответа не сохраняется внутри чанка: оно строится из текущего оригинала. Оригинал берётся из кеша;
 * если его там нет, выполняется дедуплицированный lookup по ID, не более [maxConcurrent] одновременно.
 *
 * Удалённый оригинал (tombstone или «не найден» на сервере) не раскрывает прежний текст. Временная ошибка
 * lookup не означает удаление: результата нет, и повторный запрос пойдёт снова. Превью живёт в памяти
 * и сбрасывается вместе с [reset].
 */
class HistoryReplyPreviews(
    private val chat: HistoryChatKey,
    private val store: MessageHistoryStore,
    private val lookup: HistoryTargetLookup,
    maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
) {
    private val gate = Semaphore(maxConcurrent)
    private val mutex = Mutex()
    private val resolved = mutableMapOf<Long, Shared.ReplyInfo>()
    private val inFlight = mutableMapOf<Long, CompletableDeferred<Shared.ReplyInfo?>>()
    private var generation = 0L

    /** Сбрасывает превью и отпускает ожидающих (их результат — null). Вызывается при выходе или смене чата. */
    suspend fun reset() {
        val waiting = mutex.withLock {
            generation++
            resolved.clear()
            inFlight.values.toList().also { inFlight.clear() }
        }
        waiting.forEach { it.complete(null) }
    }

    /** Превью ответа на [originalId]; null, если его пока не удалось получить. */
    suspend fun resolve(originalId: Long): Shared.ReplyInfo? {
        if (originalId <= 0L) return null
        val (deferred, owner) = mutex.withLock {
            resolved[originalId]?.let { return it }
            inFlight[originalId]?.let { return@withLock it to false }
            CompletableDeferred<Shared.ReplyInfo?>().also { inFlight[originalId] = it } to true
        }
        if (!owner) return deferred.await()

        val startedAt = mutex.withLock { generation }
        var result: Shared.ReplyInfo? = null
        try {
            result = load(originalId)
        } finally {
            mutex.withLock {
                if (startedAt == generation) {
                    result?.let { resolved[originalId] = it }
                    inFlight.remove(originalId)
                }
            }
            deferred.complete(result)
        }
        return result
    }

    private suspend fun load(originalId: Long): Shared.ReplyInfo? {
        store.findMessage(chat, originalId)?.let { return it.toReplyInfo() }
        return gate.withPermit {
            val lookupResult = lookup.around(originalId)
            if (lookupResult.isFailure) {
                if (lookupResult.exceptionOrNull() is CancellationException) throw lookupResult.exceptionOrNull()!!
                null
            } else {
                lookupResult.getOrThrow().firstOrNull { it.id == originalId }?.toReplyInfo()
                    ?: unavailableReply(originalId)
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT = 2
        const val REPLY_PREVIEW_CHARS = 200

        /** Оригинал удалён или недоступен: показываем только факт, без текста и автора. */
        internal fun unavailableReply(messageId: Long): Shared.ReplyInfo =
            Shared.ReplyInfo.newBuilder().setMessageId(messageId).setIsDeleted(true).build()
    }
}

/** Превью из сохранённого оригинала. Tombstone не раскрывает текст и вложения. */
internal fun Shared.Message.toReplyInfo(): Shared.ReplyInfo {
    val builder = Shared.ReplyInfo.newBuilder()
        .setMessageId(id)
        .setSenderId(senderId)
        .setFederatedMessageId(federatedId)
        .setIsDeleted(isDeleted)
    if (!isDeleted) {
        builder.setTextPreview(content.text.take(HistoryReplyPreviews.REPLY_PREVIEW_CHARS))
        content.attachmentsList.firstOrNull()?.let { builder.setFirstAttachmentType(it.type) }
    }
    return builder.build()
}
