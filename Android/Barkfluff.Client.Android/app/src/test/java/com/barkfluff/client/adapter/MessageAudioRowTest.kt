package com.barkfluff.client.adapter

import barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo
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

        fun matches(track: AudioTrack?) = track.matchesAudioRow("file", "chat", 10L, 1, voice = true)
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
    fun musicStillMatchesByFileButCannotControlVoice() {
        val music = original.copy(isVoice = false)
        assertTrue(music.matchesAudioRow("file", "other", 10L, 1, voice = false))
        assertFalse(music.matchesAudioRow("other", "chat", 7L, 0, voice = false))
        assertFalse(original.matchesAudioRow("file", "chat", 7L, 0, voice = false))
        assertFalse(music.matchesAudioRow("file", "chat", 7L, 0, voice = true))
    }

    @Test
    fun profileAndChatSelectOnlyTheSameVoiceOccurrence() {
        fun info(messageId: Long, type: Shared.MessageAttachmentType) = ChatAttachmentInfo.newBuilder()
            .setMessageId(messageId)
            .setAttachment(Shared.MessageAttachment.newBuilder().setType(type).setFileId("file"))
            .build()
        val voice = info(7L, Shared.MessageAttachmentType.VOICE)
        val items = listOf(info(10L, Shared.MessageAttachmentType.VOICE), voice,
            info(7L, Shared.MessageAttachmentType.AUDIO), voice)
        assertEquals(0, items.profileVoiceIndex(1))
        assertEquals(1, items.profileVoiceIndex(3))
        val profile = original.copy(rowIndex = items.profileVoiceIndex(3))
        assertTrue(profile.matchesAudioRow("file", "chat", 7L, 1, voice = true))
        assertFalse(profile.matchesAudioRow("file", "chat", 7L, 0, voice = true))
        assertFalse(profile.matchesAudioRow("file", "chat", 10L, 1, voice = true))
        assertFalse(profile.matchesAudioRow("file", "other", 7L, 1, voice = true))
        val legacy = original.copy(rowId = 0)
        assertTrue(legacy.matchesAudioRow("file", "chat", 7L, 0, voice = true))
        assertFalse(legacy.matchesAudioRow("file", "chat", 10L, 0, voice = true))
        val forward = original.copy(rowId = 10)
        assertTrue(forward.matchesAudioRow("file", "chat", 10L, 0, voice = true))
        assertFalse(forward.matchesAudioRow("file", "chat", 7L, 0, voice = true))
    }

    @Test
    fun lateDownloadsCannotTakeOverANewerSelectionOrRequest() {
        val first = AudioRowPlaybackRequest(original)
        assertTrue(first.isCurrent(original.copy()))
        assertFalse(first.isCurrent(original.copy(rowIndex = 1)))
        assertFalse(first.isCurrent(null))
        val second = AudioRowPlaybackRequest(original)
        assertFalse(first.isCurrent(original))
        assertTrue(second.isCurrent(original))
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
