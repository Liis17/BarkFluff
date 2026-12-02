package com.barkfluff.client.cache

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.withTransaction
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import barkfluff.shared.Shared
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.model.ChatFolder
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.FederatedChatStatus
import com.barkfluff.client.domain.model.LastMessageSummary
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserBadgeInfo
import com.barkfluff.client.notifications.isPushPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File
import java.security.SecureRandom

data class CacheScope(val id: String) {
    companion object {
        fun from(globalParam: GlobalParam): CacheScope? {
            val server = globalParam.socketBeacon.ifBlank { globalParam.socketMessages }
            if (server.isBlank() || globalParam.userId <= 0L) return null
            return CacheScope("$server|${globalParam.userId}")
        }
    }
}

data class CachedChatDisplay(
    val title: String,
    val avatarFileId: String?,
    val otherUserId: Long,
    val accountStatus: AccountStatus = AccountStatus.ACTIVE,
)

internal fun mergeCachedChatDisplay(previous: ChatSummary?, incoming: ChatSummary): ChatSummary =
    previous?.let {
        incoming.copy(
            title = incoming.title.ifBlank { it.title },
            picture = incoming.picture.ifBlank { it.picture },
            pictureFileId = incoming.pictureFileId.ifBlank { it.pictureFileId },
            picturePreviewFileId = incoming.picturePreviewFileId.ifBlank { it.picturePreviewFileId },
            memberIds = incoming.memberIds.ifEmpty { it.memberIds },
        )
    } ?: incoming

data class CachedChatList(
    val chats: List<ChatSummary>,
    val folders: List<ChatFolder>,
    val displays: Map<String, CachedChatDisplay>,
    val totalCount: Int,
    val localReadBadgeOwners: Set<LocalReadBadgeOwner> = emptySet(),
)

data class LocalReadBadgeOwner(val scopeId: String, val chatId: String, val messageId: Long)

data class ChatCacheStats(
    val chatCount: Int,
    val messageCount: Int,
    val sizeBytes: Long
)

data class ChatReadThrough(val chatId: String, val throughMessageId: Long)

sealed interface ChatReadOverlayEvent

data class ChatReadMessages(
    val scopeId: String,
    val chatId: String,
    val messageIds: List<Long>,
    val locallyAdjustedMessageIds: List<Long> = messageIds,
    val occurredAtMillis: Long = System.currentTimeMillis(),
) : ChatReadOverlayEvent

data class ChatReadConfirmed(
    val scopeId: String,
    val chatId: String,
    val messageId: Long,
    val occurredAtMillis: Long = System.currentTimeMillis(),
    val requiresListRefresh: Boolean = false,
) : ChatReadOverlayEvent

data class ChatReadRejected(
    val scopeId: String,
    val chatId: String,
    val messageIds: List<Long>,
    val locallyAdjustedMessageIds: List<Long>,
    val occurredAtMillis: Long = System.currentTimeMillis(),
) : ChatReadOverlayEvent

data class PendingReadEnqueueResult(
    val messageIds: List<Long>,
    val locallyAdjustedMessageIds: List<Long>,
)

internal fun exactReadHasKnownUnreadContribution(
    messageId: Long,
    firstUnreadMessageId: Long,
    lastMessageId: Long,
    countUnread: Long,
): Boolean = countUnread > 0L && firstUnreadMessageId > 0L &&
    messageId == firstUnreadMessageId && messageId <= lastMessageId

internal fun isConfirmedIncomingReadByCurrentUser(
    senderId: Long,
    currentUserId: Long,
    readBy: Collection<Long>,
): Boolean = currentUserId > 0L && senderId != currentUserId && currentUserId in readBy

data class ReadByCacheUpdate(
    val confirmedIncoming: Boolean,
    val unreadContributionConfirmed: Boolean,
    val needsListRefresh: Boolean,
)

data class ClearCacheOptions(
    val historyMessages: Int,
    val secretMessages: Int,
    val pendingOutgoing: Int,
    val drafts: Int,
)

data class CachedChatDraft(
    val chatId: String,
    val text: String,
    val replyToMessageId: Long,
    val revision: String,
    val generation: Long,
    val syncState: Int
)

enum class ProtectedChatDraftKind(val value: Int) { PRIVATE(1), SECRET(2) }

data class ProtectedChatDraftKey(
    val scope: CacheScope,
    val deviceId: String,
    val chatId: String,
    val kind: ProtectedChatDraftKind,
)

data class ProtectedChatDraftContent(
    val plaintext: String? = null,
    val ciphertext: ByteArray? = null,
    val nonce: ByteArray? = null,
)

data class ProtectedChatDraftRecord(val generation: Long, val content: ProtectedChatDraftContent)

class ProtectedChatDraftLease internal constructor(
    internal val key: ProtectedChatDraftKey,
    internal val bindingId: String,
    val generation: Long,
    internal val databaseEpoch: Long,
    internal val keyEpoch: Long,
)

/** Durable composer preview metadata. The bytes live below noBackupFilesDir/composer. */
data class ComposerAttachment(
    val attachmentIndex: Int,
    val path: String,
    val kind: String,
    val fileName: String?,
    val mimeType: String?,
    val generation: Long,
    val createdAtMillis: Long,
)

@Entity(tableName = "chat_cache_meta")
data class CachedChatMetaEntity(
    @PrimaryKey val scopeId: String,
    val totalCount: Int,
    val updatedAtMillis: Long
)

@Entity(tableName = "cached_chats", primaryKeys = ["scopeId", "chatId"])
data class CachedChatEntity(
    val scopeId: String,
    val chatId: String,
    val title: String,
    val picture: String,
    val pictureFileId: String,
    val picturePreviewFileId: String,
    val isGroupChat: Boolean,
    val lastMessageId: Long?,
    val lastMessageSenderId: Long?,
    val lastMessageText: String?,
    val lastMessageSentAt: Long?,
    val lastMessageReadBy: String,
    val memberIds: String,
    val countUnread: Long,
    val firstUnreadMessageId: Long,
    val chatTypeNumber: Int,
    val lastActivityAt: Long,
    val privateInviteStateNumber: Int,
    val privateInviterUserId: Long,
    @ColumnInfo(defaultValue = "0") val hasDraft: Boolean,
    @ColumnInfo(defaultValue = "''") val lastMessageSenderUuid: String = "",
    @ColumnInfo(defaultValue = "''") val remotePeerUuid: String = "",
    @ColumnInfo(defaultValue = "''") val remotePeerServerName: String = "",
    @ColumnInfo(defaultValue = "0") val isFederated: Boolean = false,
    @ColumnInfo(defaultValue = "0") val federatedStatusNumber: Int = 0,
)

@Entity(tableName = "federated_first_messages", primaryKeys = ["scopeId", "targetUuid"])
data class FederatedFirstMessageEntity(
    val scopeId: String,
    val targetUuid: String,
    val text: String,
    val clientOperationId: String,
    val attempted: Boolean,
    val accepted: Boolean,
    val rejected: Boolean,
    val chatId: String,
    val revision: Long,
)

data class FederatedFirstMessage(
    val targetUuid: String,
    val text: String,
    val clientOperationId: String,
    val attempted: Boolean,
    val accepted: Boolean,
    val rejected: Boolean,
    val chatId: String,
    val revision: Long,
)

interface FederatedFirstMessageCache {
    suspend fun federatedFirstMessage(scope: CacheScope, targetUuid: String): FederatedFirstMessage?
    suspend fun saveFederatedFirstMessageText(scope: CacheScope, targetUuid: String, text: String): FederatedFirstMessage
    suspend fun beginFederatedFirstMessageSend(scope: CacheScope, targetUuid: String): FederatedFirstMessage?
    suspend fun markFederatedFirstMessageAccepted(scope: CacheScope, targetUuid: String, operationId: String, chatId: String): Boolean
    suspend fun markFederatedFirstMessageRejected(scope: CacheScope, targetUuid: String, operationId: String): Boolean
    suspend fun deleteFederatedFirstMessage(scope: CacheScope, targetUuid: String, operationId: String): Boolean
}

private fun FederatedFirstMessageEntity.toDomain() = FederatedFirstMessage(
    targetUuid = targetUuid,
    text = text,
    clientOperationId = clientOperationId,
    attempted = attempted,
    accepted = accepted,
    rejected = rejected,
    chatId = chatId,
    revision = revision,
)

@Entity(tableName = "cached_chat_drafts", primaryKeys = ["scopeId", "chatId"])
data class CachedChatDraftEntity(
    val scopeId: String,
    val chatId: String,
    val text: String,
    val replyToMessageId: Long,
    val revision: String,
    val generation: Long,
    val syncState: Int
)

@Entity(
    tableName = "protected_chat_drafts",
    primaryKeys = ["scopeId", "deviceId", "chatId", "kind"],
)
data class ProtectedChatDraftEntity(
    val scopeId: String,
    val deviceId: String,
    val chatId: String,
    val kind: Int,
    val bindingId: String,
    val generation: Long,
    val deleted: Boolean,
    val plaintext: String?,
    val ciphertext: ByteArray?,
    val nonce: ByteArray?,
)

@Entity(
    tableName = "composer_attachments",
    primaryKeys = ["scopeId", "chatId", "attachmentIndex"],
    indices = [androidx.room.Index(value = ["scopeId", "chatId"])]
)
data class ComposerAttachmentEntity(
    val scopeId: String,
    val chatId: String,
    val attachmentIndex: Int,
    val path: String,
    val kind: String,
    val fileName: String?,
    val mimeType: String?,
    val generation: Long,
    val createdAtMillis: Long,
)

@Entity(tableName = "cached_chat_folders", primaryKeys = ["scopeId", "folderId"])
data class CachedChatFolderEntity(
    val scopeId: String,
    val folderId: String,
    val folderName: String,
    val folderIcon: String,
    val chatIds: String,
    val sortOrder: Int
)

@Entity(tableName = "cached_chat_displays", primaryKeys = ["scopeId", "chatId"])
data class CachedChatDisplayEntity(
    val scopeId: String,
    val chatId: String,
    val title: String,
    val avatarFileId: String?,
    val otherUserId: Long,
    @ColumnInfo(defaultValue = "0") val accountStatusNumber: Int,
)

@Entity(tableName = "cached_user_badges", primaryKeys = ["scopeId", "userId", "badgeId"])
data class CachedUserBadgeEntity(
    val scopeId: String,
    val userId: Long,
    val badgeId: Int,
    val name: String,
    val description: String,
    val imageUrl: String,
    val miniImageUrl: String,
    val assignedAt: Long,
    val isPrimary: Boolean,
    val position: Int,
)

internal fun CachedUserBadgeEntity.toDomain() = UserBadgeInfo(
    badgeId = badgeId,
    name = name,
    description = description,
    imageUrl = imageUrl,
    miniImageUrl = miniImageUrl,
    assignedAtMillis = assignedAt,
    isPrimary = isPrimary,
)

internal fun UserBadgeInfo.toCacheEntity(scopeId: String, userId: Long, position: Int) = CachedUserBadgeEntity(
    scopeId = scopeId,
    userId = userId,
    badgeId = badgeId,
    name = name,
    description = description,
    imageUrl = imageUrl,
    miniImageUrl = miniImageUrl,
    assignedAt = assignedAtMillis,
    isPrimary = isPrimary,
    position = position,
)

@Entity(
    tableName = "cached_messages",
    primaryKeys = ["scopeId", "chatId", "messageId"]
)
data class CachedMessageEntity(
    val scopeId: String,
    val chatId: String,
    val messageId: Long,
    val sentAtMillis: Long,
    val payload: ByteArray
)

@Entity(
    tableName = "cached_private_messages",
    primaryKeys = ["scopeId", "chatId", "messageId"]
)
data class CachedPrivateMessageEntity(
    val scopeId: String,
    val chatId: String,
    val messageId: Long,
    val sentAtMillis: Long,
    val payload: ByteArray
)

@Entity(
    tableName = "cached_secret_messages",
    primaryKeys = ["scopeId", "chatId", "messageId"]
)
data class CachedSecretMessageEntity(
    val scopeId: String,
    val chatId: String,
    val messageId: String,
    val senderLabel: String,
    val plaintext: String,
    val sentAtMillis: Long
)

data class CachedSecretMessage(
    val messageId: String,
    val senderLabel: String,
    val plaintext: String,
    val sentAtMillis: Long
)
@Dao
interface ChatCacheDao {
    @Query("SELECT * FROM chat_cache_meta WHERE scopeId = :scopeId")
    suspend fun meta(scopeId: String): CachedChatMetaEntity?

    @Query("DELETE FROM chat_cache_meta")
    suspend fun deleteAllMeta()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMeta(meta: CachedChatMetaEntity)

