package com.barkfluff.client.adapter

import barkfluff.shared.Shared
import com.barkfluff.client.audio.AudioTrack
import com.barkfluff.client.audio.VoiceQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageAudioRowTest {
    private val original = AudioTrack("file", chatId = "chat", messageId = 7L, rowId = 7L)

    @Test
    fun selectingAnotherCopyStartsTheQueueAfterThatOccurrence() {
        val first = original.copy(rowId = 10L)
        val second = first.copy(rowIndex = 1)
        val next = original.copy(rowId = 11L)
        val voices = listOf(original, first, second, next)
        val queue = VoiceQueue()
        queue.start(original, voices)

        fun matches(track: AudioTrack?) = track.matchesAudioRow("file", "chat", 10L, 1, queuedVoice = true)
        assertFalse(matches(queue.current))
        assertFalse(matches(first))
        assertFalse(matches(second.copy(rowId = 11L)))
        assertFalse(matches(second.copy(chatId = "other")))
        assertFalse(matches(second.copy(fileId = "other")))
        assertFalse(matches(second.copy(isVoice = false)))
        queue.start(voices.first(::matches), voices)

        assertEquals(second, queue.current)
        assertEquals(next, queue.nextToLoad())
    }

    @Test
    fun standalonePlaybackStillMatchesByFile() {
        assertTrue(original.matchesAudioRow("file", "other", 10L, 1, queuedVoice = false))
        assertFalse(original.matchesAudioRow("other", "chat", 7L, 0, queuedVoice = false))
    }

    @Test
    fun forwardedVoiceOffsetsFollowOwnVoicesThenForwardOrderAndSkipAudio() {
        val voice = Shared.MessageAttachment.newBuilder().setType(Shared.MessageAttachmentType.VOICE).setFileId("file").build()
        val audio = voice.toBuilder().setType(Shared.MessageAttachmentType.AUDIO).build()
        fun forward(order: Int, vararg nested: Shared.MessageAttachment) = Shared.MessageAttachment.newBuilder()
            .setType(Shared.MessageAttachmentType.FORWARDED_MESSAGE)
            .setForwardedMessage(Shared.ForwardedMessageAttachment.newBuilder()
                .setOrder(order).setOriginalMessageId(7L).addAllAttachments(nested.toList()))
            .build()

        val row = listOf(forward(2, voice), audio, voice, forward(1, voice, audio, voice))
        assertEquals(listOf(1 to 1, 2 to 3), row.forwardsWithVoiceOffsets().map { (data, offset) -> data.order to offset })
    }
}
