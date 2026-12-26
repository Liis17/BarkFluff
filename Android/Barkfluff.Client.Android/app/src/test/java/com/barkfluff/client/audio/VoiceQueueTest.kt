package com.barkfluff.client.audio

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceQueueTest {
    private val queue = VoiceQueue()

    private fun voice(row: Long, fileId: String = "file-$row", index: Int = 0) =
        AudioTrack(fileId, chatId = "chat", messageId = row, rowId = row, rowIndex = index)

    private fun load(track: AudioTrack) = queue.loaded(track, File(track.fileId))
    private fun readyRows() = queue.ready().map { it.first.rowId }

    @Test
    fun playsOnlyVoicesBelowTheChosenOneInListOrder() {
        // Порядок задаёт список, а не ID: время отправки может с ним расходиться.
        val voices = listOf(voice(1), voice(5), voice(3), voice(4))
        queue.start(voices[1], voices)

        assertEquals(3L, queue.nextToLoad()?.rowId)
        load(voices[2])
        load(voices[3])
        assertEquals(listOf(3L, 4L), readyRows())
    }

    @Test
    fun trackOutsideTheListPlaysAlone() {
        queue.start(voice(9), listOf(voice(1), voice(2)))

        assertNull(queue.current)
        assertFalse(queue.hasPending)
    }

    @Test
    fun preloadIsLimitedAndContinuesAfterAdvance() {
        val voices = (1L..5L).map(::voice)
        queue.start(voices[0], voices)
        load(voices[1])
        load(voices[2])
        assertNull(queue.nextToLoad())

        assertEquals(File("file-2"), queue.advanceTo(voices[1]))
        assertTrue(queue.hasAdvanced)
        assertEquals(4L, queue.nextToLoad()?.rowId)
    }

    @Test
    fun laterFileWaitsForTheEarlierOne() {
        val voices = (1L..3L).map(::voice)
        queue.start(voices[0], voices)
        load(voices[2])
        assertEquals(emptyList<Long>(), readyRows())

        load(voices[1])
        assertEquals(listOf(2L, 3L), readyRows())
    }

    @Test
    fun severalUnavailableVoicesAreSkippedOnce() {
        val voices = (1L..5L).map(::voice)
        queue.start(voices[0], voices)
        queue.skip(voices[1])
        queue.skip(voices[2])
        queue.update(voices)
        assertEquals(4L, queue.nextToLoad()?.rowId)

        queue.skip(voices[3])
        queue.skip(voices[4])
        assertNull(queue.nextToLoad())
        assertFalse(queue.hasPending)
    }

    @Test
    fun removedVoiceLeavesTheQueueEvenWhenLoadedOrLoading() {
        val voices = (1L..4L).map(::voice)
        queue.start(voices[0], voices)
        load(voices[1])
        assertTrue(queue.removeRows(setOf(2L, 3L)))
        // Загрузка удалённого голосового закончилась позже удаления.
        load(voices[2])

        assertEquals(4L, queue.nextToLoad()?.rowId)
        assertNull(queue.advanceTo(voices[1]))
        assertFalse(queue.removeRows(setOf(2L)))
    }

    @Test
    fun staleListAndLateLoadCannotRestoreRemovedRowsUntilRestart() {
        val voices = (1L..4L).map(::voice)
        queue.start(voices[0], voices)
        load(voices[1])
        queue.removeRows(setOf(2L, 3L))
        load(voices[2])
        queue.update(voices)

        assertEquals(4L, queue.nextToLoad()?.rowId)
        load(voices[3])
        assertEquals(listOf(4L), readyRows())
        assertNull(queue.advanceTo(voices[1]))
        assertNull(queue.advanceTo(voices[2]))

        queue.start(voices[0], voices)
        assertEquals(2L, queue.nextToLoad()?.rowId)
        load(voices[1])
        assertEquals(3L, queue.nextToLoad()?.rowId)
    }

    @Test
    fun fileRemovedFromCacheIsNotLoadedAgain() {
        val voices = (1L..3L).map(::voice)
        queue.start(voices[0], voices)
        load(voices[1])

        assertTrue(queue.removeFile("file-2"))
        assertFalse(queue.removeFile("file-2"))
        assertEquals(3L, queue.nextToLoad()?.rowId)
    }

    @Test
    fun listUpdateAddsNewVoicesAndKeepsLoadedFiles() {
        val voices = (1L..2L).map(::voice)
        queue.start(voices[0], voices)
        load(voices[1])
        queue.update(voices + voice(3))

        assertEquals(listOf(2L), readyRows())
        assertEquals(3L, queue.nextToLoad()?.rowId)
    }

    @Test
    fun listWithoutTheCurrentVoiceDoesNotChangeTheQueue() {
        val voices = (10L..12L).map(::voice)
        queue.start(voices[0], voices)
        queue.update(listOf(voice(1), voice(2)))

        assertEquals(11L, queue.nextToLoad()?.rowId)
    }

    @Test
    fun shorterHistoryWindowKeepsKnownVoicesBeyondItsEnd() {
        val voices = (1L..4L).map(::voice)
        queue.start(voices[0], voices)
        load(voices[1])

        queue.update(listOf(voice(0), voices[0]))
        assertEquals(listOf(2L), readyRows())

        queue.update(voices.take(2))
        load(voices[2])
        assertEquals(listOf(2L, 3L), readyRows())
        queue.removeRows(setOf(2L, 3L))
        assertEquals(4L, queue.nextToLoad()?.rowId)
    }

    @Test
    fun manualChoiceForgetsThePreviousQueue() {
        val voices = (1L..4L).map(::voice)
        queue.start(voices[0], voices)
        queue.skip(voices[2])
        load(voices[1])
        queue.advanceTo(voices[1])

        queue.start(voices[0], voices)
        assertFalse(queue.hasAdvanced)
        assertEquals(emptyList<Long>(), readyRows())
        assertEquals(2L, queue.nextToLoad()?.rowId)
    }

    @Test
    fun sameFileInSeveralPlacesIsPlayedOncePerPlace() {
        val voices = listOf(voice(1, "same"), voice(1, "same", index = 1), voice(2, "same"))
        queue.start(voices[0], voices)
        load(voices[1])
        load(voices[2])

        assertNull(queue.advanceTo(voices[0]))
        assertEquals(File("same"), queue.advanceTo(voices[1]))
        assertEquals(File("same"), queue.advanceTo(voices[2]))
        assertFalse(queue.hasPending)
    }
}
