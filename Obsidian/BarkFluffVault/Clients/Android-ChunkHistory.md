# Android — постоянная история по чанкам

Parent: [[Clients/Android]]. Серверный контракт: [[Backend/Messages-ChunkHistory-ClientGuide]]. Веб-аналог: [[Clients/Web-ChunkHistory]]. Исходники: `Android/core/src/main/java/com/barkfluff/client/history/`, `Android/Barkfluff.Client.Android/app/src/main/java/com/barkfluff/client/history/`, `.../cache/RoomMessageHistoryStore.kt`, `.../cache/MessageHistoryCacheEntities.kt`.

## Слои

`core/.../history` содержит чистую логику без Android: типы (`HistoryChatKey`, `HistoryAnchor`, `HistoryChunk`, `HistoryPageCommit`), разбор страницы `HistoryPageAccumulator` (multipart staging только в памяти), движок `MessageHistorySyncEngine` (продолжения с `expected_revision`, reset/revision/unavailable/invalidation, ревалидация чанка), координатор `MessageHistorySyncCoordinator` (один общий Sync stream, батчи до 100 чатов, follow, backoff, ожидания по чатам) и адаптер `GrpcMessageHistoryRemote` поверх `GrpcApiTransport`. `GrpcApiTransport` отвечает за `UNIMPLEMENTED` как единственный сигнал отсутствия поддержки: только он переводит клиент в `MessageHistoryUnsupportedException`.

`app` содержит постоянное хранилище и жизненный цикл. `RoomMessageHistoryStore` реализует `MessageHistoryStore` для одного аккаунта (`CacheScope.id`): страница записывается одной транзакцией (хвост, сформированные чанки и курсор), tombstones и приватные слоты хранятся как сериализованные proto (`Shared.Message` / `Shared.EncryptedMessage`); ключей шифрования в кеше нет. `MessageHistoryHub` держит один координатор на активный аккаунт.

## Хранение (Room v13)

Таблицы `cached_history_chat_states` (курсор чата и `serverScopeId`), `cached_history_chunks` (заголовок чанка, `chunkId = 0` — хвост) и `cached_history_slots` (слот по sequence с payload). Ключ строки включает `scopeId`, `chatId`, `chatType`. Миграция `MIGRATION_12_13` только создаёт три таблицы и не трогает существующие строки; схема экспортируется в `app/schemas/.../13.json`. Тест миграции: `app/src/androidTest/.../cache/MessageHistoryMigrationTest.kt`. `clearHistoryCache` очищает эти таблицы вместе с остальной историей.

## Жизненный цикл аккаунта

`BarkFluffApplication` запускает `MessageHistoryHub.start()`. Хаб следит за `ChatCacheRepository.observeCurrentScope()`: смена аккаунта останавливает прежний координатор без очистки; отсутствие аккаунта останавливает его. Каталог синхронизации берётся из кеша списка чатов (`readChatList`) и включает только `REGULAR` и `PRIVATE`; секретные чаты в серверную историю не входят.

Выход (`LogoutHelper`) вызывает `stopAndPurge` для своего аккаунта до `clearAll`: координатор остановлен до удаления базы, а очистка `purgeAll` затрагивает только `scopeId` выходящего аккаунта.

## Что ещё не подключено

Экран чата (`RegularChatSession`, `ChatViewModel`) пока читает прежний кеш сообщений и legacy-пагинацию; открытие из чанков, ленивая валидация видимых чанков через `validateChunk`, прокрутка по чанкам и пакетный `GetMessageReadStates` не подключены к UI. Realtime-события (`newMessages`, `messageEdited`, `messageDeleted`) не вызывают `invalidate`: они несут `chat_id` без типа чата, а ключ `HistoryChatKey` требует тип. Новые сообщения пока подтягивает follow-окно координатора.

Проверки: JVM-тесты `core` покрывают страницы, продолжения, reset, инвалидацию, ревалидацию и координатор; тест `MessageHistoryHubTest` покрывает фильтр каталога. Room-хранилище и миграция не запускались на устройстве, UI не проверялся.
