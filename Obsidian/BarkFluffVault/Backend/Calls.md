# BarkFluff.Calls

Сервис управления аудио- и видеозвонками один-на-один и в группах. Серверная часть управляет звонками и выдаёт LiveKit-токены; медиапоток идёт напрямую через LiveKit SFU. Пути к коду Calls ниже отсчитываются от `Backend/BarkFluff.Calls/`; `Shared/` и `Tests/` — от корня репозитория.

## Контракт

`Shared/BarkFluff.Proto/calls_api.proto` описывает `InitiateCall`, `JoinCall`, `AcceptCall`, `RejectCall`, `EndCall`, `SetCallAudioQuality`, подписку устройства `SubscribeCallEvents`, `ListCallHistory` и `GetActiveCalls`. `CallsApi` требует пользовательский токен; для подписки событий дополнительно нужен `device-id` в токене.

По умолчанию gRPC слушает порт 7025, HTTP/1.1 для LiveKit webhook — 7026. `GET /ping` добавляют общие health endpoints. Runtime-порты приходят из Settings (`ServiceId.Calls`).

## Жизненный цикл и медиа

- `Features/CallLifecycle/` разделяет сценарии: `InitiateCallHandler` начинает звонок; `CallParticipationHandler` принимает, подключает и меняет качество; `CallTerminationHandler` отклоняет и завершает звонки, обрабатывает таймаут и LiveKit webhooks; `CallQueriesHandler` читает историю и активные звонки. gRPC, sweeper и webhook вызывают соответствующий обработчик напрямую. Общие проверки прав и загрузку участников выполняет `CallAccess`, уведомления и системные сообщения — `CallNotifications`. Регистрация `AddCallLifecycle` задаёт scoped lifetime: обработчики используют один `CallsContext` в scope.
- `CallSession` хранится в PostgreSQL. База ограничивает число активных личных звонков для участника и активных групповых звонков для чата.
- `LiveKitTokenService` подписывает токены комнаты; управление комнатами использует серверный API LiveKit. Клиентское медиа не проходит через Calls.
- `LiveKit:Url` — внутренний адрес (`ws://livekit:7880`) только для серверного `RoomServiceClient`. В `livekit_url` ответов Initiate/Accept/Join клиент получает `LiveKit:PublicUrl` (публичный `wss://`, тот же, что в Beacon).
- `Host/LiveKitWebhookEndpoint.cs` регистрирует webhook `/livekit/webhook`, который завершает записи комнаты и сообщает о входе/выходе участника. Таймаут звонка обрабатывает `CallRingTimeoutSweeper`.
- События звонков идут через RabbitMQ; отдельная очередь с `InstanceId.Current` доставляет их локальным потокам устройств на каждом инстансе. При завершении Calls записывает системное сообщение через Messages.

Инициирование, принятие и вход в личный звонок требуют статуса Active у собеседника. `CallAccess` получает профиль через Users server client, настроенный для Calls, и отклоняет restricted peer через `UserUnavailableException`; проверка при Accept/Join закрывает блокировку, произошедшую после создания звонка. Групповые звонки не проверяют весь состав участников.

Текущие ограничения `CallQueriesHandler`: групповая история включает только звонки, инициированные текущим пользователем; `GetActiveCalls` проверяет членство, но не заполняет `participant_user_ids`. Наличие полей proto не означает их заполнение.

Основные файлы: `Host/CallsApiService.cs`, `Features/CallLifecycle/`, `Services/LiveKitTokenService.cs`, `Services/CallEventDispatcher.cs`, `Consumers/CallEventDeliveryConsumer.cs`, `BackgroundServices/CallRingTimeoutSweeper.cs`, `Persistence/CallsContext.cs`.

Тесты: `Tests/BarkFluff.Calls.Tests`. Повторы клиентских вызовов проверяются с новыми контекстами; подписанный LiveKit webhook и реальный проход sweeper проверяются с изолированной SQLite и общей регистрацией сценариев. Связанные сервисы: [[Backend/Messages]], [[Backend/Updates]], [[Backend/Settings]].
