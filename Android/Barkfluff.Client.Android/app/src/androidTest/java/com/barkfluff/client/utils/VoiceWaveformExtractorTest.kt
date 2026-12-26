package com.barkfluff.client.utils

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.voice.OggOpusTimeline
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceWaveformExtractorTest {
    @Test
    fun normalizedOpusFixtureDecodesThroughEndOfStream() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val file = File.createTempFile("waveform", ".ogg", instrumentation.targetContext.cacheDir)
        try {
            instrumentation.context.assets.open("voice_playback.ogg").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            OggOpusTimeline.normalize(file)
            val levels = requireNotNull(VoiceWaveformCodec.unpack(AudioWaveformExtractor.extractVoice(file)))
            assertTrue(levels.any { it > 0f })
        } finally {
            file.delete()
        }
    }
}
