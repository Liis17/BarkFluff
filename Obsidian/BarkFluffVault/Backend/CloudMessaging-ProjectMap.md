# Barkfluff.CloudMessaging — карта проекта

Основное описание, push payload и privacy ограничения: [[Backend/CloudMessaging]]. Исходники: Backend/Barkfluff.CloudMessaging/.

Program.cs регистрирует consumers и фоновые workers. Помимо legacy consumers, `ReliableChatPushEnqueueConsumer` принимает помеченный `NewMessageEvent` в фиксированной durable-очереди `reliable-chat-push-enqueue-handler` и сохраняет работу через `MessagesServerApi`; `ReliableChatPushDispatcher` забирает адресатов из Messages и отправляет FCM batches. Очередь общая для competing consumers и ограничена по возрасту сообщения 15 минутами; сервис не маппит публичный gRPC API.

Services/FirebaseService.cs строит FCM payload, пакетирует токены до 500 и отправляет отдельные payloads web-клиентам. Consumers получают device tokens через UsersServerApi и, для call/chat данных, читают MessagesServerApi. Контракты событий лежат в Shared/BarkFluff.Shared.Queue/Messages/.

Секретные и encrypted message события передают push только с метаданными, без ciphertext. Подробности reliable-push маршрута и включения gate: [ReliableChatPushRollout](../../../Docs/ReliableChatPushRollout.md). Детали payload важнее списка файлов; прочие файлы — appsettings, Dockerfile и launchSettings.
