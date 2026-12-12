package com.barkfluff.client.cache

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert

/**
 * Курсор истории чата в SQLCipher (Room v13). Ключ: аккаунт ([scopeId] = CacheScope), чат и тип чата.
 * [serverScopeId] — UUID пространства истории на ноде; при смене он не объединяется со старыми данными.
 */
@Entity(tableName = "cached_history_chat_states", primaryKeys = ["scopeId", "chatId", "chatType"])
data class CachedHistoryChatStateEntity(
    val scopeId: String,
    val chatId: String,
    val chatType: Int,
    val serverScopeId: String,
    val lastChunkId: Long,
    val lastChunkHash: String,
    val observedRevision: Long,
    val highWater: Long,
)

/** Заголовок чанка (chunkId = 0 — хвост). Слоты хранятся отдельно и идут по sequence. */
@Entity(tableName = "cached_history_chunks", primaryKeys = ["scopeId", "chatId", "chatType", "chunkId"])
data class CachedHistoryChunkEntity(
    val scopeId: String,
    val chatId: String,
    val chatType: Int,
    val chunkId: Long,
    val firstSequence: Long,
    val lastSequence: Long,
    val hash: String,
)

/**
 * Один слот истории. [payload] — сериализованный серверный proto: `Shared.Message` для обычного чата или
 * `Shared.EncryptedMessage` (только шифротекст и метаданные) для приватного. Tombstone хранится без содержимого.
 */
@Entity(
    tableName = "cached_history_slots",
    primaryKeys = ["scopeId", "chatId", "chatType", "chunkId", "sequence"],
)
data class CachedHistorySlotEntity(
    val scopeId: String,
    val chatId: String,
    val chatType: Int,
    val chunkId: Long,
    val sequence: Long,
    val messageId: Long,
    val deleted: Boolean,
    val payloadKind: Int,
    val payload: ByteArray,
)

@Dao
interface ChatHistoryDao {
    @Query("SELECT * FROM cached_history_chat_states WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType")
    suspend fun state(scopeId: String, chatId: String, chatType: Int): CachedHistoryChatStateEntity?

    @Upsert
    suspend fun upsertState(state: CachedHistoryChatStateEntity)

    @Query("SELECT hash FROM cached_history_chunks WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType AND chunkId = :chunkId")
    suspend fun chunkHash(scopeId: String, chatId: String, chatType: Int, chunkId: Long): String?

    @Query(
        "SELECT * FROM cached_history_chunks WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType " +
            "AND chunkId IN (:chunkIds)",
    )
    suspend fun chunks(scopeId: String, chatId: String, chatType: Int, chunkIds: List<Long>): List<CachedHistoryChunkEntity>

    @Query(
        "SELECT * FROM cached_history_slots WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType " +
            "AND chunkId IN (:chunkIds) ORDER BY chunkId, sequence",
    )
    suspend fun slots(scopeId: String, chatId: String, chatType: Int, chunkIds: List<Long>): List<CachedHistorySlotEntity>

    /** Слот сообщения заданного вида (обычное или приватное) по ID. Индекса по messageId нет: поиск идёт внутри префикса одного чата. */
    @Query(
        "SELECT * FROM cached_history_slots WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType " +
            "AND messageId = :messageId AND payloadKind = :payloadKind LIMIT 1",
    )
    suspend fun slotByMessageId(
        scopeId: String,
        chatId: String,
        chatType: Int,
        messageId: Long,
        payloadKind: Int,
    ): CachedHistorySlotEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunks(rows: List<CachedHistoryChunkEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSlots(rows: List<CachedHistorySlotEntity>)

    @Query("DELETE FROM cached_history_chunks WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType AND chunkId = :chunkId")
    suspend fun deleteChunk(scopeId: String, chatId: String, chatType: Int, chunkId: Long)

    @Query("DELETE FROM cached_history_slots WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType AND chunkId = :chunkId")
    suspend fun deleteChunkSlots(scopeId: String, chatId: String, chatType: Int, chunkId: Long)

    @Query("DELETE FROM cached_history_chat_states WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType")
    suspend fun deleteState(scopeId: String, chatId: String, chatType: Int)

    @Query("DELETE FROM cached_history_slots WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType")
    suspend fun deleteChatSlots(scopeId: String, chatId: String, chatType: Int)

    @Query("DELETE FROM cached_history_chunks WHERE scopeId = :scopeId AND chatId = :chatId AND chatType = :chatType")
    suspend fun deleteChatChunks(scopeId: String, chatId: String, chatType: Int)

    @Query("DELETE FROM cached_history_slots WHERE scopeId = :scopeId")
    suspend fun deleteScopeSlots(scopeId: String)

    @Query("DELETE FROM cached_history_chunks WHERE scopeId = :scopeId")
    suspend fun deleteScopeChunks(scopeId: String)

    @Query("DELETE FROM cached_history_chat_states WHERE scopeId = :scopeId")
    suspend fun deleteScopeStates(scopeId: String)

    /** Полная очистка истории (категория «история чатов»): как и у обычных сообщений, по всем аккаунтам базы. */
    @Query("DELETE FROM cached_history_slots")
    suspend fun deleteAllSlots()

    @Query("DELETE FROM cached_history_chunks")
    suspend fun deleteAllChunks()

    @Query("DELETE FROM cached_history_chat_states")
    suspend fun deleteAllStates()
}