    @Query("SELECT * FROM cached_chats WHERE scopeId = :scopeId ORDER BY lastActivityAt DESC")
    suspend fun chats(scopeId: String): List<CachedChatEntity>

    @Query("SELECT * FROM cached_chats WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun chat(scopeId: String, chatId: String): CachedChatEntity?

    @Query("SELECT * FROM cached_chats WHERE scopeId = :scopeId AND chatId IN (:chatIds)")
    suspend fun chatsByIds(scopeId: String, chatIds: List<String>): List<CachedChatEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChats(chats: List<CachedChatEntity>)

    @Query("SELECT * FROM federated_first_messages WHERE scopeId = :scopeId AND targetUuid = :targetUuid")
    suspend fun federatedFirstMessage(scopeId: String, targetUuid: String): FederatedFirstMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFederatedFirstMessage(message: FederatedFirstMessageEntity)

    @Query("UPDATE federated_first_messages SET attempted = 1 WHERE scopeId = :scopeId AND targetUuid = :targetUuid AND clientOperationId = :operationId")
    suspend fun markFederatedFirstMessageAttempted(scopeId: String, targetUuid: String, operationId: String): Int

    @Query("UPDATE federated_first_messages SET accepted = 1, rejected = 0, chatId = :chatId, revision = revision + 1 WHERE scopeId = :scopeId AND targetUuid = :targetUuid AND clientOperationId = :operationId")
    suspend fun markFederatedFirstMessageAccepted(scopeId: String, targetUuid: String, operationId: String, chatId: String): Int

    @Query("UPDATE federated_first_messages SET rejected = 1, revision = revision + 1 WHERE scopeId = :scopeId AND targetUuid = :targetUuid AND clientOperationId = :operationId AND accepted = 0")
    suspend fun markFederatedFirstMessageRejected(scopeId: String, targetUuid: String, operationId: String): Int

    @Query("DELETE FROM federated_first_messages WHERE scopeId = :scopeId AND targetUuid = :targetUuid AND clientOperationId = :operationId")
    suspend fun deleteFederatedFirstMessage(scopeId: String, targetUuid: String, operationId: String): Int

    @Query("DELETE FROM cached_chats WHERE scopeId = :scopeId")
    suspend fun deleteChats(scopeId: String)

    @Query("DELETE FROM cached_chats")
    suspend fun deleteAllChats()

    @Query("DELETE FROM cached_chats WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun deleteChat(scopeId: String, chatId: String)

    @Query("DELETE FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun deleteChatMessages(scopeId: String, chatId: String)

    @Query("DELETE FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun deleteChatPrivateMessages(scopeId: String, chatId: String)

    @Query("SELECT * FROM cached_chat_folders WHERE scopeId = :scopeId ORDER BY sortOrder")
    suspend fun folders(scopeId: String): List<CachedChatFolderEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFolders(folders: List<CachedChatFolderEntity>)

    @Query("DELETE FROM cached_chat_folders WHERE scopeId = :scopeId")
    suspend fun deleteFolders(scopeId: String)

    @Query("DELETE FROM cached_chat_folders")
    suspend fun deleteAllFolders()

    @Query("SELECT * FROM cached_chat_displays WHERE scopeId = :scopeId")
    suspend fun displays(scopeId: String): List<CachedChatDisplayEntity>

    @Query("DELETE FROM cached_chat_displays")
    suspend fun deleteAllDisplays()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDisplay(display: CachedChatDisplayEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDisplays(displays: List<CachedChatDisplayEntity>)

    @Query("SELECT * FROM cached_user_badges WHERE scopeId = :scopeId AND userId = :userId ORDER BY position")
    fun observeUserBadges(scopeId: String, userId: Long): Flow<List<CachedUserBadgeEntity>>

    @Query("SELECT * FROM cached_user_badges WHERE scopeId = :scopeId AND userId = :userId ORDER BY position")
    suspend fun userBadges(scopeId: String, userId: Long): List<CachedUserBadgeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUserBadges(badges: List<CachedUserBadgeEntity>)

    @Query("DELETE FROM cached_user_badges WHERE scopeId = :scopeId AND userId = :userId")
    suspend fun deleteUserBadges(scopeId: String, userId: Long)

    @Query("DELETE FROM cached_user_badges")
    suspend fun deleteAllUserBadges()

    @Query("UPDATE cached_user_badges SET isPrimary = CASE WHEN badgeId = :badgeId THEN 1 ELSE 0 END WHERE scopeId = :scopeId AND userId = :userId")
    suspend fun updatePrimaryUserBadge(scopeId: String, userId: Long, badgeId: Int)

    @Query("SELECT * FROM cached_chat_drafts WHERE scopeId = :scopeId")
    suspend fun drafts(scopeId: String): List<CachedChatDraftEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDraft(draft: CachedChatDraftEntity)

    @Query("DELETE FROM cached_chat_drafts WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun deleteDraft(scopeId: String, chatId: String)

    @Query("SELECT * FROM protected_chat_drafts WHERE scopeId = :scopeId AND deviceId = :deviceId AND chatId = :chatId AND kind = :kind")
    suspend fun protectedDraft(scopeId: String, deviceId: String, chatId: String, kind: Int): ProtectedChatDraftEntity?

    @Query("SELECT * FROM protected_chat_drafts WHERE (:scopeId IS NULL OR scopeId = :scopeId) AND (:deviceId IS NULL OR deviceId = :deviceId) AND (:chatId IS NULL OR chatId = :chatId) AND (:kind IS NULL OR kind = :kind)")
    suspend fun protectedDrafts(
        scopeId: String?,
        deviceId: String?,
        chatId: String?,
        kind: Int?,
    ): List<ProtectedChatDraftEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProtectedDraft(draft: ProtectedChatDraftEntity)

    @Query("DELETE FROM protected_chat_drafts WHERE scopeId = :scopeId AND deviceId = :deviceId AND chatId = :chatId AND kind = :kind")
    suspend fun deleteProtectedDraft(scopeId: String, deviceId: String, chatId: String, kind: Int)

    @Query("DELETE FROM protected_chat_drafts WHERE (:scopeId IS NULL OR scopeId = :scopeId) AND (:deviceId IS NULL OR deviceId = :deviceId) AND (:chatId IS NULL OR chatId = :chatId) AND (:kind IS NULL OR kind = :kind)")
    suspend fun deleteProtectedDrafts(
        scopeId: String?,
        deviceId: String?,
        chatId: String?,
        kind: Int?,
    )

    @Query("SELECT * FROM composer_attachments WHERE scopeId = :scopeId AND chatId = :chatId ORDER BY attachmentIndex")
    suspend fun composerAttachments(scopeId: String, chatId: String): List<ComposerAttachmentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertComposerAttachments(attachments: List<ComposerAttachmentEntity>)

    @Query("DELETE FROM composer_attachments WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun deleteComposerAttachments(scopeId: String, chatId: String)

    @Query("DELETE FROM composer_attachments WHERE scopeId = :scopeId")
    suspend fun deleteAllComposerAttachments(scopeId: String)

    @Query("SELECT DISTINCT chatId FROM composer_attachments WHERE scopeId = :scopeId")
    suspend fun composerChatIds(scopeId: String): List<String>

    @Query("SELECT * FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId ORDER BY sentAtMillis DESC LIMIT :limit")
    suspend fun latestMessages(scopeId: String, chatId: String, limit: Int): List<CachedMessageEntity>

    @Query("SELECT * FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId < :beforeMessageId ORDER BY messageId DESC LIMIT :limit")
    suspend fun messagesBefore(scopeId: String, chatId: String, beforeMessageId: Long, limit: Int): List<CachedMessageEntity>

    @Query("SELECT * FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId > :afterMessageId ORDER BY messageId ASC LIMIT :limit")
    suspend fun messagesAfter(scopeId: String, chatId: String, afterMessageId: Long, limit: Int): List<CachedMessageEntity>

    @Query("SELECT * FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId = :messageId")
    suspend fun message(scopeId: String, chatId: String, messageId: Long): CachedMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(messages: List<CachedMessageEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessageIfAbsent(message: CachedMessageEntity)

    @Query("DELETE FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId = :messageId")
    suspend fun deleteMessage(scopeId: String, chatId: String, messageId: Long)

    @Query("DELETE FROM cached_messages")
    suspend fun deleteAllMessages()
    @Query("SELECT * FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId ORDER BY sentAtMillis DESC LIMIT :limit")
    suspend fun latestPrivateMessages(scopeId: String, chatId: String, limit: Int): List<CachedPrivateMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPrivateMessages(messages: List<CachedPrivateMessageEntity>)

    @Query("DELETE FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId = :messageId")
    suspend fun deletePrivateMessage(scopeId: String, chatId: String, messageId: Long)

    @Query("DELETE FROM cached_private_messages")
    suspend fun deleteAllPrivateMessages()

    @Query("SELECT * FROM cached_secret_messages WHERE scopeId = :scopeId AND chatId = :chatId ORDER BY sentAtMillis DESC LIMIT :limit")
    suspend fun latestSecretMessages(scopeId: String, chatId: String, limit: Int): List<CachedSecretMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSecretMessage(message: CachedSecretMessageEntity)

    @Query("SELECT COUNT(*) FROM cached_private_messages")
    suspend fun privateMessageCount(): Int

    @Query("SELECT COUNT(*) FROM cached_secret_messages")
    suspend fun secretMessageCount(): Int

    @Query("DELETE FROM cached_secret_messages")
    suspend fun deleteAllSecretMessages()

    @Query("SELECT COUNT(*) FROM cached_chats")
    suspend fun chatCount(): Int

    @Query("SELECT COUNT(*) FROM cached_messages")
    suspend fun messageCount(): Int
}

@Database(
    entities = [
        CachedChatMetaEntity::class,
        CachedChatEntity::class,
        CachedChatFolderEntity::class,
        CachedChatDisplayEntity::class,
        CachedUserBadgeEntity::class,
        CachedChatDraftEntity::class,
        ProtectedChatDraftEntity::class,
        ComposerAttachmentEntity::class,
        CachedMessageEntity::class,
        CachedPrivateMessageEntity::class,
        CachedSecretMessageEntity::class,
        FederatedFirstMessageEntity::class,
        OutgoingMessageEntity::class,
        OutgoingAttachmentEntity::class,
        PendingMessageReadEntity::class,
        PendingChatReadRangeEntity::class
    ],
    version = 11,
    exportSchema = true
)
abstract class ChatCacheDatabase : RoomDatabase() {
    abstract fun cacheDao(): ChatCacheDao
    abstract fun outgoingDao(): OutgoingMessageDao
    abstract fun pendingReadDao(): PendingMessageReadDao
    abstract fun pendingChatReadRangeDao(): PendingChatReadRangeDao
}

class ChatCacheRepository(context: Context, private val secretChats: com.barkfluff.client.repository.SecretChatRepository? = null) : FederatedFirstMessageCache {

    private val appContext = context.applicationContext
    private val databaseMutex = Mutex()
    private val protectedDraftMutex = Mutex()
    private val protectedDraftEpochs = mutableMapOf<ProtectedChatDraftKey, Long>()
    private var protectedDraftDatabaseEpoch = 0L
    private val _protectedDraftInvalidations = MutableStateFlow(0L)
    internal val protectedDraftInvalidations = _protectedDraftInvalidations.asStateFlow()

    @Volatile
    private var database: ChatCacheDatabase? = null

    private val securePreferences by lazy {
        val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        EncryptedSharedPreferences.create(
            KEY_PREFERENCES,
            masterKeyAlias,
            appContext,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private val _clearedEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val clearedEvents = _clearedEvents.asSharedFlow()

    /**
     * Экран чата подтвердил прочтение. Сервер не рассылает ReadBy для уже прочитанных сообщений,
     * поэтому без этого сигнала список не узнает о прочтении, если единственное эхо потерялось.
     */
    private val _chatReadLocally = MutableSharedFlow<ChatReadThrough>(extraBufferCapacity = 16)
    val chatReadLocally = _chatReadLocally.asSharedFlow()

    private val _chatReadOverlayEvents = MutableSharedFlow<ChatReadOverlayEvent>(extraBufferCapacity = 512)
    val chatReadOverlayEvents = _chatReadOverlayEvents.asSharedFlow()

    fun notifyChatRead(chatId: String, throughMessageId: Long) {
        _chatReadLocally.tryEmit(ChatReadThrough(chatId, throughMessageId))
    }

    suspend fun enqueuePendingMessageReads(
        scope: CacheScope,
        chatId: String,
        messageIds: Collection<Long>,
    ): PendingReadEnqueueResult = withContext(Dispatchers.IO) {
        require(chatId.isNotBlank())
        val ids = messageIds.asSequence().filter { it > 0L }.distinct().toList()
        if (ids.isEmpty()) return@withContext PendingReadEnqueueResult(emptyList(), emptyList())
        require(CacheScope.from(GlobalParam(appContext)) == scope) { "Read receipt belongs to a different account" }
        val currentUserId = GlobalParam(appContext).userId
        val db = database()
        val result = db.withTransaction {
            require(CacheScope.from(GlobalParam(appContext)) == scope) { "Read receipt belongs to a different account" }
            val pendingDao = db.pendingReadDao()
            val cacheDao = db.cacheDao()
            val cachedChat = cacheDao.chat(scope.id, chatId)
            val insertedIds = ids.filter { messageId ->
                pendingDao.insert(PendingMessageReadEntity(scope.id, messageId, chatId)) != -1L
            }
            val locallyFlaggedIds = insertedIds.filter { messageId ->
                val entity = cacheDao.message(scope.id, chatId, messageId) ?: return@filter false
                val message = parseMessage(entity.payload) ?: return@filter false
                if (message.senderId == currentUserId ||
                    message.isPushPreview() || currentUserId in message.readByList
                ) return@filter false
                val updated = message.toBuilder().addReadBy(currentUserId).build()
                cacheDao.upsertMessages(listOf(entity.copy(payload = updated.toByteArray())))
                pendingDao.setLocalOverlay(scope.id, messageId, 0, true)
                true
            }
            val adjustedIds = locallyFlaggedIds.filter { id ->
                cachedChat?.let {
                    exactReadHasKnownUnreadContribution(
                        id,
                        it.firstUnreadMessageId,
                        it.lastMessageId ?: 0L,
                        it.countUnread,
                    )
                } == true
            }
            locallyFlaggedIds.forEach { messageId ->
                pendingDao.setLocalOverlay(
                    scope.id,
                    messageId,
                    if (messageId in adjustedIds) 1 else 0,
                    true,
                )
            }
            if (adjustedIds.isNotEmpty() && cachedChat != null) {
                val unreadAfter = (cachedChat.countUnread - adjustedIds.size).coerceAtLeast(0L)
                cacheDao.upsertChats(listOf(cachedChat.copy(
                    countUnread = unreadAfter,
                    firstUnreadMessageId = 0L,
                )))
            }
            PendingReadEnqueueResult(
                messageIds = insertedIds,
                locallyAdjustedMessageIds = adjustedIds,
            )
        }
        if (result.messageIds.isNotEmpty()) {
            _chatReadOverlayEvents.tryEmit(
                ChatReadMessages(
                    scope.id,
                    chatId,
                    result.messageIds,
                    result.locallyAdjustedMessageIds,
                )
            )
        }
        result
    }

    suspend fun acknowledgePendingMessageRead(scope: CacheScope, messageId: Long) = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
        val db = database()
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
        val confirmed = db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction null
            val pendingDao = db.pendingReadDao()
            val pending = pendingDao.get(scope.id, messageId) ?: return@withTransaction null
            if (pending.serverAcknowledgedAtMillis > 0L) return@withTransaction null
            val cacheDao = db.cacheDao()
            val message = cacheDao.message(scope.id, pending.chatId, messageId)
                ?.let { parseMessage(it.payload) }
            pendingDao.acknowledge(scope.id, messageId, System.currentTimeMillis())
            val decremented = message != null && message.senderId != GlobalParam(appContext).userId &&
                pending.localUnreadAdjustment == 0 &&
                decrementUnreadForExactRead(cacheDao, scope.id, pending.chatId, messageId)
            pending.chatId to decremented
        }
        if (confirmed != null && CacheScope.from(GlobalParam(appContext)) == scope) {
            _chatReadOverlayEvents.tryEmit(
                ChatReadConfirmed(scope.id, confirmed.first, messageId, requiresListRefresh = !confirmed.second)
            )
        }
    }

    suspend fun rejectPendingMessageRead(scope: CacheScope, messageId: Long) = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
        val db = database()
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
        val rejected = db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction null
            val pendingDao = db.pendingReadDao()
            val row = pendingDao.get(scope.id, messageId) ?: return@withTransaction null
            if (row.serverAcknowledgedAtMillis > 0L) return@withTransaction null
            if (pendingDao.delete(scope.id, messageId) == 0) return@withTransaction null
            val cacheDao = db.cacheDao()
            val currentUserId = GlobalParam(appContext).userId
            if (row.localReadFlagAdded) {
                val messageEntity = cacheDao.message(scope.id, row.chatId, row.messageId)
                val message = messageEntity?.let { parseMessage(it.payload) }
                if (messageEntity != null && message != null && currentUserId in message.readByList) {
                    val updated = message.toBuilder()
                        .clearReadBy()
                        .addAllReadBy(message.readByList.filterNot { it == currentUserId })
                        .build()
                    cacheDao.upsertMessages(listOf(messageEntity.copy(payload = updated.toByteArray())))
                }
            }
            val chat = cacheDao.chat(scope.id, row.chatId)
            if (chat != null && row.localUnreadAdjustment > 0) {
                val count = (chat.countUnread + row.localUnreadAdjustment).coerceAtMost(Long.MAX_VALUE)
                cacheDao.upsertChats(listOf(chat.copy(
                    countUnread = count,
                    firstUnreadMessageId = if (chat.firstUnreadMessageId <= 0L) row.messageId else chat.firstUnreadMessageId,
                )))
            }
            row
        }
        if (rejected != null) {
            _chatReadOverlayEvents.tryEmit(
                ChatReadRejected(
                    scope.id,
                    rejected.chatId,
                    listOf(rejected.messageId),
                    if (rejected.localUnreadAdjustment > 0) listOf(rejected.messageId) else emptyList(),
                )
            )
        }
    }

    suspend fun readChatList(scope: CacheScope): CachedChatList? = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext null
        val db = database()
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext null
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction null
            val dao = db.cacheDao()
            val meta = dao.meta(scope.id) ?: return@withTransaction null
            val displays = dao.displays(scope.id).associate { display ->
                display.chatId to CachedChatDisplay(
                    display.title,
                    display.avatarFileId,
                    display.otherUserId,
                    AccountStatus.fromStoredNumber(display.accountStatusNumber),
                )
            }
            CachedChatList(
                chats = dao.chats(scope.id).map { it.toChatData() },
                folders = dao.folders(scope.id).map { it.toChatFolder() },
                displays = displays,
                totalCount = meta.totalCount,
                localReadBadgeOwners = db.pendingReadDao().all(scope.id)
                    .filter { it.localUnreadAdjustment > 0 }
                    .mapTo(linkedSetOf()) { LocalReadBadgeOwner(scope.id, it.chatId, it.messageId) },
            )
        }
    }

    suspend fun readCachedChatSummary(scope: CacheScope, chatId: String): ChatSummary? = withContext(Dispatchers.IO) {
        database().cacheDao().chat(scope.id, chatId)?.toChatData()
    }

    suspend fun saveChatPage(
        scope: CacheScope,
        chats: List<ChatSummary>,
        totalCount: Int,
        folders: List<ChatFolder>? = null,
        replaceExisting: Boolean = false,
        removedChatIds: Collection<String> = emptyList(),
        preserveCachedDisplayWhenEmpty: Boolean = false,
        localReadBadgeOwners: Collection<LocalReadBadgeOwner> = emptyList(),
        authoritativeChatIds: Collection<String> = emptyList(),
        readSnapshotStartedAtMillis: Long? = null,
    ) = protectedDraftMutex.withLock {
        withContext(NonCancellable + Dispatchers.IO) {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
            val db = database()
            val invalidatedKeys = db.withTransaction {
                if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction emptySet()
                val dao = db.cacheDao()
                val invalidated = mutableSetOf<ProtectedChatDraftKey>()
                val pendingReadDao = db.pendingReadDao()
                dao.upsertMeta(CachedChatMetaEntity(scope.id, totalCount, System.currentTimeMillis()))
                val incompleteDisplayIds = if (!preserveCachedDisplayWhenEmpty || replaceExisting) emptyList() else chats.filter { chat ->
                    !chat.isGroupChat && (
                        chat.title.isBlank() || chat.picture.isBlank() || chat.pictureFileId.isBlank() ||
                            chat.picturePreviewFileId.isBlank() || chat.memberIds.isEmpty()
                        )
                }.map { it.id }
                val existingChats = if (incompleteDisplayIds.isEmpty()) emptyMap() else {
                    dao.chatsByIds(scope.id, incompleteDisplayIds).associate { it.chatId to it.toChatData() }
                }
                val mergedChats = chats.map { chat -> mergeCachedChatDisplay(existingChats[chat.id], chat) }.toMutableList()
                if (replaceExisting) dao.deleteChats(scope.id)
                removedChatIds.forEach { chatId ->
                    rollbackPendingReadFlags(
                        scope.id,
                        chatId,
                        pendingReadDao.forChat(scope.id, chatId),
                        dao,
                        GlobalParam(appContext).userId,
                    )
                    dao.deleteChat(scope.id, chatId)
                    pendingReadDao.clearChat(scope.id, chatId)
                    invalidated += invalidateProtectedDraftsUnlocked(dao, scope.id, null, chatId, null)
                }
                val authoritativeIds = if (readSnapshotStartedAtMillis != null) authoritativeChatIds.toSet() else emptySet()
                if (authoritativeIds.isNotEmpty()) {
                    val ownersByMessageId = localReadBadgeOwners
                        .filter { it.scopeId == scope.id && it.chatId in authoritativeIds && it.messageId > 0L }
                        .associateBy { it.messageId }
                    pendingReadDao.all(scope.id)
                        .filter { it.chatId in authoritativeIds }
                        .forEach { row ->
                            val owner = ownersByMessageId[row.messageId]
                            pendingReadDao.setLocalUnreadAdjustment(
                                scope.id,
                                row.messageId,
                                if (owner?.chatId == row.chatId && row.localReadFlagAdded) 1 else 0,
                            )
                        }
                }
                localReadBadgeOwners.asSequence()
                    .filter { it.scopeId == scope.id && it.messageId > 0L }
                    .distinct()
                    .forEach { owner ->
                        val chatIndex = mergedChats.indexOfFirst { it.id == owner.chatId }
                        if (chatIndex < 0) return@forEach
                        val pending = pendingReadDao.get(scope.id, owner.messageId)
                        if (pending?.chatId == owner.chatId && pending.localReadFlagAdded) {
                            pendingReadDao.setLocalUnreadAdjustment(scope.id, owner.messageId, 1)
                        } else if (pending == null) {
                            // A rejection may commit after the reducer produced its snapshot but before
                            // this write. Restore that exact owner instead of persisting its stale delta.
                            val chat = mergedChats[chatIndex]
                            mergedChats[chatIndex] = chat.copy(
                                countUnread = (chat.countUnread + 1L).coerceAtMost(Long.MAX_VALUE),
                                firstUnreadMessageId = if (chat.firstUnreadMessageId > 0L) {
                                    minOf(chat.firstUnreadMessageId, owner.messageId)
                                } else owner.messageId,
                            )
                        }
                    }
                if (mergedChats.isNotEmpty()) dao.upsertChats(mergedChats.map { it.toEntity(scope.id) })
                if (readSnapshotStartedAtMillis != null) {
                    pendingReadDao.all(scope.id)
                        .filter { row ->
                            row.chatId in authoritativeIds && row.serverAcknowledgedAtMillis > 0L &&
                                readSnapshotStartedAtMillis > row.serverAcknowledgedAtMillis
                        }
                        .forEach { pendingReadDao.delete(scope.id, it.messageId) }
                }
                if (folders != null) {
                    dao.deleteFolders(scope.id)
                    if (folders.isNotEmpty()) dao.upsertFolders(folders.map { it.toEntity(scope.id) })
                }
                invalidated
            }
            publishProtectedDraftInvalidation(invalidatedKeys)
        }
    }

    /** DeleteChat: убирает чат из кешированного списка; при contentWiped — и его сообщения. */
    suspend fun removeChat(scope: CacheScope, chatId: String, totalCount: Int, contentWiped: Boolean) =
        protectedDraftMutex.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
                val db = database()
                val invalidatedKeys = db.withTransaction {
                    if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction emptySet()
                    val dao = db.cacheDao()
                    val pendingDao = db.pendingReadDao()
                    rollbackPendingReadFlags(
                        scope.id,
                        chatId,
                        pendingDao.forChat(scope.id, chatId),
                        dao,
                        GlobalParam(appContext).userId,
                    )
                    dao.deleteChat(scope.id, chatId)
                    dao.upsertMeta(CachedChatMetaEntity(scope.id, totalCount, System.currentTimeMillis()))
                    if (contentWiped) {
                        dao.deleteChatMessages(scope.id, chatId)
                        dao.deleteChatPrivateMessages(scope.id, chatId)
                    }
                    pendingDao.clearChat(scope.id, chatId)
                    invalidateProtectedDraftsUnlocked(dao, scope.id, null, chatId, null)
                }
                publishProtectedDraftInvalidation(invalidatedKeys)
            }
        }

    suspend fun saveDisplay(scope: CacheScope, chatId: String, display: CachedChatDisplay) =
        withContext(Dispatchers.IO) {
            database().cacheDao().upsertDisplay(
                CachedChatDisplayEntity(
                    scope.id,
                    chatId,
                    display.title,
                    display.avatarFileId,
                    display.otherUserId,
                    display.accountStatus.ordinal,
                )
            )
        }

    suspend fun saveDisplays(scope: CacheScope, displays: Map<String, CachedChatDisplay>) =
        withContext(Dispatchers.IO) {
            if (displays.isNotEmpty()) {
                database().cacheDao().upsertDisplays(displays.map { (chatId, display) ->
                    CachedChatDisplayEntity(
                        scope.id,
                        chatId,
                        display.title,
                        display.avatarFileId,
                        display.otherUserId,
                        display.accountStatus.ordinal,
                    )
                })
            }
        }

    /** ID текущего scope кеша (нода + пользователь) или null без авторизованной сессии. */
    fun currentScopeId(): String? = CacheScope.from(GlobalParam(appContext))?.id

    fun observeCurrentScope(): Flow<CacheScope?> = callbackFlow {
        val preferences = GlobalParam(appContext).sharedPreferences
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(CacheScope.from(GlobalParam(appContext)))
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(CacheScope.from(GlobalParam(appContext)))
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun observeUserBadges(userId: Long): Flow<List<CachedUserBadgeEntity>> = flow {
        val scope = CacheScope.from(GlobalParam(appContext)) ?: run {
            emit(emptyList())
            return@flow
        }
        emitAll(database().cacheDao().observeUserBadges(scope.id, userId))
    }

    suspend fun readUserBadges(userId: Long): List<CachedUserBadgeEntity> = withContext(Dispatchers.IO) {
        val scope = CacheScope.from(GlobalParam(appContext)) ?: return@withContext emptyList()
        database().cacheDao().userBadges(scope.id, userId)
    }

    suspend fun replaceUserBadges(userId: Long, badges: List<UserBadgeInfo>) = withContext(Dispatchers.IO) {
        val scope = CacheScope.from(GlobalParam(appContext)) ?: return@withContext
        val db = database()
        db.withTransaction {
            val dao = db.cacheDao()
            dao.deleteUserBadges(scope.id, userId)
            if (badges.isNotEmpty()) {
                dao.upsertUserBadges(badges.mapIndexed { index, badge -> badge.toCacheEntity(scope.id, userId, index) })
            }
        }
    }

    suspend fun updatePrimaryUserBadge(userId: Long, badgeId: Int, primaryBadge: UserBadgeInfo?) =
        withContext(Dispatchers.IO) {
            val scope = CacheScope.from(GlobalParam(appContext)) ?: return@withContext
            val db = database()
            db.withTransaction {
                val dao = db.cacheDao()
                val cached = dao.userBadges(scope.id, userId)
                dao.updatePrimaryUserBadge(scope.id, userId, badgeId)
                if (badgeId > 0 && cached.none { it.badgeId == badgeId } && primaryBadge != null) {
                    dao.upsertUserBadges(
                        listOf(primaryBadge.copy(isPrimary = true).toCacheEntity(scope.id, userId, cached.size))
                    )
                }
            }
        }

    suspend fun readChatDrafts(scope: CacheScope): List<CachedChatDraft> = withContext(Dispatchers.IO) {
        database().cacheDao().drafts(scope.id).map {
            CachedChatDraft(it.chatId, it.text, it.replyToMessageId, it.revision, it.generation, it.syncState)
        }
    }

    suspend fun saveChatDraft(scope: CacheScope, draft: CachedChatDraft) = withContext(Dispatchers.IO) {
        database().cacheDao().upsertDraft(
            CachedChatDraftEntity(scope.id, draft.chatId, draft.text, draft.replyToMessageId, draft.revision, draft.generation, draft.syncState)
        )
    }

    suspend fun deleteChatDraft(scope: CacheScope, chatId: String) = withContext(Dispatchers.IO) {
        database().cacheDao().deleteDraft(scope.id, chatId)
    }

    override suspend fun federatedFirstMessage(scope: CacheScope, targetUuid: String): FederatedFirstMessage? =
        withContext(Dispatchers.IO) {
            database().cacheDao().federatedFirstMessage(scope.id, targetUuid)?.toDomain()
        }

    override suspend fun saveFederatedFirstMessageText(
        scope: CacheScope,
        targetUuid: String,
        text: String,
    ): FederatedFirstMessage = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            val dao = db.cacheDao()
            val old = dao.federatedFirstMessage(scope.id, targetUuid)
            val operationId = when {
                old == null -> java.util.UUID.randomUUID().toString()
                old.text != text && old.attempted -> java.util.UUID.randomUUID().toString()
                else -> old.clientOperationId
            }
            val sameOperation = old?.clientOperationId == operationId
            val saved = FederatedFirstMessageEntity(
                scopeId = scope.id,
                targetUuid = targetUuid,
                text = text,
                clientOperationId = operationId,
                attempted = sameOperation && old?.attempted == true,
                accepted = sameOperation && old?.accepted == true,
                rejected = sameOperation && old?.rejected == true,
                chatId = if (sameOperation) old?.chatId.orEmpty() else "",
                revision = (old?.revision ?: 0L) + 1L,
            )
            dao.upsertFederatedFirstMessage(saved)
            saved.toDomain()
        }
    }

    override suspend fun beginFederatedFirstMessageSend(
        scope: CacheScope,
        targetUuid: String,
    ): FederatedFirstMessage? = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            val dao = db.cacheDao()
            val current = dao.federatedFirstMessage(scope.id, targetUuid) ?: return@withTransaction null
            if (current.text.isBlank() || current.accepted) return@withTransaction current.toDomain()
            dao.markFederatedFirstMessageAttempted(scope.id, targetUuid, current.clientOperationId)
            dao.federatedFirstMessage(scope.id, targetUuid)?.toDomain()
        }
    }

    override suspend fun markFederatedFirstMessageAccepted(
        scope: CacheScope,
        targetUuid: String,
        operationId: String,
        chatId: String,
    ): Boolean = withContext(Dispatchers.IO) {
        database().cacheDao().markFederatedFirstMessageAccepted(scope.id, targetUuid, operationId, chatId) == 1
    }

    override suspend fun markFederatedFirstMessageRejected(
        scope: CacheScope,
        targetUuid: String,
        operationId: String,
    ): Boolean = withContext(Dispatchers.IO) {
        database().cacheDao().markFederatedFirstMessageRejected(scope.id, targetUuid, operationId) == 1
    }

    override suspend fun deleteFederatedFirstMessage(
        scope: CacheScope,
        targetUuid: String,
        operationId: String,
    ): Boolean = withContext(Dispatchers.IO) {
        database().cacheDao().deleteFederatedFirstMessage(scope.id, targetUuid, operationId) == 1
    }

    internal suspend fun openProtectedChatDraft(
        key: ProtectedChatDraftKey,
        bindingId: String,
    ): ProtectedChatDraftLease = protectedDraftMutex.withLock {
        require(key.deviceId.isNotBlank() && key.chatId.isNotBlank() && bindingId.isNotBlank())
        withContext(NonCancellable + Dispatchers.IO) {
            val db = database()
            val (current, bindingChanged) = db.withTransaction {
                val dao = db.cacheDao()
                val existing = dao.protectedDraft(key.scope.id, key.deviceId, key.chatId, key.kind.value)
                if (existing != null && existing.bindingId != bindingId) {
                    existing.copy(
                        bindingId = bindingId,
                        generation = existing.generation + 1,
                        deleted = true,
                        plaintext = null,
                        ciphertext = null,
                        nonce = null,
                    ).also { dao.upsertProtectedDraft(it) } to true
                } else {
                    existing to false
                }
            }
            if (bindingChanged) publishProtectedDraftInvalidation(setOf(key))
            // Track even an empty row: a scoped clear must invalidate a lease whose first save
            // is still pending, or that late save could recreate a draft after cleanup.
            val keyEpoch = protectedDraftEpochs.getOrPut(key) { 0L }
            ProtectedChatDraftLease(
                key = key,
                bindingId = bindingId,
                generation = current?.generation ?: 0L,
                databaseEpoch = protectedDraftDatabaseEpoch,
                keyEpoch = keyEpoch,
            )
        }
    }

    internal suspend fun readProtectedChatDraft(lease: ProtectedChatDraftLease): ProtectedChatDraftRecord? =
        protectedDraftMutex.withLock {
            if (!isCurrent(lease)) return@withLock null
            withContext(Dispatchers.IO) {
                val row = database().cacheDao().protectedDraft(
                    lease.key.scope.id,
                    lease.key.deviceId,
                    lease.key.chatId,
                    lease.key.kind.value,
                ) ?: return@withContext null
                if (row.bindingId != lease.bindingId || row.deleted || !isCurrent(lease)) return@withContext null
                ProtectedChatDraftRecord(
                    row.generation,
                    ProtectedChatDraftContent(row.plaintext, row.ciphertext, row.nonce),
                )
            }
        }

    internal suspend fun saveProtectedChatDraft(
        lease: ProtectedChatDraftLease,
        generation: Long,
        content: ProtectedChatDraftContent,
    ): Boolean = protectedDraftMutex.withLock {
        if (!isCurrent(lease)) return@withLock false
        validateProtectedDraftContent(lease.key.kind, content)
        withContext(Dispatchers.IO) {
            val db = database()
            db.withTransaction {
                val dao = db.cacheDao()
                val current = dao.protectedDraft(
                    lease.key.scope.id,
                    lease.key.deviceId,
                    lease.key.chatId,
                    lease.key.kind.value,
                )
                if (current != null && current.bindingId != lease.bindingId) return@withTransaction false
                if (current != null && current.generation > generation) return@withTransaction false
                val deleted = !content.hasPayload()
                if (current?.generation == generation) {
                    return@withTransaction current.deleted == deleted &&
                        sameProtectedDraftContent(current, content)
                }
                dao.upsertProtectedDraft(
                    ProtectedChatDraftEntity(
                        scopeId = lease.key.scope.id,
                        deviceId = lease.key.deviceId,
                        chatId = lease.key.chatId,
                        kind = lease.key.kind.value,
                        bindingId = lease.bindingId,
                        generation = generation,
                        deleted = deleted,
                        plaintext = content.plaintext,
                        ciphertext = content.ciphertext,
                        nonce = content.nonce,
                    ),
                )
                true
            }
        }
    }

    internal suspend fun clearProtectedChatDraftAfterSend(
        lease: ProtectedChatDraftLease,
        sentGeneration: Long,
    ): Boolean = protectedDraftMutex.withLock {
        if (!isCurrent(lease)) return@withLock false
        withContext(Dispatchers.IO) {
            val db = database()
            db.withTransaction {
                val dao = db.cacheDao()
                val current = dao.protectedDraft(
                    lease.key.scope.id,
                    lease.key.deviceId,
                    lease.key.chatId,
                    lease.key.kind.value,
                )
                if (current != null && current.bindingId != lease.bindingId) return@withTransaction false
                if (current != null && current.generation > sentGeneration) return@withTransaction false
                dao.upsertProtectedDraft(
                    ProtectedChatDraftEntity(
                        scopeId = lease.key.scope.id,
                        deviceId = lease.key.deviceId,
                        chatId = lease.key.chatId,
                        kind = lease.key.kind.value,
                        bindingId = lease.bindingId,
                        generation = sentGeneration,
                        deleted = true,
                        plaintext = null,
                        ciphertext = null,
                        nonce = null,
                    ),
                )
                true
            }
        }
    }

    internal suspend fun clearProtectedChatDraft(key: ProtectedChatDraftKey) =
        clearProtectedChatDrafts(key.scope, key.deviceId, key.chatId, key.kind)

    suspend fun clearProtectedChatDrafts(
        scope: CacheScope? = null,
        deviceId: String? = null,
        chatId: String? = null,
        kind: ProtectedChatDraftKind? = null,
    ) = protectedDraftMutex.withLock {
        withContext(NonCancellable + Dispatchers.IO) {
            val db = database()
            val invalidatedKeys = db.withTransaction {
                invalidateProtectedDraftsUnlocked(db.cacheDao(), scope?.id, deviceId, chatId, kind)
            }
            publishProtectedDraftInvalidation(invalidatedKeys)
        }
    }

    internal suspend fun isProtectedDraftLeaseCurrent(lease: ProtectedChatDraftLease): Boolean =
        protectedDraftMutex.withLock { isCurrent(lease) }

    private fun isCurrent(lease: ProtectedChatDraftLease): Boolean =
        lease.databaseEpoch == protectedDraftDatabaseEpoch &&
            lease.keyEpoch == protectedDraftEpochs.getOrDefault(lease.key, 0L)

    private suspend fun invalidateProtectedDraftsUnlocked(
        dao: ChatCacheDao,
        scopeId: String?,
        deviceId: String?,
        chatId: String?,
        kind: ProtectedChatDraftKind?,
    ): Set<ProtectedChatDraftKey> {
        val matchingRows = dao.protectedDrafts(scopeId, deviceId, chatId, kind?.value)
        val matchingKeys = (protectedDraftEpochs.keys + matchingRows.map { it.toProtectedDraftKey() })
            .filter { key ->
                (scopeId == null || key.scope.id == scopeId) &&
                    (deviceId == null || key.deviceId == deviceId) &&
                    (chatId == null || key.chatId == chatId) &&
                    (kind == null || key.kind == kind)
            }
            .toSet()
        dao.deleteProtectedDrafts(scopeId, deviceId, chatId, kind?.value)
        return matchingKeys
    }

    private fun publishProtectedDraftInvalidation(keys: Set<ProtectedChatDraftKey>) {
        if (keys.isEmpty()) return
        keys.forEach { key -> protectedDraftEpochs[key] = protectedDraftEpochs.getOrDefault(key, 0L) + 1L }
        _protectedDraftInvalidations.value++
    }

    private fun ProtectedChatDraftEntity.toProtectedDraftKey() = ProtectedChatDraftKey(
        scope = CacheScope(scopeId),
        deviceId = deviceId,
        chatId = chatId,
        kind = ProtectedChatDraftKind.entries.first { it.value == kind },
    )

    private fun validateProtectedDraftContent(kind: ProtectedChatDraftKind, content: ProtectedChatDraftContent) {
        when (kind) {
            ProtectedChatDraftKind.PRIVATE -> require(
                (content.ciphertext == null && content.nonce == null && content.plaintext == null) ||
                    (content.ciphertext != null && content.nonce != null && content.plaintext == null),
            )
            ProtectedChatDraftKind.SECRET -> require(
                (content.plaintext == null && content.ciphertext == null && content.nonce == null) ||
                    (content.plaintext != null && content.ciphertext == null && content.nonce == null),
            )
        }
    }

    private fun ProtectedChatDraftContent.hasPayload(): Boolean =
        plaintext?.isNotEmpty() == true || ciphertext?.isNotEmpty() == true

    private fun sameProtectedDraftContent(
        current: ProtectedChatDraftEntity,
        content: ProtectedChatDraftContent,
    ): Boolean = current.plaintext == content.plaintext &&
        current.ciphertext.contentEqualsNullable(content.ciphertext) &&
        current.nonce.contentEqualsNullable(content.nonce)

    private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
        this == null -> other == null
        other == null -> false
        else -> contentEquals(other)
    }

    suspend fun readComposerAttachments(scope: CacheScope, chatId: String): List<ComposerAttachment> =
        withContext(Dispatchers.IO) {
            database().cacheDao().composerAttachments(scope.id, chatId).map { it.toComposerAttachment() }
        }

    suspend fun saveComposerAttachments(
        scope: CacheScope,
        chatId: String,
        attachments: List<ComposerAttachment>,
    ) = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            val dao = db.cacheDao()
            dao.deleteComposerAttachments(scope.id, chatId)
            if (attachments.isNotEmpty()) {
                dao.upsertComposerAttachments(attachments.map { it.toEntity(scope.id, chatId) })
            }
        }
    }

    suspend fun deleteComposerAttachments(scope: CacheScope, chatId: String) = withContext(Dispatchers.IO) {
        database().cacheDao().deleteComposerAttachments(scope.id, chatId)
    }

    suspend fun deleteAllComposerAttachments(scope: CacheScope) = withContext(Dispatchers.IO) {
        database().cacheDao().deleteAllComposerAttachments(scope.id)
    }

    suspend fun composerChatIds(scope: CacheScope): List<String> = withContext(Dispatchers.IO) {
        database().cacheDao().composerChatIds(scope.id)
    }

    suspend fun latestMessages(scope: CacheScope, chatId: String, limit: Int): List<Shared.Message> =
        withContext(Dispatchers.IO) {
            database().cacheDao().latestMessages(scope.id, chatId, limit).toMessages()
        }

    suspend fun cachedMessage(scope: CacheScope, chatId: String, messageId: Long): Shared.Message? =
        withContext(Dispatchers.IO) {
            database().cacheDao().message(scope.id, chatId, messageId)?.let { parseMessage(it.payload) }
        }

    suspend fun messagesBefore(
        scope: CacheScope,
        chatId: String,
        beforeMessageId: Long,
        limit: Int
    ): List<Shared.Message> = withContext(Dispatchers.IO) {
        database().cacheDao().messagesBefore(scope.id, chatId, beforeMessageId, limit).toMessages()
            .filterNot { it.isPushPreview() }
    }

    suspend fun messagesAfter(
        scope: CacheScope,
        chatId: String,
        afterMessageId: Long,
        limit: Int
    ): List<Shared.Message> = withContext(Dispatchers.IO) {
        database().cacheDao().messagesAfter(scope.id, chatId, afterMessageId, limit).toMessages()
            .filterNot { it.isPushPreview() }
    }

    suspend fun saveMessages(scope: CacheScope, chatId: String, messages: List<Shared.Message>): List<Shared.Message> =
        withContext(Dispatchers.IO) {
            if (messages.isEmpty() || CacheScope.from(GlobalParam(appContext)) != scope) return@withContext messages
            val currentUserId = GlobalParam(appContext).userId
            val db = database()
            db.withTransaction {
                if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction messages
                val dao = db.cacheDao()
                val pendingReadDao = db.pendingReadDao()
                val merged = messages.map { message ->
                    val existing = dao.message(scope.id, chatId, message.id)
                        ?.let { parseMessage(it.payload) }
                    val value = if (existing != null && currentUserId in existing.readByList &&
                        currentUserId !in message.readByList
                    ) message.toBuilder().addReadBy(currentUserId).build() else message
                    if (message.senderId != currentUserId && currentUserId in message.readByList) {
                        pendingReadDao.acknowledge(scope.id, message.id, System.currentTimeMillis())
                    }
                    CachedMessageEntity(
                        scopeId = scope.id,
                        chatId = chatId,
                        messageId = message.id,
                        sentAtMillis = message.sentAt.seconds * 1000,
                        payload = value.toByteArray(),
                    ) to value
                }
                dao.upsertMessages(merged.map { it.first })
                merged.map { it.second }
            }
        }
    /** Fills a missing row only: a message already cached from the server stays authoritative. */
    suspend fun saveMessageIfAbsent(scope: CacheScope, chatId: String, message: Shared.Message) =
        withContext(Dispatchers.IO) {
            database().cacheDao().insertMessageIfAbsent(
                CachedMessageEntity(
                    scopeId = scope.id,
                    chatId = chatId,
                    messageId = message.id,
                    sentAtMillis = message.sentAt.seconds * 1000,
                    payload = message.toByteArray()
                )
            )
        }

    suspend fun latestPrivateMessages(
        scope: CacheScope,
        chatId: String,
        limit: Int
    ): List<Shared.EncryptedMessage> = withContext(Dispatchers.IO) {
        database().cacheDao().latestPrivateMessages(scope.id, chatId, limit)
            .mapNotNull { parsePrivateMessage(it.payload) }
            .sortedBy { it.sentAt.seconds }
    }

    suspend fun savePrivateMessages(
        scope: CacheScope,
        chatId: String,
        messages: List<Shared.EncryptedMessage>
    ) {
        if (messages.isEmpty()) return
        withContext(Dispatchers.IO) {
            database().cacheDao().upsertPrivateMessages(messages.map { message ->
                CachedPrivateMessageEntity(
                    scopeId = scope.id,
                    chatId = chatId,
                    messageId = message.id,
                    sentAtMillis = message.sentAt.seconds * 1000,
                    payload = message.toByteArray()
                )
            })
        }
    }

    suspend fun deletePrivateMessage(scope: CacheScope, chatId: String, messageId: Long) =
        withContext(Dispatchers.IO) {
            database().cacheDao().deletePrivateMessage(scope.id, chatId, messageId)
        }

    suspend fun latestSecretMessages(
        scope: CacheScope,
        chatId: String,
        limit: Int
    ): List<CachedSecretMessage> = withContext(Dispatchers.IO) {
        database().cacheDao().latestSecretMessages(scope.id, chatId, limit)
            .asReversed()
            .map { CachedSecretMessage(it.messageId, it.senderLabel, it.plaintext, it.sentAtMillis) }
    }

    suspend fun saveSecretMessage(
        scope: CacheScope,
        chatId: String,
        messageId: String,
        senderLabel: String,
        plaintext: String,
        sentAtMillis: Long
    ) = withContext(Dispatchers.IO) {
        database().cacheDao().upsertSecretMessage(
            CachedSecretMessageEntity(scope.id, chatId, messageId, senderLabel, plaintext, sentAtMillis)
        )
    }

    suspend fun updateReadBy(
        scope: CacheScope,
        chatId: String,
        messageId: Long,
        readBy: List<Long>
    ): ReadByCacheUpdate = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext ReadByCacheUpdate(false, false, false)
        val db = database()
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext ReadByCacheUpdate(false, false, false)
        val currentUserId = GlobalParam(appContext).userId
        val update = db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) {
                return@withTransaction ReadByCacheUpdate(false, false, false) to false
            }
            val dao = db.cacheDao()
            val pendingDao = db.pendingReadDao()
            val pending = pendingDao.get(scope.id, messageId)?.takeIf { it.chatId == chatId }
            val entity = dao.message(scope.id, chatId, messageId)
                ?: run {
                    val confirmedIncoming = pending != null && currentUserId in readBy
                    if (pending != null && confirmedIncoming && pending.serverAcknowledgedAtMillis == 0L) {
                        pendingDao.acknowledge(scope.id, messageId, System.currentTimeMillis())
                    }
                    return@withTransaction ReadByCacheUpdate(
                        confirmedIncoming,
                        false,
                        currentUserId in readBy,
                    ) to confirmedIncoming
                }
            val message = parseMessage(entity.payload)
                ?: run {
                    val confirmedIncoming = pending != null && currentUserId in readBy
                    if (pending != null && confirmedIncoming && pending.serverAcknowledgedAtMillis == 0L) {
                        pendingDao.acknowledge(scope.id, messageId, System.currentTimeMillis())
                    }
                    return@withTransaction ReadByCacheUpdate(
                        confirmedIncoming,
                        false,
                        currentUserId in readBy,
                    ) to confirmedIncoming
                }
            val hadCurrentUser = currentUserId in message.readByList
            val mergedReadBy = (message.readByList + readBy).distinct()
            val updated = message.toBuilder().clearReadBy().addAllReadBy(mergedReadBy).build()
            dao.upsertMessages(listOf(entity.copy(payload = updated.toByteArray())))
            val confirmedIncoming = isConfirmedIncomingReadByCurrentUser(message.senderId, currentUserId, readBy)
            val newlyAcknowledged = confirmedIncoming && pending != null && pending.serverAcknowledgedAtMillis == 0L
            if (newlyAcknowledged) {
                pendingDao.acknowledge(scope.id, messageId, System.currentTimeMillis())
            }
            val canConfirmExactUnread = confirmedIncoming &&
                (pending == null || pending.serverAcknowledgedAtMillis == 0L) &&
                (!hadCurrentUser || pending != null) && pending?.localUnreadAdjustment != 1 &&
                decrementUnreadForExactRead(dao, scope.id, chatId, messageId)
            ReadByCacheUpdate(
                    confirmedIncoming = confirmedIncoming,
                    unreadContributionConfirmed = canConfirmExactUnread,
                    needsListRefresh = confirmedIncoming && !canConfirmExactUnread,
                ) to confirmedIncoming
        }
        if (update.second && CacheScope.from(GlobalParam(appContext)) == scope) {
            _chatReadOverlayEvents.tryEmit(
                ChatReadConfirmed(
                    scope.id,
                    chatId,
                    messageId,
                    requiresListRefresh = update.first.needsListRefresh,
                )
            )
        }
        update.first
    }

    suspend fun deleteMessage(scope: CacheScope, chatId: String, messageId: Long) =
        withContext(Dispatchers.IO) {
            database().cacheDao().deleteMessage(scope.id, chatId, messageId)
        }

    suspend fun saveOutgoing(
        scope: CacheScope,
        record: OutgoingMessageRecord,
        expectedScopeId: String? = null
    ) = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            if (expectedScopeId != null) {
                require(scope.id == expectedScopeId && CacheScope.from(GlobalParam(appContext)) == scope) {
                    "Notification belongs to a different account"
                }
            }
            val dao = db.outgoingDao()
            val existing = dao.message(scope.id, record.operationId)
            val initialAcceptance = existing == null || existing.state == OutgoingMessageState.STAGING.name
            if (record.notificationReadMessageId != null) {
                require(record.notificationReadMessageId > 0)
                if (initialAcceptance) require(record.state == OutgoingMessageState.QUEUED)
            }
            dao.upsertMessage(record.toEntity(scope.id))
            dao.upsertAttachments(record.attachments.map { it.toEntity(scope.id, record.operationId) })
            if (initialAcceptance) record.notificationReadMessageId?.let { messageId ->
                db.pendingChatReadRangeDao().coalesce(scope.id, record.chatId, messageId, System.currentTimeMillis())
            }
        }
    }

    suspend fun updateOutgoingIfActive(scope: CacheScope, record: OutgoingMessageRecord): Boolean =
        withContext(Dispatchers.IO) {
            val db = database()
            db.withTransaction {
                val dao = db.outgoingDao()
                val existing = dao.message(scope.id, record.operationId) ?: return@withTransaction false
                if (existing.state in setOf(
                        OutgoingMessageState.STAGING.name,
                        OutgoingMessageState.SENT.name,
                        OutgoingMessageState.CANCEL_REQUESTED.name,
                    )) return@withTransaction false
                dao.upsertMessage(record.toEntity(scope.id))
                dao.upsertAttachments(record.attachments.map { it.toEntity(scope.id, record.operationId) })
                true
            }
        }

    suspend fun markOutgoingSending(scope: CacheScope, record: OutgoingMessageRecord): Boolean =
        withContext(Dispatchers.IO) {
            val db = database()
            db.withTransaction {
                if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction false
                val dao = db.outgoingDao()
                val existing = dao.message(scope.id, record.operationId) ?: return@withTransaction false
                if (existing.state !in setOf(
                        OutgoingMessageState.QUEUED.name,
                        OutgoingMessageState.PREPARING.name,
                        OutgoingMessageState.UPLOADING.name,
                    )) return@withTransaction false
                dao.upsertMessage(record.toEntity(scope.id))
                dao.upsertAttachments(record.attachments.map { it.toEntity(scope.id, record.operationId) })
                true
            }
        }

    suspend fun completeOutgoingSend(
        scope: CacheScope,
        operationId: String,
        leaseOwner: String,
        leaseExpiresAtMillis: Long,
        sent: Shared.Message,
    ): Boolean = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction false
            val outgoingDao = db.outgoingDao()
            val current = outgoingDao.message(scope.id, operationId) ?: return@withTransaction false
            if (current.state != OutgoingMessageState.SENDING.name ||
                current.leaseOwner != leaseOwner || current.leaseExpiresAtMillis != leaseExpiresAtMillis
            ) {
                return@withTransaction false
            }
            val completed = outgoingDao.markSentIfLeaseCurrent(
                scopeId = scope.id,
                operationId = operationId,
                sendingState = OutgoingMessageState.SENDING.name,
                sentState = OutgoingMessageState.SENT.name,
                leaseOwner = leaseOwner,
                leaseExpiresAtMillis = leaseExpiresAtMillis,
                serverMessageId = sent.id,
                serverMessagePayload = sent.toByteArray(),
            )
            if (completed != 1) return@withTransaction false
            db.cacheDao().upsertMessages(listOf(
                CachedMessageEntity(
                    scopeId = scope.id,
                    chatId = current.chatId,
                    messageId = sent.id,
                    sentAtMillis = sent.sentAt.seconds * 1000,
                    payload = sent.toByteArray(),
                ),
            ))
            true
        }
    }

    suspend fun enqueueChatReadRange(scope: CacheScope, chatId: String, upToMessageId: Long) = withContext(Dispatchers.IO) {
        require(chatId.isNotBlank() && upToMessageId > 0)
        require(CacheScope.from(GlobalParam(appContext)) == scope) { "Notification belongs to a different account" }
        val db = database()
        db.withTransaction {
            require(CacheScope.from(GlobalParam(appContext)) == scope) { "Notification belongs to a different account" }
            db.pendingChatReadRangeDao().coalesce(scope.id, chatId, upToMessageId, System.currentTimeMillis())
        }
    }

    suspend fun readyPendingChatReadRanges(scope: CacheScope, nowMillis: Long, limit: Int = 50) =
        withContext(Dispatchers.IO) { database().pendingChatReadRangeDao().ready(scope.id, nowMillis, limit) }

    suspend fun nextPendingChatReadRangeAttempt(scope: CacheScope): Long? =
        withContext(Dispatchers.IO) { database().pendingChatReadRangeDao().nextWakeAt(scope.id) }

    suspend fun useLegacyReadRangeFallback(scope: CacheScope, chatId: String, cutoff: Long) =
        withContext(Dispatchers.IO) { database().pendingChatReadRangeDao().useLegacyFallback(scope.id, chatId, cutoff) }

    suspend fun updatePendingChatReadRangeCursor(scope: CacheScope, chatId: String, cutoff: Long, cursor: Long) =
        withContext(Dispatchers.IO) { database().pendingChatReadRangeDao().updateCursor(scope.id, chatId, cutoff, cursor) }

    suspend fun retryPendingChatReadRange(scope: CacheScope, chatId: String, cutoff: Long, attempts: Int, nextAttemptAt: Long) =
        withContext(Dispatchers.IO) { database().pendingChatReadRangeDao().retry(scope.id, chatId, cutoff, attempts, nextAttemptAt) }

    suspend fun completePendingChatReadRange(scope: CacheScope, chatId: String, completedCutoff: Long) =
        withContext(Dispatchers.IO) { database().pendingChatReadRangeDao().completeThrough(scope.id, chatId, completedCutoff) }

    suspend fun readyPendingReads(scope: CacheScope, nowMillis: Long, limit: Int = 50) =
        withContext(Dispatchers.IO) { database().pendingReadDao().ready(scope.id, nowMillis, limit) }

    suspend fun pendingReadOverlays(scope: CacheScope): List<PendingMessageReadEntity> =
        withContext(Dispatchers.IO) { database().pendingReadDao().all(scope.id) }

    suspend fun readyPendingReadsForBatch(
        scope: CacheScope,
        chatId: String,
        messageIds: List<Long>,
        nowMillis: Long,
    ): List<PendingMessageReadEntity> = withContext(Dispatchers.IO) {
        if (messageIds.isEmpty() || CacheScope.from(GlobalParam(appContext)) != scope) return@withContext emptyList()
        val rows = database().pendingReadDao().readyForBatch(scope.id, chatId, messageIds, nowMillis)
        if (CacheScope.from(GlobalParam(appContext)) == scope) rows else emptyList()
    }

    suspend fun nextPendingReadAttempt(scope: CacheScope): Long? =
        withContext(Dispatchers.IO) { database().pendingReadDao().nextWakeAt(scope.id) }

    suspend fun deletePendingRead(scope: CacheScope, messageId: Long) =
        withContext(Dispatchers.IO) {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
            val db = database()
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
            db.withTransaction {
                if (CacheScope.from(GlobalParam(appContext)) == scope) {
                    db.pendingReadDao().delete(scope.id, messageId)
                }
            }
        }

    suspend fun retryPendingRead(scope: CacheScope, messageId: Long, attemptCount: Int, nextAttemptAtMillis: Long) =
        withContext(Dispatchers.IO) {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
            val db = database()
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
            db.withTransaction {
                if (CacheScope.from(GlobalParam(appContext)) == scope) {
                    db.pendingReadDao().retry(scope.id, messageId, attemptCount, nextAttemptAtMillis)
                }
            }
        }

    suspend fun outgoing(scope: CacheScope, operationId: String): OutgoingMessageRecord? =
        withContext(Dispatchers.IO) {
            val dao = database().outgoingDao()
            dao.message(scope.id, operationId)?.toRecord(dao.attachments(scope.id, operationId))
        }

    fun observeVisibleOutgoing(scope: CacheScope, visibleStates: List<String>): Flow<List<OutgoingMessageListRecord>> = flow {
        emitAll(database().outgoingDao().observeVisibleMessages(scope.id, visibleStates))
    }

    suspend fun retryFailedOutgoing(scope: CacheScope, operationId: String): Boolean = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction false
            db.outgoingDao().requeueFailedMessage(
                scopeId = scope.id,
                operationId = operationId,
                failedState = OutgoingMessageState.FAILED.name,
                queuedState = OutgoingMessageState.QUEUED.name,
            ) == 1
        }
    }

    suspend fun deleteCancelableOutgoing(
        scope: CacheScope,
        operationId: String,
        expectedState: String?,
        cancelableStates: List<String>,
    ): Boolean = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction false
            val dao = db.outgoingDao()
            val deleted = dao.deleteCancelableMessage(scope.id, operationId, expectedState, cancelableStates)
            if (deleted == 1) dao.deleteAttachments(scope.id, operationId)
            deleted == 1
        }
    }

    fun observeOutgoing(scope: CacheScope, chatId: String) = flow {
        val dao = database().outgoingDao()
        emitAll(dao.observeMessages(scope.id, chatId).map { entities ->
            entities.map { entity -> entity.toRecord(dao.attachments(scope.id, entity.operationId)) }
        })
    }

    suspend fun readyOutgoing(scope: CacheScope, nowMillis: Long, limit: Int): List<OutgoingMessageRecord> =
        withContext(Dispatchers.IO) {
            val dao = database().outgoingDao()
            dao.readyHeads(
                scopeId = scope.id,
                queuedState = OutgoingMessageState.QUEUED.name,
                sentState = OutgoingMessageState.SENT.name,
                cancelledState = OutgoingMessageState.CANCEL_REQUESTED.name,
                nowMillis = nowMillis,
                limit = limit
            ).map { entity -> entity.toRecord(dao.attachments(scope.id, entity.operationId)) }
        }

    suspend fun recoverExpiredOutgoingLeases(scope: CacheScope, nowMillis: Long) = withContext(Dispatchers.IO) {
        database().outgoingDao().recoverExpiredLeases(
            scopeId = scope.id,
            queuedState = OutgoingMessageState.QUEUED.name,
            preparingState = OutgoingMessageState.PREPARING.name,
            uploadingState = OutgoingMessageState.UPLOADING.name,
            sendingState = OutgoingMessageState.SENDING.name,
            nowMillis = nowMillis
        )
    }

    suspend fun deleteOutgoing(scope: CacheScope, operationId: String) = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            val dao = db.outgoingDao()
            dao.deleteAttachments(scope.id, operationId)
            dao.deleteMessage(scope.id, operationId)
        }
    }

    suspend fun nextOutgoingAttempt(scope: CacheScope): Long? = withContext(Dispatchers.IO) {
        database().outgoingDao().nextWakeAt(
            scopeId = scope.id,
            queuedState = OutgoingMessageState.QUEUED.name,
            preparingState = OutgoingMessageState.PREPARING.name,
            uploadingState = OutgoingMessageState.UPLOADING.name,
            sendingState = OutgoingMessageState.SENDING.name
        )
    }

    suspend fun clearOutgoingBackoff(scope: CacheScope, nowMillis: Long) = withContext(Dispatchers.IO) {
        database().outgoingDao().clearBackoff(scope.id, OutgoingMessageState.QUEUED.name, nowMillis)
    }

    suspend fun oldSentOutgoing(scope: CacheScope, beforeMillis: Long): List<OutgoingMessageRecord> =
        withContext(Dispatchers.IO) {
            val dao = database().outgoingDao()
            dao.oldSent(scope.id, OutgoingMessageState.SENT.name, beforeMillis)
                .map { entity -> entity.toRecord(dao.attachments(scope.id, entity.operationId)) }
        }

    suspend fun outgoingOperationIds(scope: CacheScope): Set<String> = withContext(Dispatchers.IO) {
        database().outgoingDao().operationIds(scope.id).toSet()
    }

    suspend fun hasActiveOutgoingHandoff(
        scope: CacheScope,
        chatId: String,
        generation: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        generation > 0L && database().outgoingDao().activeHandoffs(
            scopeId = scope.id,
            chatId = chatId,
            generation = generation,
            sentState = OutgoingMessageState.SENT.name,
            cancelledState = OutgoingMessageState.CANCEL_REQUESTED.name,
        ) > 0
    }

    suspend fun hasOutgoingDraftHandoff(
        scope: CacheScope,
        chatId: String,
        generation: Long,
        text: String,
        replyToMessageId: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        generation > 0L && database().outgoingDao().draftHandoffs(
            scopeId = scope.id,
            chatId = chatId,
            generation = generation,
            text = text,
            replyToMessageId = replyToMessageId,
            cancelledState = OutgoingMessageState.CANCEL_REQUESTED.name,
        ) > 0
    }

    suspend fun discardStagingOutgoing(scope: CacheScope) = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            db.outgoingDao().deleteStaging(scope.id, OutgoingMessageState.STAGING.name)
            db.outgoingDao().deleteDetachedAttachments(scope.id)
        }
    }

    suspend fun clearOutgoing(scope: CacheScope) = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            db.outgoingDao().deleteAllAttachments(scope.id)
            db.outgoingDao().deleteAllMessages(scope.id)
            db.pendingReadDao().clear(scope.id)
            db.pendingChatReadRangeDao().clear(scope.id)
        }
    }

    suspend fun clearOutgoingKeepReads(scope: CacheScope) = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            val dao = db.outgoingDao()
            dao.deleteNonSentAttachments(scope.id, OutgoingMessageState.SENT.name)
            dao.deleteNonSentMessages(scope.id, OutgoingMessageState.SENT.name)
        }
    }

    suspend fun stats(): ChatCacheStats = withContext(Dispatchers.IO) {
        val dao = database().cacheDao()
        ChatCacheStats(
            chatCount = dao.chatCount(),
            messageCount = dao.messageCount() + dao.privateMessageCount() + dao.secretMessageCount(),
            sizeBytes = databaseSize()
        )
    }

    suspend fun clearOptions(): ClearCacheOptions = withContext(Dispatchers.IO) {
        val scope = CacheScope.from(GlobalParam(appContext))
            ?: return@withContext ClearCacheOptions(0, 0, 0, 0)
        val db = database()
        val dao = db.cacheDao()
        ClearCacheOptions(
            historyMessages = dao.messageCount() + dao.privateMessageCount(),
            secretMessages = dao.secretMessageCount(),
            pendingOutgoing = db.outgoingDao().pendingOutgoingCount(scope.id),
            drafts = dao.drafts(scope.id).size,
        )
    }

    suspend fun clearHistoryCache() = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            val dao = db.cacheDao()
            dao.deleteAllMeta()
            dao.deleteAllChats()
            dao.deleteAllFolders()
            dao.deleteAllDisplays()
            dao.deleteAllUserBadges()
            dao.deleteAllMessages()
            dao.deleteAllPrivateMessages()
        }
    }

    suspend fun clearSecretHistory() {
        withContext(NonCancellable + Dispatchers.IO) {
            val db = database()
            val clear: suspend () -> Unit = {
                protectedDraftMutex.withLock {
                    val invalidatedKeys = db.withTransaction {
                        val dao = db.cacheDao()
                        dao.deleteAllSecretMessages()
                        invalidateProtectedDraftsUnlocked(dao, null, null, null, ProtectedChatDraftKind.SECRET)
                    }
                    publishProtectedDraftInvalidation(invalidatedKeys)
                }
            }
            if (secretChats != null) secretChats.clearHistory(clear) else clear()
        }
    }

    suspend fun compact() = vacuumBestEffort()

    suspend fun clearAll() {
        protectedDraftMutex.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                databaseMutex.withLock {
                    database?.close()
                    database = null
                    val databaseFile = appContext.getDatabasePath(DATABASE_NAME)
                    val deleted = appContext.deleteDatabase(DATABASE_NAME)
                    check(deleted || !databaseFile.exists()) { "Could not delete the chat cache database" }
                    listOf(File(databaseFile.path + "-wal"), File(databaseFile.path + "-shm")).forEach { sidecar ->
                        check(!sidecar.exists() || sidecar.delete()) { "Could not delete chat cache database sidecar" }
                    }
                    protectedDraftDatabaseEpoch++
                    protectedDraftEpochs.clear()
                    _protectedDraftInvalidations.value++
                    // Composer previews are deliberately outside Room so they survive process death;
                    // a full cache clear/logout must remove that journal and its private bytes too.
                    File(appContext.noBackupFilesDir, "composer").deleteRecursively()
                    securePreferences.edit().remove(KEY_PASSPHRASE).remove(KEY_RAW_KEY).remove(KEY_RAW_KEY_SALT).apply()
                }
            }
        }
        _clearedEvents.tryEmit(Unit)
    }

    private suspend fun vacuumBestEffort() {
        runCatching {
            val sqlite = database().openHelper.writableDatabase
            sqlite.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
                if (cursor.moveToFirst() && cursor.getInt(0) != 0) {
                    Log.w("ChatCacheRepository", "wal_checkpoint busy")
                }
            }
            sqlite.execSQL("VACUUM")
        }.onFailure { error ->
            Log.w("ChatCacheRepository", "Could not compact chat cache", error)
        }
    }

    private suspend fun database(): ChatCacheDatabase = databaseMutex.withLock {
        database ?: withContext(Dispatchers.IO) { buildDatabase() }.also { database = it }
    }

    private fun buildDatabase(): ChatCacheDatabase {
        val key = databaseKey()
        return Room.databaseBuilder(appContext, ChatCacheDatabase::class.java, DATABASE_NAME)
            .openHelperFactory(SupportOpenHelperFactory(key))
            .addMigrations(
                MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
                MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
            )
            .build()
    }

    /**
     * Raw key once derived from the passphrase, so connections skip PBKDF2. The file is never re-encrypted and
     * the passphrase stays valid for older builds; until derivation succeeds the passphrase is used as before.
     * The raw key is bound to the file salt: a file recreated by another build gets a fresh derivation.
     */
    private fun databaseKey(): ByteArray {
        val salt = databaseFileSalt()
        val saltTag = salt?.let(SqlCipherRawKey::format)
        val storedKey = securePreferences.getString(KEY_RAW_KEY, null)
        if (storedKey != null) {
            if (saltTag != null && securePreferences.getString(KEY_RAW_KEY_SALT, null) == saltTag) {
                return storedKey.toByteArray(Charsets.US_ASCII)
            }
            securePreferences.edit().remove(KEY_RAW_KEY).remove(KEY_RAW_KEY_SALT).apply()
        }
        val passphrase = databasePassphrase()
        val rawKey = salt?.let { deriveVerifiedRawKey(passphrase, it) } ?: return passphrase
        securePreferences.edit().putString(KEY_RAW_KEY, rawKey).putString(KEY_RAW_KEY_SALT, saltTag).apply()
        return rawKey.toByteArray(Charsets.US_ASCII)
    }

    private fun databaseFileSalt(): ByteArray? = runCatching {
        appContext.getDatabasePath(DATABASE_NAME).inputStream().use { input ->
            ByteArray(SqlCipherRawKey.SALT_LENGTH).takeIf { input.read(it) == it.size }
        }
    }.getOrNull()

    private fun deriveVerifiedRawKey(passphrase: ByteArray, salt: ByteArray): String? = runCatching {
        val rawKey = SqlCipherRawKey.format(SqlCipherRawKey.deriveFromPassphrase(passphrase, salt))
        // Read-only open does not touch the journal mode of the live WAL database.
        SQLiteDatabase.openDatabase(
            appContext.getDatabasePath(DATABASE_NAME).path,
            rawKey.toByteArray(Charsets.US_ASCII),
            null,
            SQLiteDatabase.OPEN_READONLY,
            null,
            null
        ).use { db -> db.rawQuery("SELECT count(*) FROM sqlite_master", null).use { it.moveToFirst() } }
        rawKey
    }.onFailure { error ->
        Log.w("ChatCacheRepository", "Raw database key unavailable, keeping passphrase", error)
    }.getOrNull()

    private fun databasePassphrase(): ByteArray {
        securePreferences.getString(KEY_PASSPHRASE, null)?.let {
            return Base64.decode(it, Base64.NO_WRAP)
        }
        val random = ByteArray(32)
        SecureRandom().nextBytes(random)
        securePreferences.edit()
            .putString(KEY_PASSPHRASE, Base64.encodeToString(random, Base64.NO_WRAP))
            .apply()
        return random
    }

    private fun databaseSize(): Long {
        val databaseFile = appContext.getDatabasePath(DATABASE_NAME)
        return databaseFile.length() +
            File(databaseFile.path + "-wal").length() +
            File(databaseFile.path + "-shm").length()
    }

    private fun List<CachedMessageEntity>.toMessages(): List<Shared.Message> =
        mapNotNull { parseMessage(it.payload) }.sortedBy { it.sentAt.seconds }

    private fun parseMessage(payload: ByteArray): Shared.Message? =
        runCatching { Shared.Message.parseFrom(payload) }.getOrNull()

    private suspend fun rollbackPendingReadFlags(
        scopeId: String,
        chatId: String,
        rows: List<PendingMessageReadEntity>,
        dao: ChatCacheDao,
        currentUserId: Long,
    ) {
        rows.asSequence()
            .filter { it.localReadFlagAdded && it.serverAcknowledgedAtMillis == 0L }
            .forEach { row ->
                val entity = dao.message(scopeId, chatId, row.messageId) ?: return@forEach
                val message = parseMessage(entity.payload) ?: return@forEach
                if (currentUserId !in message.readByList) return@forEach
                val restored = message.toBuilder()
                    .clearReadBy()
                    .addAllReadBy(message.readByList.filterNot { it == currentUserId })
                    .build()
                dao.upsertMessages(listOf(entity.copy(payload = restored.toByteArray())))
            }
    }

    private suspend fun decrementUnreadForExactRead(
        dao: ChatCacheDao,
        scopeId: String,
        chatId: String,
        messageId: Long,
    ): Boolean {
        val chat = dao.chat(scopeId, chatId) ?: return false
        if (chat.countUnread <= 0L || chat.firstUnreadMessageId != messageId) return false
        dao.upsertChats(listOf(chat.copy(
            countUnread = chat.countUnread - 1L,
            firstUnreadMessageId = 0L,
        )))
        return true
    }

    private fun parsePrivateMessage(payload: ByteArray): Shared.EncryptedMessage? =
        runCatching { Shared.EncryptedMessage.parseFrom(payload) }.getOrNull()

    private fun OutgoingMessageRecord.toEntity(scopeId: String) = OutgoingMessageEntity(
        scopeId = scopeId,
        operationId = operationId,
        batchId = batchId,
        chatId = chatId,
        chatTitle = chatTitle,
        text = text,
        replyToMessageId = replyToMessageId,
        draftGeneration = draftGeneration,
        sendAsFile = sendAsFile,
        existingFileIds = existingFileIds.joinToString("\u001f"),
        createdAtMillis = createdAtMillis,
        state = state.name,
        progress = progress,
        attemptCount = attemptCount,
        nextAttemptAtMillis = nextAttemptAtMillis,
        lastFailureCategory = failureCategory?.name,
        lastFailureDetail = failureDetail,
        leaseOwner = leaseOwner,
        leaseExpiresAtMillis = leaseExpiresAtMillis,
        serverMessageId = serverMessageId,
        serverMessagePayload = serverMessagePayload,
        notificationReadMessageId = notificationReadMessageId
    )

    private fun OutgoingAttachmentRecord.toEntity(scopeId: String, operationId: String) = OutgoingAttachmentEntity(
        scopeId = scopeId,
        operationId = operationId,
        attachmentIndex = attachmentIndex,
        kind = kind.name,
        uploadFileTypeNumber = uploadFileTypeNumber,
        sourcePath = sourcePath,
        preparedPath = preparedPath,
        previewPath = previewPath,
        fileName = fileName,
        mimeType = mimeType,
        uploadOperationId = uploadOperationId,
        reservedFileId = reservedFileId,
        finalFileId = finalFileId,
        trimStartMs = trimStartMs,
        trimEndMs = trimEndMs,
        compressTo480p = compressTo480p
    )

    private fun OutgoingMessageEntity.toRecord(attachments: List<OutgoingAttachmentEntity>) = OutgoingMessageRecord(
        operationId = operationId,
        batchId = batchId,
        chatId = chatId,
        chatTitle = chatTitle,
        text = text,
        replyToMessageId = replyToMessageId,
        draftGeneration = draftGeneration,
        sendAsFile = sendAsFile,
        existingFileIds = existingFileIds.split('\u001f').filter { it.isNotBlank() },
        createdAtMillis = createdAtMillis,
        state = runCatching { OutgoingMessageState.valueOf(state) }.getOrDefault(OutgoingMessageState.FAILED),
        progress = progress,
        attemptCount = attemptCount,
        nextAttemptAtMillis = nextAttemptAtMillis,
        failureCategory = lastFailureCategory?.let {
            runCatching { OutgoingFailureCategory.valueOf(it) }.getOrNull()
        },
        failureDetail = lastFailureDetail,
        leaseOwner = leaseOwner,
        leaseExpiresAtMillis = leaseExpiresAtMillis,
        serverMessageId = serverMessageId,
        serverMessagePayload = serverMessagePayload,
        notificationReadMessageId = notificationReadMessageId,
        attachments = attachments.map { attachment ->
            OutgoingAttachmentRecord(
                attachmentIndex = attachment.attachmentIndex,
                kind = runCatching { OutgoingAttachmentKind.valueOf(attachment.kind) }
                    .getOrDefault(OutgoingAttachmentKind.DOCUMENT),
                uploadFileTypeNumber = attachment.uploadFileTypeNumber,
                sourcePath = attachment.sourcePath,
                preparedPath = attachment.preparedPath,
                previewPath = attachment.previewPath,
                fileName = attachment.fileName,
                mimeType = attachment.mimeType,
                uploadOperationId = attachment.uploadOperationId,
                reservedFileId = attachment.reservedFileId,
                finalFileId = attachment.finalFileId,
                trimStartMs = attachment.trimStartMs,
                trimEndMs = attachment.trimEndMs,
                compressTo480p = attachment.compressTo480p
            )
        }
    )

    private fun ChatSummary.toEntity(scopeId: String): CachedChatEntity =
        CachedChatEntity(
            scopeId = scopeId,
            chatId = id,
            title = title,
            picture = picture,
            pictureFileId = pictureFileId,
            picturePreviewFileId = picturePreviewFileId,
            isGroupChat = isGroupChat,
            lastMessageId = lastMessage?.id,
            lastMessageSenderId = lastMessage?.senderId,
            lastMessageText = lastMessage?.text,
            lastMessageSentAt = lastMessage?.sentAt,
            lastMessageReadBy = lastMessage?.readBy.orEmpty().joinToString(SEPARATOR),
            memberIds = memberIds.joinToString(SEPARATOR),
            countUnread = countUnread,
            firstUnreadMessageId = firstUnreadMessageId,
            chatTypeNumber = chatType.number,
            lastActivityAt = lastActivityAt,
            privateInviteStateNumber = privateInviteState.number,
            privateInviterUserId = privateInviterUserId,
            hasDraft = hasDraft,
            lastMessageSenderUuid = lastMessage?.senderUuid.orEmpty(),
            remotePeerUuid = remotePeerUuid,
            remotePeerServerName = remotePeerServerName,
            isFederated = isFederated,
            federatedStatusNumber = federatedStatus.ordinal,
        )

    private fun CachedChatEntity.toChatData(): ChatSummary {
        val lastMessage = if (lastMessageId == null || lastMessageSenderId == null ||
            lastMessageText == null || lastMessageSentAt == null
        ) {
            null
        } else {
            LastMessageSummary(
                id = lastMessageId,
                senderId = lastMessageSenderId,
                text = lastMessageText,
                sentAt = lastMessageSentAt,
                readBy = lastMessageReadBy.toLongList(),
                senderUuid = lastMessageSenderUuid
            )
        }
        return ChatSummary(
            id = chatId,
            title = title,
            picture = picture,
            pictureFileId = pictureFileId,
            picturePreviewFileId = picturePreviewFileId,
            isGroupChat = isGroupChat,
            lastMessage = lastMessage,
            memberIds = memberIds.toLongList(),
            countUnread = countUnread,
            firstUnreadMessageId = firstUnreadMessageId,
            chatType = Shared.ChatType.forNumber(chatTypeNumber) ?: Shared.ChatType.CHAT_TYPE_REGULAR,
            lastActivityAt = lastActivityAt,
            privateInviteState = Shared.PrivateChatInviteState.forNumber(privateInviteStateNumber)
                ?: Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED,
            privateInviterUserId = privateInviterUserId,
            hasDraft = hasDraft,
            remotePeerUuid = remotePeerUuid,
            remotePeerServerName = remotePeerServerName,
            isFederated = isFederated,
            federatedStatus = FederatedChatStatus.values().getOrElse(federatedStatusNumber) {
                FederatedChatStatus.UNSPECIFIED
            }
        )
    }

    private fun ComposerAttachmentEntity.toComposerAttachment() = ComposerAttachment(
        attachmentIndex = attachmentIndex,
        path = path,
        kind = kind,
        fileName = fileName,
        mimeType = mimeType,
        generation = generation,
        createdAtMillis = createdAtMillis,
    )

    private fun ComposerAttachment.toEntity(scopeId: String, chatId: String) = ComposerAttachmentEntity(
        scopeId = scopeId,
        chatId = chatId,
        attachmentIndex = attachmentIndex,
        path = path,
        kind = kind,
        fileName = fileName,
        mimeType = mimeType,
        generation = generation,
        createdAtMillis = createdAtMillis,
    )

    private fun ChatFolder.toEntity(scopeId: String) = CachedChatFolderEntity(
        scopeId = scopeId,
        folderId = folderId,
        folderName = folderName,
        folderIcon = folderIcon,
        chatIds = chatIds.joinToString(SEPARATOR),
        sortOrder = sortOrder
    )

    private fun CachedChatFolderEntity.toChatFolder() = ChatFolder(
        folderId = folderId,
        folderName = folderName,
        folderIcon = folderIcon,
        chatIds = chatIds.toStringList(),
        sortOrder = sortOrder
    )

    private fun String.toLongList(): List<Long> =
        if (isBlank()) emptyList() else split(SEPARATOR).mapNotNull { it.toLongOrNull() }

    private fun String.toStringList(): List<String> =
        if (isBlank()) emptyList() else split(SEPARATOR)

    companion object {
        const val DATABASE_NAME = "offline_chat_cache.db"
        const val KEY_PREFERENCES = "offline_chat_cache_secure"
        const val KEY_PASSPHRASE = "database_passphrase"
        const val KEY_RAW_KEY = "database_raw_key"
        const val KEY_RAW_KEY_SALT = "database_raw_key_salt"
        const val SEPARATOR = ""
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN hasDraft INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_chat_drafts (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, text TEXT NOT NULL, " +
                        "replyToMessageId INTEGER NOT NULL, revision TEXT NOT NULL, " +
                        "generation INTEGER NOT NULL, syncState INTEGER NOT NULL, " +
                        "PRIMARY KEY(scopeId, chatId))"
                )
            }
        }
        /** Exposed for the Room migration integration test; production uses it in [database]. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS outgoing_messages (" +
                        "scopeId TEXT NOT NULL, operationId TEXT NOT NULL, batchId TEXT, " +
                        "chatId TEXT NOT NULL, chatTitle TEXT NOT NULL, text TEXT NOT NULL, " +
                        "replyToMessageId INTEGER NOT NULL, draftGeneration INTEGER, " +
                        "sendAsFile INTEGER NOT NULL, existingFileIds TEXT NOT NULL, createdAtMillis INTEGER NOT NULL, " +
                        "state TEXT NOT NULL, progress INTEGER NOT NULL, attemptCount INTEGER NOT NULL, " +
                        "nextAttemptAtMillis INTEGER NOT NULL, lastFailureCategory TEXT, " +
                        "lastFailureDetail TEXT, leaseOwner TEXT, leaseExpiresAtMillis INTEGER NOT NULL, " +
                        "serverMessageId INTEGER NOT NULL, serverMessagePayload BLOB, " +
                        "PRIMARY KEY(scopeId, operationId))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_outgoing_messages_scopeId_chatId_createdAtMillis " +
                        "ON outgoing_messages(scopeId, chatId, createdAtMillis)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_outgoing_messages_scopeId_state_nextAttemptAtMillis " +
                        "ON outgoing_messages(scopeId, state, nextAttemptAtMillis)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS outgoing_attachments (" +
                        "scopeId TEXT NOT NULL, operationId TEXT NOT NULL, attachmentIndex INTEGER NOT NULL, " +
                        "kind TEXT NOT NULL, uploadFileTypeNumber INTEGER NOT NULL, sourcePath TEXT NOT NULL, " +
                        "preparedPath TEXT, previewPath TEXT, fileName TEXT, mimeType TEXT, " +
                        "uploadOperationId TEXT NOT NULL, reservedFileId TEXT, finalFileId TEXT, " +
                        "trimStartMs INTEGER NOT NULL, trimEndMs INTEGER NOT NULL, compressTo480p INTEGER NOT NULL, " +
                        "PRIMARY KEY(scopeId, operationId, attachmentIndex))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_outgoing_attachments_scopeId_operationId " +
                        "ON outgoing_attachments(scopeId, operationId)"
                )
            }
        }

        /** Composer previews are metadata in SQLCipher; the actual bytes stay app-private. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS composer_attachments (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, attachmentIndex INTEGER NOT NULL, " +
                        "path TEXT NOT NULL, kind TEXT NOT NULL, fileName TEXT, mimeType TEXT, " +
                        "generation INTEGER NOT NULL, createdAtMillis INTEGER NOT NULL, " +
                        "PRIMARY KEY(scopeId, chatId, attachmentIndex))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_composer_attachments_scopeId_chatId " +
                        "ON composer_attachments(scopeId, chatId)"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS pending_message_reads (" +
                        "scopeId TEXT NOT NULL, messageId INTEGER NOT NULL, chatId TEXT NOT NULL, " +
                        "attemptCount INTEGER NOT NULL, nextAttemptAtMillis INTEGER NOT NULL, " +
                        "PRIMARY KEY(scopeId, messageId))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_pending_message_reads_scopeId_nextAttemptAtMillis " +
                        "ON pending_message_reads(scopeId, nextAttemptAtMillis)"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE outgoing_messages ADD COLUMN notificationReadMessageId INTEGER")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS pending_chat_read_ranges (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, upToMessageId INTEGER NOT NULL, " +
                        "legacyFallback INTEGER NOT NULL, cursorBeforeMessageId INTEGER NOT NULL, " +
                        "attemptCount INTEGER NOT NULL, nextAttemptAtMillis INTEGER NOT NULL, " +
                        "PRIMARY KEY(scopeId, chatId))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_pending_chat_read_ranges_scopeId_nextAttemptAtMillis " +
                        "ON pending_chat_read_ranges(scopeId, nextAttemptAtMillis)"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_user_badges (" +
                        "scopeId TEXT NOT NULL, userId INTEGER NOT NULL, badgeId INTEGER NOT NULL, " +
                        "name TEXT NOT NULL, description TEXT NOT NULL, imageUrl TEXT NOT NULL, " +
                        "miniImageUrl TEXT NOT NULL, assignedAt INTEGER NOT NULL, isPrimary INTEGER NOT NULL, " +
                        "position INTEGER NOT NULL, PRIMARY KEY(scopeId, userId, badgeId))"
                )
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_chat_displays ADD COLUMN accountStatusNumber INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE pending_message_reads ADD COLUMN localUnreadAdjustment INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE pending_message_reads ADD COLUMN localReadFlagAdded INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE pending_message_reads ADD COLUMN serverAcknowledgedAtMillis INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN lastMessageSenderUuid TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN remotePeerUuid TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN remotePeerServerName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN isFederated INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN federatedStatusNumber INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS federated_first_messages (" +
                        "scopeId TEXT NOT NULL, targetUuid TEXT NOT NULL, text TEXT NOT NULL, " +
                        "clientOperationId TEXT NOT NULL, attempted INTEGER NOT NULL, accepted INTEGER NOT NULL, " +
                        "rejected INTEGER NOT NULL, chatId TEXT NOT NULL, revision INTEGER NOT NULL, " +
                        "PRIMARY KEY(scopeId, targetUuid))"
                )
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS protected_chat_drafts (" +
                        "scopeId TEXT NOT NULL, deviceId TEXT NOT NULL, chatId TEXT NOT NULL, kind INTEGER NOT NULL, " +
                        "bindingId TEXT NOT NULL, generation INTEGER NOT NULL, deleted INTEGER NOT NULL, " +
                        "plaintext TEXT, ciphertext BLOB, nonce BLOB, " +
                        "PRIMARY KEY(scopeId, deviceId, chatId, kind))"
                )
            }
        }
    }
}
