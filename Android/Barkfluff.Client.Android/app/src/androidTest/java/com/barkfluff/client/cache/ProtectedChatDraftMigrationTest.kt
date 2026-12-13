package com.barkfluff.client.cache

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProtectedChatDraftMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ChatCacheDatabase::class.java,
    )

    @Test
    fun migrationFrom10PreservesOrdinaryAndFederatedDrafts() {
        val name = "protected-chat-draft-migration-from-10-test"
        helper.createDatabase(name, 10).use { db ->
            seedExistingDraftAndRead(db)
            db.execSQL(
                "INSERT INTO federated_first_messages " +
                    "VALUES ('scope', 'peer', 'first message', 'operation', 0, 0, 0, '', 1)"
            )
        }
        helper.runMigrationsAndValidate(name, 11, true, ChatCacheRepository.MIGRATION_10_11).use { db ->
            assertDraftAndReadPreserved(db)
            db.query("SELECT text FROM federated_first_messages WHERE targetUuid = 'peer'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("first message", cursor.getString(0))
            }
        }
    }

    @Test
    fun migrationFrom8PreservesExistingDraftAndPendingRetry() {
        val name = "protected-chat-draft-migration-from-8-test"
        helper.createDatabase(name, 8).use(::seedExistingDraftAndRead)
        helper.runMigrationsAndValidate(
            name,
            11,
            true,
            ChatCacheRepository.MIGRATION_8_9,
            ChatCacheRepository.MIGRATION_9_10,
            ChatCacheRepository.MIGRATION_10_11,
        ).use(::assertDraftAndReadPreserved)
    }

    private fun seedExistingDraftAndRead(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "INSERT INTO cached_chat_drafts(scopeId, chatId, text, replyToMessageId, revision, generation, syncState) " +
                "VALUES ('scope', 'regular', 'regular draft', 0, 'r1', 1, 0)"
        )
        db.execSQL(
            "INSERT INTO pending_message_reads(scopeId, messageId, chatId, attemptCount, nextAttemptAtMillis) " +
                "VALUES ('scope', 42, 'regular', 2, 123)"
        )
    }

    private fun assertDraftAndReadPreserved(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.query("SELECT text FROM cached_chat_drafts WHERE scopeId = 'scope' AND chatId = 'regular'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("regular draft", cursor.getString(0))
        }
        db.query("SELECT attemptCount, nextAttemptAtMillis FROM pending_message_reads WHERE messageId = 42").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(2, cursor.getInt(0))
            assertEquals(123L, cursor.getLong(1))
        }
        db.query("SELECT COUNT(*) FROM protected_chat_drafts").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
    }
}
