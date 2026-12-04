package com.barkfluff.client.cache

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageHistoryMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ChatCacheDatabase::class.java,
    )

    @Test
    fun migrationFrom12To13AddsHistoryTablesAndPreservesExistingRows() {
        val name = "message-history-migration-from-12-test"
        helper.createDatabase(name, 12).apply {
            execSQL(
                "INSERT INTO cached_chat_drafts(scopeId, chatId, text, replyToMessageId, revision, generation, syncState) " +
                    "VALUES ('scope', 'chat', 'draft', 0, 'r1', 1, 0)"
            )
            close()
        }

        helper.runMigrationsAndValidate(name, 13, true, ChatCacheRepository.MIGRATION_12_13).apply {
            query("SELECT text FROM cached_chat_drafts WHERE scopeId = 'scope' AND chatId = 'chat'").use { cursor ->
                cursor.moveToFirst()
                assertEquals("draft", cursor.getString(0))
            }
            execSQL(
                "INSERT INTO cached_history_chat_states(scopeId, chatId, chatType, serverScopeId, lastChunkId, " +
                    "lastChunkHash, observedRevision, highWater, ready) " +
                    "VALUES ('scope', 'chat', 0, 'S', 1, 'h1', 5, 70, 1)"
            )
            execSQL(
                "INSERT INTO cached_history_slots(scopeId, chatId, chatType, chunkId, sequence, messageId, deleted, " +
                    "payloadKind, payload) VALUES ('scope', 'chat', 0, 1, 1, 1001, 0, 0, X'00')"
            )
            query("SELECT COUNT(*) FROM cached_history_slots").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            close()
        }
    }
}
