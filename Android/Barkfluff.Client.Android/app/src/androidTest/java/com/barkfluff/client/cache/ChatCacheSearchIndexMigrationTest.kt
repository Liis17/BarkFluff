package com.barkfluff.client.cache

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatCacheSearchIndexMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ChatCacheDatabase::class.java,
    )

    @Test
    fun migrationFrom11PreservesRowsAndLeavesIndexForChunkedBackfill() {
        val name = "chat-cache-search-index-migration-from-11-test"
        val payload = byteArrayOf(1, 2, 3, 4)
        helper.createDatabase(name, 11).use { db ->
            db.execSQL(
                "INSERT INTO cached_messages(scopeId, chatId, messageId, sentAtMillis, payload) " +
                    "VALUES ('scope', 'regular', 42, 123000, ?)",
                arrayOf(payload),
            )
        }

        helper.runMigrationsAndValidate(name, 12, true, ChatCacheRepository.MIGRATION_11_12).use { db ->
            db.query(
                "SELECT payload, searchText, senderId, senderUuid, sentAtSeconds, sentAtNanos, " +
                    "contentTypeNumber, attachmentTypeMask, isPushPreview, hasContent " +
                    "FROM cached_messages WHERE scopeId = 'scope' AND chatId = 'regular' AND messageId = 42"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertArrayEquals(payload, cursor.getBlob(0))
                assertTrue(cursor.isNull(1))
                assertTrue(cursor.isNull(2))
                assertEquals("", cursor.getString(3))
                assertEquals(0L, cursor.getLong(4))
                assertEquals(0, cursor.getInt(5))
                assertEquals(0, cursor.getInt(6))
                assertEquals(0, cursor.getInt(7))
                assertEquals(0, cursor.getInt(8))
                assertEquals(1, cursor.getInt(9))
            }
        }
    }

    @Test
    fun migrationCreatesScopedMutationTombstonesAndSeparateVisibilityKeys() {
        val name = "chat-cache-mutation-migration-from-11-test"
        helper.createDatabase(name, 11).close()

        helper.runMigrationsAndValidate(name, 12, true, ChatCacheRepository.MIGRATION_11_12).use { db ->
            db.execSQL(
                "INSERT INTO cached_chat_search_visibility " +
                    "(scopeId, chatId, isHidden, visibleAfterSeconds, visibleAfterNanos, visibleAfterMessageId, hasPreciseNanos, isPrivateChat) " +
                    "VALUES ('scope', 'same-chat-id', 1, 10, 0, 5, 1, 0), ('scope', 'same-chat-id', 1, 10, 0, 5, 1, 1), " +
                    "('other-scope', 'same-chat-id', 1, 10, 0, 5, 1, 1)"
            )
            db.execSQL(
                "INSERT INTO cached_message_mutation_tombstones (scopeId, chatId, isPrivateChat, messageId) " +
                    "VALUES ('scope', 'same-chat-id', 0, 17), ('scope', 'same-chat-id', 1, 17), " +
                    "('other-scope', 'same-chat-id', 0, 17)"
            )
        }

        helper.runMigrationsAndValidate(name, 12, true).use { reopened ->
            reopened.query("SELECT COUNT(*) FROM cached_chat_search_visibility").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(3, cursor.getInt(0))
            }
            reopened.query("SELECT COUNT(*) FROM cached_message_mutation_tombstones").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(3, cursor.getInt(0))
            }
        }
    }

    @Test
    fun migrationCreatesScopedEditVersionMetadataWithSeparateMessageKinds() {
        val name = "chat-cache-edit-version-migration-from-11-test"
        helper.createDatabase(name, 11).close()

        helper.runMigrationsAndValidate(name, 12, true, ChatCacheRepository.MIGRATION_11_12).use { db ->
            val editVersionColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(cached_message_edit_versions)").use { cursor ->
                while (cursor.moveToNext()) editVersionColumns += cursor.getString(1)
            }
            assertEquals(
                setOf("scopeId", "chatId", "isPrivateChat", "messageId", "editedAtSeconds", "editedAtNanos"),
                editVersionColumns,
            )
            db.execSQL(
                "INSERT INTO cached_message_edit_versions " +
                    "(scopeId, chatId, isPrivateChat, messageId, editedAtSeconds, editedAtNanos) " +
                    "VALUES ('scope', 'same-chat', 0, 17, 100, 7), " +
                    "('scope', 'same-chat', 1, 17, 200, 8), " +
                    "('other-scope', 'same-chat', 0, 17, 300, 9)"
            )
        }

        helper.runMigrationsAndValidate(name, 12, true).use { reopened ->
            reopened.query("SELECT COUNT(*) FROM cached_message_edit_versions").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(3, cursor.getInt(0))
            }
            reopened.query(
                "SELECT legacyPayloadBackfillPending FROM cached_message_edit_version_backfill WHERE id = 1"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            reopened.query(
                "SELECT editedAtSeconds, editedAtNanos FROM cached_message_edit_versions " +
                    "WHERE scopeId = 'scope' AND chatId = 'same-chat' AND isPrivateChat = 1 AND messageId = 17"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(200L, cursor.getLong(0))
                assertEquals(8, cursor.getInt(1))
            }
        }
    }
}
