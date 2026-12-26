package com.barkfluff.client.voice

import com.barkfluff.client.utils.AudioWaveformExtractor
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import java.nio.ShortBuffer

private const val OPUS_RATE = 48_000

internal fun transcribeVoice(audio: File, directory: File): String {
    val model = OfflineModelConfig(
        whisper = OfflineWhisperModelConfig(
            encoder = File(directory, WhisperModel.ENCODER).absolutePath,
            decoder = File(directory, WhisperModel.DECODER).absolutePath,
            language = "",
            task = "transcribe",
        ),
        tokens = File(directory, WhisperModel.TOKENS).absolutePath,
        modelType = "whisper",
        numThreads = 2,
        debug = false,
    )
    val recognizer = OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = model))
    try {
        val result = StringBuilder()
        val chunks = VoiceChunks { samples ->
            check(!Thread.currentThread().isInterrupted)
            val stream = recognizer.createStream()
            try {
                // sherpa-onnx resamples to the model's 16 kHz input rate.
                stream.acceptWaveform(samples, OPUS_RATE)
                recognizer.decode(stream)
                val text = recognizer.getResult(stream).text.trim()
                if (text.isNotEmpty()) {
                    if (result.isNotEmpty()) result.append(' ')
                    result.append(text)
                }
            } finally {
                stream.release()
            }
        }
        AudioWaveformExtractor.decodeVoice(audio, chunks::append)
        chunks.finish()
        return result.toString()
    } finally {
        recognizer.release()
    }
}

/** Keep the model's 10 s end padding within Whisper's 30 s window. */
internal class VoiceChunks(
    capacity: Int = OPUS_RATE * 20,
    private val consume: (FloatArray) -> Unit,
) {
    private val mono = FloatArray(capacity)
    private var count = 0

    fun append(samples: ShortBuffer, channels: Int) {
        require(channels > 0 && samples.remaining() % channels == 0)
        while (samples.hasRemaining()) {
            var sum = 0f
            repeat(channels) { sum += samples.get() }
            mono[count++] = sum / (32768f * channels)
            if (count == mono.size) {
                consume(mono)
                count = 0
            }
        }
    }

    fun finish() {
        if (count > 0) consume(mono.copyOf(count))
    }
}
