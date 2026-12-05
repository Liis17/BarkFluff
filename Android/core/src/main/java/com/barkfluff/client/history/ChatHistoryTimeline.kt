package com.barkfluff.client.history

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Синхронизация чата и ревалидация чанка для окна истории; реализуется [MessageHistorySyncCoordinator]. */
interface HistorySyncPort {
    suspend fun await(chat: HistoryChatKey): Result<Unit>
    suspend fun validateChunk(chat: HistoryChatKey, chunkId: Long): HistoryValidationOutcome
}

/**
 * Legacy-запрос вокруг ID (ListMessages или ListPrivateMessages). Используется только чтобы узнать serverSequence
 * цели, которой нет в кеше, и для превью оригинала ответа. Успех без сообщения с нужным ID означает «нет такого сообщения».
 */
fun interface HistoryTargetLookup<T : Any> {
    suspend fun around(messageId: Long): Result<List<T>>
}

/** Окно для UI: слоты (включая tombstone) по возрастанию sequence и признаки направлений. */
data class HistoryWindowSnapshot<T : Any>(
    val window: HistoryWindow,
    val messages: List<T>,
) {
    val hasOlder: Boolean get() = window.olderExists
    val hasNewer: Boolean get() = window.newerExists
}

/** Цели нет в кеше, а lookup не вернул её serverSequence. */
class HistoryTargetMissingException(val messageId: Long) : IllegalStateException("History target $messageId is missing")

/** Окно нельзя собрать из кеша после синхронизации: чанк не сформирован или чат недоступен. */
class HistoryWindowIncompleteException(message: String) : IllegalStateException(message)

/**
 * Окно истории одного чата поверх кеша и координатора. Все операции сериализованы: окно меняется
 * только при успешной сборке из кеша. Недостающие чанки и изменившиеся видимые чанки подтягиваются
 * через [sync] (validateChunk); кеш после этого перечитывается целиком.
 *
 * Сообщения возвращаются без прочтений и без превью ответа: их добавляют [HistoryReadStates] и
 * [HistoryReplyPreviews], потому что chunk-ответ их не содержит.
 */
