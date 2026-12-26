# BarkFluff.Federation

Federation связывает независимые узлы BarkFluff для удалённых профилей, личных чатов, вложений, presence и typing. Сервис предоставляет межузловой S2S gRPC и внутренний API для сервисов своего узла. Пути ниже указаны относительно `Backend/BarkFluff.Federation/`; `Shared/` и `Tests/` — от корня репозитория.

## Доверие и поиск узлов

- S2S-запросы используют подписи XFed, а не XAuth: `XFedClientInterceptor` подписывает канонические байты запроса; `XFedRawBytesMiddleware` и `XFedServerInterceptor` проверяют origin, destination, timestamp, ключ пира и подпись.
- Ed25519-ключи узла обслуживает `SigningKeyService`; открытые ключи и возможности публикуются в подписанном well-known документе. `ServerResolver` объединяет обнаруженные и заданные вручную пиры и обновляет ключи.
- События Federation отдельно подписывает `EventSigner`: подпись строится по protobuf-событию с очищенными полями подписи. Приёмник проверяет origin и ключ до применения события.

## Доставка событий

`OutboxWriter` создаёт подписанную запись для каждого уникального удалённого участника. Для первого сообщения создаются `ChatCreated` и `NewMessage`; при обработке событий не по порядку `ChatCreated` может обойти более ранний `NewMessage`. Остальные события чата ждут доставку `ChatCreated`, если такая запись есть, и сохраняют порядок по ID среди незавершённых записей; предыдущий `ChatCreated` остаётся упорядочен относительно других созданий. Если у legacy-чата записи создания нет, прежний порядок событий сохраняется. `OutboxDispatcher` обеспечивает at-least-once доставку в рамках `(Destination, ChatId)`; разные чаты отправляются независимо. Он атомарно забирает записи через PostgreSQL `FOR UPDATE SKIP LOCKED`, задаёт lease на 2 минуты, размер пакета — до 100 записей/1 МБ. Истёкшие `Processing` leases возвращаются в `Pending` одним условным relational `UPDATE` с повторной проверкой статуса и срока lease, чтобы устаревший снимок не мог отменить конкурентный `Delivered` или новый lease. Паузы повторов: 30 сек → 2 мин → 10 мин → 1 ч → 6 ч; предел — настраиваемое число попыток (по умолчанию 20, около семи суток). Внутренний Messages `ChatUnknownException` приходит как `NotFound` с wire `x-error-code=D4B6F9A3-2C8E-4F7D-BD3A-4C9E2F6A3D04`; Federation возвращает этот код в `EventResult.Retry`.

Для дочерних событий claim вычисляет текущую eligibility, порядок и фазу в одном statement: PostgreSQL использует destination-scoped CTE с `FOR UPDATE SKIP LOCKED`, SQLite — эквивалентный LINQ-предикат. Claim сохраняет `before_chat_created:in_flight`, если в снимке statement ещё нет записи создания, и `after_chat_created:in_flight`, если она уже есть, включая первую попытку после подтверждения `ChatCreated`. Retry и transport outcomes сохраняют выбранную фазу в `LastError`; bounded recovery по-прежнему ограничен заранее разрешёнными причинами. Отдельный запрос после claim может только отменить fallback-кандидата, если к тому моменту появилась любая запись `ChatCreated`; он не меняет выбранную фазу или порядок. Если корневая запись появляется уже после этой последней проверки, но до RPC, строгий глобальный порядок не гарантируется: при `ChatUnknown` bounded recovery использует сохранённый fallback-маркер после ACK.

После подтверждённой доставки `ChatCreated` fallback-запись с `Retry` и пустым либо точным `ChatUnknown` wire code получает один свежий bounded retry budget. Для исторических строк без маркера как `retry`, так и `ChatUnknown` eligibility определяется по времени последней попытки (`NextAttemptAt - backoff`) относительно earliest подходящей записи `ChatCreated`; без такого временного доказательства старый ряд попыток не сбрасывается. Для SQLite сравнение использует epoch seconds и семизначную дробную часть timestamp, сохраняя строгую границу при субмиллисекундных значениях; PostgreSQL сравнивает timestamp с микросекундной точностью. Recovery читает только метаданные подходящих Pending/DeadLetter строк и сбрасывает не более 100 за проход; порядок по ID позволяет следующим строкам перейти на следующем цикле. Обычные post-creation retries и terminal/privacy-отказы не блокируют очередь и не получают fallback-reset. `OutboxJanitor` сохраняет Delivered `ChatCreated` как durable gate после TTL и очищает payload даже у старых строк; прочие Delivered записи удаляются по TTL. Без Delivered подтверждения terminal/privacy-отказ остаётся dead letter; legacy чат без записи создания сохраняет прежнюю доставку.

