package com.barkfluff.client.cache

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ChatCacheDatabase::class.java)

    @Test
    fun migrationFrom15PreservesDraftsAndAddsScopedNotificationState() {
        val name = "notification-migration-from-15-test"
        helper.createDatabase(name, 15).use { db ->
            db.execSQL("INSERT INTO cached_chat_drafts(scopeId, chatId, text, replyToMessageId, revision, generation, syncState) " +
                "VALUES ('scope', 'chat', 'draft', 0, 'r1', 1, 0)")
        }
        helper.runMigrationsAndValidate(name, 16, true, ChatCacheRepository.MIGRATION_15_16).use { db ->
            db.query("SELECT text FROM cached_chat_drafts").use { cursor ->
                cursor.moveToFirst()
                assertEquals("draft", cursor.getString(0))
            }
            for (scope in listOf("a", "b")) {
                db.execSQL("INSERT INTO notification_ids(scopeId, chatId, messageId, sentAt, generation, expiresAt) " +
                    "VALUES (?, 'chat', 1, 100, 1, 0)", arrayOf(scope))
            }
            db.query("SELECT * FROM notification_ids").use { assertEquals(2, it.count) }
        }
    }
}
