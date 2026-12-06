# BarkFluff.Messages

Messages управляет членством в чатах, историей обычных сообщений и зашифрованными личными сообщениями. Сервис предоставляет пользовательский и межсервисный API. Пути кода ниже указаны относительно `Backend/BarkFluff.Messages/`; `Shared/` и `Tests/` — от корня репозитория.

## Контракты

- `Shared/BarkFluff.Proto/messages_api.proto` описывает `MessagesApi` (`TokenType.User`) и `MessagesServerApi` (`TokenType.Service`). Пользовательские RPC охватывают чаты/участников, список и поиск, отправку/правку/удаление/прочтение, drafts, pins, личные приглашения и секретные чаты.
- Типы `ChatType`: `Regular`, `Private`, `Secret` (`Domain/ChatType.cs`, `Shared/BarkFluff.Proto/shared.proto`). Обычные группы и личные чаты используют `Regular`; зашифрованные личные чаты и секретные чаты между устройствами имеют отдельные модели.
- `ListChats` возвращает drafts, mute для чата, unread, последнюю активность и персональное состояние списка (архив, закрепление, отметку «непрочитанный»). `GetChat` использует ту же видимость для прямого открытия чата вне загруженных страниц: доступны участники и получатель ожидающего private invite; скрытые, secret, чужие и недоступные чаты возвращают общий `chat_unavailable`. `SearchChats` ищет подстроку без учёта регистра в названии группы и профиле собеседника среди видимых чатов; `%` и `_` трактуются буквально. Запрос ограничен 200 символами, страницы — 50 чатами; курсор UUID-keyset привязан к вызывающему, запросу и флагу `include_saved_messages`. Кандидаты собеседников передаются Users пакетами до 200 ID, затем Messages фильтрует и выбирает страницу до полной загрузки метаданных. Число работы пропорционально числу уникальных собеседников видимых чатов. «Избранное» включается явным флагом и не создаётся поиском. `DeleteChat` скрывает чат только у пользователя (или у всех локальных участников при `delete_for_everyone`): он снова появится после новой активности; скрытие публикуется как `ChatHiddenEvent`. У скрываемых участников сбрасываются закрепление, архив и отметка «непрочитанный», изменение уходит в outbox состояния списка. `LeaveChat` (группы) удаляет участника и рассылает системное сообщение, но `ChatHiddenEvent` не публикует. Отказ от личного приглашения сохраняет запись со статусом `Rejected` и удаляет pending invite; чат не удаляется.
- Для федеративного DM `ListChats` сохраняет `Chat.is_federated`, статус и UUID/server удалённого `ChatMember`; `GetChatInfo` возвращает тот же peer identity и статус `UNSPECIFIED/ACTIVE/REJECTED`. Имя разрешается через `Users.GetUsersByUuid`, а при недоступности профиля остаётся UUID/server fallback. Старые клиенты игнорируют добавленные поля; старые серверы возвращают `UNSPECIFIED`/пустые поля.
- `SearchMessages` ищет по доступным пользователю обычным чатам с фильтрами по запросу, автору (user ID или UUID), полуоткрытому диапазону времени, вложениям и курсору. Зашифрованные личные/секретные сообщения не индексируются. `SearchChats` зависит от Users `MatchChatPeers`; rollout нового контракта — Users, Messages, затем Web. Если внутренний RPC отсутствует, запрос явно сообщает об обновлении Users и не возвращает неполные результаты по личным чатам.
- Drafts и закрепления имеют отдельные RPC. В чате может быть не более 100 pins; успешные изменения pin/unpin публикуют update и системное сообщение.
- Архив, закрепление чата и отметка «непрочитанный» — персональное состояние `ChatMember` (`SetChatArchived`, `SetChatPinned`, `SetChatMarkedUnread`); правила выборки, авто-возврата из архива и снятия отметки при чтении — в `Features/Shared/ChatListStateService.cs` и `ChatResponseEnricher`. Чтения `MarkAsRead`, `MarkChatAsReadUpTo` и `MarkPrivateMessagesAsRead` снимают отметку. Контракт клиента: [[Backend/Messages-ChatListState-ClientGuide]].

## Чанки сообщений

`SyncMessageHistory` и `ValidateMessageChunk` предоставляют постоянные чанки по 50 слотов и авторитетный хвост: при 70 слотах формируются первые 50, 20 остаются хвостом. Обычная и private-история сохраняют отдельные строки; secret envelopes исключены. `MessagesContext.History.cs` транзакционно назначает node-local последовательности всем путям вставки, отслеживает контентные ревизии и инвалидирует только затронутые кеши хешей. Новая история сортируется по приходу на ноду; `SentAt` сохраняется для отображения, старые RPC сохраняют прежнюю сортировку. Ресинхронизация начинается с последнего полностью сохранённого сформированного чанка; follow уведомляет о ревизиях независимо от live-only Updates. `GetMessageReadStates` отдельно восстанавливает текущие local/federated read receipts для 1..100 известных ID видимого окна, включая Private ID watermarks, без загрузки контента и изменения chunk hash/revision. Полный контракт, client staging, limits, hash semantics и rollout — [[Messages-ChunkHistory-ClientGuide]].

