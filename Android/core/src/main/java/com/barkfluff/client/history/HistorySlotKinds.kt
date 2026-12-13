package com.barkfluff.client.history

import barkfluff.shared.Shared

/**
 * Вид слотов истории: обычное или приватное сообщение. Окно, timeline и lookup работают с любым видом
 * одинаково; различаются только поля чанка, номер и ID слота и поиск сохранённого слота по ID.
 */
interface HistorySlotKind<T : Any> {
    fun slots(chunk: HistoryChunk): List<T>
    fun sequence(slot: T): Long
    fun messageId(slot: T): Long
    suspend fun findCached(store: MessageHistoryStore, chat: HistoryChatKey, messageId: Long): T?
}

/** Обычный чат: слоты в [HistoryChunk.messages]. */
object RegularHistorySlots : HistorySlotKind<Shared.Message> {
    override fun slots(chunk: HistoryChunk): List<Shared.Message> = chunk.messages
    override fun sequence(slot: Shared.Message): Long = slot.serverSequence
    override fun messageId(slot: Shared.Message): Long = slot.id
    override suspend fun findCached(store: MessageHistoryStore, chat: HistoryChatKey, messageId: Long): Shared.Message? =
        store.findMessage(chat, messageId)
}

/** Приватный чат: слоты в [HistoryChunk.privateMessages], в кеше только серверный шифротекст. */
object PrivateHistorySlots : HistorySlotKind<Shared.EncryptedMessage> {
    override fun slots(chunk: HistoryChunk): List<Shared.EncryptedMessage> = chunk.privateMessages
    override fun sequence(slot: Shared.EncryptedMessage): Long = slot.serverSequence
    override fun messageId(slot: Shared.EncryptedMessage): Long = slot.id
    override suspend fun findCached(
        store: MessageHistoryStore,
        chat: HistoryChatKey,
        messageId: Long,
    ): Shared.EncryptedMessage? = store.findPrivateMessage(chat, messageId)
}
