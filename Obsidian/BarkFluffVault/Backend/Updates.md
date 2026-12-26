# BarkFluff.Updates

Updates преобразует RabbitMQ domain events в gRPC-потоки для пользователей и устройств. Состояние сообщений он не хранит и не ведёт журнал повторного воспроизведения; после reconnect клиент догружает состояние через сервисы-владельцы. Пути к коду ниже указаны относительно `Backend/BarkFluff.Updates/`; `Shared/` и `Tests/` — от корня репозитория.

Для persistent chunk cache источником snapshot/continuation служит Messages `SyncMessageHistory` с follow revision invalidations; он закрывает sync/subscribe gap без replay Updates. Chunk-клиенты используют Updates для уведомлений/read state и refresh hints, а контент принимают с revision reconciliation. После cache reload/reconnect исторические прочтения видимого окна восстанавливаются одним Messages GetMessageReadStates batch до 100 ID; новые Updates read receipts объединяются с ответом без регрессии. Read state не входит в chunk hash/revision. См. [[Messages-ChunkHistory-ClientGuide]].

## Потоки событий

`Shared/BarkFluff.Proto/updates_api.proto` объявляет 19 подписок:

- Обычные чаты: новое сообщение, read, edit/delete, pin/unpin, unpin-all и hide. `ChatHiddenConsumer` передаёт опциональный `HiddenAt` через `ChatHiddenNotification` в `ChatHiddenEvent.hidden_at` на все устройства перечисленных пользователей. Для старых событий поле остаётся пустым.
- Состояние чата в списке: `SubscribeChatListStateChanged` рассылает архив, закрепление, pinned_at и отметку «непрочитанный» одного чата всем устройствам пользователя, включая инициатора. Событие несёт полное состояние; клиентский контракт — [[Backend/Messages-ChatListState-ClientGuide]].
- Папки чатов: пустой сигнал `ChatFoldersChangedEvent` по событию Users `ChatFoldersChanged`; клиент перечитывает папки через Users.
- Личные чаты: encrypted message/edit/delete/read и invite/resolution.
- Секретные чаты: invite/resolution, доставка encrypted envelope и закрытие группы инвайта на другом устройстве получателя (`resolved_elsewhere` приходит в `SubscribeSecretChatResolutions`).

Обычные и private-потоки имеют user scope; secret-потоки — device scope. Закрытие группы инвайта (`SecretChatInviteResolvedElsewhereEvent`) маршрутизируется на `TargetDeviceId` через отдельную fan-out очередь `secret-chat-invite-resolved-elsewhere-updates-{InstanceId}`, а не на устройство-инициатор. XAuth определяет пользователя/устройство. Поля событий и фильтры задаются proto и соответствующими `Features/Subscribe*/Handlers/`.

## Доставка

Каждый инстанс Updates создаёт отдельные RabbitMQ очереди с `InstanceId.Current`, `AutoDelete=true`, `Durable=false`. Каждый активный инстанс получает копию события и рассылает её своим локальным stream managers. Сообщения не сохраняются, пока инстанс выключен. `Consumers/` связывает broker events с handlers; `Host/UpdatesApiService.cs` регистрирует и снимает подписки.

Все user- и device-scope подписки хранят `StreamSubscription<TEvent>` из `Features/Shared/`: один writer сериализует события, начальный пустой `NewMessages` event и heartbeat. Каждая попытка записи, включая ожидание writer, ограничена 30 секундами. Отмена RPC, таймаут или ошибка закрывают только эту подписку; RPC дожидается завершения текущей записи и отменённых ожидающих записей перед выходом. `StreamBroadcast` рассылает события параллельно между разными подписками, обрабатывая сбой каждой отдельно.

Push notifications используют отдельный от stream delivery pipeline в `Features/PushNotifications/`; прочтение сообщения может отменить отложенный legacy push. `PushNotificationSchedulerHandler` передаёт ревизию, время отправки и правки, число вложений и метаданные первого фото либо первого вложения. При `NewMessageEvent.PushDeliveryVersion>0` handler подавляет legacy отправку и считает `reliable_chat_push_legacy_push_suppressed`; durable маршрут выполняет CloudMessaging. Включение gate описано в [ReliableChatPushRollout](../../../Docs/ReliableChatPushRollout.md).

Основные файлы: `Program.cs`, `Host/UpdatesApiService.cs`, `DependencyInjection.cs`, `Consumers/`, `Features/Subscribe*/`, `Features/PushNotifications/`.

Связанные заметки: [[Backend/Messages]], [[Backend/Onliner]], [[Backend/CloudMessaging]]. Метрики: [[Backend/Updates-Metrics]].
