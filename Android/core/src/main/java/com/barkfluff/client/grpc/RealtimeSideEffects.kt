package com.barkfluff.client.grpc

import barkfluff.updates.UpdatesApiOuterClass
import barkfluff.shared.Shared

/**
 * App-слойные эффекты [RealtimeService]: durable cache mutations, уведомления и виджеты.
 *
 * Модуль :core не зависит от UI/Notification/Widget, поэтому всё, что требует
 * Activity/NotificationManager/AppWidget или загрузку bitmap (Coil), вынесено сюда.
 * Каждый app-модуль предоставляет свою реализацию; V2 на этапе MVP передаёт null.
 */
interface RealtimeSideEffects {

    /** Persist mutation and return the accepted cache version before realtime publishes it to UI. */
    suspend fun cacheRegularMessage(event: UpdatesApiOuterClass.NewMessageEvent): Shared.Message? = event.message
    suspend fun editRegularMessage(event: UpdatesApiOuterClass.MessageEditedEvent): Shared.Message? = event.message
    suspend fun deleteRegularMessage(event: UpdatesApiOuterClass.MessageDeletedEvent) {}
    suspend fun cachePrivateMessage(event: UpdatesApiOuterClass.NewEncryptedMessageEvent): Shared.EncryptedMessage? = event.message
    suspend fun editPrivateMessage(event: UpdatesApiOuterClass.EncryptedMessageEditedEvent): Shared.EncryptedMessage? = event.message
    suspend fun deletePrivateMessage(event: UpdatesApiOuterClass.EncryptedMessageDeletedEvent) {}
    suspend fun markChatHidden(event: UpdatesApiOuterClass.ChatHiddenEvent) {}

    /** Чат изменился (новое/изменённое/удалённое сообщение) — обновить превью виджетов. */
    fun onChatChanged(chatId: String)

    /** Coalesced reconciliation on startup and on each independent stream reconnect. */
    fun reconcileNotifications() {}

    /** One exact regular message read by this user. */
    fun dismissChatNotifications(chatId: String, messageId: Long = 0)

    /**
     * Показать уведомление о новом входящем сообщении.
     * Реализация сама решает, показывать ли (открыт ли чат, включены ли уведомления,
     * не своё ли сообщение), резолвит отправителя и грузит аватар/превью.
     */
    suspend fun showMessageNotification(event: UpdatesApiOuterClass.NewMessageEvent)

    /** Metadata-only markers: the app must not decrypt message contents to display them. */
    suspend fun showPrivateMessageNotification(
        chatId: String, messageId: Long, senderUserId: Long, expectedScopeId: String? = null
    ) {}

    suspend fun showSecretMessageNotification(
        messageId: String, senderUserId: Long, senderDeviceId: String, expectedScopeId: String? = null
    ) {}
}
