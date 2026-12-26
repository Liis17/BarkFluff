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
import com.barkfluff.client.history.HistoryReplyPreviews
import com.barkfluff.client.history.MessageHistoryStore
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import barkfluff.shared.Shared
import com.barkfluff.client.chat.messageChronologicalOrder
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.model.ChatFolder
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.FederatedChatStatus
import com.barkfluff.client.domain.model.LastMessageSummary
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.MessageSearchAuthor
import com.barkfluff.client.domain.model.MessageSearchHit
import com.barkfluff.client.domain.model.MessageSearchQuery
import com.barkfluff.client.domain.model.SearchAttachmentPresence
import com.barkfluff.client.domain.model.UserBadgeInfo
import com.barkfluff.client.notifications.isPushPreview
import com.google.protobuf.ByteString
import com.google.protobuf.Timestamp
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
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

/** Удалённые сообщения чата; [messageIds] == null означает, что скрыт весь чат. */
data class RemovedMessages(val scope: CacheScope, val chatId: String, val messageIds: Set<Long>?)

data class MessageSearchMutation(val scope: CacheScope, val revision: Long)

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
    val syncState: Int,
    val replyQuote: Shared.ReplyQuote? = null,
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
    val voiceWaveform: ByteString = ByteString.EMPTY,
)

@Entity(tableName = "chat_cache_meta")
data class CachedChatMetaEntity(
    @PrimaryKey val scopeId: String,
    val totalCount: Int,
    val updatedAtMillis: Long
)

@Entity(tableName = "cached_message_search_progress")
data class CachedMessageSearchProgressEntity(
    @PrimaryKey val scopeId: String,
    val chatId: String,
    val messageId: Long,
)

@Entity(tableName = "cached_chat_search_visibility", primaryKeys = ["scopeId", "chatId", "isPrivateChat"])
data class CachedChatSearchVisibilityEntity(
    val scopeId: String,
    val chatId: String,
    val isHidden: Boolean,
    val visibleAfterSeconds: Long?,
    val visibleAfterNanos: Int?,
    val visibleAfterMessageId: Long?,
    val hasPreciseNanos: Boolean,
    @ColumnInfo(defaultValue = "0") val isPrivateChat: Boolean = false,
)

@Entity(
    tableName = "cached_message_mutation_tombstones",
    primaryKeys = ["scopeId", "chatId", "isPrivateChat", "messageId"],
)
data class CachedMessageMutationTombstoneEntity(
    val scopeId: String,
    val chatId: String,
    val isPrivateChat: Boolean,
    val messageId: Long,
)

@Entity(
    tableName = "cached_message_edit_versions",
    primaryKeys = ["scopeId", "chatId", "isPrivateChat", "messageId"],
)
data class CachedMessageEditVersionEntity(
    val scopeId: String,
    val chatId: String,
    val isPrivateChat: Boolean,
    val messageId: Long,
    val editedAtSeconds: Long?,
    val editedAtNanos: Int?,
)

@Entity(tableName = "cached_message_edit_version_backfill")
data class CachedMessageEditVersionBackfillEntity(
    @PrimaryKey val id: Int,
    val legacyPayloadBackfillPending: Boolean,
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
    @ColumnInfo(defaultValue = "0") val archived: Boolean = false,
    @ColumnInfo(defaultValue = "0") val pinned: Boolean = false,
    @ColumnInfo(defaultValue = "0") val pinnedAt: Long = 0L,
    @ColumnInfo(defaultValue = "0") val markedUnread: Boolean = false,
    @ColumnInfo(defaultValue = "0") val muted: Boolean = false,
    @ColumnInfo(defaultValue = "0") val mutedUntil: Long = 0L,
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
    val syncState: Int,
    val replyQuoteText: String? = null,
    val replyQuoteOffset: Int? = null,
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
    val voiceWaveform: ByteArray? = null,
)

@Entity(tableName = "cached_chat_folders", primaryKeys = ["scopeId", "folderId"])
data class CachedChatFolderEntity(
    val scopeId: String,
    val folderId: String,
    val folderName: String,
    val folderIcon: String,
    val chatIds: String,
    val sortOrder: Int,
    @ColumnInfo(defaultValue = "''") val folderIconKey: String = "",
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
    primaryKeys = ["scopeId", "chatId", "messageId"],
    indices = [androidx.room.Index(value = ["scopeId", "sentAtSeconds", "sentAtNanos", "messageId"])],
)
data class CachedMessageEntity(
    val scopeId: String,
    val chatId: String,
    val messageId: Long,
    val sentAtMillis: Long,
    val payload: ByteArray,
    val searchText: String? = null,
    val senderId: Long? = null,
    @ColumnInfo(defaultValue = "''") val senderUuid: String = "",
    @ColumnInfo(defaultValue = "0") val sentAtSeconds: Long = 0L,
    @ColumnInfo(defaultValue = "0") val sentAtNanos: Int = 0,
    @ColumnInfo(defaultValue = "0") val contentTypeNumber: Int = 0,
    @ColumnInfo(defaultValue = "0") val attachmentTypeMask: Int = 0,
    @ColumnInfo(defaultValue = "0") val isPushPreview: Boolean = false,
    @ColumnInfo(defaultValue = "1") val hasContent: Boolean = true,
)

internal fun String.foldMessageSearchCase(): String = buildString(length) {
    var offset = 0
    while (offset < this@foldMessageSearchCase.length) {
        val codePoint = Character.codePointAt(this@foldMessageSearchCase, offset)
        appendCodePoint(Character.toLowerCase(Character.toUpperCase(codePoint)))
        offset += Character.charCount(codePoint)
    }
}

internal fun Shared.Message.toCachedMessageEntity(scopeId: String, chatId: String) = CachedMessageEntity(
    scopeId = scopeId,
    chatId = chatId,
    messageId = id,
    sentAtMillis = sentAt.seconds * 1000L + sentAt.nanos / 1_000_000L,
    payload = toByteArray(),
    searchText = if (hasContent()) content.text.foldMessageSearchCase() else "",
    senderId = senderId.takeIf { it > 0L },
    senderUuid = senderUuid,
    sentAtSeconds = sentAt.seconds,
    sentAtNanos = sentAt.nanos,
    contentTypeNumber = typeValue,
    attachmentTypeMask = content.attachmentsList.fold(0) { mask, attachment ->
        val type = attachment.typeValue
        if (type in 0..30 && Shared.MessageAttachmentType.forNumber(type) != null) {
            mask or (1 shl type)
        } else {
            mask
        }
    },
    isPushPreview = isPushPreview(),
    hasContent = hasContent(),
)

internal fun CachedMessageEntity.withPayload(message: Shared.Message): CachedMessageEntity =
    if (searchText == null) message.toCachedMessageEntity(scopeId, chatId) else copy(payload = message.toByteArray())

internal fun mergeCachedMessageVersions(
    existing: Shared.Message,
    incoming: Shared.Message,
): Shared.Message {
    val useIncoming = when {
        existing.isEdited && !incoming.isEdited -> false
        !existing.isEdited && incoming.isEdited -> true
        !existing.isEdited -> true
        incoming.hasEditedAt() && !existing.hasEditedAt() -> true
        !incoming.hasEditedAt() -> false
        else -> compareTimestamps(incoming.editedAt, existing.editedAt) > 0
    }
    val base = if (useIncoming) incoming else existing
    return base.toBuilder()
        .clearReadBy()
        .addAllReadBy((existing.readByList + incoming.readByList).distinct())
        .apply {
            // Сервер снимает цитату вместе с оригиналом, не меняя времени правки самого ответа.
            if (!useIncoming && !incoming.hasReplyQuote() && !incoming.isPushPreview()) clearReplyQuote()
        }
        .build()
}

private fun replyQuoteOf(text: String?, offset: Int?): Shared.ReplyQuote? =
    text?.let { Shared.ReplyQuote.newBuilder().setText(it).setOffset(offset ?: 0).build() }

/** Ответ на удалённое сообщение: ни цитаты, ни превью оригинала. */
internal fun Shared.Message.withDeletedOriginal(): Shared.Message = toBuilder()
    .clearReplyQuote()
    .setReplyTo(HistoryReplyPreviews.unavailableReply(replyToMessageId))
    .build()

internal fun mergeCachedMessageVersionsWithKnownEdit(
    existing: Shared.Message?,
    incoming: Shared.Message,
    knownEdit: CachedMessageEditVersionEntity?,
): Shared.Message? {
    val frontier = laterEditedAt(knownEdit?.editedAt(), existing?.editTimestamp())
    val hasPriorEdit = knownEdit != null || existing?.isEdited == true
    if (!hasPriorEdit) return existing?.let { mergeCachedMessageVersions(it, incoming) } ?: incoming
    val incomingTimestamp = incoming.editTimestamp()
    val incomingIsStale = !incoming.isEdited ||
        (frontier != null && (incomingTimestamp == null || incomingTimestamp.isBefore(frontier)))
    if (incomingIsStale) return existing?.takeIf { it.isCurrentEdit(frontier) }
        ?.let { mergeCachedMessageVersions(it, incoming) }
    return existing?.let { mergeCachedMessageVersions(it, incoming) } ?: incoming
}

internal fun mergeCachedEncryptedMessageVersions(
    existing: Shared.EncryptedMessage,
    incoming: Shared.EncryptedMessage,
): Shared.EncryptedMessage {
    val useIncoming = when {
        existing.isEdited && !incoming.isEdited -> false
        !existing.isEdited && incoming.isEdited -> true
        !existing.isEdited -> true
        incoming.hasEditedAt() && !existing.hasEditedAt() -> true
        !incoming.hasEditedAt() -> false
        else -> compareTimestamps(incoming.editedAt, existing.editedAt) > 0
    }
    return if (useIncoming) incoming else existing
}

internal fun mergeCachedEncryptedMessageVersionsWithKnownEdit(
    existing: Shared.EncryptedMessage?,
    incoming: Shared.EncryptedMessage,
    knownEdit: CachedMessageEditVersionEntity?,
): Shared.EncryptedMessage? {
    val frontier = laterEditedAt(knownEdit?.editedAt(), existing?.editTimestamp())
    val hasPriorEdit = knownEdit != null || existing?.isEdited == true
    if (!hasPriorEdit) return existing?.let { mergeCachedEncryptedMessageVersions(it, incoming) } ?: incoming
    val incomingTimestamp = incoming.editTimestamp()
    val incomingIsStale = !incoming.isEdited ||
        (frontier != null && (incomingTimestamp == null || incomingTimestamp.isBefore(frontier)))
    if (incomingIsStale) return existing?.takeIf { it.isCurrentEdit(frontier) }
        ?.let { mergeCachedEncryptedMessageVersions(it, incoming) }
    return existing?.let { mergeCachedEncryptedMessageVersions(it, incoming) } ?: incoming
}

