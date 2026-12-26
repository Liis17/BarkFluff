package com.barkfluff.client.cache

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import barkfluff.shared.Shared
import com.google.protobuf.ByteString
import kotlinx.coroutines.flow.Flow

/** Persistent lifecycle of one logical regular-chat send operation. */
enum class OutgoingMessageState {
    STAGING,
    QUEUED,
    PREPARING,
    UPLOADING,
    SENDING,
    FAILED,
    SENT,
    CANCEL_REQUESTED
}

enum class OutgoingAttachmentKind {
    RAW_IMAGE,
    EDITED_IMAGE,
    VIDEO,
    DOCUMENT,
    STICKER,
    VOICE
}

enum class OutgoingFailureCategory {
    NETWORK,
    SERVER,
    AUTH_REQUIRED,
    ACCESS,
    VALIDATION,
    SOURCE_UNAVAILABLE,
    UNKNOWN
}

@Entity(
    tableName = "outgoing_messages",
    primaryKeys = ["scopeId", "operationId"],
    indices = [
        Index(value = ["scopeId", "chatId", "createdAtMillis"]),
        Index(value = ["scopeId", "state", "nextAttemptAtMillis"])
    ]
)
data class OutgoingMessageEntity(
    val scopeId: String,
    val operationId: String,
    val batchId: String?,
    val chatId: String,
    val chatTitle: String,
    val text: String,
    val replyToMessageId: Long,
    val draftGeneration: Long?,
    val sendAsFile: Boolean,
    /** Already-uploaded file ids, e.g. a sticker chosen from a server pack. */
    val existingFileIds: String,
    val createdAtMillis: Long,
    val state: String,
    val progress: Int,
    val attemptCount: Int,
    val nextAttemptAtMillis: Long,
    val lastFailureCategory: String?,
    val lastFailureDetail: String?,
    val leaseOwner: String?,
    val leaseExpiresAtMillis: Long,
    val serverMessageId: Long,
    val serverMessagePayload: ByteArray?,
    val notificationReadMessageId: Long? = null,
    val replyQuoteText: String? = null,
    val replyQuoteOffset: Int? = null,
)

@Entity(
    tableName = "outgoing_attachments",
    primaryKeys = ["scopeId", "operationId", "attachmentIndex"],
    indices = [Index(value = ["scopeId", "operationId"])]
)
data class OutgoingAttachmentEntity(
    val scopeId: String,
    val operationId: String,
    val attachmentIndex: Int,
    val kind: String,
    val uploadFileTypeNumber: Int,
    val sourcePath: String,
    val preparedPath: String?,
    val previewPath: String?,
    val fileName: String?,
    val mimeType: String?,
    val uploadOperationId: String,
    val reservedFileId: String?,
    val finalFileId: String?,
    val trimStartMs: Long,
    val trimEndMs: Long,
    val compressTo480p: Boolean,
    val voiceWaveform: ByteArray? = null,
)

data class OutgoingAttachmentRecord(
    val attachmentIndex: Int,
    val kind: OutgoingAttachmentKind,
    val uploadFileTypeNumber: Int,
    val sourcePath: String,
    val preparedPath: String?,
    val previewPath: String?,
    val fileName: String?,
    val mimeType: String?,
    val uploadOperationId: String,
    val reservedFileId: String?,
    val finalFileId: String?,
    val trimStartMs: Long,
    val trimEndMs: Long,
    val compressTo480p: Boolean,
    val voiceWaveform: ByteString = ByteString.EMPTY,
)

data class OutgoingMessageRecord(
    val operationId: String,
    val batchId: String?,
    val chatId: String,
    val chatTitle: String,
    val text: String,
    val replyToMessageId: Long,
    val draftGeneration: Long?,
    val sendAsFile: Boolean,
    val existingFileIds: List<String>,
    val createdAtMillis: Long,
    val state: OutgoingMessageState,
    val progress: Int,
    val attemptCount: Int,
    val nextAttemptAtMillis: Long,
    val failureCategory: OutgoingFailureCategory?,
    val failureDetail: String?,
    val leaseOwner: String?,
    val leaseExpiresAtMillis: Long,
    val serverMessageId: Long,
    val serverMessagePayload: ByteArray?,
    val attachments: List<OutgoingAttachmentRecord>,
    val notificationReadMessageId: Long? = null,
    val replyQuote: Shared.ReplyQuote? = null,
)

/** Compact row for the scope-wide outgoing screen; it intentionally excludes local file paths. */
data class OutgoingMessageListRecord(
    val operationId: String,
    val chatId: String,
    val chatTitle: String,
    val text: String,
    val createdAtMillis: Long,
    val state: String,
    val progress: Int,
    val failureCategory: String?,
    val attachmentCount: Int,
    val firstAttachmentKind: String?,
    val existingFileIds: String,
)