## Отправка и события

`SendMessageCommandHandler` атомарно сохраняет сообщение и сериализованный `NewMessageEvent` через `MessagesStorage.AddMessageWithOutboxAsync`. При первой отправке в новый исходящий федеративный DM создание чата выполняется в той же транзакции, что первое сообщение и его MessageOutbox row; уникальная пара UUID сохраняет конкурентное разрешение на чат-победитель. Публикации из этой транзакции нет. Federation consumer для события первого сообщения записывает `ChatCreated`, затем `NewMessage` в FederationOutbox. `MessageOutboxDispatcher` забирает batch через PostgreSQL `FOR UPDATE SKIP LOCKED`, использует lease, публикует и повторяет отправку; истёкшие lease возвращаются в обработку. Доставка at-least-once, downstream-потребители должны учитывать event ID/идемпотентность. Остальные типы message events используют отдельные publishers.

Первое сообщение в новый федеративный DM адресуется по `SendMessageRequest.user_uuid`. `SendMessageResponse.chat_id` содержит канонический ID чата при первой записи, раннем идемпотентном возврате и конкурентном дубле. Ключ `(sender_id, client_operation_id)` не меняется. Повтор сверяет ID чата или идентичность получателя сохранённого сообщения. Запрос к самому себе совпадает только с личным чатом, где обе записи участника принадлежат отправителю. При конфликте цели сервер возвращает `AlreadyExists`, в том числе при конкурентной отправке.

Dispatcher polling — 2 секунды, batch до 100, lease 2 минуты; backoff 1/5/30 секунд → 2/10/30 минут, окно retries 7 дней, затем DeadLetter. `MessageOutboxJanitor` раз в час удаляет Delivered старше 7 дней по CreatedAt; DeadLetter автоматически не удаляет. Обычный outbox не гарантирует порядок по чату.

`MessageOutboxWakeSignal` будит dispatcher сразу после commit новых сообщений/read outbox rows; запись внутри ambient transaction вызывает сигнал только после подтверждённого commit. Сигнал coalesces в bounded channel, а polling раз в 2 секунды остаётся fallback. Reliable chat push использует отдельные таблицы PostgreSQL и внутренние `MessagesServerApi` RPC для idempotent enqueue, fenced recipient leases, device outcomes и повторов. Claim повторно проверяет unread, deleted и membership, ждёт 5 секунд от локального времени исходного сообщения и закрывает окно после 15 минут; системные сообщения сохраняют намеренную audience семантику. Подробности rollout: [ReliableChatPushRollout](../../../Docs/ReliableChatPushRollout.md).

`ChatListStateChangedEvent` (состояние списка чата) пишется в `MessageOutboxEntry` с видом `ChatListStateChanged` в той же транзакции, что и изменение `ChatMember`, и публикуется `MessageOutboxDispatcher`. У такой записи `MessageId = 0`: уникальный индекс MessageId действует только для `NewMessage`. `ChatHiddenEvent` по-прежнему публикуется напрямую через `MessageQueueSender`. Контракт клиента: [[Backend/Messages-ChatListState-ClientGuide]].

Janitor обрабатывает истёкшие задачи push ограниченными пачками, освобождает сохранённое превью после завершения работы и удаляет ключи дедупликации старше восьми дней.

`UserChangedNameConsumer` и `UserChangedAvatarConsumer` перечитывают профиль через `UsersServerApi.GetById` перед обновлением `ChatCache`; payload события не является источником значения. Поэтому позднее событие не возвращает прежние имя/аватар после ограничения аккаунта, а потерянное событие может быть повторно опубликовано Users идемпотентным RPC.

При обновлении имени или аватара обработчики пропускают личные чаты с числом участников меньше двух и продолжают обновлять кеш остальных личных чатов пользователя.

## Ограниченные аккаунты

Для личных взаимодействий Messages проверяет `User.account_status` через `Features/Shared/UserAccountStatusGuard`. Отправка сообщения в существующий личный чат использует уже загруженных участников; статус собеседника берётся из in-memory кеша с TTL 45 секунд, при промахе — один `Users.GetAccountRestriction`. `UserAccountStatusChangedConsumer` инвалидирует запись в каждом инстансе через отдельную временную broadcast-очередь. Периодической сверки DM-кеша нет: потерянное событие самоустраняется через TTL при следующей проверке; повтор администратором исходного действия немедленно публикует событие повторно. Запись статуса в Users и публикация события в Identity не атомарны. Неактивного собеседника нельзя вызвать в личном чате/secret-chat, добавить в новую группу, пригласить или принять приглашение; `ImportFederatedChat` также требует Active. Уже существующий групповой участник остаётся в группе с замаскированным профилем; чтение истории и разрешённые операции с ней сохраняются. Запрет возвращает `UserUnavailableException`. Список и сведения о чатах получают настоящее имя/аватар только из `ChatCache`, который name/avatar consumers обновляют актуальным замаскированным Users-профилем.

## Диапазон прочтения и read outbox

