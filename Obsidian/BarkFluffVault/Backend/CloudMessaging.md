# Barkfluff.CloudMessaging

Worker для RabbitMQ → Firebase Cloud Messaging. Program.cs регистрирует legacy consumers, consumer сохранения reliable chat push и фонового dispatcher-а, а также их очереди. Legacy маршруты: обычные push, dismiss чата/звонка, admin broadcast, incoming call, private-chat invite, encrypted message и secret message. Список: [[Backend/CloudMessaging-ProjectMap]].

Public gRPC API не маппится. ASP.NET listener настраивается через SetRunningAddress. Program.cs регистрирует `AddBarkFluffHealth`, гейт старта и `MapHealthEndpoints`: анонимные `/health/live` и `/health/ready` нужны для [[Backend/AdminPanel]] при плавном обновлении. Бизнес-события обрабатываются через RabbitMQ; public gRPC API не маппится.

## Payload и границы приватности

Обычный new_message Android payload включает metadata и preview текста до 100 символов. Для Web формируется отдельный data-only payload без message body, image preview и attachment content. Dismiss, call и invite события также получают platform-specific payload.

Encrypted и secret message consumers отбирают не-Web токены и отправляют только идентификаторы/метаданные события — ciphertext/envelope в push не включается. Admin broadcast Android получает notification title/body; Web payload содержит только type=admin_broadcast.

FCM принимает не более 500 токенов на multicast-запрос. Reliable chat push режет работу по 500 токенов, сохраняет per-device результаты и перед повтором перепроверяет статус получателя. Токены не пишутся в durable таблицы или логи; удаление выполняется только при подтверждённом Unregistered и compare-and-clear совпавшего токена. Успех означает принятие запроса Firebase, не подтверждённую доставку устройству. Reliable маршрут пишет EventId в корреляционные логи и метрики времени Rabbit→Messages, ожидания очереди и FCM; существующие push метрики остаются. Полный rollout и stand capture описаны в [ReliableChatPushRollout](../../../Docs/ReliableChatPushRollout.md).

Firebase credentials, RabbitMQ и service tokens поступают из Settings; сервис вызывает Users и Messages APIs. Сборка: dotnet build Backend/Barkfluff.CloudMessaging/Barkfluff.CloudMessaging.csproj.