@Dao
interface OutgoingMessageDao {
    @Query("SELECT COUNT(*) FROM outgoing_messages WHERE scopeId = :scopeId AND state NOT IN ('SENT','CANCEL_REQUESTED')")
    suspend fun pendingOutgoingCount(scopeId: String): Int

    @Query("DELETE FROM outgoing_attachments WHERE scopeId = :scopeId AND operationId NOT IN (SELECT operationId FROM outgoing_messages WHERE scopeId = :scopeId AND state = :sentState)")
    suspend fun deleteNonSentAttachments(scopeId: String, sentState: String)

    @Query("DELETE FROM outgoing_messages WHERE scopeId = :scopeId AND state != :sentState")
    suspend fun deleteNonSentMessages(scopeId: String, sentState: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(message: OutgoingMessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAttachments(attachments: List<OutgoingAttachmentEntity>)

    @Query("SELECT * FROM outgoing_messages WHERE scopeId = :scopeId AND operationId = :operationId")
    suspend fun message(scopeId: String, operationId: String): OutgoingMessageEntity?

    @Query("SELECT * FROM outgoing_attachments WHERE scopeId = :scopeId AND operationId = :operationId ORDER BY attachmentIndex")
    suspend fun attachments(scopeId: String, operationId: String): List<OutgoingAttachmentEntity>

    @Query("SELECT * FROM outgoing_messages WHERE scopeId = :scopeId AND chatId = :chatId ORDER BY createdAtMillis, operationId")
    fun observeMessages(scopeId: String, chatId: String): Flow<List<OutgoingMessageEntity>>

    @Query("""
        SELECT message.operationId AS operationId,
               message.chatId AS chatId,
               message.chatTitle AS chatTitle,
               message.text AS text,
               message.createdAtMillis AS createdAtMillis,
               message.state AS state,
               message.progress AS progress,
               message.lastFailureCategory AS failureCategory,
               (SELECT COUNT(*) FROM outgoing_attachments AS attachment
                WHERE attachment.scopeId = message.scopeId
                  AND attachment.operationId = message.operationId) AS attachmentCount,
               (SELECT attachment.kind FROM outgoing_attachments AS attachment
                WHERE attachment.scopeId = message.scopeId
                  AND attachment.operationId = message.operationId
                ORDER BY attachment.attachmentIndex LIMIT 1) AS firstAttachmentKind,
               message.existingFileIds AS existingFileIds
        FROM outgoing_messages AS message
        WHERE message.scopeId = :scopeId AND message.state IN (:visibleStates)
        ORDER BY message.createdAtMillis DESC, message.operationId DESC
    """)
    fun observeVisibleMessages(
        scopeId: String,
        visibleStates: List<String>,
    ): Flow<List<OutgoingMessageListRecord>>

    @Query("""
        UPDATE outgoing_messages
        SET state = :queuedState, progress = 0, nextAttemptAtMillis = 0,
            lastFailureCategory = NULL, lastFailureDetail = NULL,
            leaseOwner = NULL, leaseExpiresAtMillis = 0
        WHERE scopeId = :scopeId AND operationId = :operationId AND state = :failedState
    """)
    suspend fun requeueFailedMessage(
        scopeId: String,
        operationId: String,
        failedState: String,
        queuedState: String,
    ): Int

    @Query("""
        DELETE FROM outgoing_messages
        WHERE scopeId = :scopeId AND operationId = :operationId
          AND (:expectedState IS NULL OR state = :expectedState)
          AND state IN (:cancelableStates)
    """)
    suspend fun deleteCancelableMessage(
        scopeId: String,
        operationId: String,
        expectedState: String?,
        cancelableStates: List<String>,
    ): Int

    @Query("""
        UPDATE outgoing_messages
        SET state = :sentState, serverMessageId = :serverMessageId,
            serverMessagePayload = :serverMessagePayload, leaseOwner = NULL,
            leaseExpiresAtMillis = 0, lastFailureCategory = NULL, lastFailureDetail = NULL
        WHERE scopeId = :scopeId AND operationId = :operationId
          AND state = :sendingState AND leaseOwner = :leaseOwner
          AND leaseExpiresAtMillis = :leaseExpiresAtMillis
    """)
    suspend fun markSentIfLeaseCurrent(
        scopeId: String,
        operationId: String,
        sendingState: String,
        sentState: String,
        leaseOwner: String,
        leaseExpiresAtMillis: Long,
        serverMessageId: Long,
        serverMessagePayload: ByteArray,
    ): Int

    @Query("""
        SELECT * FROM outgoing_messages AS candidate
        WHERE candidate.scopeId = :scopeId
          AND candidate.state = :queuedState
          AND candidate.nextAttemptAtMillis <= :nowMillis
          AND NOT EXISTS (
              SELECT 1 FROM outgoing_messages AS earlier
              WHERE earlier.scopeId = candidate.scopeId
                AND earlier.chatId = candidate.chatId
                AND (earlier.createdAtMillis < candidate.createdAtMillis
                    OR (earlier.createdAtMillis = candidate.createdAtMillis AND earlier.operationId < candidate.operationId))
                AND earlier.state NOT IN (:sentState, :cancelledState)
          )
        ORDER BY candidate.createdAtMillis, candidate.operationId
        LIMIT :limit
    """)
    suspend fun readyHeads(
        scopeId: String,
        queuedState: String,
        sentState: String,
        cancelledState: String,
        nowMillis: Long,
        limit: Int
    ): List<OutgoingMessageEntity>

    @Query("""
        UPDATE outgoing_messages
        SET state = :queuedState, leaseOwner = NULL, leaseExpiresAtMillis = 0
        WHERE scopeId = :scopeId
          AND state IN (:preparingState, :uploadingState, :sendingState)
          AND leaseExpiresAtMillis > 0
          AND leaseExpiresAtMillis < :nowMillis
    """)
    suspend fun recoverExpiredLeases(
        scopeId: String,
        queuedState: String,
        preparingState: String,
        uploadingState: String,
        sendingState: String,
        nowMillis: Long
    ): Int

    @Query("DELETE FROM outgoing_attachments WHERE scopeId = :scopeId AND operationId = :operationId")
    suspend fun deleteAttachments(scopeId: String, operationId: String)

    @Query("DELETE FROM outgoing_messages WHERE scopeId = :scopeId AND operationId = :operationId")
    suspend fun deleteMessage(scopeId: String, operationId: String)

    @Query("""
        SELECT MIN(
            CASE WHEN state = :queuedState THEN nextAttemptAtMillis ELSE leaseExpiresAtMillis END
        )
        FROM outgoing_messages
        WHERE scopeId = :scopeId
          AND (
              state = :queuedState OR
              (state IN (:preparingState, :uploadingState, :sendingState) AND leaseExpiresAtMillis > 0)
          )
    """)
    suspend fun nextWakeAt(
        scopeId: String,
        queuedState: String,
        preparingState: String,
        uploadingState: String,
        sendingState: String
    ): Long?

    @Query("""
        UPDATE outgoing_messages
        SET nextAttemptAtMillis = 0
        WHERE scopeId = :scopeId AND state = :queuedState AND nextAttemptAtMillis > :nowMillis
    """)
    suspend fun clearBackoff(scopeId: String, queuedState: String, nowMillis: Long): Int

    @Query("SELECT * FROM outgoing_messages WHERE scopeId = :scopeId AND state = :sentState AND createdAtMillis < :beforeMillis")
    suspend fun oldSent(scopeId: String, sentState: String, beforeMillis: Long): List<OutgoingMessageEntity>

    @Query("SELECT operationId FROM outgoing_messages WHERE scopeId = :scopeId")
    suspend fun operationIds(scopeId: String): List<String>

    @Query("""
        SELECT COUNT(*) FROM outgoing_messages
        WHERE scopeId = :scopeId
          AND chatId = :chatId
          AND draftGeneration = :generation
          AND state NOT IN (:sentState, :cancelledState)
    """)
    suspend fun activeHandoffs(
        scopeId: String,
        chatId: String,
        generation: Long,
        sentState: String,
        cancelledState: String,
    ): Int

    /**
     * Unlike [activeHandoffs] this also counts SENT rows (kept for a day), so it needs the text and
     * reply (with its quote) to pin the exact draft: journal generations restart from 1 once an entry is removed.
     */
    @Query("""
        SELECT COUNT(*) FROM outgoing_messages
        WHERE scopeId = :scopeId
          AND chatId = :chatId
          AND draftGeneration = :generation
          AND text = :text
          AND replyToMessageId = :replyToMessageId
          AND replyQuoteText IS :replyQuoteText
          AND replyQuoteOffset IS :replyQuoteOffset
          AND state != :cancelledState
    """)
    suspend fun draftHandoffs(
        scopeId: String,
        chatId: String,
        generation: Long,
        text: String,
        replyToMessageId: Long,
        replyQuoteText: String?,
        replyQuoteOffset: Int?,
        cancelledState: String,
    ): Int

    @Query("DELETE FROM outgoing_messages WHERE scopeId = :scopeId AND state = :stagingState")
    suspend fun deleteStaging(scopeId: String, stagingState: String): Int

    @Query("DELETE FROM outgoing_attachments WHERE scopeId = :scopeId AND operationId NOT IN (SELECT operationId FROM outgoing_messages WHERE scopeId = :scopeId)")
    suspend fun deleteDetachedAttachments(scopeId: String): Int

    @Query("DELETE FROM outgoing_attachments WHERE scopeId = :scopeId")
    suspend fun deleteAllAttachments(scopeId: String)

    @Query("DELETE FROM outgoing_messages WHERE scopeId = :scopeId")
    suspend fun deleteAllMessages(scopeId: String)
}
