# Barkfluff.CloudMessaging

Worker для RabbitMQ → Firebase Cloud Messaging. Program.cs регистрирует legacy consumers, consumer сохранения reliable chat push и фонового dispatcher-а, а также их очереди. Legacy маршруты: обычные push, dismiss чата/звонка, admin broadcast, incoming call, private-chat invite, encrypted message и secret message. Список: [[Backend/CloudMessaging-ProjectMap]].

Public gRPC API не маппится. ASP.NET listener настраивается через SetRunningAddress. Program.cs регистрирует `AddBarkFluffHealth`, гейт старта и `MapHealthEndpoints`: анонимные `/health/live` и `/health/ready` используются HTTP-проверками [[Backend/AdminPanel]]. Бизнес-события обрабатываются через RabbitMQ; public gRPC API не маппится.

## Актуальность уведомлений

Перед отправкой обычных сообщений в legacy и reliable путях CloudMessaging запрашивает у [[Backend/Users]] устройства с включёнными уведомлениями и фильтром mute чата. `MessagesServerApi.GetNotificationSnapshot` проверяет до 500 пользователей за вызов и возвращает актуальное содержимое и разрешённых получателей. Пустой ответ исключает отправку. Для импортированных сообщений с `sender_id = 0` оба пути пропускают поиск локального автора в Users, сохраняют нулевой ID и подставляют имя `Unknown` без аватара. Reliable dispatcher дополнительно проверяет разрешения на отправку и остаток времени аренды. При временном сбое RPC исходный текст из очереди не используется. Legacy пропускает отправку, а reliable сохраняет возможность повтора после истечения аренды.

Для внутреннего клиента Messages применяется `MessagesService:NotificationToken` с идентификатором CloudMessaging. При отсутствии ключа используется `MessagesService:Token`, который также остаётся у `MessagesApi`. При `UNIMPLEMENTED` либо `PERMISSION_DENIED` без нового ключа обычные уведомления сохраняют прежний путь с содержимым события. Отправка текста правки всегда требует успешного снимка.

Общая очередь `chat-notification-updates-handler` принимает `MessageEditedEvent`, `MessageDeletedEvent` и `ChatHiddenEvent` напрямую. `NotificationUpdateConsumer` отправляет data-only актуализации только Android с непустым идентификатором регистрации. `message_edited` повторно проверяет доступ и mute и получает свежий снимок. `message_deleted` передаёт ID и ревизию без текста, `chat_hidden` передаёт границу `hidden_at` и `content_wiped`. Скрытие без границы пропускается. Удаление и скрытие действуют также в заглушённых чатах. При повторной доставке клиент сверяет ревизию, ID сообщения или время скрытия. Отправка этих событий в FCM работает без хранения результатов по устройствам.

## Payload и границы приватности

Для Android `recipient_user_id` и доступный `registration_id` берутся из записи устройства. Токены с противоречивыми привязками в одной выборке исключаются. Это распространяется и на нейтральные маркеры приватных и секретных сообщений.

`incoming_call`, `dismiss_call` и `private_chat_invite` отправляются Android отдельными data-only сообщениями высокого приоритета. Каждый токен используется один раз для текущего владельца из списка адресатов события. Старым устройствам без регистрации передаётся только `recipient_user_id` из полей адресации. Время начала звонка `started_at` передаётся в Unix-секундах. Приглашение не содержит соли или данных проверки пароля. Web получает прежний отдельный формат.

`dismiss_chat_notifications` сохраняет точные `message_ids` партиями до 100 ID с общей границей `message_id`. Когда известна только граница, ключ `message_ids` отсутствует.

Обычный `new_message` и правки содержат до 100 символов текста с многоточием при усечении, `history_revision`, время отправки и правки в Unix-миллисекундах, количество вложений и доступные метаданные одного вложения (`file_id`, `preview_file_id`, `origin_server`, `attachment_size` в байтах). При превышении бюджета FCM в 4096 байт с учётом адресации CloudMessaging убирает сначала URL превью и аватаров, затем подписи. ID сообщений и файлов сохраняются. Для Web формируется отдельный data-only payload без message body, image preview и attachment content. Dismiss, call и invite события также получают platform-specific payload.

Encrypted и secret message consumers отбирают не-Web токены и отправляют только идентификаторы/метаданные события — ciphertext/envelope в push не включается. Admin broadcast Android получает notification title/body; Web payload содержит только type=admin_broadcast.

FCM принимает не более 500 токенов на multicast-запрос. Reliable chat push режет работу по 500 токенов, сохраняет per-device результаты и перед повтором перепроверяет статус получателя. Токены не пишутся в durable таблицы или логи; удаление выполняется только при подтверждённом Unregistered и compare-and-clear совпавшего токена. Успех означает принятие запроса Firebase, не подтверждённую доставку устройству. Reliable маршрут пишет EventId в корреляционные логи и метрики времени Rabbit→Messages, ожидания очереди и FCM; существующие push метрики остаются. Полный rollout и stand capture описаны в [ReliableChatPushRollout](../../../Docs/ReliableChatPushRollout.md).

Firebase credentials, RabbitMQ и service tokens поступают из Settings; сервис вызывает Users и Messages APIs. Сборка: dotnet build Backend/Barkfluff.CloudMessaging/Barkfluff.CloudMessaging.csproj.
