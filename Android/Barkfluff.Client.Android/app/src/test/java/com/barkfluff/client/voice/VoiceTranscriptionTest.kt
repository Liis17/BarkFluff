package com.barkfluff.client.voice

import java.nio.ShortBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceTranscriptionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun stereoIsMixedAcrossBuffersAndLastWindowIsFlushed() {
        val windows = mutableListOf<FloatArray>()
        val chunks = VoiceChunks(2) { windows.add(it.copyOf()) }
        chunks.append(ShortBuffer.wrap(shortArrayOf(16384, -16384)), 2)
        chunks.append(ShortBuffer.wrap(shortArrayOf(-32768, -32768, 16384, 0)), 2)
        chunks.finish()
        assertEquals(2, windows.size)
        assertArrayEquals(floatArrayOf(0f, -1f), windows.first(), 0f)
        assertArrayEquals(floatArrayOf(0.25f), windows.last(), 0f)
    }

    @Test fun exactWindowHasNoEmptyTail() {
        val windows = mutableListOf<FloatArray>()
        val chunks = VoiceChunks(1) { windows.add(it.copyOf()) }
        chunks.append(ShortBuffer.wrap(shortArrayOf(123, 456)), 1)
        chunks.finish()
        assertEquals(2, windows.size)
        assertEquals(123f / 32768, windows.first().single(), 0f)
    }

    @Test fun modelRequiresConsentAndFailedDownloadLeavesNoFiles() {
        val model = WhisperModel(folder.root)
        assertFalse(model.prepare(false) { throw AssertionError("Network without consent") })
        assertThrows(IllegalStateException::class.java) {
            model.prepare(true) { "truncated".byteInputStream() }
        }
        assertFalse(model.installed)
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun modelChecksLengthAndDigestOnInstallAndReuse() {
        val part = WhisperPart("part", 3, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        val file = folder.newFile()
        part.install("abc".byteInputStream(), file)
        assertTrue(part.matches(file))
        for (bad in listOf("ab", "abd", "abcd")) {
            assertThrows(IllegalStateException::class.java) { part.install(bad.byteInputStream(), file) }
            file.writeText(bad)
            assertFalse(part.matches(file))
        }
    }

    @Test fun removalIsIdempotentAndKeepsUnrelatedFiles() = runBlocking {
        val model = WhisperModel(folder.root)
        val unrelated = folder.newFile()
        folder.newFolder("whisper-tiny-65176e2").resolve("model").writeText("broken")
        folder.newFolder("whisper-tiny.part").resolve("partial").writeText("partial")
        model.remove()
        model.remove()
        assertFalse(model.installed)
        assertEquals(listOf(unrelated), folder.root.listFiles()!!.toList())
    }
}
