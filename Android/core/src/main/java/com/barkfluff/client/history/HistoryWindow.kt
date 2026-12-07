package com.barkfluff.client.history

import barkfluff.shared.Shared

/** Окно истории ограничено 200 слотами (как окно DOM в вебе); обрезка идёт целыми чанками. */
internal const val HISTORY_WINDOW_MAX_SLOTS = 200L

/** Минимум слотов при открытии: хвост плюс предыдущий сформированный чанк, если он есть. */
private const val HISTORY_OPEN_MIN_SLOTS = 50L

/**
 * Номер чанка, содержащего [sequence]. 0 — хвост (последние слоты при [highWater], которые ещё не сформированы).
 * Слоты 1..50 — чанк 1, 51..100 — чанк 2 и т.д.
 */
internal fun historyChunkIdFor(sequence: Long, highWater: Long): Long {
    require(sequence in 1..highWater) { "sequence $sequence outside 1..$highWater" }
    val id = (sequence - 1) / HISTORY_CHUNK_SLOTS + 1
    return if (id > lastFormedChunkId(highWater)) 0L else id
}

/** Первый и последний слот чанка [chunkId] при [highWater]. Для хвоста последний слот — highWater. */
internal fun historyChunkBounds(chunkId: Long, highWater: Long): LongRange {
    require(chunkId >= 0L) { "chunk id $chunkId" }
    return if (chunkId == 0L) {
        val first = lastFormedChunkId(highWater) * HISTORY_CHUNK_SLOTS + 1
        first..highWater
    } else {
        val first = (chunkId - 1) * HISTORY_CHUNK_SLOTS + 1
        first..(first + HISTORY_CHUNK_SLOTS - 1)
    }
}

/**
 * Непрерывный диапазон слотов, выровненный по границам чанков. [lastSequence] = [highWater] означает,
 * что окно доходит до хвоста. Пустое окно: [lastSequence] = [firstSequence] - 1.
 */
