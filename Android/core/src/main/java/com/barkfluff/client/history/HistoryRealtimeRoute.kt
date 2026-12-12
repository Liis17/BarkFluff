package com.barkfluff.client.history

import barkfluff.shared.Shared
import barkfluff.updates.UpdatesApiOuterClass

/**
 * Что нужно пересверить в истории по realtime-событию: чат (с типом) и наблюдаемая ревизия события.
 * [revision] = 0, если событие её не несёт (удаление): тогда пересверка безусловна.
 */
data class HistoryInvalidation(val chat: HistoryChatKey, val revision: Long)

/*
 * Обычные чаты: NewMessage/MessageEdited/MessageDeleted из updates_api.proto относятся только к типу REGULAR.
 * Приватные события приходят отдельными потоками и маршрутизируются в тип PRIVATE. Контент из событий
 * не записывается в кеш: событие лишь запускает пересверку от сохранённого anchor.
 */

fun UpdatesApiOuterClass.NewMessageEvent.historyInvalidation(): HistoryInvalidation =
    HistoryInvalidation(HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_REGULAR), message.historyRevision)

fun UpdatesApiOuterClass.MessageEditedEvent.historyInvalidation(): HistoryInvalidation =
    HistoryInvalidation(HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_REGULAR), message.historyRevision)

fun UpdatesApiOuterClass.MessageDeletedEvent.historyInvalidation(): HistoryInvalidation =
    HistoryInvalidation(HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_REGULAR), revision = 0L)

fun UpdatesApiOuterClass.NewEncryptedMessageEvent.historyInvalidation(): HistoryInvalidation =
    HistoryInvalidation(HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_PRIVATE), message.historyRevision)

fun UpdatesApiOuterClass.EncryptedMessageEditedEvent.historyInvalidation(): HistoryInvalidation =
    HistoryInvalidation(HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_PRIVATE), message.historyRevision)

fun UpdatesApiOuterClass.EncryptedMessageDeletedEvent.historyInvalidation(): HistoryInvalidation =
    HistoryInvalidation(HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_PRIVATE), revision = 0L)

/**
 * Нужен ли повторный sync по событию с ревизией [eventRevision], если кеш наблюдал [observedRevision].
 * Ревизия уже наблюдённая или меньше — изменение отражено в кеше. Без ревизии или без кеша — sync нужен.
 */
internal fun historyEventNeedsSync(observedRevision: Long?, eventRevision: Long): Boolean =
    eventRevision <= 0L || observedRevision == null || eventRevision > observedRevision
