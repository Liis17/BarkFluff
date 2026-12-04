package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.MessageHistoryChunkPart
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryFrame
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.shared.Shared

/** Что делать с чатом после очередного кадра. */
internal sealed interface PageStep {
    data object Pending : PageStep

    /** Страница завершена. [commit] = null — ревалидация без изменений или непримененной записи. */
    data class Done(val commit: HistoryPageCommit?, val nextChunkId: Long, val revision: Long) : PageStep

    /** Чат недоступен: очистить его кеш. */
    data object Unavailable : PageStep

    /** Другой scope или недопустимый anchor: очистить чат и повторить первичную синхронизацию. */
    data object Reset : PageStep

    /** Staging отброшен: ревизия сменилась или кадр устарел. Повтор без expected revision от того же anchor. */
    data object Restart : PageStep

    data object NotFormed : PageStep

    /** Изменение после snapshot: контента нет, staging уже отброшен; чат нужно пересверить. */
    data class Invalidated(val revision: Long) : PageStep
}

/**
 * Покадровый разбор одной страницы чата: частей чанков, порядка, границ и ревизии. Ничего не пишет в хранилище.
 * Частичные части живут только в памяти этого объекта: при обрыве потока записи не происходит.
 *
 * [validation] = true — разбор ответа ValidateMessageChunk для одного известного чанка [validationChunkId].
 */