private data class CachedEditedAt(val seconds: Long, val nanos: Int)

private fun CachedMessageEditVersionEntity.editedAt(): CachedEditedAt? =
    editedAtSeconds?.let { seconds -> editedAtNanos?.let { nanos -> CachedEditedAt(seconds, nanos) } }

private fun Shared.Message.editTimestamp(): CachedEditedAt? =
    takeIf { isEdited && hasEditedAt() }?.let { CachedEditedAt(editedAt.seconds, editedAt.nanos) }

private fun Shared.EncryptedMessage.editTimestamp(): CachedEditedAt? =
    takeIf { isEdited && hasEditedAt() }?.let { CachedEditedAt(editedAt.seconds, editedAt.nanos) }

private fun laterEditedAt(left: CachedEditedAt?, right: CachedEditedAt?): CachedEditedAt? = when {
    left == null -> right
    right == null -> left
    left.isBefore(right) -> right
    else -> left
}

private fun CachedEditedAt.isBefore(other: CachedEditedAt?): Boolean =
    other != null && compareEditedAt(seconds, nanos, other.seconds, other.nanos) < 0

private fun Shared.Message.isCurrentEdit(frontier: CachedEditedAt?): Boolean =
    isEdited && (frontier == null || editTimestamp()?.isBefore(frontier) == false)

private fun Shared.EncryptedMessage.isCurrentEdit(frontier: CachedEditedAt?): Boolean =
    isEdited && (frontier == null || editTimestamp()?.isBefore(frontier) == false)

private fun Shared.Message.toEditVersion(
    scopeId: String,
    chatId: String,
    isPrivateChat: Boolean,
): CachedMessageEditVersionEntity? = if (!isEdited) null else CachedMessageEditVersionEntity(
    scopeId = scopeId,
    chatId = chatId,
    isPrivateChat = isPrivateChat,
    messageId = id,
    editedAtSeconds = editedAt.takeIf { hasEditedAt() }?.seconds,
    editedAtNanos = editedAt.takeIf { hasEditedAt() }?.nanos,
)

private fun Shared.EncryptedMessage.toEditVersion(
    scopeId: String,
    chatId: String,
    isPrivateChat: Boolean,
): CachedMessageEditVersionEntity? = if (!isEdited) null else CachedMessageEditVersionEntity(
    scopeId = scopeId,
    chatId = chatId,
    isPrivateChat = isPrivateChat,
    messageId = id,
    editedAtSeconds = editedAt.takeIf { hasEditedAt() }?.seconds,
    editedAtNanos = editedAt.takeIf { hasEditedAt() }?.nanos,
)

private fun newerCachedMessageEditVersion(
    current: CachedMessageEditVersionEntity?,
    candidate: CachedMessageEditVersionEntity?,
): CachedMessageEditVersionEntity? {
    if (current == null) return candidate
    if (candidate == null) return current
    val currentSeconds = current.editedAtSeconds
    val currentNanos = current.editedAtNanos
    val candidateSeconds = candidate.editedAtSeconds
    val candidateNanos = candidate.editedAtNanos
    if (currentSeconds == null || currentNanos == null) {
        return if (candidateSeconds != null && candidateNanos != null) candidate else current
    }
    if (candidateSeconds == null || candidateNanos == null) return current
    return if (compareEditedAt(candidateSeconds, candidateNanos, currentSeconds, currentNanos) > 0) candidate else current
}

private fun compareEditedAt(leftSeconds: Long, leftNanos: Int, rightSeconds: Long, rightNanos: Int): Int =
    compareValues(leftSeconds, rightSeconds).takeIf { it != 0 } ?: compareValues(leftNanos, rightNanos)

private fun compareTimestamps(
    left: Timestamp,
    right: Timestamp,
): Int = compareValues(left.seconds, right.seconds).takeIf { it != 0 }
    ?: compareValues(left.nanos, right.nanos)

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

data class CachedPrivateMessagePage(
    val messages: List<Shared.EncryptedMessage> = emptyList(),
    val nextBeforeMessageId: Long? = null,
    val nextAfterMessageId: Long? = null,
)

private val PRIVATE_CHRONOLOGY = compareBy<Shared.EncryptedMessage> { it.sentAt.seconds }
    .thenBy { it.sentAt.nanos }
    .thenBy { it.id }

internal class PrivateMessageWindowSelector(
    private val target: Shared.EncryptedMessage,
    beforeCount: Int,
    afterCount: Int,
) {
    private val beforeLimit = beforeCount.coerceIn(0, 50)
    private val afterLimit = afterCount.coerceIn(0, 50)
    private val before = java.util.PriorityQueue<Shared.EncryptedMessage>(PRIVATE_CHRONOLOGY)
    private val after = java.util.PriorityQueue<Shared.EncryptedMessage>(PRIVATE_CHRONOLOGY.reversed())

    fun consider(message: Shared.EncryptedMessage) {
        if (message.id == target.id || message.chatId != target.chatId || message.isDeleted) return
        val comparison = PRIVATE_CHRONOLOGY.compare(message, target)
        if (comparison < 0) add(before, message, beforeLimit) { candidate, current ->
            PRIVATE_CHRONOLOGY.compare(candidate, current) > 0
        }
        if (comparison > 0) add(after, message, afterLimit) { candidate, current ->
            PRIVATE_CHRONOLOGY.compare(candidate, current) < 0
        }
    }

    fun result(): List<Shared.EncryptedMessage> =
        before.toList().sortedWith(PRIVATE_CHRONOLOGY) + target + after.toList().sortedWith(PRIVATE_CHRONOLOGY)

    private inline fun add(
        queue: java.util.PriorityQueue<Shared.EncryptedMessage>,
        message: Shared.EncryptedMessage,
        limit: Int,
        replace: (Shared.EncryptedMessage, Shared.EncryptedMessage) -> Boolean,
    ) {
        if (limit == 0) return
        if (queue.size < limit) queue.add(message)
        else if (queue.peek()?.let { replace(message, it) } == true) {
            queue.poll()
            queue.add(message)
        }
    }
}

internal fun selectPrivateMessageWindow(
    targetMessageId: Long,
    messages: Iterable<Shared.EncryptedMessage>,
    beforeCount: Int = 15,
    afterCount: Int = 15,
): List<Shared.EncryptedMessage>? {
    val candidates = messages.filterNot { it.isDeleted }
    val target = candidates.firstOrNull { it.id == targetMessageId } ?: return null
    return PrivateMessageWindowSelector(target, beforeCount, afterCount).also { selector ->
        candidates.forEach(selector::consider)
    }.result()
}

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

