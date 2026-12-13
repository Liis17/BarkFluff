package com.barkfluff.client.cache

import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Independent of the send operation: cancelling/pruning a send must not lose its read receipt. */
@Entity(
    tableName = "pending_message_reads",
    primaryKeys = ["scopeId", "messageId"],
    indices = [Index(value = ["scopeId", "nextAttemptAtMillis"])]
)
data class PendingMessageReadEntity(
    val scopeId: String,
    val messageId: Long,
    val chatId: String,
    val attemptCount: Int = 0,
    val nextAttemptAtMillis: Long = 0,
    @ColumnInfo(defaultValue = "0") val localUnreadAdjustment: Int = 0,
    @ColumnInfo(defaultValue = "0") val localReadFlagAdded: Boolean = false,
    @ColumnInfo(defaultValue = "0") val serverAcknowledgedAtMillis: Long = 0L,
)

@Dao
interface PendingMessageReadDao {
    @Query("SELECT * FROM pending_message_reads WHERE scopeId = :scopeId AND messageId = :messageId")
    suspend fun get(scopeId: String, messageId: Long): PendingMessageReadEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(read: PendingMessageReadEntity): Long

    @Query("SELECT * FROM pending_message_reads WHERE scopeId = :scopeId AND serverAcknowledgedAtMillis = 0 AND nextAttemptAtMillis <= :nowMillis ORDER BY nextAttemptAtMillis, chatId, messageId LIMIT :limit")
    suspend fun ready(scopeId: String, nowMillis: Long, limit: Int): List<PendingMessageReadEntity>

    @Query("SELECT * FROM pending_message_reads WHERE scopeId = :scopeId AND chatId = :chatId AND messageId IN (:messageIds) AND serverAcknowledgedAtMillis = 0 AND nextAttemptAtMillis <= :nowMillis ORDER BY messageId")
    suspend fun readyForBatch(scopeId: String, chatId: String, messageIds: List<Long>, nowMillis: Long): List<PendingMessageReadEntity>

    @Query("SELECT * FROM pending_message_reads WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun forChat(scopeId: String, chatId: String): List<PendingMessageReadEntity>

    @Query("SELECT * FROM pending_message_reads WHERE scopeId = :scopeId ORDER BY chatId, messageId")
    suspend fun all(scopeId: String): List<PendingMessageReadEntity>

    @Query("UPDATE pending_message_reads SET localUnreadAdjustment = :count, localReadFlagAdded = :readFlagAdded WHERE scopeId = :scopeId AND messageId = :messageId")
    suspend fun setLocalOverlay(
        scopeId: String,
        messageId: Long,
        count: Int,
        readFlagAdded: Boolean,
    )

    @Query("UPDATE pending_message_reads SET localUnreadAdjustment = :count WHERE scopeId = :scopeId AND messageId = :messageId")
    suspend fun setLocalUnreadAdjustment(scopeId: String, messageId: Long, count: Int)

    @Query("SELECT MIN(nextAttemptAtMillis) FROM pending_message_reads WHERE scopeId = :scopeId AND serverAcknowledgedAtMillis = 0")
    suspend fun nextWakeAt(scopeId: String): Long?

    @Query("UPDATE pending_message_reads SET serverAcknowledgedAtMillis = CASE WHEN serverAcknowledgedAtMillis = 0 THEN :acknowledgedAtMillis ELSE serverAcknowledgedAtMillis END WHERE scopeId = :scopeId AND messageId = :messageId")
    suspend fun acknowledge(scopeId: String, messageId: Long, acknowledgedAtMillis: Long)

    @Query("UPDATE pending_message_reads SET attemptCount = :attemptCount, nextAttemptAtMillis = :nextAttemptAtMillis WHERE scopeId = :scopeId AND messageId = :messageId AND serverAcknowledgedAtMillis = 0")
    suspend fun retry(scopeId: String, messageId: Long, attemptCount: Int, nextAttemptAtMillis: Long)

    @Query("DELETE FROM pending_message_reads WHERE scopeId = :scopeId AND messageId = :messageId")
    suspend fun delete(scopeId: String, messageId: Long): Int

    @Query("DELETE FROM pending_message_reads WHERE scopeId = :scopeId AND chatId = :chatId")
    suspend fun clearChat(scopeId: String, chatId: String)

    @Query("DELETE FROM pending_message_reads WHERE scopeId = :scopeId")
    suspend fun clear(scopeId: String)
}
