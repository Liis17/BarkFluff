# BarkFluff.Shared.Queue

Контракты событий RabbitMQ для MassTransit: `Shared/BarkFluff.Shared.Queue/`. Библиотека хранит POCO-типы; публикацию и обработку реализуют backend-сервисы. Поля добавляйте совместимо с уже опубликованными сообщениями.

## Messages

Обычные события содержат chat/user IDs и сериализованный `barkfluff.shared.Message` там, где нужен полный снимок. `NewMessageEvent`, `MessageEditedEvent` и `MessageDeletedEvent` несут стабильный `EventId` для корреляции at-least-once доставки. `MessageReadEvent.NewReadBy` — полный снимок прочитавших, `NewReaders` — новые читатели. У правки `HistoryRevision` находится в сериализованном сообщении, у удаления в `MessageDeletedEvent.HistoryRevision`. У старых событий отсутствующие ID и ревизия имеют нулевые значения. `ChatHiddenEvent.HiddenAt` задаёт необязательную границу скрытия, `ChatHiddenEvent.ContentWiped` сообщает клиентам, нужно ли очистить локальную историю; `ChatMemberKickedEvent` адресует исключённого участника.

`ChatListStateChangedEvent` (UserId, ChatId и сохранённое состояние: архив, закрепление с `PinnedAt`, отметка «непрочитанный») публикует Messages после изменения состояния списка. Событие несёт состояние, а не дельту, поэтому повторная доставка безопасна. Updates рассылает его на все устройства пользователя.

Push-контракты:
- `PushNotificationEvent` несёт превью и данные чата. В legacy-ветке обычных сообщений добавлены `HistoryRevision`, `SentAt`, `EditedAt`, а для выбранного вложения `FileId`, `PreviewFileId`, `OriginServer` и `AttachmentSize` в байтах. Политику обработки содержимого задаёт [[Backend/CloudMessaging]].
- В `DismissPushEvent` положительный `MessageId` задаёт прочитанную границу, а 0 сохраняет legacy-отзыв push для всего чата.
- Пустой `AdminBroadcastNotificationEvent.TargetDeviceIds` означает рассылку на все устройства с FCM-токеном; непустой список ограничивает аудиторию.
- `IncomingCallPushEvent` и `CallDismissPushEvent` запускают звонковый push и его отмену.

Private-chat события (`NewEncryptedMessageEvent`, edit/delete, invite/resolution, `PrivateMessagesReadEvent`) доставляются пользователям; message bytes — сериализованный `EncryptedMessage`. Secret-chat invite/resolution/message события содержат opaque envelope и адресованы конкретным device IDs. `SecretChatInviteEvent` и `SecretChatInviteResolutionEvent` несут `InviteGroupId` (пусто для одиночного инвайта). `SecretChatInviteResolvedElsewhereEvent` адресован `TargetDeviceId` и сообщает, что группу закрыло устройство `WinnerDeviceId`. Серверный стрим secret-событий device-scoped; envelope не интерпретируется Updates/CloudMessaging, а push не включает ciphertext. См. [[Backend/Updates]] и [[Backend/CloudMessaging]].

## Federation и присутствие

Для `NewMessageEvent`, `MessageEditedEvent`, `MessageDeletedEvent` и `MessageReadEvent` доступны федеративные поля: `IsFederated`, `RemoteParticipants`, `FederatedId`, `LastChangeAt`; набор дополнительных полей зависит от типа события. `NewMessageEvent` также несёт `ReplyToFederatedMessageId`. Поля с default-значениями совместимы со старыми сообщениями.

`FederatedParticipant` — UUID удалённого участника и `ServerName`. `FederatedFileRefInfo` содержит имя, размер, тип, превью и размеры изображения. Для голосового сообщения поле `VoiceWaveform` может содержать 63 байта звуковой волны в формате [[Shared/Proto]]. У старых событий поле отсутствует. Байты файла через это событие не реплицируются. `FederatedChatRejectedEvent` возвращает постоянный отказ создания чата в origin-ноду. `SigningKeyRotatedEvent` сигнализирует всем инстансам перечитать текущий signing key.

`OnlineStatusChangedEvent` расположен в этом проекте, но намеренно сохраняет namespace `BarkFluff.Onliner.Messages`: namespace входит в MassTransit URN, его смена нарушит совместимость сообщений между версиями. В событии: UserId, Status, LastSeen, опциональный UserUuid для remote-пользователя.

## Остальные контракты

- `SessionRevokedEvent`: UserId, DeviceId и срок действия access token; Identity публикует его для очистки XAuth revocation cache на сервисах.
- `UserAccountStatusChanged`: UserId и числовой AccountStatus для синхронизации ограничения владельца ботов. Bots использует отдельную временную очередь на каждый инстанс, перечитывает актуальный status из Users, сохраняет флаг в Bots DB и обновляет локальный registry cache.
- User profile events `UserChangedAvatar/Name/Username/Bio/Password` сообщают изменения подписчикам, в том числе Messages.
- `ChatFoldersChanged` (UserId) — сигнал без снимка об изменении папок чатов; Updates пересылает его в user-scope стрим.
- `Notification` задаёт TransportId, ServiceId, OwnerId, CreatedAt, Type и string Payload; `EmailNotification` добавляет Title/Address. `TransportId.Email=1`; значения `NotificationType` 1–10 сохранены, а account status emails используют 11–14 (`AccountBlocked`, `AccountUnblocked`, `AccountDeletionScheduled`, `AccountDeletionCancelled`).

Контракты событий и фактическую маршрутизацию см. в `Shared/BarkFluff.Shared.Queue/Messages/`, `Notifications/`, `Identity/`, `Users/`, `Federation/`, `Onliner/` и в соответствующих consumers.
