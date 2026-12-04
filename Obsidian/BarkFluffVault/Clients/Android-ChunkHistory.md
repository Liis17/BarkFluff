# Android — постоянная история по чанкам

Parent: [[Clients/Android]]. Серверный контракт: [[Backend/Messages-ChunkHistory-ClientGuide]]. Веб-аналог: [[Clients/Web-ChunkHistory]]. Исходники: `Android/core/src/main/java/com/barkfluff/client/history/`, `Android/Barkfluff.Client.Android/app/src/main/java/com/barkfluff/client/history/`, `.../chat/ChunkChatHistory.kt`, `.../cache/RoomMessageHistoryStore.kt`, `.../cache/MessageHistoryCacheEntities.kt`.

## Слои

`core/.../history` содержит чистую логику без Android: типы (`HistoryChatKey`, `HistoryAnchor`, `HistoryChunk`, `HistoryPageCommit`), разбор страницы `HistoryPageAccumulator` (multipart staging только в памяти), движок `MessageHistorySyncEngine` (продолжения с `expected_revision`, reset/revision/unavailable/invalidation, ревалидация чанка), координатор `MessageHistorySyncCoordinator` (один общий Sync stream, батчи до 100 чатов, follow, backoff, ожидания по чатам) и адаптер `GrpcMessageHistoryRemote` поверх `GrpcApiTransport`. `GrpcApiTransport` отвечает за `UNIMPLEMENTED` как единственный сигнал отсутствия поддержки: только он переводит клиент в `MessageHistoryUnsupportedException`. Окно, прочтения, превью ответов и маршрутизация realtime описаны ниже.

`app` содержит постоянное хранилище и жизненный цикл. `RoomMessageHistoryStore` реализует `MessageHistoryStore` для одного аккаунта (`CacheScope.id`): страница записывается одной транзакцией (хвост, сформированные чанки и курсор), tombstones и приватные слоты хранятся как сериализованные proto (`Shared.Message` / `Shared.EncryptedMessage`); ключей шифрования в кеше нет. `MessageHistoryHub` держит один координатор на активный аккаунт, отдаёт сессию экранам и переводит realtime-события в инвалидацию.

## Хранение (Room v13)

Таблицы `cached_history_chat_states` (курсор чата и `serverScopeId`), `cached_history_chunks` (заголовок чанка, `chunkId = 0` — хвост) и `cached_history_slots` (слот по sequence с payload). Ключ строки включает `scopeId`, `chatId`, `chatType`. Миграция `MIGRATION_12_13` только создаёт три таблицы и не трогает существующие строки; схема экспортируется в `app/schemas/.../13.json`. Тест миграции: `app/src/androidTest/.../cache/MessageHistoryMigrationTest.kt`. `clearHistoryCache` очищает эти таблицы вместе с остальной историей.

## Жизненный цикл аккаунта

`BarkFluffApplication` запускает `MessageHistoryHub.start()`. Хаб следит за `ChatCacheRepository.observeCurrentScope()`: смена аккаунта останавливает прежний координатор без очистки; отсутствие аккаунта останавливает его. Каталог синхронизации берётся из кеша списка чатов (`readChatList`) и включает только `REGULAR` и `PRIVATE`; секретные чаты в серверную историю не входят.

Выход (`LogoutHelper`) вызывает `stopAndPurge` для своего аккаунта до `clearAll`: координатор остановлен до удаления базы, а очистка `purgeAll` затрагивает только `scopeId` выходящего аккаунта.

## Окно истории (core)

`HistoryWindow` (`HistoryWindow.kt`) описывает диапазон слотов, выровненный по границам чанков, и признаки «старше есть» и «новее есть» относительно high water чата. Окно не выходит за 200 слотов: при догрузке с противоположного края отбрасываются целые чанки. Хвост (`chunkId = 0`) не ревалидируется: он авторитетен в sync.

`ChatHistoryTimeline` ведёт окно одного чата поверх кеша и координатора; все операции сериализованы. Открытие (`openLatest`), перечитывание после коммита (`refresh`) и `resync` ждут синхронизацию, затем ревалидируют видимые сформированные чанки по хешу. Догрузка соседнего чанка (`loadOlder`, `loadNewer`) ревалидирует только чанки, которых нет в кеше. Окно становится текущим только после успешной сборки из кеша. `RETRY` повторяет ревалидацию один раз; `NOT_FORMED` и `UNAVAILABLE` прерывают сборку.

