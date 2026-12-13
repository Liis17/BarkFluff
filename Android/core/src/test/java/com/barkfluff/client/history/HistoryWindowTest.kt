package com.barkfluff.client.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryWindowTest {

    @Test
    fun sequencesMapToFormedChunksAndTailByHighWater() {
        // 70 слотов: 1..50 — сформированный чанк 1, 51..70 — хвост.
        assertEquals(1L, historyChunkIdFor(1, 70))
        assertEquals(1L, historyChunkIdFor(50, 70))
        assertEquals(0L, historyChunkIdFor(51, 70))
        assertEquals(0L, historyChunkIdFor(70, 70))
        assertEquals(1L..50L, historyChunkBounds(1, 70))
        assertEquals(51L..70L, historyChunkBounds(0, 70))
    }

    @Test
    fun openingAtTailReachesHistoryStartWhenTailIsShort() {
        val window = HistoryWindow.latest(70)

        assertEquals(1L, window.firstSequence)
        assertEquals(70L, window.lastSequence)
        assertFalse("у короткого чата старше ничего нет", window.olderExists)
        assertFalse("окно уже у хвоста", window.newerExists)
        assertEquals(listOf(1L, 0L), window.chunkIds())
    }

    @Test
    fun openingLongChatShowsTailWithOlderHistoryAvailable() {
        val window = HistoryWindow.latest(400)

        assertEquals(351L, window.firstSequence)
        assertEquals(400L, window.lastSequence)
        assertTrue(window.olderExists)
        assertFalse(window.newerExists)
        assertEquals(7L, window.olderChunkId())
    }

    @Test
    fun trimmingHeadAfterScrollingDownResetsNoOlderFlag() {
        // Окно от начала истории: признака «старше есть» нет, пока хвост помещается в лимит.
        var window = HistoryWindow.around(25, 400)
        assertEquals(1L, window.firstSequence)
        assertFalse(window.olderExists)

        // Прокрутка вниз: как только окно переполняется, начало отрезается целыми чанками.
        while (window.firstSequence == 1L) window = window.withNewerChunk()

        assertEquals(51L, window.firstSequence)
        assertTrue("после обрезки начала старые сообщения снова догружаются", window.olderExists)
        assertTrue(window.slotCount <= HISTORY_WINDOW_MAX_SLOTS)
    }

    @Test
    fun loadingOlderChunksTrimsNewestSideWhenWindowExceedsLimit() {
        var window = HistoryWindow.latest(400)
        assertEquals(351L, window.firstSequence)

        // Идём вверх: каждый чанк 50 слотов, верхняя часть (хвост) отрезается, когда окно переполняется.
        repeat(4) { window = window.withOlderChunk() }

        assertEquals(151L, window.firstSequence)
        assertTrue("окно не превышает 200 слотов", window.slotCount <= HISTORY_WINDOW_MAX_SLOTS)
        assertEquals("новее есть после обрезки хвоста", 350L, window.lastSequence)
        assertTrue(window.newerExists)
    }

    @Test
    fun rebasingWindowAtTailFollowsNewHighWater() {
        val atTail = HistoryWindow.latest(70)

        val rebased = atTail.rebased(75)

        assertEquals(75L, rebased.lastSequence)
        assertFalse(rebased.newerExists)
    }

    @Test
    fun rebasingWindowAwayFromTailKeepsPositionAndReportsNewer() {
        // При 200 слотах чанки 1..3 сформированы, хвост 151..200: окно вокруг 10 не доходит до хвоста.
        val scrolledUp = HistoryWindow.around(10, 200)
        assertEquals(1L, scrolledUp.firstSequence)
        assertEquals(100L, scrolledUp.lastSequence)
        assertTrue(scrolledUp.newerExists)

        val rebased = scrolledUp.rebased(250)

        assertEquals("окно вверху не уезжает к новому хвосту", 100L, rebased.lastSequence)
        assertTrue(rebased.newerExists)
    }

    @Test
    fun assembleReturnsOrderedMessagesOnlyWhenEveryChunkIsPresent() {
        val window = HistoryWindow.latest(70)
        val tail = HistoryChunk(
            chunkId = 0,
            firstSequence = 51,
            lastSequence = 70,
            hash = "t",
            messages = msgRange(51, 70),
        )
        val formed = HistoryChunk(chunkId = 1, firstSequence = 1, lastSequence = 50, hash = "c1", messages = msgRange(1, 50))

        assertNull("без чанка 1 окно не собирается", window.assemble(listOf(tail)))
        val assembled = window.assemble(listOf(tail, formed))!!

        assertEquals((1L..70L).toList(), assembled.map { it.serverSequence })
    }

    @Test
    fun assembleRejectsChunkWhoseSlotsDoNotMatchBounds() {
        val window = HistoryWindow.latest(70)
        val broken = HistoryChunk(chunkId = 1, firstSequence = 1, lastSequence = 50, hash = "c1", messages = msgRange(1, 49))
        val tail = HistoryChunk(chunkId = 0, firstSequence = 51, lastSequence = 70, hash = "t", messages = msgRange(51, 70))

        assertNull(window.assemble(listOf(tail, broken)))
    }
}
