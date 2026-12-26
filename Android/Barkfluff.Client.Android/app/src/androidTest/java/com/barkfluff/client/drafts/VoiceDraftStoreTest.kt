package com.barkfluff.client.drafts

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.cache.CacheScope
import com.google.protobuf.ByteString
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceDraftStoreTest {
    @Test
    fun missingVoiceWaveformIsRestoredOnceAndSurvivesRebinding() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BarkFluffApplication
        val scope = CacheScope("voice-wave-${UUID.randomUUID()}|1")
        val store = ComposerAttachmentStore(app, app.chatCacheRepository)
        val wave = ByteString.copyFrom(ByteArray(63) { 1 })
        var decodes = 0
        val extract: (File) -> ByteString = {
            decodes++
            wave
        }
        try {
            store.stageBytes(scope, "chat", byteArrayOf(1), 7L, "VOICE", "voice.ogg", "audio/ogg")
            val restored = store.restoreVoiceWaveform(scope, "chat", store.restore(scope, "chat"), extract)
            assertEquals(wave, restored.single().voiceWaveform)

            val reopened = ComposerAttachmentStore(app, app.chatCacheRepository)
            val saved = reopened.restore(scope, "chat")
            assertEquals(wave, reopened.restoreVoiceWaveform(scope, "chat", saved, extract).single().voiceWaveform)
            assertEquals(1, decodes)
            assertEquals(wave, reopened.rebindGeneration(scope, "chat", 8L).single().voiceWaveform)
        } finally {
            store.clearScope(scope)
        }
    }

    @Test
    fun staleWaveformCannotOverwriteReboundOrDeletedDraft() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BarkFluffApplication
        val scope = CacheScope("voice-stale-${UUID.randomUUID()}|1")
        val store = ComposerAttachmentStore(app, app.chatCacheRepository)
        val wave = ByteString.copyFrom(ByteArray(63))
        try {
            store.stageBytes(scope, "chat", byteArrayOf(1), 7L, "VOICE", "voice.ogg", "audio/ogg")
            val original = store.restore(scope, "chat")
            store.rebindGeneration(scope, "chat", 8L)
            val current = store.restoreVoiceWaveform(scope, "chat", original) { wave }
            assertEquals(8L, current.single().generation)
            assertEquals(ByteString.EMPTY, current.single().voiceWaveform)
            store.clear(scope, "chat")
            assertEquals(emptyList<Any>(), store.restoreVoiceWaveform(scope, "chat", current) { wave })
        } finally {
            store.clearScope(scope)
        }
    }

    @Test
    fun completedVoiceSurvivesStoreRecreationAndIsIsolatedByAccountAndChat() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BarkFluffApplication
        val scope = CacheScope("voice-test-${UUID.randomUUID()}|1")
        val source = File.createTempFile("voice", ".ogg", app.cacheDir).apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val store = ComposerAttachmentStore(app, app.chatCacheRepository)
        try {
            store.stageFile(scope, "chat", source, 7L, "VOICE", "voice.ogg", "audio/ogg")
            source.delete()
            val recreated = ComposerAttachmentStore(app, app.chatCacheRepository)
            val restored = recreated.restore(scope, "chat").single()
            assertEquals("VOICE", restored.kind)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), File(restored.path).readBytes())
            assertEquals(emptyList<Any>(), recreated.restore(CacheScope(scope.id + "other"), "chat"))
            assertEquals(emptyList<Any>(), recreated.restore(scope, "another-chat"))
            recreated.clearAfterEnqueue(scope, "chat", 7L)
            assertEquals(emptyList<Any>(), recreated.restore(scope, "chat"))
            assertFalse(File(restored.path).exists())
        } finally {
            source.delete()
            store.clearScope(scope)
        }
    }
}