Additive `MessagesApi.MarkChatAsReadUpTo(chat_id, up_to_message_id)` возвращает `has_more`; прежний `MarkAsRead(message_ids)` сохраняет explicit-ID контракт. Новый RPC по умолчанию отвечает `UNIMPLEMENTED` при `Messages:ChatReadRangeEnabled=false` или отсутствующей настройке. При включении проверяются положительный cutoff, доступ к чату, `ChatType.Regular` и принадлежность anchor чату; anchor может быть soft-deleted. Меняются максимум 100 сообщений за вызов по предикату `chat_id + id<=cutoff + !deleted + user not in ReadBy`, без исключения sender/system/imported типов. `has_more` сообщает о следующих непрочитанных строках.

При gate=true range RPC и exact MarkAsRead записывают изменение `ReadBy` и `MessageReadEvent` в одной транзакции; при gate=false exact RPC сохраняет прежний прямой publisher. `MessageOutboxEntry.EventKind=0` — прежний NewMessage payload, `1` — ReadBy; миграция `20261024002540_AddReadByMessageOutbox` добавляет default 0, сохраняет уникальность `EventId`, ограничивает уникальность MessageId только kind 0 и добавляет claim index по Status/EventKind/Id/NextAttemptAt. Dispatcher обрабатывает оба вида даже при выключенном gate, публикует не более 100 за batch и сортирует NewMessage перед ReadBy. ReadBy snapshots сохраняют `ReadBy`, `NewReaders`, локальных `ChatMembers` и прежний Updates wire semantics. Метрики имеют отдельный суффикс `new_message`/`read_by` для pending, delivered, reclaim, ошибок и dead letter.

Миграция подготовлена, но не применена. Включать gate можно только после обновления всех Messages replicas и их dispatcher; при откате сначала выключить gate, дождаться отсутствия Pending/Processing строк EventKind=1 и разрешить все DeadLetter до возврата старого бинарника. Уже Delivered rows могут оставаться до обычного retention. Полная последовательность: [ChatReadRangeRollout](../../../Docs/ChatReadRangeRollout.md).

## Личные и секретные чаты

- Состояние приглашения в зашифрованный личный чат хранится в Messages; pending invitations находятся в Redis до принятия, отказа или истечения срока. `AcceptPrivateChat` добавляет участника; отказ оставляет статус `Rejected`.
- `ListPrivateMessages` включает опорное сообщение и до 50 элементов с каждой стороны. `EncryptedMessagesStorage.ListByChatAsync` использует стабильный порядок `(SentAt, Id)` во всех направлениях и тот же составной курсор в before/after предикатах, чтобы сообщения с одинаковым временем не пропускались.
- Секретные чаты привязаны к устройству. Messages хранит только непрозрачный зашифрованный envelope в Redis с TTL 24 часа до подтверждения доставки; plaintext сервис не видит. Этот TTL не удаляет обычные сообщения.
- Одноразовые prekeys устройств хранятся в Users; Messages не реализует общий KeyStore.

## Граница федерации

`MessagesServerApiService` реализует импорт федеративных чатов/сообщений, применение edit/delete/read, проверки членства/участников, получение сведений о чате, системные сообщения звонков, серверные send/edit/delete и проверки доступа для файлов/presence. `ExportChatEvents` объявлен в proto, но override отсутствует, RPC остаётся `Unimplemented`.

Участник удалённого чата может задаваться UUID/server без локального user ID. Метаданные вложения сохраняются в сообщении снимком, чтобы отображать удалённый файл без запроса к Files исходного узла. Edit/delete/read проверяют origin и применяют детерминированный LWW resolver. Messages отвечает на RPC проверки членства/файла/presence, которыми пользуются Federation, Files и Onliner.

## Хранение и источники

PostgreSQL-модель находится в `Persistence/MessagesContext.cs` и миграциях. Redis используется для chat cache, состояния приглашений и 24-часового secret buffer. `Program.cs` связывает пользовательский/межсервисный API, publishers/consumers, outbox dispatcher и janitor.

Основной код: `Host/MessagesApiService.cs`, `Host/MessagesServerApiService.cs`, `Features/SendMessage/SendMessageCommandHandler.cs`, `Persistence/Services/MessagesStorage.cs`, `BackgroundServices/MessageOutboxDispatcher.cs`, `Persistence/Services/ChatsStorage.cs`.

Связанные заметки: [[Backend/Updates]], [[Backend/Users]], [[Backend/Files]], [[Backend/Federation]], [[Backend/Calls]]. Тесты: `Tests/BarkFluff.Messages.Tests`.

## Trace-контекст outbox

Внутренние nullable-поля `TraceParent`, `TraceState`, `CorrelationId` в `MessageOutboxEntry` сохраняют контекст операции отдельно от event payload. Dispatcher восстанавливает его через `BarkFluff.GrpcServer.Tracing.TraceContext`: повторные попытки сохраняют TraceId, получая новый SpanId. Строки без контекста по-прежнему доставляются. Миграция `20261019211114_AddOutboxTraceContext` добавляет только nullable text-колонки.