`Shared/BarkFluff.Proto/federation_api.proto` задаёт S2S-контракт. `FederationS2SApiService` маршрутизирует RPC к прикладным обработчикам: `GetUserProfileHandler`, `FetchFileHandler` и `DeliverEventsHandler` отделены от presence/typing и ключевых RPC. `DeliverEventsHandler` проверяет origin и подпись, направляет события чатов/сообщений в Messages и записывает `ProcessedEvents` только после успешной маршрутизации; повтор получает `AlreadyProcessed`. `NewMessageFederationConsumer` сохраняет стабильный `FederatedMessageId` отдельно от event ID.

Для исходящих правок и удалений `MessageEditedFederationConsumer` и `MessageDeletedFederationConsumer` переносят стабильный `EventId` из Messages в подписанное событие. Для старых сообщений без ID используется `MessageId` транспорта, при отсутствии обоих создаётся новый UUID. `OutboxWriter.EnqueueMessageChangeAsync` сериализует конкурирующие повторы транзакционной advisory-блокировкой PostgreSQL по ID события и пропускает уже записанные назначения. После очистки строки повтор остаётся с тем же ID для дедупликации на приёмнике. Импорт с пустым `RemoteParticipants` не пересылается.

Для локальных read changes `Messages` создаёт read outbox в той же транзакции, что и `ReadBy`. В одном chat/batch только одно событие несёт federated anchor: самый поздний уже прочитанный федеративный message по `(SentAt, Id)` после изменения. Транзакция блокирует строку чата, чтобы конкурентные read batches не публиковали регрессирующий anchor. `MessageReadFederationConsumer` сохраняет исходный `LastChangeAt` и использует MassTransit `context.MessageId` как стабильный Federation `EventId`; если ID отсутствует у legacy event, создаётся новый. Redelivery может создать несколько локальных outbox строк с одним EventId; receiver deduplicates, уникальный индекс Federation outbox для этого не добавлялся. `FederatedReadStates` остаётся моделью удалённых readers и не используется для локального читателя.

`FederationS2SApiService` реализует `Ping`, `GetServerKeys`, `GetUserProfile`, `DeliverEvents`, `FetchFile`, `SubscribePresence` и `DeliverTyping`. `FetchChatHistory` объявлен в proto, но service override отсутствует. Внутренний proto также объявляет `FetchRemoteChatHistory`, но `FederationInternalApiService` его не реализует. Оба history RPC остаются `Unimplemented`; `MessagesServerApi.ExportChatEvents` тоже не реализован.

Входящие `ChatCreated` ограничены Redis-квотой на origin в час (по умолчанию 100, настраивается); повторная доставка одного event ID не расходует квоту заново. Отказ из-за приватности личного чата возвращает `FederatedDmRejected`, событие уходит в dead letter, а отправителю публикуется `FederatedChatRejectedEvent`.

`NewMessagePayload.reply_quote=9` передаётся только вместе с `reply_to_federated_message_id`. Нода-получатель сверяет цитату с локальной копией оригинала. Несовпадение принимается, только если оригинал правили: правка могла прийти раньше ответа. Поэтому нода может приписать отредактированному сообщению текст, которого в нём не было. Если оригинал отсутствует или удалён, цитата отбрасывается, а сообщение сохраняется. `MessageEdited` цитату не несёт. Подписанные байты в `FederatedMessageEvents.EventBytes` хранят цитату и после удаления оригинала, поэтому будущий catch-up обязан проверять её повторно.

## Удалённые пользователи, presence и typing

Users разрешает и хранит ссылки на удалённых пользователей по UUID сервера. Федерация применяет ограничения на origin и правила приватности перед передачей удалённых данных.

`Users.ResolveFederatedUser` трактует успешное отсутствие remote profile как not-found, но сохраняет `UNIMPLEMENTED` и transport errors от Federation как RPC-ошибки. Android может показать несовместимость удалённого API отдельно от временной недоступности; S2S wire contract Federation при этом не меняется.

