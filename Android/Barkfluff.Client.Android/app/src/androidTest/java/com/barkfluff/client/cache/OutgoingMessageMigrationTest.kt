package com.barkfluff.client.cache

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OutgoingMessageMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ChatCacheDatabase::class.java
    )

    @Test
    fun migrationFrom4PreservesDraftsAndAddsIndependentReadJournal() {
        val name = "notification-read-migration-test"
        helper.createDatabase(name, 4).apply {
            execSQL("INSERT INTO cached_chat_drafts(scopeId, chatId, text, replyToMessageId, revision, generation, syncState) " +
                "VALUES ('scope', 'chat', 'draft', 0, 'r1', 1, 0)")
            close()
        }
        helper.runMigrationsAndValidate(name, 5, true, ChatCacheRepository.MIGRATION_4_5).apply {
            query("SELECT text FROM cached_chat_drafts").use { cursor ->
                cursor.moveToFirst()
                assertEquals("draft", cursor.getString(0))
            }
            execSQL("INSERT INTO pending_message_reads(scopeId, messageId, chatId, attemptCount, nextAttemptAtMillis) " +
                "VALUES ('scope', 42, 'chat', 0, 0)")
            query("SELECT messageId FROM pending_message_reads").use { cursor ->
                cursor.moveToFirst()
                assertEquals(42L, cursor.getLong(0))
            }
            close()
        }
    }

    @Test
    fun migrationFrom5PreservesExactReadQueueAndAddsRangeQueue() {
        val name = "notification-read-range-migration-test"
        helper.createDatabase(name, 5).apply {
            execSQL("INSERT INTO pending_message_reads(scopeId, messageId, chatId, attemptCount, nextAttemptAtMillis) " +
                "VALUES ('scope', 42, 'chat', 2, 100)")
            close()
        }
        helper.runMigrationsAndValidate(name, 6, true, ChatCacheRepository.MIGRATION_5_6).apply {
            query("SELECT messageId, attemptCount, nextAttemptAtMillis FROM pending_message_reads").use { cursor ->
                cursor.moveToFirst()
                assertEquals(42L, cursor.getLong(0))
                assertEquals(2, cursor.getInt(1))
                assertEquals(100L, cursor.getLong(2))
            }
            query("SELECT count(*) FROM pending_chat_read_ranges").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
            query("SELECT notificationReadMessageId FROM outgoing_messages LIMIT 1").use { cursor ->
                assertEquals(false, cursor.moveToFirst())
            }
            close()
        }
    }

    @Test
    fun migrationFrom8PreservesPendingExactReadsAndAddsExactOverlayMetadata() {
        val name = "exact-read-overlay-migration-test"
        helper.createDatabase(name, 8).apply {
            execSQL(
                "INSERT INTO pending_message_reads(scopeId, messageId, chatId, attemptCount, nextAttemptAtMillis) " +
                    "VALUES ('scope', 84, 'chat', 3, 789)"
            )
            close()
        }

        helper.runMigrationsAndValidate(name, 9, true, ChatCacheRepository.MIGRATION_8_9).apply {
            query(
                "SELECT messageId, chatId, attemptCount, nextAttemptAtMillis, localUnreadAdjustment, " +
                    "localReadFlagAdded, serverAcknowledgedAtMillis FROM pending_message_reads"
            ).use { cursor ->
                cursor.moveToFirst()
                assertEquals(84L, cursor.getLong(0))
                assertEquals("chat", cursor.getString(1))
                assertEquals(3, cursor.getInt(2))
                assertEquals(789L, cursor.getLong(3))
                assertEquals(0, cursor.getInt(4))
                assertEquals(0, cursor.getInt(5))
                assertEquals(0L, cursor.getLong(6))
            }
            close()
        }
    }

    @Test
    fun migrationFrom2PreservesCachedMessagesAndAddsOutboxTables() {
        val name = "outgoing-migration-test"
        helper.createDatabase(name, 2).apply {
            execSQL(
                "INSERT INTO cached_messages(scopeId, chatId, messageId, sentAtMillis, payload) " +
                    "VALUES ('scope', 'chat', 1, 123, X'00')"
            )
            execSQL(
                "INSERT INTO cached_chats(scopeId, chatId, title, picture, pictureFileId, " +
                    "picturePreviewFileId, isGroupChat, lastMessageId, lastMessageSenderId, " +
                    "lastMessageText, lastMessageSentAt, lastMessageReadBy, memberIds, countUnread, " +
                    "firstUnreadMessageId, chatTypeNumber, lastActivityAt, privateInviteStateNumber, " +
                    "privateInviterUserId, hasDraft) VALUES " +
                    "('scope', 'chat', 'Chat', '', '', '', 0, NULL, NULL, NULL, NULL, '', '', " +
                    "0, 0, 0, 0, 0, 0, 0)"
            )
            execSQL(
                "INSERT INTO cached_chat_drafts(scopeId, chatId, text, replyToMessageId, revision, generation, syncState) " +
                    "VALUES ('scope', 'chat', 'draft', 0, 'r1', 1, 0)"
            )
            close()
        }

        helper.runMigrationsAndValidate(name, 3, true, ChatCacheRepository.MIGRATION_2_3).apply {
            query("SELECT COUNT(*) FROM cached_messages").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            query("SELECT COUNT(*) FROM cached_chats").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            query("SELECT COUNT(*) FROM cached_chat_drafts").use { cursor ->
                cursor.moveToFirst()
                assertEquals(1, cursor.getInt(0))
            }
            query("SELECT COUNT(*) FROM outgoing_messages").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
            query("SELECT COUNT(*) FROM outgoing_attachments").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
            close()
        }
    }
}