data class HistoryWindow(
    val firstSequence: Long,
    val lastSequence: Long,
    val highWater: Long,
) {
    init {
        require(firstSequence >= 1L) { "first sequence $firstSequence" }
        require(lastSequence >= firstSequence - 1 && lastSequence <= highWater) {
            "window $firstSequence..$lastSequence outside high water $highWater"
        }
    }

    val slotCount: Long get() = lastSequence - firstSequence + 1

    /** Есть более старые слоты, которых нет в окне: «старше есть». */
    val olderExists: Boolean get() = firstSequence > 1L

    /** Есть более новые слоты, которых нет в окне: «новее есть». */
    val newerExists: Boolean get() = lastSequence < highWater

    /** Номера чанков окна по возрастанию sequence (хвост, если входит, — последним). */
    fun chunkIds(): List<Long> {
        if (slotCount <= 0L) return emptyList()
        val ids = mutableListOf<Long>()
        var id = historyChunkIdFor(firstSequence, highWater)
        val lastId = historyChunkIdFor(lastSequence, highWater)
        while (true) {
            ids += id
            if (id == lastId) break
            id = nextChunkId(id)
        }
        return ids
    }

    /** Номер чанка, который следует загрузить, чтобы расширить окно вверх; null, если выше нечего. */
    fun olderChunkId(): Long? = if (olderExists) historyChunkIdFor(firstSequence - 1, highWater) else null

    /** Номер чанка, который следует загрузить, чтобы расширить окно вниз; null, если ниже нечего. */
    fun newerChunkId(): Long? = if (newerExists) historyChunkIdFor(lastSequence + 1, highWater) else null

    /** Расширяет окно вверх одним чанком и обрезает низ, если окно превысило лимит. */
    fun withOlderChunk(): HistoryWindow {
        val id = olderChunkId() ?: return this
        return HistoryWindow(historyChunkBounds(id, highWater).first, lastSequence, highWater).trimTail()
    }

    /** Расширяет окно вниз одним чанком и обрезает верх, если окно превысило лимит. */
    fun withNewerChunk(): HistoryWindow {
        val id = newerChunkId() ?: return this
        return HistoryWindow(firstSequence, historyChunkBounds(id, highWater).last, highWater).trimHead()
    }

    /**
     * Перенос окна на новый high water. Окно, дошедшее до прежнего хвоста, тянется за новым хвостом;
     * остальное остаётся на месте и получает признак «новее есть».
     */
    fun rebased(newHighWater: Long): HistoryWindow {
        require(newHighWater >= highWater) { "high water moved backwards: $highWater -> $newHighWater" }
        if (newHighWater == highWater) return this
        if (slotCount == 0L) return latest(newHighWater)
        val reachedTail = lastSequence == highWater
        val last = if (reachedTail) newHighWater else lastSequence
        return HistoryWindow(firstSequence, last, newHighWater).trimHead()
    }

    /** Отрезает новые чанки целиком, пока окно не уложится в лимит; хотя бы один чанк остаётся. */
    private fun trimTail(): HistoryWindow {
        var window = this
        while (window.slotCount > HISTORY_WINDOW_MAX_SLOTS && window.chunkIds().size > 1) {
            val tailId = historyChunkIdFor(window.lastSequence, highWater)
            window = window.copy(lastSequence = historyChunkBounds(tailId, highWater).first - 1)
        }
        return window
    }

    /** Отрезает старые чанки целиком, пока окно не уложится в лимит; хотя бы один чанк остаётся. */
    private fun trimHead(): HistoryWindow {
        var window = this
        while (window.slotCount > HISTORY_WINDOW_MAX_SLOTS && window.chunkIds().size > 1) {
            val headId = historyChunkIdFor(window.firstSequence, highWater)
            window = window.copy(firstSequence = historyChunkBounds(headId, highWater).last + 1)
        }
        return window
    }

    /** Следующий по возрастанию sequence чанк: за последним сформированным идёт хвост (0). */
    private fun nextChunkId(id: Long): Long {
        check(id != 0L) { "tail is the last chunk" }
        return if (id == lastFormedChunkId(highWater)) 0L else id + 1
    }

    companion object {
        /** Пустое окно при нулевом high water. */
        fun empty(highWater: Long = 0L): HistoryWindow = HistoryWindow(1L, highWater, highWater)

        /** Окно у хвоста: хвост и, если он короткий, предыдущий сформированный чанк. */
        fun latest(highWater: Long): HistoryWindow {
            if (highWater <= 0L) return empty(highWater)
            val tail = single(highWater, historyChunkIdFor(highWater, highWater))
            var window = tail
            while (window.slotCount < HISTORY_OPEN_MIN_SLOTS && window.olderExists) {
                window = window.withOlderChunk()
            }
            return window.copy(lastSequence = highWater)
        }

        /** Окно из одного чанка и соседей с каждой стороны: цель перехода попадает внутрь с контекстом. */
        fun around(sequence: Long, highWater: Long): HistoryWindow {
            val id = historyChunkIdFor(sequence, highWater)
            return single(highWater, id).withOlderChunk().withNewerChunk()
        }

        private fun single(highWater: Long, chunkId: Long): HistoryWindow {
            val bounds = historyChunkBounds(chunkId, highWater)
            return HistoryWindow(bounds.first, bounds.last, highWater)
        }
    }
}

/**
 * Собирает слоты окна из чанков по возрастанию sequence. Возвращает null, если хотя бы одного чанка
 * окна нет или его слоты не совпадают с границами: такое окно нельзя показать, пока не загружены недостающие чанки.
 */
internal fun <T : Any> HistoryWindow.assembleSlots(chunks: Collection<HistoryChunk>, kind: HistorySlotKind<T>): List<T>? {
    if (slotCount <= 0L) return emptyList()
    val byId = chunks.associateBy { it.chunkId }
    val result = ArrayList<T>(slotCount.toInt())
    for (id in chunkIds()) {
        val chunk = byId[id] ?: return null
        val bounds = historyChunkBounds(id, highWater)
        if (chunk.firstSequence != bounds.first || chunk.lastSequence != bounds.last) return null
        val slots = kind.slots(chunk)
        if (slots.size.toLong() != chunk.slotCount) return null
        slots.forEach { slot ->
            val sequence = kind.sequence(slot)
            if (sequence !in bounds) return null
            if (sequence in firstSequence..lastSequence) result += slot
        }
    }
    return result
}

/** Сообщения обычного чата окна; см. [assembleSlots]. */
internal fun HistoryWindow.assemble(chunks: Collection<HistoryChunk>): List<Shared.Message>? =
    assembleSlots(chunks, RegularHistorySlots)
