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
class ReplyQuoteMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ChatCacheDatabase::class.java)

    @Test
    fun migrationFrom16KeepsDraftsAndQueueWithoutQuotes() {
        val name = "reply-quote-migration-from-16-test"
        helper.createDatabase(name, 16).use { db ->
            db.execSQL("INSERT INTO cached_chat_drafts(scopeId, chatId, text, replyToMessageId, revision, generation, syncState) " +
                "VALUES ('scope', 'chat', 'draft', 42, 'r1', 1, 0)")
            db.execSQL("INSERT INTO outgoing_messages(scopeId, operationId, chatId, chatTitle, text, replyToMessageId, " +
                "sendAsFile, existingFileIds, createdAtMillis, state, progress, attemptCount, nextAttemptAtMillis, " +
                "leaseExpiresAtMillis, serverMessageId) " +
                "VALUES ('scope', 'operation', 'chat', 'Chat', 'queued', 42, 0, '', 1, 'QUEUED', 0, 0, 0, 0, 0)")
        }
        helper.runMigrationsAndValidate(name, 17, true, ChatCacheRepository.MIGRATION_16_17).use { db ->
            for ((table, text) in listOf("cached_chat_drafts" to "draft", "outgoing_messages" to "queued")) {
                db.query("SELECT text, replyToMessageId, replyQuoteText, replyQuoteOffset FROM $table").use { cursor ->
                    assertEquals(1, cursor.count)
                    cursor.moveToFirst()
                    assertEquals(text, cursor.getString(0))
                    assertEquals(42L, cursor.getLong(1))
                    assertTrue(cursor.isNull(2))
                    assertTrue(cursor.isNull(3))
                }
            }
        }
    }
}
