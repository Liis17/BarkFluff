package com.barkfluff.client.utils

import com.google.protobuf.ByteString
import java.nio.ShortBuffer
import kotlin.math.abs

object VoiceWaveformCodec {
    internal const val WINDOWS = 100
    private const val BYTES = 63

    internal fun isValid(bytes: ByteString): Boolean =
        bytes.size() == BYTES && bytes.byteAt(BYTES - 1).toInt() and 0xf0 == 0

    fun unpack(bytes: ByteString): FloatArray? {
        if (!isValid(bytes)) return null
        return FloatArray(WINDOWS) { index ->
            val offset = index * 5 / 8
            val shift = index * 5 % 8
            var bits = bytes.byteAt(offset).toInt() and 255
            if (shift > 3) bits = bits or (bytes.byteAt(offset + 1).toInt() shl 8)
            ((bits ushr shift) and 31) / 31f
        }
    }

    internal fun encode(peaks: IntArray): ByteString {
        require(peaks.size == WINDOWS)
        val threshold = maxOf(2500, peaks.sum() * 18 / (WINDOWS * 10))
        val bytes = ByteArray(BYTES)
        peaks.forEachIndexed { index, peak ->
            val offset = index * 5 / 8
            val shift = index * 5 % 8
            val bits = minOf(31, peak * 31 / threshold) shl shift
            bytes[offset] = (bytes[offset].toInt() or bits).toByte()
            if (shift > 3) bytes[offset + 1] = (bits ushr 8).toByte()
        }
        return ByteString.copyFrom(bytes)
    }
}

/** Normalized Opus is contiguous. Count frames, never interleaved channel values or wall time. */
internal class VoicePcmPeaks(private val totalFrames: Long) {
    private val peaks = IntArray(VoiceWaveformCodec.WINDOWS)
    private var frame = 0L

    init {
        require(totalFrames > 0)
    }

    fun append(samples: ShortBuffer, channels: Int) {
        require(channels > 0 && samples.remaining() % channels == 0)
        // The decoder can emit padding from the last Opus packet beyond the EOS granule.
        while (samples.hasRemaining() && frame < totalFrames) {
            val index = (frame * peaks.size / totalFrames).toInt()
            var peak = peaks[index]
            repeat(channels) { peak = maxOf(peak, abs(samples.get().toInt())) }
            peaks[index] = peak
            frame++
        }
    }

    fun finish(): ByteString =
        if (frame == totalFrames) VoiceWaveformCodec.encode(peaks) else ByteString.EMPTY
}