- Onliner периодически сообщает полный набор UUID, за которыми следят активные инстансы. `PresenceInterestRegistry` объединяет наборы; `PresenceStreamManager` открывает/сверяет S2S presence-потоки и убирает истёкший интерес.
- Presence фильтруется на исходном узле по членству и приватности владельца; Federation передаёт удалённый статус в UUID-кеш Onliner.
- Исходящий typing объединяет повторные heartbeat-события; получатель проверяет членство. Typing временный и не хранится в долговременной очереди.

Код: `Features/FederationInternalApi/`, `BackgroundServices/PresenceStreamManager.cs`, `Services/PresenceInterestRegistry.cs`, `Services/TypingCoalescer.cs`.

## Файлы

Волна голосового сообщения передаётся внутри `FederatedFileRef` как для обычного вложения, так и для файла в снимке пересылки. `DeliverEventsHandler` переносит её в `FederatedFileRefFlat`, при импорте [[Backend/Messages]] проверяет тип и формат. В событии правки передаются только обычные файлы, поэтому получатель сохраняет уже имеющиеся снимки пересылок. Для воспроизведения байты самого аудио по-прежнему запрашиваются у ноды происхождения.

Для удалённого вложения Files сначала проверяет через Messages, что пользователь имеет доступ к сообщению; затем Federation получает поток у origin через `FetchFile`. На origin `FetchFileHandler` проверяет блоклист, лимит и доступ узла: вложения сверяются через Messages, аватары — отдельной проверкой Files. Только после разрешения вызывается Files `FetchFileStream`. Загрузки используют чанки; временная ссылка на стороне пользователя является capability, а не публичным URL origin.

`RemoteFileCircuitBreaker` хранит состояние в памяти отдельно для каждого origin. Учитываются только транспортные ошибки; `NotFound`/`PermissionDenied` от доступного узла не открывают breaker. Отмена вызывающим (`FetchRemoteFile` определяет её по токену вызова) тоже не сбой origin: состояние breaker не меняется, вызов завершается с `Cancelled`. `ResourceExhausted` от лимита origin передаётся в Files без изменений. После порога ошибок circuit открывается и блокирует обращения до истечения окна. `TryEnter` после окна разрешает обращения; отдельной блокировки единственного half-open запроса в текущем коде нет.

## Внутренний API и источники

`FederationInternalApiService` защищён сервисным токеном; он предоставляет операции удалённых пользователей/файлов, управление пирами, статус и запросы исходящей доставки. S2S защищён XFed. Настройки находятся в Settings, ServiceId Federation: имя узла, ротация ключей, обнаружение пиров, пределы outbox, circuit breaker файлов и необязательные клиенты Onliner/Files/Messages/Users.

Основные файлы: `Host/FederationS2SApiService.cs`, `Features/FederationS2SApi/`, `Host/FederationInternalApiService.cs`, `Infrastructure/OutboxWriter.cs`, `BackgroundServices/OutboxDispatcher.cs`, `Services/EventSigner.cs`, `Host/XFedServerInterceptor.cs`, `Services/ServerResolver.cs`.

Тесты: `Tests/BarkFluff.Federation.Tests`; двухузловой стенд: `Backend/dev-federation-testbed/`. Связанные заметки: [[Backend/Messages]], [[Backend/Users]], [[Backend/Onliner]], [[Backend/Files]].

## Trace-контекст outbox

`OutboxWriter` сохраняет nullable `TraceParent`/`TraceState`/`CorrelationId` в `FederationOutbox`, отдельно от подписанного `PayloadBytes`. Миграция `20261019211114_AddOutboxTraceContext` добавляет эти text-колонки; signed payload и публичный S2S-контракт не меняются. Dispatcher группирует выбранные строки по полному контексту перед отправкой: один RPC имеет одного родителя, поэтому смешанные trace дают несколько RPC в пределах прежнего лимита выбранных строк/байтов. `Tracing.TraceContext` восстанавливает исходный TraceId с новым SpanId на каждую попытку; legacy-строки без контекста остаются доставляемыми. Claim, lease, per-chat порядок и retry-классификация сохраняются.

## Порядок локальной истории

Импортированные обычные сообщения получают `ServerSequence` в Messages в node-local commit order наравне с локальными/системными сообщениями. Поздний федеративный импорт добавляется в конец новых chunk API; исходный `SentAt` остаётся timestamp для отображения и LWW-контракты не меняются. Правки/удаления через LWW сохраняют слот и инвалидируют только его чанк. Старые ListMessages/search API сохраняют прежнюю пагинацию. См. [[Messages-ChunkHistory-ClientGuide]].
