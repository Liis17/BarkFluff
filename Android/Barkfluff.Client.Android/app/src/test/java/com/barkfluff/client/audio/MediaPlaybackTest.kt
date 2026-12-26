package com.barkfluff.client.audio

import com.barkfluff.client.viewer.readSubtitles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPlaybackTest {
    @Test fun voicePauseRespectsMusicAndProximityScreenOff() {
        assertTrue(pauseVoiceInBackground(true, voice = true, atEar = false))
        assertFalse(pauseVoiceInBackground(true, voice = true, atEar = true))
        assertFalse(pauseVoiceInBackground(true, voice = false, atEar = false))
        assertFalse(pauseVoiceInBackground(false, voice = true, atEar = false))
    }

    @Test fun visiblePipKeepsPlayingButLockOverridesBackgroundVideo() {
        assertFalse(pauseVideoOnLeave(true, appLocked = false, inPip = true))
        assertFalse(pauseVideoOnLeave(false, appLocked = false, inPip = false))
        assertTrue(pauseVideoOnLeave(true, appLocked = false, inPip = false))
        assertTrue(pauseVideoOnLeave(false, appLocked = true, inPip = false))
    }

    @Test fun seeksClampAtBothEndsAndRespectTheInterval() {
        assertEquals(0L, videoSeekTarget(250, 20000, 5, false))
        assertEquals(20000L, videoSeekTarget(15000, 20000, 10, true))
        assertEquals(5000L, videoSeekTarget(20000, 30000, 15, false))
        assertEquals(300L, videoSeekTarget(300, 20000, 0, true))
    }

    @Test fun localLrcSupportsRepeatedTimestampsAndBackwardsSeeking() {
        val lines = parseLrc("[ar:test]\n[00:03.00][00:01.2]A\n[00:02.001]B\n[00:04.00]")
        assertEquals("", lines.atPosition(1199))
        assertEquals("A", lines.atPosition(1200))
        assertEquals("A", lines.atPosition(3000))
        assertEquals("B", lines.atPosition(2001))
        assertEquals("", lines.atPosition(4000))
    }

    @Test fun syltRejectsFrameUnitsAndIgnoresTruncatedTail() {
        val data = byteArrayOf(3, 101, 110, 103, 2, 1, 0, 65, 0, 0, 0, 3, -24, 66, 0, 0)
        assertEquals(listOf(TimedLine(1000, "A")), id3Lyrics(data, true))
        data[4] = 1
        assertTrue(id3Lyrics(data, true).isEmpty())
        assertTrue(id3Lyrics(byteArrayOf(1), false).isEmpty())
    }

    @Test fun srtAndVttHaveExclusiveEndsAndPreserveGaps() {
        val srt = readSubtitles("1\r\n00:00:01,100 --> 00:00:02,000\r\nA\r\nB\r\n".byteInputStream())
        assertEquals("A\nB", srt.atPosition(1100))
        assertEquals("", srt.atPosition(2000))
        val vtt = readSubtitles("WEBVTT\n\n00:00.500 --> 00:01.000 align:start\nC".byteInputStream())
        assertEquals("C", vtt.atPosition(500))
        assertTrue(readSubtitles(ByteArray(2097153).inputStream()).isEmpty())
        assertTrue(readSubtitles("00:00:02,000 --> 00:00:01,000\nA".byteInputStream()).isEmpty())
    }
}
