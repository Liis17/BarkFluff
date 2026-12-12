package com.barkfluff.client.cache

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.ChatActivity
import com.barkfluff.client.data.GlobalParam
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FederatedFirstMessageCacheTest {

    @get:Rule
    val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ChatCacheDatabase::class.java,
    )

    private lateinit var database: ChatCacheDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            ChatCacheDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun lateAcknowledgementCannotReplaceOrDeleteANewerDraft() = runBlocking {
        val dao = database.cacheDao()
        dao.upsertFederatedFirstMessage(message("old-operation", "sent text", attempted = true))
        dao.upsertFederatedFirstMessage(message("new-operation", "newer draft", attempted = false))

        assertEquals(0, dao.markFederatedFirstMessageAccepted(SCOPE, UUID, "old-operation", "old-chat"))
        assertEquals(0, dao.deleteFederatedFirstMessage(SCOPE, UUID, "old-operation"))

        val current = dao.federatedFirstMessage(SCOPE, UUID)!!
        assertEquals("new-operation", current.clientOperationId)
        assertEquals("newer draft", current.text)
        assertFalse(current.accepted)
        assertTrue(current.chatId.isEmpty())
    }

    @Test
    fun openingAnExistingChatResumesTheSavedFirstSendAfterALostAcknowledgement() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val application = context.applicationContext as BarkFluffApplication
        val cache = application.chatCacheRepository
        val drafts = application.federatedFirstMessageDraftRepository
        val params = GlobalParam(context)
        val oldBeacon = params.socketBeacon
        val oldUserId = params.userId
        params.socketBeacon = "federated-test-${java.util.UUID.randomUUID()}"
        params.userId = Long.MAX_VALUE - 7
        val scope = requireNotNull(CacheScope.from(params))
        val session = requireNotNull(drafts.captureSession(scope))
        val draft = cache.saveFederatedFirstMessageText(scope, UUID, "saved first message")

        suspend fun openChat() = requireNotNull(
            ChatActivity.federatedChatIntentForOpen(
                context, drafts, "known-chat", "Remote peer", UUID, "node.test", session,
            )
        )

        try {
            cache.beginFederatedFirstMessageSend(scope, UUID)
            // The node knows the chat ID, but the device can still retry its original operation.
            assertNull(openChat().getStringExtra("chat_id"))
            assertEquals(draft.clientOperationId, cache.federatedFirstMessage(scope, UUID)?.clientOperationId)
            cache.deleteFederatedFirstMessage(scope, UUID, draft.clientOperationId)
            assertEquals("known-chat", openChat().getStringExtra("chat_id"))
        } finally {
            cache.deleteFederatedFirstMessage(scope, UUID, draft.clientOperationId)
            params.socketBeacon = oldBeacon
            params.userId = oldUserId
        }
    }

    @Test
    fun migrationFromVersion8Through9PreservesReadStateAndDraftsAndAddsFederatedStorage() {
        val name = "federated-first-message-migration-v9"
        migrationHelper.createDatabase(name, 8).apply {
            execSQL(
                "INSERT INTO cached_chats(scopeId, chatId, title, picture, pictureFileId, picturePreviewFileId, " +
                    "isGroupChat, lastMessageId, lastMessageSenderId, lastMessageText, lastMessageSentAt, " +
                    "lastMessageReadBy, memberIds, countUnread, firstUnreadMessageId, chatTypeNumber, " +
                    "lastActivityAt, privateInviteStateNumber, privateInviterUserId, hasDraft) " +
                    "VALUES ('scope', 'chat', 'Remote peer', '', '', '', 0, NULL, NULL, NULL, NULL, '', '', " +
                    "0, 0, 0, 0, 0, 0, 0)"
            )
            execSQL(
                "INSERT INTO cached_chat_drafts(scopeId, chatId, text, replyToMessageId, revision, generation, syncState) " +
                    "VALUES ('scope', 'chat', 'saved draft', 0, 'r1', 2, 0)"
            )
            execSQL(
                "INSERT INTO pending_message_reads(scopeId, messageId, chatId, attemptCount, nextAttemptAtMillis) " +
                    "VALUES ('scope', 84, 'chat', 3, 789)"
            )
            close()
        }

        migrationHelper.runMigrationsAndValidate(
            name,
            10,
            true,
            ChatCacheRepository.MIGRATION_8_9,
            ChatCacheRepository.MIGRATION_9_10,
        ).apply {
            query("SELECT title, lastMessageSenderUuid, remotePeerUuid, remotePeerServerName, isFederated, federatedStatusNumber " +
                "FROM cached_chats WHERE scopeId = 'scope' AND chatId = 'chat'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Remote peer", cursor.getString(0))
                assertEquals("", cursor.getString(1))
                assertEquals("", cursor.getString(2))
                assertEquals("", cursor.getString(3))
                assertEquals(0, cursor.getInt(4))
                assertEquals(0, cursor.getInt(5))
            }
            query("SELECT text FROM cached_chat_drafts WHERE scopeId = 'scope' AND chatId = 'chat'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("saved draft", cursor.getString(0))
            }
            query(
                "SELECT messageId, attemptCount, nextAttemptAtMillis, localUnreadAdjustment, " +
                    "localReadFlagAdded, serverAcknowledgedAtMillis FROM pending_message_reads " +
                    "WHERE scopeId = 'scope' AND messageId = 84"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(84L, cursor.getLong(0))
                assertEquals(3, cursor.getInt(1))
                assertEquals(789L, cursor.getLong(2))
                assertEquals(0, cursor.getInt(3))
                assertEquals(0, cursor.getInt(4))
                assertEquals(0L, cursor.getLong(5))
            }
            query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'federated_first_messages'").use { cursor ->
                assertTrue(cursor.moveToFirst())
            }
            execSQL(
                "INSERT INTO federated_first_messages(scopeId, targetUuid, text, clientOperationId, attempted, " +
                    "accepted, rejected, chatId, revision) VALUES ('scope', '$UUID', 'first message', " +
                    "'operation', 0, 0, 0, '', 1)"
            )
            query("SELECT text, clientOperationId FROM federated_first_messages WHERE scopeId = 'scope'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("first message", cursor.getString(0))
                assertEquals("operation", cursor.getString(1))
            }
            close()
        }
    }

    @Test
    fun migrationFromVersion9PreservesReadStateAndDraftsWhileAddingFederatedStorage() {
        val name = "federated-first-message-migration-direct-v9"
        migrationHelper.createDatabase(name, 9).apply {
            execSQL(
                "INSERT INTO cached_chats(scopeId, chatId, title, picture, pictureFileId, picturePreviewFileId, " +
                    "isGroupChat, lastMessageId, lastMessageSenderId, lastMessageText, lastMessageSentAt, " +
                    "lastMessageReadBy, memberIds, countUnread, firstUnreadMessageId, chatTypeNumber, " +
                    "lastActivityAt, privateInviteStateNumber, privateInviterUserId, hasDraft) " +
                    "VALUES ('scope', 'chat', 'Remote peer', '', '', '', 0, NULL, NULL, NULL, NULL, '', '', " +
                    "0, 0, 0, 0, 0, 0, 0)"
            )
            execSQL(
                "INSERT INTO cached_chat_drafts(scopeId, chatId, text, replyToMessageId, revision, generation, syncState) " +
                    "VALUES ('scope', 'chat', 'saved draft', 0, 'r1', 2, 0)"
            )
            execSQL(
                "INSERT INTO pending_message_reads(scopeId, messageId, chatId, attemptCount, nextAttemptAtMillis, " +
                    "localUnreadAdjustment, localReadFlagAdded, serverAcknowledgedAtMillis) " +
                    "VALUES ('scope', 84, 'chat', 3, 789, 2, 1, 1234)"
            )
            close()
        }

        migrationHelper.runMigrationsAndValidate(
            name,
            10,
            true,
            ChatCacheRepository.MIGRATION_9_10,
        ).apply {
            query("SELECT title, remotePeerUuid, remotePeerServerName, isFederated, federatedStatusNumber " +
                "FROM cached_chats WHERE scopeId = 'scope' AND chatId = 'chat'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("Remote peer", cursor.getString(0))
                assertEquals("", cursor.getString(1))
                assertEquals("", cursor.getString(2))
                assertEquals(0, cursor.getInt(3))
                assertEquals(0, cursor.getInt(4))
            }
            query("SELECT text FROM cached_chat_drafts WHERE scopeId = 'scope' AND chatId = 'chat'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("saved draft", cursor.getString(0))
            }
            query(
                "SELECT messageId, attemptCount, nextAttemptAtMillis, localUnreadAdjustment, " +
                    "localReadFlagAdded, serverAcknowledgedAtMillis FROM pending_message_reads " +
                    "WHERE scopeId = 'scope' AND messageId = 84"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(84L, cursor.getLong(0))
                assertEquals(3, cursor.getInt(1))
                assertEquals(789L, cursor.getLong(2))
                assertEquals(2, cursor.getInt(3))
                assertEquals(1, cursor.getInt(4))
                assertEquals(1234L, cursor.getLong(5))
            }
            query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'federated_first_messages'").use { cursor ->
                assertTrue(cursor.moveToFirst())
            }
            close()
        }
    }

    private fun message(
        operationId: String,
        text: String,
        attempted: Boolean,
    ) = FederatedFirstMessageEntity(
        scopeId = SCOPE,
        targetUuid = UUID,
        text = text,
        clientOperationId = operationId,
        attempted = attempted,
        accepted = false,
        rejected = false,
        chatId = "",
        revision = 1,
    )

    private companion object {
        const val SCOPE = "https://node.test|42"
        const val UUID = "8dcf93cb-743a-4af8-88c9-21d86d080f2a"
    }
}