`jumpTo` сначала ищет позицию сообщения в кеше. Если его там нет, `HistoryTargetLookup` делает ограниченный legacy-запрос вокруг ID только ради serverSequence; ответ без этого ID означает, что цели нет. Офлайн (`requireSync = false`) синхронизацию не ждут.

## Прочтения и превью ответов (core)

`HistoryReadStates` запрашивает `GetMessageReadStates` пакетами до 100 ID; при `RESOURCE_EXHAUSTED` пакет делится пополам. Ответы старого поколения (после смены аккаунта или выхода) отбрасываются. Наборы читателей объединяются монотонно: live-прочтение и ответ сервера не откатывают друг друга.

`HistoryReplyPreviews` берёт превью оригинала ответа из кеша; при промахе делает lookup. Запросы по одному ID дедуплицируются, параллелизм ограничен. Удалённый оригинал даёт превью без текста. Chunk-слот не содержит превью ответа, поэтому `replyTo` дополняется на клиенте.

## Экран обычного чата (app)

`ChunkChatHistory` (`app/.../chat/ChunkChatHistory.kt`) связывает `ChatHistoryTimeline`, `HistoryReadStates` и `HistoryReplyPreviews` для `REGULAR`-чата. `ChatViewModel` получает сессию через `MessageHistoryHub.sessionFor` и показывает окно вместо legacy-загрузки:

- открытие: сначала окно из кеша, затем синхронизация с таймаутом 15 секунд; по таймауту остаётся уже показанное окно, а если его нет, экран переходит на legacy-путь;
- прокрутка вверх и вниз догружает соседний чанк; legacy-пагинация при показанном окне не запускается;
- прочтения и превью догружаются после показа окна и перерисовывают его;
- tombstone показывается системной строкой «Сообщение удалено»;
- отправка и правка не пишут контент в окно: после отправки инвалидируется чат, а контент приходит от пересверки;
- `MessageHistoryUnsupportedException` отключает историю по чанкам до конца жизни экрана; другая ошибка снимает окно, и экран работает по legacy-пути до следующего открытия;
- без сессии аккаунта или без показанного окна работает legacy-путь.

## Realtime и инвалидация

`HistoryRealtimeRoute` переводит события в инвалидацию: `NewMessage`, `MessageEdited` и `MessageDeleted` обычного чата идут с типом `REGULAR`, `NewEncryptedMessage`, `EncryptedMessageEdited` и `EncryptedMessageDeleted` — с типом `PRIVATE`. Ревизия берётся из `history_revision` сообщения; для удаления она равна 0, что означает пересверку. Синхронизация запускается, если ревизия неизвестна или новее наблюдаемой (`historyEventNeedsSync`), поэтому событие, уже отражённое в кеше, её не вызывает.

Пока окно обычного чата показано из чанков, события о новых, изменённых и удалённых сообщениях не меняют список напрямую: контент приходит после коммита чата (`MessageHistorySyncCoordinator.committed`). Прочтения применяются сразу через `applyLiveRead`.

## Не подключено и не проверено

- Приватный чат (`PrivateChatController`) показывает прежний кеш и legacy-загрузку; в него приходит только инвалидация из хаба.
- В превью ответа из чанков не заполняется имя отправителя (`sender_name`).
- Поиск слота по `messageId` (`ChatHistoryDao.slotByMessageId`) идёт без индекса внутри префикса одного чата. Индекс не добавлен: новой схемы в этой задаче нет.
- Отправленное сообщение может появиться в окне с задержкой после пересверки.
- Legacy-кеш сообщений при показанном окне из чанков экран не пополняет.
- `ChatCacheRepository.clearAll()` не менялся: очистка истории по-прежнему идёт через `clearHistoryCache`.

Проверки: JVM-тесты `core` (60 тестов истории) покрывают окно, страницы, продолжения, reset, инвалидацию, ревалидацию, координатор, прочтения, превью и маршрутизацию realtime; `MessageHistoryHubTest` покрывает фильтр каталога. Сборка `assembleStableDebug` и тесты `app` проходят. Room-хранилище и миграция не запускались на устройстве, экран чата на устройстве не проверен.