/** Общие условия локального поиска по обычным чатам: выборка и подсчёт не должны расходиться. */
private const val REGULAR_MESSAGE_SEARCH_MATCH = """
        INNER JOIN cached_chats AS c ON c.scopeId = m.scopeId AND c.chatId = m.chatId
        WHERE m.scopeId = :scopeId AND c.chatTypeNumber = 0
          AND m.hasContent = 1 AND m.contentTypeNumber != 2 AND m.isPushPreview = 0
          AND m.searchText IS NOT NULL
          AND NOT EXISTS (
            SELECT 1 FROM cached_chat_search_visibility AS v
            WHERE v.scopeId = m.scopeId AND v.chatId = m.chatId AND v.isPrivateChat = 0 AND (
              v.isHidden = 1 OR (v.visibleAfterSeconds IS NOT NULL AND (
                m.sentAtSeconds < v.visibleAfterSeconds OR
                (m.sentAtSeconds = v.visibleAfterSeconds AND (
                  (v.hasPreciseNanos = 1 AND (
                    m.sentAtNanos < v.visibleAfterNanos OR
                    (m.sentAtNanos = v.visibleAfterNanos AND m.messageId < v.visibleAfterMessageId)
                  )) OR
                  (v.hasPreciseNanos = 0 AND m.messageId != v.visibleAfterMessageId)
                ))
              ))
            )
          )
          AND (:chatId = '' OR m.chatId = :chatId)
          AND (:needle = '' OR instr(m.searchText, :needle) > 0)
          AND (:authorId IS NULL OR m.senderId = :authorId)
          AND (:authorUuid = '' OR m.senderUuid = :authorUuid)
          AND (:sentFromMillis IS NULL OR m.sentAtMillis >= :sentFromMillis)
          AND (:sentBeforeMillis IS NULL OR m.sentAtMillis < :sentBeforeMillis)
          AND (:attachmentPresence = 0
            OR (:attachmentPresence = 1 AND (m.attachmentTypeMask & 254) != 0)
            OR (:attachmentPresence = 2 AND (m.attachmentTypeMask & 254) = 0))
          AND (:attachmentTypesMask = 0 OR (m.attachmentTypeMask & :attachmentTypesMask) != 0)
"""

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

    @Query("SELECT * FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId IN (:messageIds)")
    suspend fun messagesByIds(scopeId: String, chatId: String, messageIds: List<Long>): List<CachedMessageEntity>

    @Query("SELECT * FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId ORDER BY messageId DESC LIMIT 1")
    suspend fun lastCachedMessage(scopeId: String, chatId: String): CachedMessageEntity?

    @Query("SELECT m.* FROM cached_messages AS m " + REGULAR_MESSAGE_SEARCH_MATCH + """
          AND (:cursorSeconds IS NULL OR m.sentAtSeconds < :cursorSeconds
            OR (m.sentAtSeconds = :cursorSeconds AND (m.sentAtNanos < :cursorNanos
              OR (m.sentAtNanos = :cursorNanos AND (m.messageId < :cursorMessageId
                OR (m.messageId = :cursorMessageId AND :cursorIsPrivate = 0 AND m.chatId < :cursorChatId))))))
        ORDER BY m.sentAtSeconds DESC, m.sentAtNanos DESC, m.messageId DESC, m.chatId DESC
        LIMIT :limit
    """)
    suspend fun searchRegularMessages(
        scopeId: String,
        chatId: String,
        needle: String,
        authorId: Long?,
        authorUuid: String,
        sentFromMillis: Long?,
        sentBeforeMillis: Long?,
        attachmentPresence: Int,
        attachmentTypesMask: Int,
        cursorSeconds: Long?,
        cursorNanos: Int,
        cursorMessageId: Long,
        cursorChatId: String,
        cursorIsPrivate: Boolean,
        limit: Int,
    ): List<CachedMessageEntity>

    @Query("SELECT COUNT(*) FROM cached_messages AS m " + REGULAR_MESSAGE_SEARCH_MATCH)
    suspend fun countRegularMessages(
        scopeId: String,
        chatId: String,
        needle: String,
        authorId: Long?,
        authorUuid: String,
        sentFromMillis: Long?,
        sentBeforeMillis: Long?,
        attachmentPresence: Int,
        attachmentTypesMask: Int,
    ): Int

    @Query("SELECT * FROM cached_message_search_progress WHERE scopeId = :scopeId")
    suspend fun searchProgress(scopeId: String): CachedMessageSearchProgressEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveSearchProgress(progress: CachedMessageSearchProgressEntity)

    @Query("SELECT * FROM cached_messages WHERE scopeId = :scopeId ORDER BY chatId, messageId LIMIT :limit")
    suspend fun firstMessagesSearchBackfillPage(scopeId: String, limit: Int): List<CachedMessageEntity>

    @Query("""SELECT * FROM cached_messages WHERE scopeId = :scopeId
        AND (chatId, messageId) > (:afterChatId, :afterMessageId)
        ORDER BY chatId, messageId LIMIT :limit""")
    suspend fun messagesAfterSearchProgress(
        scopeId: String,
        afterChatId: String,
        afterMessageId: Long,
        limit: Int,
    ): List<CachedMessageEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM cached_messages WHERE scopeId = :scopeId)")
    suspend fun hasCachedMessages(scopeId: String): Boolean

    @Query("""SELECT EXISTS(SELECT 1 FROM cached_messages WHERE scopeId = :scopeId
        AND (chatId, messageId) > (:afterChatId, :afterMessageId))""")
    suspend fun hasMessagesAfterSearchProgress(scopeId: String, afterChatId: String, afterMessageId: Long): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSearchVisibility(visibility: CachedChatSearchVisibilityEntity)

    @Query("SELECT * FROM cached_chat_search_visibility WHERE scopeId = :scopeId AND chatId = :chatId AND isPrivateChat = :isPrivateChat")
    suspend fun searchVisibility(
        scopeId: String,
        chatId: String,
        isPrivateChat: Boolean = false,
    ): CachedChatSearchVisibilityEntity?

    @Query("DELETE FROM cached_message_search_progress")
    suspend fun deleteAllSearchProgress()

    @Query("SELECT EXISTS(SELECT 1 FROM cached_message_mutation_tombstones WHERE scopeId = :scopeId AND chatId = :chatId AND isPrivateChat = :isPrivateChat AND messageId = :messageId)")
    suspend fun hasMessageTombstone(scopeId: String, chatId: String, isPrivateChat: Boolean, messageId: Long): Boolean

    @Query("SELECT messageId FROM cached_message_mutation_tombstones WHERE scopeId = :scopeId AND chatId = :chatId AND isPrivateChat = :isPrivateChat AND messageId IN (:messageIds)")
    suspend fun messageTombstones(
        scopeId: String,
        chatId: String,
        isPrivateChat: Boolean,
        messageIds: List<Long>,
    ): List<Long>

    @Query("SELECT * FROM cached_message_edit_versions WHERE scopeId = :scopeId AND chatId = :chatId AND isPrivateChat = :isPrivateChat AND messageId IN (:messageIds)")
    suspend fun messageEditVersions(
        scopeId: String,
        chatId: String,
        isPrivateChat: Boolean,
        messageIds: List<Long>,
    ): List<CachedMessageEditVersionEntity>

    @Query("SELECT * FROM cached_message_edit_versions")
    suspend fun allMessageEditVersions(): List<CachedMessageEditVersionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessageEditVersions(versions: List<CachedMessageEditVersionEntity>)

    @Query("SELECT * FROM cached_message_edit_version_backfill WHERE id = 1")
    suspend fun legacyMessageEditVersionBackfill(): CachedMessageEditVersionBackfillEntity?

    @Query("UPDATE cached_message_edit_version_backfill SET legacyPayloadBackfillPending = 0 WHERE id = 1")
    suspend fun markLegacyMessageEditVersionBackfillComplete()

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessageTombstone(tombstone: CachedMessageMutationTombstoneEntity)

    @Query("DELETE FROM cached_message_mutation_tombstones")
    suspend fun deleteAllMessageTombstones()

    @Query("""SELECT * FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId
        AND messageId != :excludedMessageId AND (
          sentAtSeconds > :afterSeconds OR
          (sentAtSeconds = :afterSeconds AND (
            (:hasPreciseNanos = 1 AND (sentAtNanos > :afterNanos OR (sentAtNanos = :afterNanos AND messageId > :afterMessageId))) OR
            (:hasPreciseNanos = 0 AND messageId = :afterMessageId)
          ))
        ) ORDER BY sentAtSeconds, sentAtNanos, messageId LIMIT 1""")
    suspend fun firstCachedMessageAfterVisibilityBoundary(
        scopeId: String,
        chatId: String,
        afterSeconds: Long,
        afterNanos: Int,
        afterMessageId: Long,
        hasPreciseNanos: Boolean,
        excludedMessageId: Long,
    ): CachedMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(messages: List<CachedMessageEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessageIfAbsent(message: CachedMessageEntity): Long

    /**
     * Ответы, в payload которых может быть цитата: X'9201' — тег поля reply_quote (18) в protobuf.
     * Совпадение бывает случайным, поэтому строки нужно разобрать. Ответ всегда новее оригинала.
     */
    @Query("SELECT * FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId > :originalId AND instr(payload, X'9201') > 0")
    suspend fun messagesWithReplyQuote(scopeId: String, chatId: String, originalId: Long): List<CachedMessageEntity>

    @Query("DELETE FROM cached_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId = :messageId")
    suspend fun deleteMessage(scopeId: String, chatId: String, messageId: Long)

    @Query("DELETE FROM cached_messages")
    suspend fun deleteAllMessages()
    @Query("SELECT * FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId ORDER BY sentAtMillis DESC LIMIT :limit")
    suspend fun latestPrivateMessages(scopeId: String, chatId: String, limit: Int): List<CachedPrivateMessageEntity>

    @Query("SELECT * FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId = :messageId")
    suspend fun privateMessage(scopeId: String, chatId: String, messageId: Long): CachedPrivateMessageEntity?

    @Query("SELECT * FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId IN (:messageIds)")
    suspend fun privateMessagesByIds(scopeId: String, chatId: String, messageIds: List<Long>): List<CachedPrivateMessageEntity>

    @Query("SELECT COUNT(*) FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun scopedPrivateMessageCount(scopeId: String, chatId: String): Int

    @Query("SELECT * FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId ORDER BY messageId DESC LIMIT :limit")
    suspend fun firstPrivateMessagesPage(scopeId: String, chatId: String, limit: Int): List<CachedPrivateMessageEntity>

    @Query("SELECT * FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId < :beforeMessageId ORDER BY messageId DESC LIMIT :limit")
    suspend fun privateMessagesBeforePage(scopeId: String, chatId: String, beforeMessageId: Long, limit: Int): List<CachedPrivateMessageEntity>

    @Query("SELECT * FROM cached_private_messages WHERE scopeId = :scopeId AND chatId = :chatId AND messageId > :afterMessageId ORDER BY messageId ASC LIMIT :limit")
    suspend fun privateMessagesAfterPage(scopeId: String, chatId: String, afterMessageId: Long, limit: Int): List<CachedPrivateMessageEntity>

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

@Entity(tableName = "notification_cards", primaryKeys = ["scopeId", "chatId"])
data class NotificationCardEntity(
    val scopeId: String,
    val chatId: String,
    val generation: Long,
    val cutoff: Long,
    val lastAlert: Long,
    val hiddenAt: Long,
    val readThrough: Long,
    val expiresAt: Long,
    val history: String,
)

// Generation zero denotes a temporary read/delete/dismiss marker or an edit waiting for delivery.
@Entity(tableName = "notification_ids", primaryKeys = ["scopeId", "chatId", "messageId"])
data class NotificationIdEntity(
    val scopeId: String,
    val chatId: String,
    val messageId: Long,
    val sentAt: Long,
    val generation: Long,
    val expiresAt: Long = 0,
    val edit: String? = null,
)

@Dao
interface NotificationDao {
    @Query("SELECT * FROM notification_cards WHERE scopeId = :scopeId")
    suspend fun cards(scopeId: String): List<NotificationCardEntity>

    @Query("SELECT * FROM notification_ids WHERE scopeId = :scopeId AND generation > 0")
    suspend fun active(scopeId: String): List<NotificationIdEntity>

    @Query("SELECT * FROM notification_ids WHERE scopeId = :scopeId AND chatId = :chatId AND messageId = :id AND expiresAt > :now")
    suspend fun marker(scopeId: String, chatId: String, id: Long, now: Long): NotificationIdEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun save(card: NotificationCardEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveIds(entries: List<NotificationIdEntity>)

    @Query("DELETE FROM notification_ids WHERE expiresAt > 0 AND expiresAt <= :now")
    suspend fun pruneIds(now: Long)

    @Query("DELETE FROM notification_cards WHERE expiresAt > 0 AND expiresAt <= :now AND generation = 0")
    suspend fun pruneCards(now: Long)

    @Query("DELETE FROM notification_ids WHERE scopeId = :scopeId")
    suspend fun clearIds(scopeId: String)

    @Query("DELETE FROM notification_cards WHERE scopeId = :scopeId")
    suspend fun clearCards(scopeId: String)
}

@Database(
    entities = [
        NotificationCardEntity::class,
        NotificationIdEntity::class,
        CachedChatMetaEntity::class,
        CachedMessageSearchProgressEntity::class,
        CachedChatSearchVisibilityEntity::class,
        CachedMessageMutationTombstoneEntity::class,
        CachedMessageEditVersionEntity::class,
        CachedMessageEditVersionBackfillEntity::class,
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
        PendingChatReadRangeEntity::class,
        CachedHistoryChatStateEntity::class,
        CachedHistoryChunkEntity::class,
        CachedHistorySlotEntity::class
    ],
    version = 18,
    exportSchema = true
)
abstract class ChatCacheDatabase : RoomDatabase() {
    abstract fun notificationDao(): NotificationDao
    abstract fun cacheDao(): ChatCacheDao
    abstract fun outgoingDao(): OutgoingMessageDao
    abstract fun pendingReadDao(): PendingMessageReadDao
    abstract fun pendingChatReadRangeDao(): PendingChatReadRangeDao
    abstract fun chatHistoryDao(): ChatHistoryDao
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

    private val _removedMessages = MutableSharedFlow<RemovedMessages>(extraBufferCapacity = 64)
    /** Подтверждённые удаления сообщений и скрытия чатов, в том числе найденные при синхронизации. */
    val removedMessages = _removedMessages.asSharedFlow()

    suspend fun notifyMessagesRemoved(scope: CacheScope, chatId: String, messageIds: Set<Long>?) =
        _removedMessages.emit(RemovedMessages(scope, chatId, messageIds))

    /** Постоянная история по чанкам для аккаунта [scope]; записи внутри Room разделены по scope. */
    fun messageHistoryStore(scope: CacheScope): MessageHistoryStore =
        RoomMessageHistoryStore(scope.id) { database() }

    /**
     * Экран чата подтвердил прочтение. Сервер не рассылает ReadBy для уже прочитанных сообщений,
     * поэтому без этого сигнала список не узнает о прочтении, если единственное эхо потерялось.
     */
    private val _chatReadLocally = MutableSharedFlow<ChatReadThrough>(extraBufferCapacity = 16)
    val chatReadLocally = _chatReadLocally.asSharedFlow()

    private val _chatReadOverlayEvents = MutableSharedFlow<ChatReadOverlayEvent>(extraBufferCapacity = 512)
    val chatReadOverlayEvents = _chatReadOverlayEvents.asSharedFlow()

    private val messageSearchRevisions = ConcurrentHashMap<String, AtomicLong>()
    private val _messageSearchMutations = MutableStateFlow<MessageSearchMutation?>(null)
    val messageSearchMutations = _messageSearchMutations.asStateFlow()

    fun messageSearchRevision(scope: CacheScope): Long =
        messageSearchRevisions.getOrPut(scope.id) { AtomicLong() }.get()

    private fun invalidateMessageSearch(scope: CacheScope) {
        val revision = messageSearchRevisions.getOrPut(scope.id) { AtomicLong() }.incrementAndGet()
        _messageSearchMutations.value = MessageSearchMutation(scope, revision)
    }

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
                cacheDao.upsertMessages(listOf(entity.withPayload(updated)))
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
                    cacheDao.upsertMessages(listOf(messageEntity.withPayload(updated)))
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
            val shouldInvalidateSearch = chats.isNotEmpty() || removedChatIds.isNotEmpty() || replaceExisting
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
                removedChatIds.forEach { chatId ->
                    val isPrivateChat = isPrivateChatCached(scope.id, chatId, dao)
                    if (dao.searchVisibility(scope.id, chatId, isPrivateChat)?.isHidden != true) {
                        dao.upsertSearchVisibility(hiddenSearchVisibility(scope.id, chatId, dao, isPrivateChat))
                    }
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
                if (replaceExisting) dao.deleteChats(scope.id)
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
                if (mergedChats.isNotEmpty()) {
                    dao.upsertChats(mergedChats.map { it.toEntity(scope.id) })
                    mergedChats.forEach { chat ->
                        val isPrivateChat = chat.chatType == Shared.ChatType.CHAT_TYPE_PRIVATE
                        val hidden = dao.searchVisibility(scope.id, chat.id, isPrivateChat) ?: return@forEach
                        if (!hidden.isHidden) return@forEach
                        val last = chat.lastMessage ?: return@forEach
                        if (last.id <= 0L ||
                            dao.hasMessageTombstone(scope.id, chat.id, isPrivateChat, last.id)
                        ) return@forEach
                        val exactPrivateWitness = if (isPrivateChat) {
                            dao.privateMessage(scope.id, chat.id, last.id)?.payload
                                ?.let(::parsePrivateMessage)?.takeIf { it.chatId == chat.id && !it.isDeleted }
                        } else null
                        val isAfterBoundary = exactPrivateWitness?.let { isPrivateMessageAfterVisibilityBoundary(it, hidden) }
                            ?: isSummaryAfterVisibilityBoundary(last, hidden)
                        if (!isAfterBoundary) return@forEach
                        dao.upsertSearchVisibility(
                            hidden.copy(
                                isHidden = false,
                                visibleAfterSeconds = exactPrivateWitness?.sentAt?.seconds ?: last.sentAt / 1_000L,
                                visibleAfterNanos = exactPrivateWitness?.sentAt?.nanos,
                                visibleAfterMessageId = exactPrivateWitness?.id ?: last.id,
                                hasPreciseNanos = exactPrivateWitness != null,
                                isPrivateChat = isPrivateChat,
                            )
                        )
                    }
                }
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
            if (shouldInvalidateSearch) invalidateMessageSearch(scope)
            publishProtectedDraftInvalidation(invalidatedKeys)
        }
    }

    /** DeleteChat: убирает чат из кешированного списка; при contentWiped — и его сообщения. */
    suspend fun removeChat(scope: CacheScope, chatId: String, totalCount: Int, contentWiped: Boolean) =
        protectedDraftMutex.withLock {
            withContext(NonCancellable + Dispatchers.IO) {
                if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
                notifyMessagesRemoved(scope, chatId, messageIds = null)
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
                    val isPrivateChat = isPrivateChatCached(scope.id, chatId, dao)
                    if (dao.searchVisibility(scope.id, chatId, isPrivateChat)?.isHidden != true) {
                        dao.upsertSearchVisibility(hiddenSearchVisibility(scope.id, chatId, dao, isPrivateChat))
                    }
                    dao.deleteChat(scope.id, chatId)
                    dao.upsertMeta(CachedChatMetaEntity(scope.id, totalCount, System.currentTimeMillis()))
                    if (contentWiped) {
                        dao.deleteChatMessages(scope.id, chatId)
                        dao.deleteChatPrivateMessages(scope.id, chatId)
                    }
                    pendingDao.clearChat(scope.id, chatId)
                    invalidateProtectedDraftsUnlocked(dao, scope.id, null, chatId, null)
                }
                invalidateMessageSearch(scope)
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
            CachedChatDraft(it.chatId, it.text, it.replyToMessageId, it.revision, it.generation, it.syncState,
                replyQuoteOf(it.replyQuoteText, it.replyQuoteOffset))
        }
    }

    suspend fun saveChatDraft(scope: CacheScope, draft: CachedChatDraft) = withContext(Dispatchers.IO) {
        database().cacheDao().upsertDraft(
            CachedChatDraftEntity(scope.id, draft.chatId, draft.text, draft.replyToMessageId, draft.revision, draft.generation, draft.syncState,
                draft.replyQuote?.text, draft.replyQuote?.offset)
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

    internal suspend fun saveVoiceWaveformIfCurrent(
        scope: CacheScope,
        chatId: String,
        expected: ComposerAttachment,
        waveform: ByteString,
    ) = withContext(Dispatchers.IO) {
        val db = database()
        db.withTransaction {
            val dao = db.cacheDao()
            val current = dao.composerAttachments(scope.id, chatId)
                .firstOrNull { it.toComposerAttachment() == expected } ?: return@withTransaction
            dao.upsertComposerAttachments(listOf(current.copy(voiceWaveform = waveform.toByteArray())))
        }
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

    suspend fun cachedRegularMessageWindow(
        scope: CacheScope,
        chatId: String,
        messageId: Long,
        beforeCount: Int,
        afterCount: Int,
    ): List<Shared.Message>? = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext null
        val dao = database().cacheDao()
        if (dao.chat(scope.id, chatId) == null) return@withContext null
        val visibility = dao.searchVisibility(scope.id, chatId)
        val targetRow = dao.message(scope.id, chatId, messageId) ?: return@withContext null
        val target = parseMessage(targetRow.payload)?.takeIf { it.id == messageId } ?: return@withContext null
        if (!isAfterSearchVisibility(target, visibility)) return@withContext null
        val before = dao.messagesBefore(scope.id, chatId, messageId, beforeCount.coerceIn(0, 50))
            .mapNotNull { parseMessage(it.payload) }
            .filter { isAfterSearchVisibility(it, visibility) }
        val after = dao.messagesAfter(scope.id, chatId, messageId, afterCount.coerceIn(0, 50))
            .mapNotNull { parseMessage(it.payload) }
            .filter { isAfterSearchVisibility(it, visibility) }
        before + target + after
    }

    private fun isAfterSearchVisibility(
        message: Shared.Message,
        visibility: CachedChatSearchVisibilityEntity?,
    ): Boolean {
        if (visibility == null) return true
        if (visibility.isHidden) return false
        val seconds = visibility.visibleAfterSeconds ?: return true
        val messageId = visibility.visibleAfterMessageId ?: return false
        if (message.sentAt.seconds != seconds) return message.sentAt.seconds > seconds
        if (!visibility.hasPreciseNanos) return message.id == messageId
        val nanos = visibility.visibleAfterNanos ?: return false
        return message.sentAt.nanos > nanos || (message.sentAt.nanos == nanos && message.id >= messageId)
    }

    /** Число всех совпадений [query] без учёта курсора. */
    suspend fun countRegularMessages(scope: CacheScope, query: MessageSearchQuery): Int = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext 0
        database().cacheDao().countRegularMessages(
            scopeId = scope.id,
            chatId = query.chatId,
            needle = query.text.trim().foldMessageSearchCase(),
            authorId = query.author?.userId?.takeIf { it > 0L },
            authorUuid = query.author?.takeIf { it.userId <= 0L }?.userUuid.orEmpty(),
            sentFromMillis = query.sentFromSeconds?.times(1000L),
            sentBeforeMillis = query.sentBeforeSeconds?.times(1000L),
            attachmentPresence = query.attachmentPresenceCode(),
            attachmentTypesMask = query.attachmentTypesMask(),
        )
    }

    private fun MessageSearchQuery.attachmentPresenceCode(): Int = when (attachmentPresence) {
        SearchAttachmentPresence.Any -> 0
        SearchAttachmentPresence.With -> 1
        SearchAttachmentPresence.Without -> 2
    }

    private fun MessageSearchQuery.attachmentTypesMask(): Int =
        attachmentTypes.fold(0) { mask, type -> mask or (1 shl type.number) }

    suspend fun searchRegularMessages(
        scope: CacheScope,
        query: MessageSearchQuery,
        limit: Int,
    ): List<MessageSearchHit> = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext emptyList()
        val dao = database().cacheDao()
        val cursor = query.cursor
        val rows = dao.searchRegularMessages(
            scopeId = scope.id,
            chatId = query.chatId,
            needle = query.text.trim().foldMessageSearchCase(),
            authorId = query.author?.userId?.takeIf { it > 0L },
            authorUuid = query.author?.takeIf { it.userId <= 0L }?.userUuid.orEmpty(),
            sentFromMillis = query.sentFromSeconds?.times(1000L),
            sentBeforeMillis = query.sentBeforeSeconds?.times(1000L),
            attachmentPresence = query.attachmentPresenceCode(),
            attachmentTypesMask = query.attachmentTypesMask(),
            cursorSeconds = cursor?.sentAtSeconds,
            cursorNanos = cursor?.sentAtNanos ?: 0,
            cursorMessageId = cursor?.messageId ?: 0L,
            cursorChatId = cursor?.chatId.orEmpty(),
            cursorIsPrivate = cursor?.isPrivateChat ?: false,
            limit = limit.coerceAtLeast(1),
        )
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext emptyList()

        val chats = dao.chats(scope.id).associateBy { it.chatId }
        val displays = dao.displays(scope.id).associateBy { it.chatId }
        val global = GlobalParam(appContext)
        val currentUserId = global.userId
        val currentUserName = listOf(global.firstName, global.lastName).filter(String::isNotBlank)
            .joinToString(" ").ifBlank { global.userName }
        rows.mapNotNull { row ->
            val chatEntity = chats[row.chatId] ?: return@mapNotNull null
            val message = parseMessage(row.payload)?.takeIf { it.hasContent() } ?: return@mapNotNull null
            val chat = chatEntity.toChatData()
            val display = displays[row.chatId]
            val title = display?.title?.takeIf(String::isNotBlank) ?: chat.title
            val peerId = if (chat.isGroupChat) 0L else display?.otherUserId?.takeIf { it > 0L }
                ?: chat.memberIds.firstOrNull { it != currentUserId } ?: 0L
            val authorName = when {
                message.senderId > 0L && message.senderId == currentUserId -> currentUserName
                message.senderId > 0L && !chat.isGroupChat && message.senderId == peerId -> title
                else -> ""
            }
            MessageSearchHit(
                messageId = message.id,
                chatId = row.chatId,
                chatTitle = title,
                isGroupChat = chat.isGroupChat,
                chatPictureFileId = chat.picturePreviewFileId.ifBlank { chat.pictureFileId },
                otherUserId = peerId,
                author = MessageSearchAuthor(message.senderId, message.senderUuid, authorName),
                sentAtMillis = row.sentAtMillis,
                text = message.content.text,
                attachmentTypes = message.content.attachmentsList
                    .map { it.type }
                    .filter { it != Shared.MessageAttachmentType.UNRECOGNIZED &&
                        it != Shared.MessageAttachmentType.MESSAGE_ATTACHMENT_TYPE_UNKNOWN &&
                        it != Shared.MessageAttachmentType.FORWARDED_MESSAGE }
                    .toSet(),
                sentAtSeconds = message.sentAt.seconds,
                sentAtNanos = message.sentAt.nanos,
            )
        }
    }

    suspend fun hasUnindexedSearchMessages(scope: CacheScope): Boolean = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext false
        val dao = database().cacheDao()
        val progress = dao.searchProgress(scope.id)
        if (progress == null) dao.hasCachedMessages(scope.id)
        else dao.hasMessagesAfterSearchProgress(scope.id, progress.chatId, progress.messageId)
    }

    /** Indexes one bounded chunk; nullable searchText is the per-row backfill marker. */
    suspend fun backfillSearchIndex(scope: CacheScope, limit: Int = 100): Int = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext 0
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction 0
            val dao = db.cacheDao()
            val progress = dao.searchProgress(scope.id)
            val boundedLimit = limit.coerceIn(1, 500)
            val rows = if (progress == null) dao.firstMessagesSearchBackfillPage(scope.id, boundedLimit)
            else dao.messagesAfterSearchProgress(scope.id, progress.chatId, progress.messageId, boundedLimit)
            if (rows.isEmpty()) return@withTransaction 0
            dao.upsertMessages(rows.mapNotNull { cached ->
                if (cached.searchText != null) return@mapNotNull null
                parseMessage(cached.payload)?.toCachedMessageEntity(scope.id, cached.chatId)
                    ?: cached.copy(searchText = "", senderId = null, senderUuid = "", contentTypeNumber = 0,
                        attachmentTypeMask = 0, isPushPreview = false, hasContent = false)
            })
            val last = rows.last()
            dao.saveSearchProgress(CachedMessageSearchProgressEntity(scope.id, last.chatId, last.messageId))
            rows.size
        }
    }

    suspend fun cachedPrivateMessagesPage(
        scope: CacheScope,
        chatId: String,
        beforeMessageId: Long?,
        limit: Int = 100,
    ): CachedPrivateMessagePage = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext CachedPrivateMessagePage()
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction CachedPrivateMessagePage()
            val dao = db.cacheDao()
            val visibility = dao.searchVisibility(scope.id, chatId, isPrivateChat = true)
            if (visibility?.isHidden == true) return@withTransaction CachedPrivateMessagePage()
            val boundedLimit = limit.coerceIn(1, 500)
            val rows = if (beforeMessageId == null) {
                dao.firstPrivateMessagesPage(scope.id, chatId, boundedLimit)
            } else {
                dao.privateMessagesBeforePage(scope.id, chatId, beforeMessageId, boundedLimit)
            }
            val visible = rows.mapNotNull { parsePrivateMessage(it.payload) }
                .filter { it.chatId == chatId && isAfterPrivateVisibilityBoundary(it, visibility) }
            val next = rows.lastOrNull()?.messageId?.takeIf { rows.size == boundedLimit }
            CachedPrivateMessagePage(visible, next)
        }
    }

    suspend fun cachedPrivateMessagesAfterPage(
        scope: CacheScope,
        chatId: String,
        afterMessageId: Long,
        limit: Int = 100,
    ): CachedPrivateMessagePage = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext CachedPrivateMessagePage()
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction CachedPrivateMessagePage()
            val dao = db.cacheDao()
            val visibility = dao.searchVisibility(scope.id, chatId, isPrivateChat = true)
            if (visibility?.isHidden == true) return@withTransaction CachedPrivateMessagePage()
            val rows = dao.privateMessagesAfterPage(scope.id, chatId, afterMessageId, limit.coerceIn(1, 500))
            val visible = rows.mapNotNull { parsePrivateMessage(it.payload) }
                .filter { it.chatId == chatId && isAfterPrivateVisibilityBoundary(it, visibility) }
            val next = rows.lastOrNull()?.messageId?.takeIf { rows.size == limit.coerceIn(1, 500) }
            CachedPrivateMessagePage(messages = visible, nextAfterMessageId = next)
        }
    }

    suspend fun cachedPrivateMessagesAround(
        scope: CacheScope,
        chatId: String,
        messageId: Long,
        beforeCount: Int = 15,
        afterCount: Int = 15,
    ): List<Shared.EncryptedMessage> = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext emptyList()
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction emptyList()
            val dao = db.cacheDao()
            val chat = dao.chat(scope.id, chatId) ?: return@withTransaction emptyList()
            if (chat.chatTypeNumber != Shared.ChatType.CHAT_TYPE_PRIVATE_VALUE ||
                chat.privateInviteStateNumber != Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED_VALUE
            ) return@withTransaction emptyList()
            val visibility = dao.searchVisibility(scope.id, chatId, isPrivateChat = true)
            if (visibility?.isHidden == true) return@withTransaction emptyList()
            val target = dao.privateMessage(scope.id, chatId, messageId)?.payload
                ?.let(::parsePrivateMessage)
                ?.takeIf { it.chatId == chatId && !it.isDeleted && isAfterPrivateVisibilityBoundary(it, visibility) }
                ?: return@withTransaction emptyList()
            val selector = PrivateMessageWindowSelector(target, beforeCount, afterCount)
            var beforeMessageId: Long? = null
            while (CacheScope.from(GlobalParam(appContext)) == scope) {
                val page = if (beforeMessageId == null) {
                    dao.firstPrivateMessagesPage(scope.id, chatId, 100)
                } else {
                    dao.privateMessagesBeforePage(scope.id, chatId, beforeMessageId, 100)
                }
                if (page.isEmpty()) break
                page.forEach { row ->
                    parsePrivateMessage(row.payload)
                        ?.takeIf { it.chatId == chatId && !it.isDeleted && isAfterPrivateVisibilityBoundary(it, visibility) }
                        ?.let(selector::consider)
                }
                val lastId = page.last().messageId
                if (lastId <= 0L || lastId == beforeMessageId) break
                beforeMessageId = lastId
            }
            selector.result()
        }
    }

    private fun isAfterPrivateVisibilityBoundary(
        message: Shared.EncryptedMessage,
        visibility: CachedChatSearchVisibilityEntity?,
    ): Boolean {
        if (visibility == null) return true
        if (!visibility.isPrivateChat || visibility.isHidden) return false
        val seconds = visibility.visibleAfterSeconds ?: return false
        val boundaryId = visibility.visibleAfterMessageId ?: return false
        if (message.sentAt.seconds != seconds) return message.sentAt.seconds > seconds
        if (!visibility.hasPreciseNanos) return message.id == boundaryId
        val nanos = visibility.visibleAfterNanos ?: return false
        return message.sentAt.nanos > nanos || (message.sentAt.nanos == nanos && message.id >= boundaryId)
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
        saveMessages(scope, chatId, messages, realtimeWitness = false)

    private suspend fun saveMessages(
        scope: CacheScope,
        chatId: String,
        messages: List<Shared.Message>,
        realtimeWitness: Boolean,
    ): List<Shared.Message> = withContext(Dispatchers.IO) {
        if (messages.isEmpty()) return@withContext emptyList()
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext messages
        val currentUserId = GlobalParam(appContext).userId
        val db = database()
        val saved = db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction messages
            val dao = db.cacheDao()
            val pendingReadDao = db.pendingReadDao()
            val incoming = messages.filter { it.id > 0L }
            if (incoming.isEmpty()) return@withTransaction emptyList()
            val messageIds = incoming.map { it.id }.distinct()
            val quotedIds = incoming.filter { it.hasReplyQuote() }.map { it.replyToMessageId }
            val tombstones = dao.messageTombstones(scope.id, chatId, false, (messageIds + quotedIds).distinct()).toHashSet()
            val existing = dao.messagesByIds(scope.id, chatId, messageIds)
                .mapNotNull { row -> parseMessage(row.payload)?.let { row.messageId to it } }
                .toMap()
                .toMutableMap()
            val editVersions = dao.messageEditVersions(scope.id, chatId, false, messageIds)
                .associateBy { it.messageId }
                .toMutableMap()
            val versionsToPersist = linkedMapOf<Long, CachedMessageEditVersionEntity>()
            val accepted = mutableListOf<Shared.Message>()
            incoming.forEach { received ->
                if (received.id in tombstones) return@forEach
                val quotesDeleted = received.hasReplyQuote() && received.replyToMessageId in tombstones
                val message = if (quotesDeleted) received.withDeletedOriginal() else received
                if (message.senderId != currentUserId && currentUserId in message.readByList) {
                    pendingReadDao.acknowledge(scope.id, message.id, System.currentTimeMillis())
                }
                val value = mergeCachedMessageVersionsWithKnownEdit(
                    existing[message.id],
                    message,
                    editVersions[message.id],
                ) ?: return@forEach
                existing[message.id] = value
                accepted += value
                value.toEditVersion(scope.id, chatId, false)?.let { observed ->
                    val newest = newerCachedMessageEditVersion(editVersions[message.id], observed)!!
                    editVersions[message.id] = newest
                    versionsToPersist[message.id] = newest
                }
            }
            if (accepted.isNotEmpty()) dao.upsertMessages(accepted.map { it.toCachedMessageEntity(scope.id, chatId) })
            if (versionsToPersist.isNotEmpty()) dao.upsertMessageEditVersions(versionsToPersist.values.toList())
            if (realtimeWitness) {
                accepted.forEach { value ->
                    val visibility = dao.searchVisibility(scope.id, chatId, isPrivateChat = false)
                    if (visibility?.isHidden == true && isMessageAfterVisibilityBoundary(value, visibility)) {
                        dao.upsertSearchVisibility(
                            visibility.copy(
                                isHidden = false,
                                visibleAfterSeconds = value.sentAt.seconds,
                                visibleAfterNanos = value.sentAt.nanos,
                                visibleAfterMessageId = value.id,
                                hasPreciseNanos = true,
                            )
                        )
                    }
                }
            }
            accepted
        }
        invalidateMessageSearch(scope)
        saved
    }
    /** Fills a missing row only: a message already cached from the server stays authoritative. */
    suspend fun saveMessageIfAbsent(scope: CacheScope, chatId: String, message: Shared.Message) =
        withContext(Dispatchers.IO) {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
            val db = database()
            db.withTransaction {
                if (CacheScope.from(GlobalParam(appContext)) != scope ||
                    db.cacheDao().hasMessageTombstone(scope.id, chatId, false, message.id)
                ) return@withTransaction
                val dao = db.cacheDao()
                val knownEdit = dao.messageEditVersions(scope.id, chatId, false, listOf(message.id)).firstOrNull()
                if (mergeCachedMessageVersionsWithKnownEdit(null, message, knownEdit) == null) {
                    return@withTransaction
                }
                val insertedId = dao.insertMessageIfAbsent(
                    withoutDeletedQuote(dao, scope.id, chatId, message).toCachedMessageEntity(scope.id, chatId)
                )
                if (insertedId != -1L) message.toEditVersion(scope.id, chatId, false)?.let { observed ->
                    dao.upsertMessageEditVersions(listOf(newerCachedMessageEditVersion(knownEdit, observed)!!))
                }
            }
            invalidateMessageSearch(scope)
        }

    /** Событие с цитатой может прийти после удаления оригинала: удаление помнит только кеш. */
    suspend fun withoutDeletedQuote(scope: CacheScope, chatId: String, message: Shared.Message): Shared.Message =
        if (!message.hasReplyQuote()) message
        else withContext(Dispatchers.IO) { withoutDeletedQuote(database().cacheDao(), scope.id, chatId, message) }

    suspend fun saveRealtimeMessage(scope: CacheScope, chatId: String, message: Shared.Message): Shared.Message? =
        saveMessages(scope, chatId, listOf(message), realtimeWitness = true).firstOrNull()

    private suspend fun hiddenSearchVisibility(
        scopeId: String,
        chatId: String,
        dao: ChatCacheDao,
        isPrivateChat: Boolean = false,
    ): CachedChatSearchVisibilityEntity {
        val existing = dao.searchVisibility(scopeId, chatId, isPrivateChat)
        val cachedChat = dao.chat(scopeId, chatId)
        val summaryId = cachedChat?.lastMessageId
        val summaryAt = cachedChat?.lastMessageSentAt
        if (isPrivateChat) {
            val summaryMessage = summaryId?.let { dao.privateMessage(scopeId, chatId, it) }
                ?.let { parsePrivateMessage(it.payload) }
                ?.takeIf { it.chatId == chatId && !it.isDeleted }
            var latestMessage: Shared.EncryptedMessage? = null
            var beforeMessageId: Long? = null
            while (true) {
                val page = if (beforeMessageId == null) {
                    dao.firstPrivateMessagesPage(scopeId, chatId, PRIVATE_VISIBILITY_SCAN_PAGE_SIZE)
                } else {
                    dao.privateMessagesBeforePage(scopeId, chatId, beforeMessageId, PRIVATE_VISIBILITY_SCAN_PAGE_SIZE)
                }
                if (page.isEmpty()) break
                page.forEach { row ->
                    val message = parsePrivateMessage(row.payload)
                        ?.takeIf { it.chatId == chatId && !it.isDeleted } ?: return@forEach
                    if (latestMessage == null || PRIVATE_CHRONOLOGY.compare(message, latestMessage) > 0) {
                        latestMessage = message
                    }
                }
                val lastId = page.last().messageId
                if (lastId <= 0L || lastId == beforeMessageId) break
                beforeMessageId = lastId
            }
            val latestIsAfterSummary = when {
                latestMessage == null || summaryId == null -> false
                summaryMessage != null -> PRIVATE_CHRONOLOGY.compare(latestMessage, summaryMessage) > 0
                summaryAt != null -> latestMessage.sentAt.seconds * 1_000L > summaryAt
                else -> true
            }
            val latest = when {
                latestIsAfterSummary -> latestMessage
                summaryMessage != null -> summaryMessage
                summaryId == null -> latestMessage
                else -> null
            }
            if (latest != null) {
                return CachedChatSearchVisibilityEntity(
                    scopeId, chatId, true, latest.sentAt.seconds, latest.sentAt.nanos, latest.id, true, true,
                )
            }
            if (summaryId != null && summaryId > 0L && summaryAt != null) {
                return CachedChatSearchVisibilityEntity(
                    scopeId, chatId, true, summaryAt / 1_000L, null, summaryId, false, true,
                )
            }
            return existing?.copy(isHidden = true, isPrivateChat = true)
                ?: CachedChatSearchVisibilityEntity(scopeId, chatId, true, null, null, null, false, true)
        }
        val summaryMessage = summaryId?.let { dao.message(scopeId, chatId, it) }
            ?.let { parseMessage(it.payload) }?.takeUnless { it.isPushPreview() }
        val latestRow = dao.lastCachedMessage(scopeId, chatId)
        val latestMessage = latestRow?.let { parseMessage(it.payload) }?.takeUnless { it.isPushPreview() }
        val latestIsAfterSummary = when {
            latestRow == null || latestMessage == null -> false
            summaryMessage != null -> messageChronologicalOrder.compare(latestMessage, summaryMessage) > 0
            summaryAt != null -> latestRow.sentAtMillis > summaryAt
            summaryId == null -> true
            else -> false
        }
        val latest = when {
            latestIsAfterSummary -> latestMessage
            summaryMessage != null -> summaryMessage
            summaryId == null -> latestMessage
            else -> null
        }
        if (latest != null) {
            return CachedChatSearchVisibilityEntity(
                scopeId, chatId, true, latest.sentAt.seconds, latest.sentAt.nanos, latest.id, true, false,
            )
        }
        if (summaryId != null && summaryAt != null) {
            return CachedChatSearchVisibilityEntity(
                scopeId, chatId, true, summaryAt / 1_000L, null, summaryId, false, false,
            )
        }
        return existing?.copy(isHidden = true)
            ?: CachedChatSearchVisibilityEntity(scopeId, chatId, true, null, null, null, false, false)
    }

    private suspend fun isPrivateChatCached(scopeId: String, chatId: String, dao: ChatCacheDao): Boolean {
        val cachedChat = dao.chat(scopeId, chatId)
        if (cachedChat != null) return cachedChat.chatTypeNumber == Shared.ChatType.CHAT_TYPE_PRIVATE.number
        return dao.scopedPrivateMessageCount(scopeId, chatId) > 0
    }

    private fun isPrivateMessageAfterVisibilityBoundary(
        message: Shared.EncryptedMessage,
        visibility: CachedChatSearchVisibilityEntity,
    ): Boolean {
        val seconds = visibility.visibleAfterSeconds ?: return false
        val messageId = visibility.visibleAfterMessageId ?: return false
        if (message.sentAt.seconds != seconds) return message.sentAt.seconds > seconds
        if (!visibility.hasPreciseNanos) return false
        val nanos = visibility.visibleAfterNanos ?: return false
        return message.sentAt.nanos > nanos || (message.sentAt.nanos == nanos && message.id > messageId)
    }

    private suspend fun latestPrivateMessageAfterVisibilityBoundary(
        scopeId: String,
        chatId: String,
        visibility: CachedChatSearchVisibilityEntity,
        dao: ChatCacheDao,
    ): Shared.EncryptedMessage? {
        var earliest: Shared.EncryptedMessage? = null
        var beforeMessageId: Long? = null
        while (true) {
            val page = if (beforeMessageId == null) {
                dao.firstPrivateMessagesPage(scopeId, chatId, PRIVATE_VISIBILITY_SCAN_PAGE_SIZE)
            } else {
                dao.privateMessagesBeforePage(scopeId, chatId, beforeMessageId, PRIVATE_VISIBILITY_SCAN_PAGE_SIZE)
            }
            if (page.isEmpty()) break
            page.forEach { row ->
                val message = parsePrivateMessage(row.payload)
                    ?.takeIf { it.chatId == chatId && !it.isDeleted && isPrivateMessageAfterVisibilityBoundary(it, visibility) }
                    ?: return@forEach
                if (earliest == null || PRIVATE_CHRONOLOGY.compare(message, earliest) < 0) earliest = message
            }
            val lastId = page.last().messageId
            if (lastId <= 0L || lastId == beforeMessageId) break
            beforeMessageId = lastId
        }
        return earliest
    }

    private fun isMessageAfterVisibilityBoundary(
        message: Shared.Message,
        visibility: CachedChatSearchVisibilityEntity,
    ): Boolean {
        val seconds = visibility.visibleAfterSeconds ?: return false
        val messageId = visibility.visibleAfterMessageId ?: return false
        if (message.sentAt.seconds != seconds) return message.sentAt.seconds > seconds
        if (!visibility.hasPreciseNanos) return false
        val nanos = visibility.visibleAfterNanos ?: return false
        return message.sentAt.nanos > nanos || (message.sentAt.nanos == nanos && message.id > messageId)
    }

    private fun isSummaryAfterVisibilityBoundary(
        summary: LastMessageSummary,
        visibility: CachedChatSearchVisibilityEntity,
    ): Boolean {
        if (summary.id <= 0L || summary.id == visibility.visibleAfterMessageId) return false
        val seconds = visibility.visibleAfterSeconds ?: return false
        if (summary.sentAt / 1_000L != seconds) return summary.sentAt / 1_000L > seconds
        if (!visibility.hasPreciseNanos) return false
        val nanos = visibility.visibleAfterNanos ?: return false
        val summaryNanos = (summary.sentAt % 1_000L).toInt() * 1_000_000
        return summaryNanos > nanos
    }

    suspend fun markChatSearchHidden(scope: CacheScope, chatId: String) = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
        notifyMessagesRemoved(scope, chatId, messageIds = null)
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction
            val dao = db.cacheDao()
            val isPrivateChat = isPrivateChatCached(scope.id, chatId, dao)
            dao.upsertSearchVisibility(hiddenSearchVisibility(scope.id, chatId, dao, isPrivateChat))
        }
        invalidateMessageSearch(scope)
    }

    suspend fun latestPrivateMessages(
        scope: CacheScope,
        chatId: String,
        limit: Int
    ): List<Shared.EncryptedMessage> = withContext(Dispatchers.IO) {
        if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext emptyList()
        val db = database()
        db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction emptyList()
            val dao = db.cacheDao()
            val visibility = dao.searchVisibility(scope.id, chatId, isPrivateChat = true)
            if (visibility?.isHidden == true) return@withTransaction emptyList()
            dao.latestPrivateMessages(scope.id, chatId, limit.coerceIn(1, 500))
                .mapNotNull { parsePrivateMessage(it.payload) }
                .filter { it.chatId == chatId && isAfterPrivateVisibilityBoundary(it, visibility) }
                .sortedWith(PRIVATE_CHRONOLOGY)
        }
    }

    suspend fun savePrivateMessages(
        scope: CacheScope,
        chatId: String,
        messages: List<Shared.EncryptedMessage>
    ): List<Shared.EncryptedMessage> = savePrivateMessages(scope, chatId, messages, realtimeWitness = false)

    suspend fun saveRealtimePrivateMessage(
        scope: CacheScope,
        chatId: String,
        message: Shared.EncryptedMessage,
    ): List<Shared.EncryptedMessage> = savePrivateMessages(scope, chatId, listOf(message), realtimeWitness = true)

    private suspend fun savePrivateMessages(
        scope: CacheScope,
        chatId: String,
        messages: List<Shared.EncryptedMessage>,
        realtimeWitness: Boolean,
    ): List<Shared.EncryptedMessage> = withContext(Dispatchers.IO) {
        if (messages.isEmpty() || CacheScope.from(GlobalParam(appContext)) != scope) return@withContext emptyList()
        val db = database()
        val saved = db.withTransaction {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction emptyList()
            val dao = db.cacheDao()
            val incoming = messages.filter { it.chatId == chatId && it.id > 0L }
            if (incoming.isEmpty()) return@withTransaction emptyList()
            val messageIds = incoming.map { it.id }.distinct()
            val tombstones = dao.messageTombstones(scope.id, chatId, true, messageIds).toMutableSet()
            val existing = dao.privateMessagesByIds(scope.id, chatId, messageIds)
                .mapNotNull { row -> parsePrivateMessage(row.payload)?.let { row.messageId to it } }
                .toMap()
                .toMutableMap()
            val editVersions = dao.messageEditVersions(scope.id, chatId, true, messageIds)
                .associateBy { it.messageId }
                .toMutableMap()
            val versionsToPersist = linkedMapOf<Long, CachedMessageEditVersionEntity>()
            val accepted = mutableListOf<Shared.EncryptedMessage>()
            incoming.forEach { message ->
                if (message.id in tombstones) return@forEach
                if (message.isDeleted) {
                    applyPrivateMessageDeletion(scope.id, chatId, message.id, dao)
                    tombstones += message.id
                    existing.remove(message.id)
                    return@forEach
                }
                val value = mergeCachedEncryptedMessageVersionsWithKnownEdit(
                    existing[message.id],
                    message,
                    editVersions[message.id],
                ) ?: return@forEach
                existing[message.id] = value
                accepted += value
                value.toEditVersion(scope.id, chatId, true)?.let { observed ->
                    val newest = newerCachedMessageEditVersion(editVersions[message.id], observed)!!
                    editVersions[message.id] = newest
                    versionsToPersist[message.id] = newest
                }
            }
            if (accepted.isNotEmpty()) {
                dao.upsertPrivateMessages(
                    accepted.map { value ->
                        CachedPrivateMessageEntity(
                            scopeId = scope.id,
                            chatId = chatId,
                            messageId = value.id,
                            sentAtMillis = value.sentAt.seconds * 1_000L + value.sentAt.nanos / 1_000_000L,
                            payload = value.toByteArray(),
                        )
                    }
                )
            }
            if (versionsToPersist.isNotEmpty()) dao.upsertMessageEditVersions(versionsToPersist.values.toList())
            if (realtimeWitness) {
                accepted.forEach { value ->
                    val visibility = dao.searchVisibility(scope.id, chatId, isPrivateChat = true)
                    if (visibility?.isHidden == true && isPrivateMessageAfterVisibilityBoundary(value, visibility)) {
                        dao.upsertSearchVisibility(
                            visibility.copy(
                                isHidden = false,
                                visibleAfterSeconds = value.sentAt.seconds,
                                visibleAfterNanos = value.sentAt.nanos,
                                visibleAfterMessageId = value.id,
                                hasPreciseNanos = true,
                                isPrivateChat = true,
                            )
                        )
                    }
                }
            }
            accepted
        }
        invalidateMessageSearch(scope)
        saved
    }

    suspend fun deletePrivateMessage(scope: CacheScope, chatId: String, messageId: Long) =
        withContext(Dispatchers.IO) {
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
            val db = database()
            db.withTransaction {
                if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction
                val dao = db.cacheDao()
                applyPrivateMessageDeletion(scope.id, chatId, messageId, dao)
            }
            invalidateMessageSearch(scope)
        }

    private suspend fun applyPrivateMessageDeletion(
        scopeId: String,
        chatId: String,
        messageId: Long,
        dao: ChatCacheDao,
    ) {
        dao.insertMessageTombstone(CachedMessageMutationTombstoneEntity(scopeId, chatId, true, messageId))
        dao.deletePrivateMessage(scopeId, chatId, messageId)
        val visibility = dao.searchVisibility(scopeId, chatId, isPrivateChat = true)
        if (visibility != null && !visibility.isHidden && visibility.visibleAfterMessageId == messageId) {
            val next = latestPrivateMessageAfterVisibilityBoundary(scopeId, chatId, visibility, dao)
            dao.upsertSearchVisibility(
                if (next == null) visibility.copy(isHidden = true) else visibility.copy(
                    visibleAfterSeconds = next.sentAt.seconds,
                    visibleAfterNanos = next.sentAt.nanos,
                    visibleAfterMessageId = next.id,
                    hasPreciseNanos = true,
                )
            )
        }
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
            dao.upsertMessages(listOf(entity.withPayload(updated)))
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
            if (CacheScope.from(GlobalParam(appContext)) != scope) return@withContext
            notifyMessagesRemoved(scope, chatId, setOf(messageId))
            val db = database()
            db.withTransaction {
                if (CacheScope.from(GlobalParam(appContext)) != scope) return@withTransaction
                val dao = db.cacheDao()
                dao.insertMessageTombstone(
                    CachedMessageMutationTombstoneEntity(scope.id, chatId, false, messageId)
                )
                dao.deleteMessage(scope.id, chatId, messageId)
                val replies = dao.messagesWithReplyQuote(scope.id, chatId, messageId).mapNotNull { row ->
                    parseMessage(row.payload)?.takeIf { it.hasReplyQuote() && it.replyToMessageId == messageId }
                        ?.let { row.withPayload(it.withDeletedOriginal()) }
                }
                if (replies.isNotEmpty()) dao.upsertMessages(replies)
                val visibility = dao.searchVisibility(scope.id, chatId, isPrivateChat = false)
                if (visibility != null && !visibility.isHidden && visibility.visibleAfterMessageId == messageId) {
                    val seconds = visibility.visibleAfterSeconds
                    if (seconds != null) {
                        val next = dao.firstCachedMessageAfterVisibilityBoundary(
                            scope.id,
                            chatId,
                            seconds,
                            visibility.visibleAfterNanos ?: 0,
                            messageId,
                            visibility.hasPreciseNanos,
                            messageId,
                        )
                        dao.upsertSearchVisibility(
                            if (next == null) visibility.copy(isHidden = true) else visibility.copy(
                                visibleAfterSeconds = next.sentAtSeconds,
                                visibleAfterNanos = next.sentAtNanos,
                                visibleAfterMessageId = next.messageId,
                                hasPreciseNanos = true,
                            )
                        )
                    }
                }
            }
            invalidateMessageSearch(scope)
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
            // Удаление оригинала могло прийти раньше ответа сервера на отправку.
            val message = withoutDeletedQuote(db.cacheDao(), scope.id, current.chatId, sent)
            val completed = outgoingDao.markSentIfLeaseCurrent(
                scopeId = scope.id,
                operationId = operationId,
                sendingState = OutgoingMessageState.SENDING.name,
                sentState = OutgoingMessageState.SENT.name,
                leaseOwner = leaseOwner,
                leaseExpiresAtMillis = leaseExpiresAtMillis,
                serverMessageId = message.id,
                serverMessagePayload = message.toByteArray(),
            )
            if (completed != 1) return@withTransaction false
            db.cacheDao().upsertMessages(listOf(
                message.toCachedMessageEntity(scope.id, current.chatId),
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
        replyQuote: Shared.ReplyQuote?,
    ): Boolean = withContext(Dispatchers.IO) {
        generation > 0L && database().outgoingDao().draftHandoffs(
            scopeId = scope.id,
            chatId = chatId,
            generation = generation,
            text = text,
            replyToMessageId = replyToMessageId,
            replyQuoteText = replyQuote?.text,
            replyQuoteOffset = replyQuote?.offset,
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
        val scope = CacheScope.from(GlobalParam(appContext))
        val db = database()
        db.withTransaction {
            val historyDao = db.chatHistoryDao()
            historyDao.deleteAllSlots()
            historyDao.deleteAllChunks()
            historyDao.deleteAllStates()
            val dao = db.cacheDao()
            if (dao.legacyMessageEditVersionBackfill()?.legacyPayloadBackfillPending == true) {
                preserveEditVersionsBeforeHistoryClear(db, dao)
                dao.markLegacyMessageEditVersionBackfillComplete()
            }
            dao.deleteAllMeta()
            dao.deleteAllChats()
            dao.deleteAllFolders()
            dao.deleteAllDisplays()
            dao.deleteAllUserBadges()
            dao.deleteAllMessages()
            dao.deleteAllPrivateMessages()
            dao.deleteAllSearchProgress()
            // Keep visibility boundaries and delete tombstones across history-cache clears. They
            // are small scoped metadata that prevent a delayed RPC page from restoring hidden or
            // deleted history. A full cache clear/logout removes both with the database file.
        }
        scope?.let(::invalidateMessageSearch)
    }

    private suspend fun preserveEditVersionsBeforeHistoryClear(db: ChatCacheDatabase, dao: ChatCacheDao) {
        data class Key(val scopeId: String, val chatId: String, val isPrivateChat: Boolean, val messageId: Long)

        val versions = dao.allMessageEditVersions().associateBy {
            Key(it.scopeId, it.chatId, it.isPrivateChat, it.messageId)
        }.toMutableMap()
        val updates = linkedMapOf<Key, CachedMessageEditVersionEntity>()

        fun record(version: CachedMessageEditVersionEntity?) {
            if (version == null) return
            val key = Key(version.scopeId, version.chatId, version.isPrivateChat, version.messageId)
            val newest = newerCachedMessageEditVersion(versions[key], version)!!
            if (versions[key] != newest) {
                versions[key] = newest
                updates[key] = newest
            }
        }

        db.openHelper.writableDatabase.query(
            "SELECT scopeId, chatId, messageId, payload FROM cached_messages"
        ).use { cursor ->
            val scopeIndex = cursor.getColumnIndexOrThrow("scopeId")
            val chatIndex = cursor.getColumnIndexOrThrow("chatId")
            val messageIndex = cursor.getColumnIndexOrThrow("messageId")
            val payloadIndex = cursor.getColumnIndexOrThrow("payload")
            while (cursor.moveToNext()) {
                val scopeId = cursor.getString(scopeIndex)
                val chatId = cursor.getString(chatIndex)
                val messageId = cursor.getLong(messageIndex)
                parseMessage(cursor.getBlob(payloadIndex))?.toEditVersion(scopeId, chatId, false)
                    ?.copy(messageId = messageId)
                    ?.let(::record)
            }
        }
        db.openHelper.writableDatabase.query(
            "SELECT scopeId, chatId, messageId, payload FROM cached_private_messages"
        ).use { cursor ->
            val scopeIndex = cursor.getColumnIndexOrThrow("scopeId")
            val chatIndex = cursor.getColumnIndexOrThrow("chatId")
            val messageIndex = cursor.getColumnIndexOrThrow("messageId")
            val payloadIndex = cursor.getColumnIndexOrThrow("payload")
            while (cursor.moveToNext()) {
                val scopeId = cursor.getString(scopeIndex)
                val chatId = cursor.getString(chatIndex)
                val messageId = cursor.getLong(messageIndex)
                parsePrivateMessage(cursor.getBlob(payloadIndex))?.toEditVersion(scopeId, chatId, true)
                    ?.copy(messageId = messageId)
                    ?.let(::record)
            }
        }
        updates.values.toList().chunked(100).forEach { dao.upsertMessageEditVersions(it) }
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
        val scope = CacheScope.from(GlobalParam(appContext))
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
        scope?.let(::invalidateMessageSearch)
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

    internal suspend fun <T> notificationTransaction(block: suspend NotificationDao.() -> T): T {
        val db = database()
        return db.withTransaction { db.notificationDao().block() }
    }

    internal suspend fun clearNotificationScope(scopeId: String) {
        if (appContext.getDatabasePath(DATABASE_NAME).exists()) {
            notificationTransaction {
                clearIds(scopeId)
                clearCards(scopeId)
            }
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
                MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16,
                MIGRATION_16_17, MIGRATION_17_18,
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

    private suspend fun withoutDeletedQuote(
        dao: ChatCacheDao,
        scopeId: String,
        chatId: String,
        message: Shared.Message,
    ): Shared.Message =
        if (message.hasReplyQuote() && dao.hasMessageTombstone(scopeId, chatId, false, message.replyToMessageId)) {
            message.withDeletedOriginal()
        } else message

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
                dao.upsertMessages(listOf(entity.withPayload(restored)))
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
        notificationReadMessageId = notificationReadMessageId,
        replyQuoteText = replyQuote?.text,
        replyQuoteOffset = replyQuote?.offset,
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
        voiceWaveform = voiceWaveform.takeUnless { it.isEmpty }?.toByteArray(),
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
        replyQuote = replyQuoteOf(replyQuoteText, replyQuoteOffset),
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
                voiceWaveform = attachment.voiceWaveform?.let { ByteString.copyFrom(it) } ?: ByteString.EMPTY,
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
            archived = archived,
            pinned = pinned,
            pinnedAt = pinnedAt,
            markedUnread = markedUnread,
            muted = muted,
            mutedUntil = mutedUntil,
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
            },
            archived = archived,
            pinned = pinned,
            pinnedAt = pinnedAt,
            markedUnread = markedUnread,
            muted = muted,
            mutedUntil = mutedUntil,
        )
    }

    private fun ComposerAttachmentEntity.toComposerAttachment() = ComposerAttachment(
        voiceWaveform = voiceWaveform?.let { ByteString.copyFrom(it) } ?: ByteString.EMPTY,
        attachmentIndex = attachmentIndex,
        path = path,
        kind = kind,
        fileName = fileName,
        mimeType = mimeType,
        generation = generation,
        createdAtMillis = createdAtMillis,
    )

    private fun ComposerAttachment.toEntity(scopeId: String, chatId: String) = ComposerAttachmentEntity(
        voiceWaveform = voiceWaveform.takeUnless { it.isEmpty }?.toByteArray(),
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
        sortOrder = sortOrder,
        folderIconKey = folderIconKey,
    )

    private fun CachedChatFolderEntity.toChatFolder() = ChatFolder(
        folderId = folderId,
        folderName = folderName,
        folderIcon = folderIcon,
        chatIds = chatIds.toStringList(),
        sortOrder = sortOrder,
        folderIconKey = folderIconKey,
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
        private const val PRIVATE_VISIBILITY_SCAN_PAGE_SIZE = 100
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

        /** Архив, закрепление и отметка «непрочитанный» чатов, иконка папки. */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN pinnedAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN markedUnread INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_chat_folders ADD COLUMN folderIconKey TEXT NOT NULL DEFAULT ''")
            }
        }

        /** Цитата фрагмента в черновике ответа и в очереди отправки. */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                for (table in listOf("cached_chat_drafts", "outgoing_messages")) {
                    db.execSQL("ALTER TABLE $table ADD COLUMN replyQuoteText TEXT")
                    db.execSQL("ALTER TABLE $table ADD COLUMN replyQuoteOffset INTEGER")
                }
            }
        }

        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE composer_attachments ADD COLUMN voiceWaveform BLOB")
                db.execSQL("ALTER TABLE outgoing_attachments ADD COLUMN voiceWaveform BLOB")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS notification_cards (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, generation INTEGER NOT NULL, " +
                        "cutoff INTEGER NOT NULL, lastAlert INTEGER NOT NULL, hiddenAt INTEGER NOT NULL, " +
                        "readThrough INTEGER NOT NULL, expiresAt INTEGER NOT NULL, history TEXT NOT NULL, " +
                        "PRIMARY KEY(scopeId, chatId))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS notification_ids (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, messageId INTEGER NOT NULL, " +
                        "sentAt INTEGER NOT NULL, generation INTEGER NOT NULL, expiresAt INTEGER NOT NULL, edit TEXT, " +
                        "PRIMARY KEY(scopeId, chatId, messageId))"
                )
            }
        }

        /** Уведомления чата и срок отключения: значок заглушения и правило возврата из архива. */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN muted INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_chats ADD COLUMN mutedUntil INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Только новые таблицы постоянной истории по чанкам; существующие строки и индексы не меняются.
         * Схема совпадает с сущностями MessageHistoryCacheEntities.kt (проверяется runMigrationsAndValidate).
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_history_chat_states (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, chatType INTEGER NOT NULL, " +
                        "serverScopeId TEXT NOT NULL, lastChunkId INTEGER NOT NULL, lastChunkHash TEXT NOT NULL, " +
                        "observedRevision INTEGER NOT NULL, highWater INTEGER NOT NULL, " +
                        "PRIMARY KEY(scopeId, chatId, chatType))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_history_chunks (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, chatType INTEGER NOT NULL, chunkId INTEGER NOT NULL, " +
                        "firstSequence INTEGER NOT NULL, lastSequence INTEGER NOT NULL, hash TEXT NOT NULL, " +
                        "PRIMARY KEY(scopeId, chatId, chatType, chunkId))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_history_slots (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, chatType INTEGER NOT NULL, chunkId INTEGER NOT NULL, " +
                        "sequence INTEGER NOT NULL, messageId INTEGER NOT NULL, deleted INTEGER NOT NULL, " +
                        "payloadKind INTEGER NOT NULL, payload BLOB NOT NULL, " +
                        "PRIMARY KEY(scopeId, chatId, chatType, chunkId, sequence))"
                )
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN searchText TEXT")
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN senderId INTEGER")
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN senderUuid TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN sentAtSeconds INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN sentAtNanos INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN contentTypeNumber INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN attachmentTypeMask INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN isPushPreview INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE cached_messages ADD COLUMN hasContent INTEGER NOT NULL DEFAULT 1")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_cached_messages_scopeId_sentAtSeconds_sentAtNanos_messageId " +
                        "ON cached_messages(scopeId, sentAtSeconds, sentAtNanos, messageId)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_message_search_progress (" +
                        "scopeId TEXT NOT NULL PRIMARY KEY, chatId TEXT NOT NULL, messageId INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_chat_search_visibility (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, isHidden INTEGER NOT NULL, " +
                        "visibleAfterSeconds INTEGER, visibleAfterNanos INTEGER, visibleAfterMessageId INTEGER, " +
                        "hasPreciseNanos INTEGER NOT NULL, isPrivateChat INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(scopeId, chatId, isPrivateChat))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_message_mutation_tombstones (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, isPrivateChat INTEGER NOT NULL, " +
                        "messageId INTEGER NOT NULL, PRIMARY KEY(scopeId, chatId, isPrivateChat, messageId))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_message_edit_versions (" +
                        "scopeId TEXT NOT NULL, chatId TEXT NOT NULL, isPrivateChat INTEGER NOT NULL, " +
                        "messageId INTEGER NOT NULL, editedAtSeconds INTEGER, editedAtNanos INTEGER, " +
                        "PRIMARY KEY(scopeId, chatId, isPrivateChat, messageId))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS cached_message_edit_version_backfill (" +
                        "id INTEGER NOT NULL PRIMARY KEY, legacyPayloadBackfillPending INTEGER NOT NULL)"
                )
                db.execSQL(
                    "INSERT OR IGNORE INTO cached_message_edit_version_backfill (id, legacyPayloadBackfillPending) " +
                        "VALUES (1, 1)"
                )
            }
        }
    }
}
