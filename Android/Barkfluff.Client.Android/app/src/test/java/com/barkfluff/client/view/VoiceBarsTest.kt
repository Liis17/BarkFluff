package com.barkfluff.client.view

import com.barkfluff.client.audio.AudioTrack
import com.barkfluff.client.adapter.matchesProfileVoice
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.VoiceReveals
import org.junit.Assert.*
import org.junit.Test

class VoiceBarsTest {
    @Test fun barsFitAtFixedPitchAndKeepPeaks() {
        val samples = floatArrayOf(0f, 0f, 1f, 0f, 0f, 15f / 31f)
        assertArrayEquals(floatArrayOf(4f, 32f, 4f + 28f * 15f / 31f),
            voiceBarHeights(16, 2f, samples), 0.001f)
        assertEquals(2, voiceBarHeights(15, 2f, samples).size)
        assertEquals(32f, voiceBarHeights(2, 2f, samples).single(), 0f)
        val wide = voiceBarHeights(600, 1f, samples)
        assertEquals(200, wide.size)
        assertEquals(16f, wide.max(), 0f)
        assertTrue(voiceBarHeights(301, 1f, floatArrayOf(0f)).all { it == 2f })
    }

    @Test fun profileVoiceDoesNotSelectAnotherForwardOfTheSameFile() {
        val playing = AudioTrack("file", chatId = "chat", messageId = 8, rowId = 15)
        assertTrue(playing.matchesProfileVoice("file", "chat", 15))
        assertFalse(playing.matchesProfileVoice("file", "chat", 8))
        assertFalse(playing.matchesProfileVoice("file", "other", 15))
        assertTrue(playing.copy(rowId = 0).matchesProfileVoice("file", "chat", 8))
        assertFalse(playing.copy(isVoice = false).matchesProfileVoice("file", "chat", 15))
    }

    @Test fun sendIsTheOnlyClockAcrossRebindServerReplacementAndRetry() {
        val local = MessageItem(-1, 7, text = "", timestamp = 0, attachments = emptyList(), localId = "voice")
        val server = local.copy(messageId = 42, localId = null, clientOperationId = "voice")
        val reveals = VoiceReveals()
        assertNull(reveals.start(local, 900))
        reveals.accepted("voice", 1000)
        assertEquals(1000L, reveals.start(local, 1020))
        assertNull(reveals.start(local.copy(localId = "another"), 1100))
        assertEquals(1000L, reveals.start(server, 1200))
        assertEquals(1000L, reveals.start(server, 1610))
        assertNull(reveals.start(local, 1725))
        assertNull(VoiceReveals().start(server, 1020))
        assertEquals(0f, voiceBarScale(125, 0, 50), 0f)
        assertTrue(voiceBarScale(300, 0, 50) > voiceBarScale(300, 49, 50))
        assertEquals(1f, voiceBarScale(725, 49, 50), 0f)
    }
}
