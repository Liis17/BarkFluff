package com.barkfluff.client.cache

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.shared.Shared
import com.barkfluff.client.data.GlobalParam
import com.google.protobuf.ByteString
import com.google.protobuf.Timestamp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatCacheMessageEditVersionClearTest {
    private lateinit var context: Context
    private lateinit var globalParam: GlobalParam
    private lateinit var scope: CacheScope
    private lateinit var cache: ChatCacheRepository
    private val repositories = mutableListOf<ChatCacheRepository>()
    private var originalSocketBeacon = ""
    private var originalSocketMessages = ""
    private var originalUserId = 0L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        globalParam = GlobalParam(context)
        originalSocketBeacon = globalParam.socketBeacon
        originalSocketMessages = globalParam.socketMessages
        originalUserId = globalParam.userId
        globalParam.socketBeacon = "https://edit-version-clear-test.local"
        globalParam.userId = 987654323L
        scope = CacheScope("https://edit-version-clear-test.local|987654323")
        cache = ChatCacheRepository(context)
        repositories += cache
    }

    @After
    fun tearDown() = runBlocking {
        repositories.asReversed().forEach { it.clearAll() }
        GlobalParam(context).apply {
            socketBeacon = originalSocketBeacon
            socketMessages = originalSocketMessages
            userId = originalUserId
        }
        Unit
    }

    @Test
    fun historyClearPreservesScopedRegularAndPrivateEditVersionsAcrossRepositoryReopen() = runBlocking {
        val chatId = "same-chat-id"
        val messageId = 88L
        val regularOriginal = regularMessage(messageId, "regular-original")
        val regularEqualEdit = regularOriginal.toBuilder()
            .setContent(Shared.MessageContent.newBuilder().setText("regular-equal-edit"))
            .setIsEdited(true)
            .setEditedAt(timestamp(100, 20))
            .build()
        val regularStaleEdit = regularOriginal.toBuilder()
            .setContent(Shared.MessageContent.newBuilder().setText("regular-stale-edit"))
            .setIsEdited(true)
            .setEditedAt(timestamp(99, 999_999_999))
            .build()
        val regularNewerEdit = regularOriginal.toBuilder()
            .setContent(Shared.MessageContent.newBuilder().setText("regular-newer-edit"))
            .setIsEdited(true)
            .setEditedAt(timestamp(100, 21))
            .build()

        val privateOriginal = privateMessage(messageId, byteArrayOf(1))
        val privateEqualEdit = privateOriginal.toBuilder()
            .setCiphertext(ByteString.copyFrom(byteArrayOf(2)))
            .setIsEdited(true)
            .setEditedAt(timestamp(200, 40))
            .build()
        val privateStaleEdit = privateOriginal.toBuilder()
            .setCiphertext(ByteString.copyFrom(byteArrayOf(3)))
            .setIsEdited(true)
            .setEditedAt(timestamp(199, 999_999_999))
            .build()
        val privateNewerEdit = privateOriginal.toBuilder()
            .setCiphertext(ByteString.copyFrom(byteArrayOf(4)))
            .setIsEdited(true)
            .setEditedAt(timestamp(200, 41))
            .build()

        cache.saveMessages(scope, chatId, listOf(regularEqualEdit))
        cache.savePrivateMessages(scope, chatId, listOf(privateEqualEdit))

        val databaseField = ChatCacheRepository::class.java.getDeclaredField("database").apply { isAccessible = true }
        val database = databaseField.get(cache) as ChatCacheDatabase
        database.openHelper.writableDatabase.execSQL(
            "DELETE FROM cached_message_edit_versions WHERE scopeId = ? AND chatId = ? AND messageId = ?",
            arrayOf<Any>(scope.id, chatId, messageId),
        )
        database.openHelper.writableDatabase.execSQL(
            "INSERT OR REPLACE INTO cached_message_edit_version_backfill (id, legacyPayloadBackfillPending) VALUES (1, 1)"
        )

        cache.clearHistoryCache()
        database.openHelper.writableDatabase.query(
            "SELECT legacyPayloadBackfillPending FROM cached_message_edit_version_backfill WHERE id = 1"
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        val reopened = ChatCacheRepository(context)
        repositories += reopened

        assertTrue(reopened.saveMessages(scope, chatId, listOf(regularOriginal)).isEmpty())
        assertTrue(reopened.saveMessages(scope, chatId, listOf(regularStaleEdit)).isEmpty())
        reopened.saveMessageIfAbsent(scope, chatId, regularOriginal)
        assertNull(reopened.cachedMessage(scope, chatId, messageId))
        assertEquals("regular-equal-edit", reopened.saveMessages(scope, chatId, listOf(regularEqualEdit)).single().content.text)
        reopened.saveMessages(scope, chatId, listOf(regularNewerEdit, regularEqualEdit))
        assertEquals("regular-newer-edit", reopened.cachedMessage(scope, chatId, messageId)?.content?.text)

        assertTrue(reopened.savePrivateMessages(scope, chatId, listOf(privateOriginal)).isEmpty())
        assertTrue(reopened.savePrivateMessages(scope, chatId, listOf(privateStaleEdit)).isEmpty())
        assertTrue(reopened.cachedPrivateMessagesPage(scope, chatId, null).messages.isEmpty())
        assertArrayEquals(
            byteArrayOf(2),
            reopened.savePrivateMessages(scope, chatId, listOf(privateEqualEdit)).single().ciphertext.toByteArray(),
        )
        reopened.savePrivateMessages(scope, chatId, listOf(privateNewerEdit, privateEqualEdit))
        assertArrayEquals(
            byteArrayOf(4),
            reopened.cachedPrivateMessagesPage(scope, chatId, null).messages.single().ciphertext.toByteArray(),
        )

        reopened.clearAll()
        val fresh = ChatCacheRepository(context)
        repositories += fresh
        fresh.stats()
        val freshDatabase = databaseField.get(fresh) as ChatCacheDatabase
        freshDatabase.openHelper.writableDatabase.query("SELECT COUNT(*) FROM cached_message_edit_versions").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
    }

    private fun regularMessage(id: Long, text: String) = Shared.Message.newBuilder()
        .setId(id)
        .setSenderId(5L)
        .setSentAt(timestamp(10))
        .setContent(Shared.MessageContent.newBuilder().setText(text))
        .build()

    private fun privateMessage(id: Long, ciphertext: ByteArray) = Shared.EncryptedMessage.newBuilder()
        .setId(id)
        .setChatId("same-chat-id")
        .setSenderId(6L)
        .setSentAt(timestamp(10))
        .setCiphertext(ByteString.copyFrom(ciphertext))
        .setNonce(ByteString.copyFrom(ByteArray(12)))
        .build()

    private fun timestamp(seconds: Long, nanos: Int = 0) = Timestamp.newBuilder()
        .setSeconds(seconds)
        .setNanos(nanos)
        .build()
}
