package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.MessageHistoryFrame
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.shared.Shared
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull

/** Итог синхронизации чата в одном пакете. */
enum class HistoryChatOutcome { COMMITTED, UNAVAILABLE }

/** Итог ревалидации одного сформированного чанка. */
enum class HistoryValidationOutcome { UNCHANGED, REPLACED, NOT_FORMED, UNAVAILABLE, RETRY }

/**
 * Исполнитель одного пакета синхронизации поверх [MessageHistoryRemote] и [MessageHistoryStore].
 * Вызывается только из координатора: один stream за раз, записи последовательны.
 *
 * Страница пишется целиком при ее завершении. Продолжение (next_chunk_id > 0) повторяет запрос только для
 * этого чата с последним сохранённым anchor и expected_revision страницы. RESET и UNAVAILABLE очищают чат.
 */
class MessageHistorySyncEngine(
    private val store: MessageHistoryStore,
    private val remote: MessageHistoryRemote,
    private val maxChunksPerChat: Int = DEFAULT_MAX_CHUNKS_PER_CHAT,
) {
    private data class Work(val chat: HistoryChatKey, val expectedRevision: Long, val restarts: Int)

    /**
     * Синхронизирует до [MAX_BATCH_CHATS] чатов. Возвращает итог только для завершённых чатов; чаты,
     * которым понадобился повтор, доводятся внутри пакета и попадают в результат после последней страницы.
     */
    suspend fun sync(chats: List<HistoryChatKey>): Map<HistoryChatKey, HistoryChatOutcome> {
        require(chats.isNotEmpty() && chats.size <= MAX_BATCH_CHATS) { "batch size ${chats.size}" }
        require(chats.toSet().size == chats.size) { "duplicate chats in batch" }
        val outcomes = linkedMapOf<HistoryChatKey, HistoryChatOutcome>()
        var round = chats.map { Work(it, expectedRevision = 0L, restarts = 0) }
        var rounds = 0
        while (round.isNotEmpty()) {
            if (++rounds > MAX_ROUNDS) throw MessageHistoryProtocolException("continuation limit")
            round = runRound(round, outcomes)
        }
        return outcomes
    }

    private suspend fun runRound(work: List<Work>, outcomes: MutableMap<HistoryChatKey, HistoryChatOutcome>): List<Work> {
        val byChat = work.associateBy { it.chat }
        val anchors = work.associate { it.chat to store.anchor(it.chat) }
        val cursorByChat = work.associate { it.chat to cursorFor(it.chat, anchors.getValue(it.chat), it.expectedRevision) }
        val cursors = cursorByChat.values.toList()
        val pages = cursorByChat.mapValues { (chat, cursor) ->
            HistoryPageAccumulator(chat, cursor, anchors.getValue(chat))
        }
        val next = mutableListOf<Work>()
        val finished = mutableSetOf<HistoryChatKey>()
        var allComplete = false

        remote.sync(cursors, maxChunksPerChat, follow = false).collect { frame ->
            if (allComplete) throw MessageHistoryProtocolException("frame after all_complete")
            if (frame.allComplete) {
                allComplete = true
                return@collect
            }
            if (frame.heartbeat) return@collect
            val key = frame.historyKey() ?: throw MessageHistoryProtocolException("unsupported chat type in frame")
            val current = byChat[key] ?: throw MessageHistoryProtocolException("foreign chat in history frame")
            // Остаток уже перезапущенной или завершённой страницы чата в этом раунде устарел и не применяется.
            if (key in finished) return@collect
            val page = pages.getValue(key)
            when (val step = page.accept(frame)) {
                PageStep.Pending -> Unit
                is PageStep.Done -> {
                    finished += key
                    val commit = step.commit
                    if (commit != null) commitPage(key, anchors.getValue(key), commit)
                    if (step.nextChunkId > 0L) {
                        next += Work(key, expectedRevision = step.revision, restarts = current.restarts)
                    } else {
                        outcomes[key] = HistoryChatOutcome.COMMITTED
                    }
                }
                PageStep.Unavailable -> {
                    store.purgeChat(key)
                    finished += key
                    outcomes[key] = HistoryChatOutcome.UNAVAILABLE
                }
                // Наблюдаемая ревизия сбрасывается вместе с purge (см. store.purgeChat), поэтому новый scope примется.
                PageStep.Reset -> {
                    store.purgeChat(key)
                    finished += key
                    next += restart(current, expectedRevision = 0L)
                }
                PageStep.Restart, is PageStep.Invalidated -> {
                    finished += key
                    next += restart(current, expectedRevision = 0L)
                }
                PageStep.NotFormed -> throw MessageHistoryProtocolException("NOT_FORMED in sync")
            }
        }
        if (!allComplete) throw MessageHistoryProtocolException("stream ended without all_complete")
        val missing = work.firstOrNull { it.chat !in finished }
        if (missing != null) throw MessageHistoryProtocolException("chat page incomplete")
        return next
    }

    private fun restart(work: Work, expectedRevision: Long): Work {
        if (work.restarts + 1 > MAX_RESTARTS) throw MessageHistoryProtocolException("restart limit")
        return Work(work.chat, expectedRevision, work.restarts + 1)
    }

    private suspend fun commitPage(chat: HistoryChatKey, previous: HistoryAnchor?, commit: HistoryPageCommit) {
        val next = commit.anchor
        // Смена scope внутри одного ответа не объединяется со старыми данными.
        if (previous != null && next != null && previous.serverScopeId != next.serverScopeId) store.purgeChat(chat)
        store.commit(chat, commit)
    }

    /** Ревалидация одного сформированного чанка по известному хешу. Курсор и anchor не меняются. */
    suspend fun validate(chat: HistoryChatKey, chunkId: Long): HistoryValidationOutcome {
        require(chunkId > 0L) { "validation requires a formed chunk id" }
        // Ревалидируется только то, что уже есть в кеше: без anchor нечего сверять.
        val anchor = checkNotNull(store.anchor(chat)) { "validation without cached anchor" }
        val known = store.chunkHash(chat, chunkId).orEmpty()
        val cursor = cursorFor(chat, anchor, expectedRevision = 0L)
        val page = HistoryPageAccumulator(chat, cursor, anchor, validation = true, validationChunkId = chunkId)
        var outcome: HistoryValidationOutcome? = null
        remote.validate(chat, anchor.serverScopeId, chunkId, known).collect { frame ->
            if (outcome != null) return@collect
            if (frame.heartbeat || frame.allComplete) return@collect
            when (val step = page.accept(frame)) {
                PageStep.Pending -> Unit
                is PageStep.Done -> {
                    val commit = step.commit
                    // Совпавший хеш не перезаписывает уже сохранённый контент, даже если сервер прислал снимок.
                    outcome = if (commit == null || commit.formedChunks.single().hash == known) {
                        HistoryValidationOutcome.UNCHANGED
                    } else {
                        store.commit(chat, commit)
                        HistoryValidationOutcome.REPLACED
                    }
                }
                PageStep.NotFormed -> outcome = HistoryValidationOutcome.NOT_FORMED
                PageStep.Unavailable, PageStep.Reset -> {
                    store.purgeChat(chat)
                    outcome = HistoryValidationOutcome.UNAVAILABLE
                }
                PageStep.Restart, is PageStep.Invalidated -> outcome = HistoryValidationOutcome.RETRY
            }
        }
        return outcome ?: throw MessageHistoryProtocolException("validation ended without result")
    }

    /**
     * Follow-поток по набору чатов: возвращает первый чат, который изменился относительно сохранённого anchor,
     * либо пусто по истечении [timeoutMs]. Чат меняется по invalidated-кадру или по начальному кадру страницы:
     * сервер берёт начальные страницы follow за базу наблюдения, поэтому изменение между commit и стартом
     * follow видно только там. Поток закрывается сразу после первого такого чата; контент не пишется.
     */
    suspend fun follow(chats: List<HistoryChatKey>, timeoutMs: Long): Set<HistoryChatKey> {
        if (chats.isEmpty()) return emptySet()
        val anchors = chats.associateWith { store.anchor(it) }
        val cursors = chats.map { cursorFor(it, anchors.getValue(it), expectedRevision = 0L) }
        val moved: HistoryChatKey? = withTimeoutOrNull(timeoutMs) {
            remote.sync(cursors, maxChunksPerChat, follow = true)
                .mapNotNull { frame -> frame.movedChat(anchors) }
                .firstOrNull()
        }
        return moved?.let { setOf(it) }.orEmpty()
    }

    companion object {
        const val MAX_BATCH_CHATS = 100
        const val DEFAULT_MAX_CHUNKS_PER_CHAT = 2
        const val MAX_CHUNKS_PER_CHAT = 4
        private const val MAX_ROUNDS = 1000
        private const val MAX_RESTARTS = 3

        internal fun cursorFor(chat: HistoryChatKey, anchor: HistoryAnchor?, expectedRevision: Long) = HistoryCursorRequest(
            chat = chat,
            serverScopeId = anchor?.serverScopeId.orEmpty(),
            lastChunkId = anchor?.lastChunkId ?: 0L,
            lastChunkHash = anchor?.lastChunkHash.orEmpty(),
            hasCache = anchor != null,
            expectedRevision = expectedRevision,
        )
    }
}

/**
 * Чат кадра follow, требующий пересверки: инвалидация, либо начальный кадр, чья scope/ревизия или результат
 * расходятся с сохранённым anchor. Чат без anchor начальными кадрами не проверяется: его ставит очередь.
 */
private fun MessageHistoryFrame.movedChat(anchors: Map<HistoryChatKey, HistoryAnchor?>): HistoryChatKey? {
    if (heartbeat || allComplete) return null
    val key = historyKey()?.takeIf { it in anchors } ?: return null
    if (invalidated) return key
    val anchor = anchors.getValue(key) ?: return null
    val settled = result == MessageHistoryResult.MESSAGE_HISTORY_RESULT_SNAPSHOT ||
        result == MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNCHANGED
    val same = settled && scopeId == anchor.serverScopeId && revision <= anchor.observedRevision
    return key.takeUnless { same }
}

/** Ключ чата кадра; null для типов вне истории (секретные чаты и неизвестные значения). */
internal fun MessageHistoryFrame.historyKey(): HistoryChatKey? =
    when (chatType) {
        Shared.ChatType.CHAT_TYPE_REGULAR, Shared.ChatType.CHAT_TYPE_PRIVATE -> HistoryChatKey(chatId, chatType)
        else -> null
    }
