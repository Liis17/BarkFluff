package com.barkfluff.client.cache

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceWaveformMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ChatCacheDatabase::class.java)

    @Test
    fun preservesVoiceDraftAndUploadedOutboxEntryWithoutInventingWaveforms() {
        val name = "voice-migration-from-16-test"
        helper.createDatabase(name, 16).use { db ->
            db.execSQL("INSERT INTO composer_attachments(scopeId, chatId, attachmentIndex, path, kind, generation, createdAtMillis) " +
                "VALUES ('scope', 'chat', 0, 'draft.ogg', 'VOICE', 42, 1)")
            db.execSQL("INSERT INTO outgoing_attachments(scopeId, operationId, attachmentIndex, kind, uploadFileTypeNumber, " +
                "sourcePath, uploadOperationId, finalFileId, trimStartMs, trimEndMs, compressTo480p) " +
                "VALUES ('scope', 'operation', 0, 'VOICE', 1, 'sent.ogg', 'upload', 'final', 0, -1, 0)")
        }
        helper.runMigrationsAndValidate(
            name, 18, true, ChatCacheRepository.MIGRATION_16_17, ChatCacheRepository.MIGRATION_17_18,
        ).use { db ->
            db.query("SELECT path, generation, voiceWaveform FROM composer_attachments").use {
                assertTrue(it.moveToFirst())
                assertEquals("draft.ogg", it.getString(0))
                assertEquals(42L, it.getLong(1))
                assertTrue(it.isNull(2))
            }
            db.query("SELECT finalFileId, voiceWaveform FROM outgoing_attachments").use {
                assertTrue(it.moveToFirst())
                assertEquals("final", it.getString(0))
                assertTrue(it.isNull(1))
            }
        }
    }
}
