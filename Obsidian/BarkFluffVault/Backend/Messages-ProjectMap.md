# BarkFluff.Messages — карта проекта

Messages хранит чаты и сообщения, публикует события и предоставляет пользовательские и межсервисные операции. Пути `Host/`, `Features/`, `Persistence/` и другие пути компонента ниже — относительно `Backend/BarkFluff.Messages/`; `Shared/` и `Tests/` — от корня репозитория.

## Точки входа

- `Program.cs` регистрирует MediatR, `MetricsBehavior`, PostgreSQL/Redis, RabbitMQ, outbox wake interceptors и два gRPC service.
- `Host/MessagesApiService.cs` — пользовательский `MessagesApi` (`TokenType.User`). `Host/MessagesServerApiService.cs` — `MessagesServerApi` (`TokenType.Service`). Последний реализует импорт/применение федеративных событий, проверки доступа и серверные операции; `ExportChatEvents` объявлен в proto, но остаётся `Unimplemented`.
- `Infrastructure/` содержит издателей событий и behaviors; `Consumers/` принимает изменения профиля, revoke и отказ от федеративного чата.

## Функциональные области

- Чаты и обычные сообщения: создание группы/личного чата, списки, участники, send/edit/delete/read, покинуть/скрыть/удалить чат.
- Приглашения в зашифрованный личный чат: `Features/{Create,Accept,Reject}PrivateChat`; private ciphertext хранит PostgreSQL через `Persistence/Services/EncryptedMessagesStorage.cs`, приглашения — Redis через `Persistence/Services/PrivateChatInviteStore.cs`.
- Секретные чаты с привязкой к устройству: invite/accept/reject/send/ack; `Persistence/Services/SecretMessageBuffer.cs` хранит opaque envelopes и secret invites в Redis; сервер их не расшифровывает.
- `Features/MessageHistory/` и `Persistence/Services/MessageHistoryStorage.cs` обслуживают bounded all-chat sync/validation и отдельный batch read-state RPC; `Persistence/MessagesContext.History.cs` выделяет последовательности и инвалидирует хеши на всех EF content-write путях. Контракт — [[Messages-ChunkHistory-ClientGuide]].
- Drafts, full-text search, pinned messages и reply previews имеют отдельные features/storage.
- Федерация: import/apply handlers, UUID-членство, снимки метаданных вложений, LWW resolver и проверки доступа к файлам/presence расположены в `Features/` и `Persistence/Services/ChatsStorage.cs`.
- Reliable chat push: `MessagesServerApi` сохраняет Rabbit events и адресатов в PostgreSQL; claim RPC применяет unread/deleted/access и 5-секундную grace проверку, fenced leases и 15-минутное окно попыток.

## Данные и интеграции

- `Domain/` содержит Chat, ChatMember, Message, состояние private/secret сообщений, drafts, pins и outbox.
- `Persistence/MessagesContext.cs`, `Persistence/Services/` и миграции обслуживают PostgreSQL.
- `SendMessageCommandHandler` пишет сообщение и `NewMessageEvent` в transactional outbox через `MessagesStorage.AddMessageWithOutboxAsync`; read operations при включённом gate сохраняют ReadBy и read outbox атомарно. `MessageOutboxDispatcher` выполняет повторы; порядок по чату гарантирует outbox Federation, не обычный Messages outbox.
- Redis хранит chat cache, pending private invites и 24-часовой буфер секретных сообщений/приглашений.
- Тесты: `Tests/BarkFluff.Messages.Tests`; PostgreSQL integration test поиска включается переменной окружения.

← [[Backend/Messages]]
