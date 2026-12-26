package com.barkfluff.client.utils

import com.barkfluff.client.voice.OggOpusTimeline
import com.google.protobuf.ByteString
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import org.junit.Assert.*
import org.junit.Test

class VoiceWaveformCodecTest {
    @Test
    fun packsFiveBitsLeastSignificantFirstAndValidatesPadding() {
        val peaks = IntArray(100) { if (it < 8) (it + 1) * 81 else 0 }
        peaks[99] = 32768
        val bytes = VoiceWaveformCodec.encode(peaks)
        assertEquals(63, bytes.size())
        assertArrayEquals(byteArrayOf(0x41, 0x0c, 0x52, 0xcc.toByte(), 0x41), bytes.substring(0, 5).toByteArray())
        assertEquals(15, bytes.byteAt(62).toInt())
        val levels = requireNotNull(VoiceWaveformCodec.unpack(bytes))
        assertArrayEquals(FloatArray(8) { (it + 1) / 31f }, levels.copyOf(8), 0f)
        assertEquals(1f, levels.last(), 0f)
        assertNull(VoiceWaveformCodec.unpack(ByteString.EMPTY))
        assertNull(VoiceWaveformCodec.unpack(bytes.substring(1)))
        assertNull(VoiceWaveformCodec.unpack(ByteString.copyFrom(bytes.toByteArray().apply { this[62] = 16 })))
    }

    @Test
    fun oneFrameOfSilenceIsValidAndPaddedSamplesAreIgnored() {
        val pcm = VoicePcmPeaks(1)
        pcm.append(ShortBuffer.wrap(shortArrayOf(0, 0, 32767, 32767)), 2)
        assertArrayEquals(FloatArray(100), VoiceWaveformCodec.unpack(pcm.finish()), 0f)
    }

    @Test
    fun usesAbsolutePeakAcrossChannelsAndMeanBasedThreshold() {
        val pcm = VoicePcmPeaks(100)
        pcm.append(ShortBuffer.wrap(ShortArray(200) { if (it % 2 == 0) 100 else -10_000 }), 2)
        assertArrayEquals(FloatArray(100) { 17 / 31f }, VoiceWaveformCodec.unpack(pcm.finish()), 0f)
    }

    @Test
    fun longRecordingKeepsLastFrameAndSilentGapWithoutCycling() {
        val pcm = VoicePcmPeaks(5000L * 960)
        val block = ShortArray(960)
        repeat(5000) { i ->
            if (i == 500) block[0] = 1250
            if (i == 4999) block[959] = Short.MIN_VALUE
            pcm.append(ShortBuffer.wrap(block), 1)
            block[0] = 0
        }
        val expected = FloatArray(100)
        expected[10] = 15 / 31f
        expected[99] = 1f
        assertArrayEquals(expected, VoiceWaveformCodec.unpack(pcm.finish()), 0f)
    }

    @Test
    fun noPartialResultForMissingFramesOrBrokenFile() {
        val pcm = VoicePcmPeaks(20)
        pcm.append(ShortBuffer.wrap(shortArrayOf(32000)), 1)
        assertEquals(ByteString.EMPTY, pcm.finish())
        assertThrows(IllegalArgumentException::class.java) { pcm.append(ShortBuffer.allocate(3), 2) }
        val file = File.createTempFile("broken", ".ogg")
        try {
            file.writeBytes(ByteArray(100) { 127 })
            assertEquals(ByteString.EMPTY, AudioWaveformExtractor.extractVoice(file))
        } finally {
            file.delete()
        }
    }

    @Test
    fun normalizedGranulesExcludePausePreSkipAndEndTrimWithoutDurationMetadata() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/voice_timeline.ogg")).use { it.readBytes() }
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 0
        var page = 0
        while (offset < bytes.size) {
            if (page++ >= 3) data.putLong(offset + 6, data.getLong(offset + 6) + 96_000L)
            val segments = bytes[offset + 26].toInt() and 255
            offset += 27 + segments + (0 until segments).sumOf { bytes[offset + 27 + it].toInt() and 255 }
        }
        val file = File.createTempFile("paused", ".ogg")
        try {
            file.writeBytes(bytes)
            OggOpusTimeline.normalize(file)
            assertEquals(193_440L, AudioWaveformExtractor.voiceFrameCount(file))
        } finally {
            file.delete()
        }
    }
}