internal class HistoryPageAccumulator(
    private val chat: HistoryChatKey,
    private val cursor: HistoryCursorRequest,
    private val anchor: HistoryAnchor?,
    private val validation: Boolean = false,
    private val validationChunkId: Long = 0L,
) {
    private var header: MessageHistoryFrame? = null
    private val completed = mutableListOf<HistoryChunk>()
    /** Anchor, подтверждённый UNCHANGED в sync: засчитан как первый чанк, содержимого в странице нет. */
    private var keptChunkId = 0L
    private var staging: Staging? = null
    private var finished = false

    private class Staging(
        val chunkId: Long,
        val hash: String,
        val first: Long,
        val last: Long,
    ) {
        var nextPart = 0
        val messages = mutableListOf<Shared.Message>()
        val privateMessages = mutableListOf<Shared.EncryptedMessage>()
    }

    fun accept(frame: MessageHistoryFrame): PageStep {
        if (frame.heartbeat) return PageStep.Pending
        if (frame.invalidated) {
            discardStaging()
            return PageStep.Invalidated(frame.revision)
        }
        if (finished) {
            // Завершающий пустой кадр после терминального результата допустим; контент — нет.
            if (frame.hasChunk()) throw MessageHistoryProtocolException("chunk after terminal result")
            return PageStep.Pending
        }
        return when (frame.result) {
            MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNAVAILABLE -> terminal(discard = true) { PageStep.Unavailable }
            MessageHistoryResult.MESSAGE_HISTORY_RESULT_RESET_REQUIRED -> terminal(discard = true) { PageStep.Reset }
            MessageHistoryResult.MESSAGE_HISTORY_RESULT_REVISION_CHANGED -> terminal(discard = true) { PageStep.Restart }
            MessageHistoryResult.MESSAGE_HISTORY_RESULT_NOT_FORMED -> {
                if (!validation) throw MessageHistoryProtocolException("NOT_FORMED outside validation")
                terminal(discard = true) { PageStep.NotFormed }
            }
            MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNCHANGED -> unchanged(frame)
            MessageHistoryResult.MESSAGE_HISTORY_RESULT_SNAPSHOT -> snapshot(frame)
            else -> throw MessageHistoryProtocolException("unknown history result ${frame.result}")
        }
    }

    private inline fun terminal(discard: Boolean, step: () -> PageStep): PageStep {
        if (discard) discardStaging()
        finished = true
        return step()
    }

    private fun discardStaging() {
        staging = null
        completed.clear()
        keptChunkId = 0L
        header = null
    }

    /**
     * UNCHANGED подтверждает хеш сохранённого чанка без содержимого. Validation принимает его только для
     * запрошенного чанка; sync — только для anchor первым в странице. Ничего не перезаписывается.
     */
    private fun unchanged(frame: MessageHistoryFrame): PageStep {
        if (!frame.hasChunk()) throw MessageHistoryProtocolException("UNCHANGED without chunk header")
        val part = frame.chunk
        if (part.partIndex != 0 || !part.lastPart) throw MessageHistoryProtocolException("UNCHANGED chunk is not a single part")
        if (part.messagesCount > 0 || part.privateMessagesCount > 0) throw MessageHistoryProtocolException("UNCHANGED carries content")
        if (validation) {
            if (part.chunkId != validationChunkId) throw MessageHistoryProtocolException("UNCHANGED chunk mismatch")
            if (!frame.complete) return PageStep.Pending
            finished = true
            return PageStep.Done(commit = null, nextChunkId = 0L, revision = frame.revision)
        }
        keepAnchorChunk(frame, part)
        if (!frame.complete) return PageStep.Pending
        return complete(frame)
    }

    /** Sync: совпавший с anchor хеш засчитывает его первым чанком страницы. Границы и scope обязаны совпасть. */
    private fun keepAnchorChunk(frame: MessageHistoryFrame, part: MessageHistoryChunkPart) {
        if (!cursor.hasCache || cursor.lastChunkId <= 0L || part.chunkId != cursor.lastChunkId) {
            throw MessageHistoryProtocolException("UNCHANGED outside anchor")
        }
        if (part.hash != cursor.lastChunkHash || part.chunkId > frame.lastFormedChunkId) {
            throw MessageHistoryProtocolException("UNCHANGED hash or anchor mismatch")
        }
        if (frame.scopeId != cursor.serverScopeId) throw MessageHistoryProtocolException("UNCHANGED scope mismatch")
        if (staging != null || completed.isNotEmpty() || keptChunkId != 0L) {
            throw MessageHistoryProtocolException("UNCHANGED after chunk content")
        }
        val (first, last) = expectedBounds(frame, part.chunkId)
        if (part.firstSequence != first || part.lastSequence != last) throw MessageHistoryProtocolException("UNCHANGED bounds mismatch")
        keptChunkId = part.chunkId
    }

    private fun snapshot(frame: MessageHistoryFrame): PageStep {
        if (frame.scopeId.isEmpty()) throw MessageHistoryProtocolException("snapshot without scope")
        if (frame.lastFormedChunkId != lastFormedChunkId(frame.highWaterSequence)) {
            throw MessageHistoryProtocolException("formed bounds mismatch")
        }
        val first = header
        if (first == null) {
            if (cursor.hasCache && anchor != null && anchor.serverScopeId != frame.scopeId) {
                return terminal(discard = true) { PageStep.Reset }
            }
            // Наблюдаемая ревизия не может откатываться. После Reset она сброшена, поэтому новый scope принимается.
            if (frame.revision < (anchor?.observedRevision ?: 0L)) {
                return terminal(discard = true) { PageStep.Restart }
            }
            header = frame
        } else if (first.scopeId != frame.scopeId ||
            first.revision != frame.revision ||
            first.highWaterSequence != frame.highWaterSequence ||
            first.lastFormedChunkId != frame.lastFormedChunkId
        ) {
            throw MessageHistoryProtocolException("mixed snapshot headers")
        }
        if (frame.hasChunk()) acceptPart(frame, frame.chunk)
        if (!frame.complete) return PageStep.Pending
        return complete(frame)
    }

    private fun acceptPart(frame: MessageHistoryFrame, part: MessageHistoryChunkPart) {
        val current = staging ?: openChunk(frame, part)
        if (part.partIndex != current.nextPart) throw MessageHistoryProtocolException("part order")
        if (part.hash != current.hash || part.firstSequence != current.first || part.lastSequence != current.last) {
            throw MessageHistoryProtocolException("part metadata changed")
        }
        when (chat.chatType) {
            Shared.ChatType.CHAT_TYPE_PRIVATE -> {
                if (part.messagesCount > 0) throw MessageHistoryProtocolException("regular payload in private chat")
                current.privateMessages.addAll(part.privateMessagesList)
            }
            else -> {
                if (part.privateMessagesCount > 0) throw MessageHistoryProtocolException("private payload in regular chat")
                current.messages.addAll(part.messagesList)
            }
        }
        current.nextPart++
        if (!part.lastPart) {
            staging = current
            return
        }
        staging = null
        completed += finalizeChunk(frame, current)
    }

    private fun openChunk(frame: MessageHistoryFrame, part: MessageHistoryChunkPart): Staging {
        if (part.partIndex != 0) throw MessageHistoryProtocolException("chunk must start at part 0")
        if (part.hash.isEmpty()) throw MessageHistoryProtocolException("chunk without hash")
        val id = part.chunkId
        if (validation) {
            if (id <= 0L || id != validationChunkId || completed.isNotEmpty()) {
                throw MessageHistoryProtocolException("validation chunk mismatch")
            }
        } else {
            checkChunkOrder(frame, id)
        }
        val (first, last) = expectedBounds(frame, id)
        if (part.firstSequence != first || part.lastSequence != last) {
            throw MessageHistoryProtocolException("chunk bounds mismatch")
        }
        return Staging(chunkId = id, hash = part.hash, first = first, last = last)
    }

    private fun checkChunkOrder(frame: MessageHistoryFrame, id: Long) {
        if (id < 0L) throw MessageHistoryProtocolException("negative chunk id")
        val previous = completed.lastOrNull()?.chunkId ?: keptChunkId.takeIf { it > 0L }
        if (previous == 0L) throw MessageHistoryProtocolException("chunk after tail")
        if (id == 0L) {
            val lastFormed = frame.lastFormedChunkId
            if (lastFormed > 0L && (previous ?: 0L) != lastFormed) throw MessageHistoryProtocolException("tail before formed chunk $lastFormed")
            return
        }
        if (id > frame.lastFormedChunkId) throw MessageHistoryProtocolException("chunk beyond last formed")
        val expected = previous?.let { it + 1 } ?: startChunkId(frame)
        if (id != expected) throw MessageHistoryProtocolException("chunk order: expected $expected got $id, completed=${completed.map { it.chunkId }}, cursorHasCache=${cursor.hasCache}, cursorLast=${cursor.lastChunkId}")
    }

    /** Anchor с hasCache=true пересылается первым, затем идут новые; без кеша — только последний сформированный. */
    private fun startChunkId(frame: MessageHistoryFrame): Long =
        if (cursor.hasCache) maxOf(1L, cursor.lastChunkId) else maxOf(1L, frame.lastFormedChunkId)

    private fun expectedBounds(frame: MessageHistoryFrame, id: Long): Pair<Long, Long> =
        if (id == 0L) {
            val first = frame.lastFormedChunkId * HISTORY_CHUNK_SLOTS + 1
            first to frame.highWaterSequence
        } else {
            val first = (id - 1) * HISTORY_CHUNK_SLOTS + 1
            first to id * HISTORY_CHUNK_SLOTS
        }

    private fun finalizeChunk(frame: MessageHistoryFrame, staged: Staging): HistoryChunk {
        val chunk = HistoryChunk(
            chunkId = staged.chunkId,
            firstSequence = staged.first,
            lastSequence = staged.last,
            hash = staged.hash,
            messages = staged.messages.toList(),
            privateMessages = staged.privateMessages.toList(),
        )
        val slots = chunk.messages.size + chunk.privateMessages.size
        val expectedSlots = chunk.slotCount
        if (slots.toLong() != expectedSlots) throw MessageHistoryProtocolException("chunk ${chunk.chunkId} has $slots slots, expected $expectedSlots")
        if (chunk.chunkId > 0L && expectedSlots != HISTORY_CHUNK_SLOTS) throw MessageHistoryProtocolException("formed chunk size")
        chunk.messages.forEachIndexed { index, message ->
            if (message.id <= 0L || message.serverSequence != chunk.firstSequence + index) {
                throw MessageHistoryProtocolException("message sequence in chunk ${chunk.chunkId}")
            }
        }
        chunk.privateMessages.forEachIndexed { index, message ->
            if (message.id <= 0L || message.serverSequence != chunk.firstSequence + index) {
                throw MessageHistoryProtocolException("private sequence in chunk ${chunk.chunkId}")
            }
        }
        return chunk
    }

    private fun complete(frame: MessageHistoryFrame): PageStep {
        if (staging != null) throw MessageHistoryProtocolException("page completed with partial chunk")
        finished = true
        if (validation) {
            // Ревалидация заменяет только запрошенный чанк; хвост и anchor здесь не участвуют.
            if (completed.size != 1 || completed[0].chunkId != validationChunkId) {
                throw MessageHistoryProtocolException("validation completed without requested chunk")
            }
            return PageStep.Done(
                commit = HistoryPageCommit(formedChunks = completed.toList(), tail = null, dropTail = false, anchor = null),
                nextChunkId = 0L,
                revision = frame.revision,
            )
        }
        val next = frame.nextChunkId
        val tail = completed.firstOrNull { it.chunkId == 0L }
        if (next == 0L && tail == null) throw MessageHistoryProtocolException("missing authoritative tail")
        if (next > 0L && tail != null) throw MessageHistoryProtocolException("tail before continuation")
        val formed = completed.filter { it.chunkId > 0L }
        if (next > 0L) {
            val lastSent = formed.lastOrNull()?.chunkId ?: 0L
            if (lastSent < next - 1L || lastSent <= cursor.lastChunkId) {
                throw MessageHistoryProtocolException("continuation without progress")
            }
        }
        val lastFormed = formed.lastOrNull()
        val sameScope = anchor?.takeIf { it.serverScopeId == frame.scopeId }
        val newAnchor = HistoryAnchor(
            serverScopeId = frame.scopeId,
            lastChunkId = lastFormed?.chunkId ?: sameScope?.lastChunkId ?: 0L,
            lastChunkHash = lastFormed?.hash ?: sameScope?.lastChunkHash ?: "",
            observedRevision = maxOf(anchor?.observedRevision ?: 0L, frame.revision),
            highWater = frame.highWaterSequence,
            ready = next == 0L,
        )
        return PageStep.Done(
            commit = HistoryPageCommit(
                formedChunks = formed,
                tail = tail?.takeIf { next == 0L },
                dropTail = next > 0L,
                anchor = newAnchor,
            ),
            nextChunkId = next,
            revision = frame.revision,
        )
    }
}