class ChatHistoryTimeline<T : Any>(
    private val chat: HistoryChatKey,
    private val store: MessageHistoryStore,
    private val sync: HistorySyncPort,
    private val lookup: HistoryTargetLookup<T>,
    private val kind: HistorySlotKind<T>,
) {
    private val lock = Mutex()
    private var window: HistoryWindow? = null

    /** Окно из кеша без сети: null, если чат не сохранён или кеш неполон. Сеть и валидацию не трогает. */
    suspend fun cached(): HistoryWindowSnapshot<T>? = lock.withLock {
        val highWater = store.anchor(chat)?.highWater ?: return@withLock null
        val candidate = rebaseTo(highWater)
        val messages = readMessages(candidate) ?: return@withLock null
        window = candidate
        HistoryWindowSnapshot(candidate, messages)
    }

    /** Синхронизирует чат и открывает окно у хвоста. Ошибка синхронизации возвращается как есть. */
    suspend fun openLatest(): Result<HistoryWindowSnapshot<T>> = guarded {
        sync.await(chat).getOrThrow()
        showWindow(HistoryWindow.latest(highWater()), revalidatePresent = true)
    }

    /** Перечитывает кеш после коммита: окно переносится на новый high water, видимые чанки ревалидируются. */
    suspend fun refresh(): Result<HistoryWindowSnapshot<T>> = guarded {
        showWindow(rebaseTo(highWater()), revalidatePresent = true)
    }

    /** После инвалидации или переподключения: дождаться синхронизации, затем перечитать окно, сохранив позицию. */
    suspend fun resync(): Result<HistoryWindowSnapshot<T>> = guarded {
        sync.await(chat).getOrThrow()
        showWindow(rebaseTo(highWater()), revalidatePresent = true)
    }

    /** Расширяет окно вверх одним чанком; без «старше есть» возвращает текущее окно. */
    suspend fun loadOlder(): Result<HistoryWindowSnapshot<T>> = guarded {
        if (window == null) return@guarded showWindow(HistoryWindow.latest(highWater()), revalidatePresent = false)
        showWindow(rebaseTo(highWater()).withOlderChunk(), revalidatePresent = false)
    }

    /** Расширяет окно вниз одним чанком; без «новее есть» возвращает текущее окно. */
    suspend fun loadNewer(): Result<HistoryWindowSnapshot<T>> = guarded {
        if (window == null) return@guarded showWindow(HistoryWindow.latest(highWater()), revalidatePresent = false)
        showWindow(rebaseTo(highWater()).withNewerChunk(), revalidatePresent = false)
    }

    /**
     * Переход к сообщению: позиция из кеша, иначе ограниченный lookup по ID только ради serverSequence.
     * Окно строится вокруг позиции и ревалидирует свои чанки. Без [requireSync] (офлайн) синхронизации не ждём.
     */
    suspend fun jumpTo(messageId: Long, requireSync: Boolean = true): Result<HistoryWindowSnapshot<T>> = guarded {
        if (requireSync) sync.await(chat).getOrThrow()
        val highWater = highWater()
        val sequence = locate(messageId)
        if (sequence > highWater) throw HistoryTargetMissingException(messageId)
        showWindow(HistoryWindow.around(sequence, highWater), revalidatePresent = true)
    }

    /** Позиция сообщения: из кеша, иначе из lookup. Lookup без нужного ID — цель отсутствует. */
    private suspend fun locate(messageId: Long): Long {
        kind.findCached(store, chat, messageId)?.let { cached ->
            val sequence = kind.sequence(cached)
            if (sequence > 0L) return sequence
        }
        val found = lookup.around(messageId).getOrThrow().firstOrNull { kind.messageId(it) == messageId }
            ?: throw HistoryTargetMissingException(messageId)
        val sequence = kind.sequence(found)
        if (sequence <= 0L) throw HistoryWindowIncompleteException("Target $messageId has no server sequence")
        return sequence
    }

    private suspend fun highWater(): Long = store.anchor(chat)?.highWater ?: 0L

    /** Окно текущее или новое у хвоста, если ни одного окна ещё не было либо high water уменьшился. */
    private fun rebaseTo(highWater: Long): HistoryWindow {
        val current = window
        return if (current == null || current.highWater > highWater) HistoryWindow.latest(highWater)
        else current.rebased(highWater)
    }

    /**
     * Ревалидирует нужные чанки, перечитывает их из кеша и только тогда объявляет окно текущим.
     * Чанк, который сервер уже отдал как изменённый, не остаётся в окне со старым содержимым.
     */
    private suspend fun showWindow(target: HistoryWindow, revalidatePresent: Boolean): HistoryWindowSnapshot<T> {
        ensureChunks(target, revalidatePresent)
        val messages = readMessages(target)
            ?: throw HistoryWindowIncompleteException("window ${target.firstSequence}..${target.lastSequence} is not cached")
        window = target
        return HistoryWindowSnapshot(target, messages)
    }

    /**
     * Сформированные чанки окна: отсутствующие загружаются, присутствующие сверяются по хешу, если
     * [revalidatePresent]. Хвост не ревалидируется — он авторитетен в sync. Ответ NOT_FORMED или UNAVAILABLE
     * прерывает сборку; RETRY повторяется один раз.
     */
    private suspend fun ensureChunks(target: HistoryWindow, revalidatePresent: Boolean) {
        val cachedHashes = target.chunkIds().filter { it > 0L }.associateWith { store.chunkHash(chat, it) }
        for ((chunkId, hash) in cachedHashes) {
            if (hash != null && !revalidatePresent) continue
            validate(chunkId)
        }
    }

    private suspend fun validate(chunkId: Long) {
        repeat(VALIDATION_ATTEMPTS) { attempt ->
            when (sync.validateChunk(chat, chunkId)) {
                HistoryValidationOutcome.UNCHANGED, HistoryValidationOutcome.REPLACED -> return
                HistoryValidationOutcome.NOT_FORMED -> throw HistoryWindowIncompleteException("chunk $chunkId is not formed")
                HistoryValidationOutcome.UNAVAILABLE -> throw HistoryChatUnavailableException(chat)
                HistoryValidationOutcome.RETRY -> if (attempt == VALIDATION_ATTEMPTS - 1) {
                    throw HistoryWindowIncompleteException("chunk $chunkId kept changing during validation")
                }
            }
        }
    }

    /** Слоты окна из кеша; null, если хотя бы один чанк отсутствует или не совпадает с границами. */
    private suspend fun readMessages(target: HistoryWindow): List<T>? {
        val ids = target.chunkIds()
        if (ids.isEmpty()) return emptyList()
        return target.assembleSlots(store.chunks(chat, ids), kind)
    }

    private suspend fun guarded(block: suspend () -> HistoryWindowSnapshot<T>): Result<HistoryWindowSnapshot<T>> = lock.withLock {
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private companion object {
        const val VALIDATION_ATTEMPTS = 2
    }
}
