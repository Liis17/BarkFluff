# Тестирование

Parent: [[Index]]

## Где находятся проверки

Backend unit/integration проекты находятся в `Tests/BarkFluff.*.Tests/` (проекты `.csproj`). Тесты выполняются только в PR в `nightly` (`.github/workflows/ci.yml`); PR в `dev`/`master` проверяют лишь ветку-источник, push в ветки тесты не повторяет. Job `changes` выбирает затронутые наборы через `.github/scripts/pr_tests.py`. Backend и Windows тесты выбираются по графу зависимостей test-проектов: `ProjectReference` транзитивно и файлы из MSBuild items (`Protobuf`, `Compile`, `Content` и др.) вне папки проекта. Backend-набор запускает только test-проекты, которые собираются из изменённых путей, плюс общий `BarkFluff.GrpcServer.Tests` (Beacon/WebServer без своих тестов — только он); Windows-набор — если изменённый путь входит в зависимости Windows test-проектов или лежит в `Windows/`. Android и macOS не используют `Shared/` (у них свои копии `.proto`): Android выбирается по `Android/`, legal-markdown WebServer и `Docs/bft` (векторы BFT читают и Android-тесты), macOS — только по `Mac/`. Пути без известного test-проекта под `Backend/`, `Shared/`, `Docker/`, `Tools/` и т. п., а также `global.json`, `.props/.targets`, `.dockerignore` запускают все backend-тесты; сам механизм выбора (`ci.yml`, `pr_tests.py`, `ci_plan.py`) — все наборы. Docs-only PR выполняет выбор и итоговый check без сборок приложений. Ручной запуск `ci.yml` с `mode: tests` запускает все наборы. Diff берётся между synthetic PR merge и его первым родителем (`checkout fetch-depth: 2`), без несвязанных изменений целевой ветки.

`Tests/BarkFluff.Builder.Tests/` — тестовый проект `net10.0` для модели, генераторов, валидации, записи/повторного открытия конфигурации и guard-проверок против дрейфа Docker/nginx и Lognara agent. `Tools/` и этот проект выбирают backend-набор в `.github/scripts/pr_tests.py`, а пути Builder — ещё и набор `builder`: тесты на Windows и проверку сгенерированных примеров на Ubuntu в `ci.yml`; детали — [[Tools/Builder|BarkFluff Builder]].

`Tests/BarkFluff.Status.Tests/` проверяет классификацию readiness, SPKI-пин и HTTPS/HTTP/2 через Kestrel на localhost (самоподписанный сертификат — только экспортируемый PFX, эфемерный ключ на Windows не работает для SChannel), SQLite-батчи и идемпотентность, смену суток, пропуски слотов, конфигурацию и отсутствие адресов в публичном отчёте. Smoke `Docker/nightly/status/smoke/` выполняется в CI-job `status-docker` и не запускается локально без Docker.

`Tests/BarkFluff.Bft.Tests/` проверяет общие протокольные примитивы и `Docs/bft/bftv1-vectors.json`; `.csproj` копирует fixture из репозитория в test output. `Docs/bft/generate_vectors.py` генерирует этот файл.

`Tests/BarkFluff.BftProxy.Tests/` проверяет Exit/Relay через loopback TCP, TLS, HTTP и gRPC: handshake/pending limits, активные туннельные лимиты, ротацию ключей, мультиплексированные запросы, forwarding заголовков и освобождение Relay соединений по `ManualTimeProvider`. Четыре теста намеренно ждут по 9 с реального времени для проверки длительных HTTP/gRPC потоков; общая коллекция запрещает их параллельный запуск, то есть добавляет не менее 36 с к этому набору CI, кроме обычной сборки и тестов. Оба BFT test project входят в backend-набор PR в `nightly`.

`Tests/BarkFluff.Nginx.Proxy.Tests/run-matrix.ps1` — отдельная PowerShell trust/rate-limit матрица для production Nginx конфигурации: источники Exit/direct, корректный/неверный секрет и валидность IP проверяют фактические forwarded headers и rate-limit keys. Это не `.csproj`, поэтому общий `test-backend.yml` его не обнаруживает. Windows mode скачивает официальный nginx for Windows во временный каталог; Docker mode использует только временные compose-имена и требует работающий Docker daemon.

Выбранный reusable `test-backend.yml` обнаруживает все backend-проекты и запускает каждый отдельной matrix job; Windows-проекты исключаются по Windows TargetFramework. PostgreSQL 16 в service container включает Messages search и Developers concurrent seed через соответствующие env; рабочие БД не используются.

`test-clients.yml` запускает Windows test projects на Windows, Android JVM tests (`:core:testDebugUnitTest`, `:app-v1:testNightlyDebugUnitTest`) и UI checker на Ubuntu, BFNetworking и BFCore Swift tests на macOS 26. Android instrumented tests с эмулятором, iOS UI и Linux Qt в этот набор не входят. `test-scripts.yml` запускает Python CI helper tests и JavaScript-тесты Web/AdminPanel. TRX и Android XML сохраняются как artifacts.

Private-chat reliability coverage: `PrivateChatTimelineTest` проверяет точный порядок `(sentAt seconds, nanos, id)`, ID deduplication, late-history/edit/delete merge, server tombstone против ранее показанного cache plaintext, неизменность раннего снимка во время незавершённого render и видимый incoming read cutoff с coalescing/retry по active period. Те же controllable page/scroll gates упражняют `PrivateHistoryPagination`: цепочку all-deleted server pages до live строки, начальную и последующую ошибку RPC с cache fallback, повтор сервера после восстановления сети, раздельные cursors, строгий progress, очистку mixed cursors при revoke, отклонение позднего server page после revoke и остановку на повторяющемся cursor. Commit-barrier тесты проверяют, что drag после планирования BOTTOM/TARGET отменяет принудительную прокрутку, новые строки остаются в timeline, отсутствие drag сохраняет scroll action, а drag до следующего layout запрещает устаревшее anchor restore. `PrivateChatSearchKeyInstrumentedTest` также проверяет guarded decrypt до и после Forget. `ChatCacheRepositoryClearTest.privateCachePagesTraverseEveryMessageByIdBeforeAndAfterSearchTarget` проверяет полный обход cache страниц и движение after-ID cursor. `EncryptedMessagesStorageTests` покрывает равные timestamp и отсутствующий anchor на InMemory; `EncryptedMessagesStorageRelationalTests` использует SQLite для проверки EF translation, anchor inclusion, лимита 50 на сторону и одинаковых timestamp. Это не проверка PostgreSQL-плана.

Android instrumented-тесты локально компилируют как артефакт (`:app-v1:assembleStableDebugAndroidTest`) и прогоняют только с подключённым эмулятором/устройством (`connectedStableDebugAndroidTest`). Задачи именуют с flavor: короткие `compileDebugKotlin`/`testDebugUnitTest`/`assembleDebug` неоднозначны из-за dev/nightly/stable, на Windows обёртку запускают через gradlew.bat (gradlew падает из-за CRLF). Выборочная очистка кеша покрыта `app/src/androidTest/java/com/barkfluff/client/cache/ChatCacheRepositoryClearTest.kt`: clearHistoryCache/clearSecretHistory с переоткрываемостью БД по ключу, wipeAll(scope) с изоляцией аккаунтов/серверов, ожиданием upsert (flushAll/clearAfterSent), сохранением более нового редактирования, ComposerAttachmentStore.clearScope и clearOutgoingKeepReads с сохранением exact/range read queues и SENT-строк; exact-read кейсы проверяют дедупликацию, частичное уменьшение только доказанного первого unread ID, первый RPC ack и повторный `ReadBy` после перезапуска без второго декремента, owners после Room hydration, rollback/reject относительно полного server snapshot и snapshot-save гонку. OutgoingMessageQueueTest проверяет перепланирование worker после cancelPendingOutgoing, batch внутри одного чата, конечный бюджет, retry/permanent rejection и удаление pending IDs во время ожидания авторизации. ChatCacheRepositoryClearTest удаляет тестовую БД: запускай его отдельным instrumentation-процессом от тестов, использующих singleton cache приложения. `AndroidUiCheckerTest` использует `py -3` на Windows и `python3` на остальных ОС; эквивалентная самостоятельная команда — `py -3 Android/tools/check_android_ui.py` (скрипт не зависит от CWD и использует только stdlib).
`Android/core/src/test/java/com/barkfluff/client/utils/ScopedMediaFileCacheTest.kt` проверяет scoped LRU, legacy-файлы без владельца, атомарное скачивание, уборку собственных `.part`, точное совпадение oversize-файла по file ID/scope и eventual trim. `MediaSessionGateTest.kt` проверяет legacy-восстановление, close до первой активации, блокировку старой Identity-проверки, same-scope повторную авторизацию, stale grant и scope-изоляцию. `OfflineMediaFileStoreTest.kt` проверяет восстановление после пересоздания store, одинаковые file ID в разных scope, остановку сохранений ниже занятого лимита, отсутствие stale setLimit-публикации и гонки save/remove/clear. App JVM `MediaSessionRestoreTest` проверяет пользователя и endpoint, `ScopedAttachmentUrlCacheTest` — 404 retry только для совпадающей URL/сессии, а `OfflineMediaShareFileTest` — scoped cleanup и истечение TTL с отзывом URI grant.

Целевые команды: `./gradlew :core:testDebugUnitTest --tests com.barkfluff.client.utils.ScopedMediaFileCacheTest --tests com.barkfluff.client.utils.MediaSessionGateTest --tests com.barkfluff.client.utils.OfflineMediaFileStoreTest`, затем `./gradlew :app-v1:testNightlyDebugUnitTest --tests com.barkfluff.client.utils.MediaSessionRestoreTest --tests com.barkfluff.client.utils.ScopedAttachmentUrlCacheTest --tests com.barkfluff.client.utils.OfflineMediaShareFileTest --tests com.barkfluff.client.utils.ExpiredFileUrlRefresherTest`.

`VisibleReadReceiptPolicyTest` проверяет захват только видимых adapter-позиций при STARTED lifecycle, пропуск структурных строк, фильтрацию неподтверждённых/своих/push-preview/read-by сообщений, точное владение локальной badge-дельтой и исключение исходящих `ReadBy`. `ChatListRealtimeMergeTest` покрывает exact ID, двойной `ReadBy`, rejection на новом серверном baseline, фильтрацию старого scoped replay, скрытые regular/private чаты при добавлении страницы и сохранение возможных unread.

`PendingChatReadRangeDaoTest` checks cutoff coalescing and stale completion; migration instrumentation covers Room v5→v6, v6→v7, v7→v8, v8→v9 v9→v10 and v10→v11, preserving pre-existing exact-read rows with zero local delta/flag/ack defaults. `FederatedFirstMessageCacheTest` validates both direct 9→10 and 8→9→10 upgrades, retaining cached drafts and read journal entries while adding federated chat columns and first-message storage. `UserBadgeMigrationTest` validates 6→7→8 while preserving drafts, badge cache and the default active peer status, and separately validates upgrade from the already-installed nightly v7 while preserving badge rows. `MessageNotificationTest` covers scoped actions, extras/history roundtrip, hash/legacy collision safety, bounded sender icons, late event/avatar merge, reply/read persistence failures and cold/warm/foreign-scope navigation. `ColdNotificationScenarioTest` covers reply/read-range recovery after process death and independent read retry. Compile/assemble does not execute these instrumented scenarios.
`CachedMessageSearchDaoTest` checks literal substring matching (including `%`, `_`, backslash, quotes, Cyrillic case/ё, sigma, and emoji), visible-chat and push-preview exclusion, server-compatible author/date/attachment filters, scope isolation, bounded paging, cache replacement/deletion, and keyset query plans at volume. `ChatCacheSearchIndexMigrationTest` verifies v11→v12 keeps stored payload and leaves legacy rows nullable for bounded keyset backfill; it also checks persisted regular/private visibility, edit-version metadata, and message-delete tombstones across database reopen. `ChatCacheRepositoryClearTest` covers a stale chat snapshot arriving before backfill. `ChatCacheSearchVisibilityTest` covers hidden regular/private chats, realtime and snapshot witnesses, deletion of the restoring message, scope-safe regular/private ID spaces, edit-before-stale-new, delete-before-stale-new, and cache-only target windows. `CachedMessageMutationMergeTest` checks `editedAt` ordering and preservation of optimistic regular `readBy`; private ciphertext remains opaque while selecting the newest edit. `ChatCacheMessageEditVersionClearTest` checks durable regular/private edit ordering across history clear and repository reopen, legacy payload recovery on first clear, equal/newer edits, duplicate IDs in a batch, and metadata removal by clearAll. `PrivateChatSearchKeyInstrumentedTest` checks remembered-key access after repository recreation and revocation by forget key/forget all. `CachedMessageIndexTest` checks shared Unicode fold and private chronological windows with nanosecond timestamps and out-of-order IDs. `MessageSearchViewModelTest` covers unsupported-node/online-RPC fallback state, recovery, scope/key invalidation, cancellation, mutation between scan and publish, and pending-index completion. Build commands are `:app-v1:testNightlyDebugUnitTest`, `:core:testDebugUnitTest --tests com.barkfluff.client.crypto.PrivateChatDraftCryptoTest`, `:app-v1:assembleNightlyDebug`, `:app-v1:assembleNightlyDebugAndroidTest`, `:app-v1:assembleStableDebugAndroidTest`, and `:core:assembleDebugAndroidTest`. Instrumented scenarios are compiled in AndroidTest artifacts and require Android runtime to execute.

Защищённые черновики покрывают сценарии protected draft restart/device/session binding, rollback cleanup без отзыва живого lease, durable source generation до ACK и после repository recreation, ожидание delayed ACK при reopen, условная очистка только отправленного поколения, сохранение более нового редактирования и fencing cleanup во время RPC. `ProtectedChatDraftMigrationTest` проверяет v10→v11 и сохранность синхронизируемых черновиков. App JVM `ProtectedChatDraftWriteQueueTest` проверяет запись после уничтожения Activity, coalescing изменений, snapshot flush перед RPC, ACK barrier после ответа, блокировку повторного send по ключу/binding/epoch/generation и release marker после ошибки с сохранением поколения при reopen; `SecretSendOutcomeTest` проверяет очистку подтверждённой версии до задержанного refresh и при отмене ожидающего caller. Core Secret/Signal instrumentation компилируется через `:core:compileDebugAndroidTestKotlin` и требует Android runtime для запуска.

`Android/Barkfluff.Client.Android/app/src/test/.../cache/UserBadgeRepositoryTest.kt` управляет задержкой ответа fake gateway и проверяет, что refresh, начатый до смены primary, не перезаписывает успешный выбор. `Tests/BarkFluff.Users.Tests/Host/UsersApiServiceBadgeTests.cs` проходит через Host-маппинг и handler и проверяет выдачу всех назначенных активных бейджей при пропуске optional limit.

## Android app lock

Локальная блокировка Android покрыта JVM-тестами `AppLockPolicyTest`, `AppLockEntryPolicyTest` и `AppLockAuthenticationFlowTest`: интервалы по monotonic elapsed time, холодный старт, scope/device/session/boot grant, границы public/call/protected entry points и одиночное завершение системной проверки. `AppLockWindowPolicyTest` проверяет реальные Activity-классы: уведомление с подтверждением защищено, а call и public Activities остаются исключениями. `AppLockWindowCoordinatorTest` проверяет синхронное покрытие нескольких окон, повторный focus и видимость только реально started lock Activities; `AppLockResultLifecycleOwnerTest` ограничивает ActivityResult callback одновременным lifecycle Activity и Fragment и удерживает callback ниже STARTED при lock. `DeferredCreateTeardownTest` воспроизводит снятие deferred marker внутри `super.onDestroy` и проверяет пропуск cleanup неинициализированного контента; `AppLockDeferredTeardownInstrumentedTest` закрывает настоящие deferred `MediaEditorActivity` и `QrScannerActivity`. `AppLockLifecycleInstrumentedTest` проходит через production controller/window cover, проверяет блокировку input/accessibility, безопасный Bundle, encrypted ActivityResult payload и сохранение URI/caption/grant при deferred restore. `PendingActionExecutionGateTest` управляемым барьером проверяет единственное исполнение одного pending ID и освобождение claim после ошибки/отмены. `OutgoingMessageQueueTest` проверяет стабильную идентичность notification reply при конкурентном подтверждении и повторе после пересоздания queue. `MessageNotificationTest` проверяет user-tapped Activity route, scope invalidation, скрытие и восстановление уже показанного reply confirmation при re-lock, отсутствие outbox записи после отмены и durable enqueue с pending ID только после подтверждения. `BftProxyBackupRulesTest` проверяет исключение secure app-lock preferences и local settings из cloud backup и device transfer. `AppLockPersistenceInstrumentedTest` покрывает encrypted reboot grant, отказ повреждённой записи, ограниченный snapshot уведомления и redaction MessagingStyle/history/RemoteInput/publicVersion; instrumented tests требуют Android runtime. Команды:

`AppLockLifecycleInstrumentedTest` повторно defer-ит тот же full snapshot, проверяя что сохранённые экранные поля не заменяются безопасной оболочкой; `AppLockDeferredTeardownInstrumentedTest.actualDeferredEditorsCanSaveStateBeforeTheirBindingsExist` пересоздаёт реальные image/video editor Activities до инициализации binding. `NotificationActionViewModelTest` проверяет single-flight во время config recreation и uncertain process-death результат без повтора.

```bash
./gradlew :app-v1:testNightlyDebugUnitTest
./gradlew :app-v1:assembleNightlyDebug
./gradlew :app-v1:assembleNightlyDebugAndroidTest
./gradlew :core:testDebugUnitTest
python3 tools/check_android_ui.py
```

Instrumentation compile не проверяет системный BiometricPrompt, lifecycle/Recents на реальном устройстве или восстановление карточек через NotificationManager. Runtime smoke требует отдельного тестового Android устройства; он не заменяется unit tests или APK сборкой.

## Android performance

Измерительная инфраструктура относится к Android V1 (`:app-v1`) и запускается на физическом Pixel 10 Pro с тестовым аккаунтом и одним длинным чатом. Эмулятор не используется. Сборка не запускает задачи установки или подключения к устройству; оба perf-скрипта требуют `--serial` и `--expect-model`, проверяют состояние и модель перед командами замера и всегда добавляют выбранный serial к `adb`.

Локальная проверка на Windows из корня репозитория:

```powershell
py -3 -m unittest discover -s Android/tools/perf -p "test_*.py"
py -3 Android/tools/perf/capture_power.py --help
py -3 Android/tools/perf/run_benchmark.py --help
py -3 Android/tools/check_android_ui.py
```

Первый прогон выполняй в `Android/`:

1. Собери app и instrumentation APK.
2. Установи их в режиме `--install-only`; если появится `INSTALL_FAILED_UPDATE_INCOMPATIBLE` из-за CI-подписи уже установленного приложения, один раз удали ту установку вручную и повтори шаг.
3. Выдай `POST_NOTIFICATIONS`, войди в тестовый аккаунт и открой длинный чат вручную.
4. Запусти полный Macrobenchmark два раза подряд. После каждого запуска должен открываться авторизованный список без повторного входа.

```powershell
.\gradlew.bat :app-v1:assembleNightlyBenchmark :benchmark:assembleBenchmark
py -3 tools/perf/run_benchmark.py --serial <serial> --expect-model "Pixel 10 Pro" --install-only
adb -s <serial> shell pm grant com.barkfluff.nightly android.permission.POST_NOTIFICATIONS
py -3 tools/perf/run_benchmark.py --serial <serial> --expect-model "Pixel 10 Pro"
```

Не очищай данные приложения: прогоны используют сохранённый логин.

Полный запуск из `Android/`: `py -3 tools/perf/run_benchmark.py --serial <serial> --expect-model "Pixel 10 Pro"`; `--class` запускает один benchmark-класс. Макробенчмарки покрывают холодный старт, открытие чата и прокрутку в режимах `CompilationMode.None` и `Partial` с тремя итерациями прогрева.

Перед каждой итерацией открытие и прокрутка продолжают работу с видимого списка чатов, возвращаются из открытого чата или заново запускают приложение при неизвестном состоянии; финальное ожидание `chatTitle` сохраняет понятную ошибку для незалогиненного аккаунта.

`run_benchmark.py` сохраняет результаты и завершает работу с ошибкой при `FAILURES!!!`, сбое instrumentation или отсутствии финальной строки `OK (...)`, даже когда `am instrument` вернул код 0.

`BF:appToChats` заканчивается на первом реальном чате, `BF:chatOpen` — на первом непустом списке сообщений, а `BF:onlinePing` остаётся async-секцией. Трейсы отдельных итераций Macrobenchmark находятся в его `build/outputs`; скачанные отчёты и логи — в `Android/tools/perf/out/<timestamp>/`.

Энергозамер запускается из `Android/` командой `py -3 tools/perf/capture_power.py --serial <serial> --expect-model "Pixel 10 Pro" --trace-processor "C:\Tools\Perfetto\trace_processor_shell.exe"`. По умолчанию записываются 60 секунд прогрева, 10 минут замера и 30 секунд запаса; SQL-анализ использует ровно `minutes * 60` секунд начиная с `trace_bounds.start_ts + warmup`. Без trace processor анализ получает статус `NOT_RUN`; трейс всё равно сохраняется. `summary.json`, сырой Perfetto trace и справочный `batterystats.txt` остаются в папке прогона. При ошибке анализа, ошибках trace processor или потерях данных команда завершается с ненулевым кодом.

Для энергетических выводов используй только аппаратные power rails (ODPM), сравнивая подсистемы, в первую очередь модем/радио. Батарейные счётчики Perfetto и `batterystats` при USB-подключении — справочные данные. Во время сценария выключи Wi-Fi, оставь мобильную сеть, включённый экран и приложение на списке чатов; те же действия можно измерить Android Studio Power Profiler. Число завершённых `BF:onlinePing` — диагностическая метрика: ожидаемый порядок `600 / (3 + средняя длительность RPC в секундах)`, обычно меньше 200; незавершённых ping-секций быть не должно. Debug-сборка StrictMode только пишет нарушения в лог: `adb -s <serial> logcat -s StrictMode:D`.

## Android PQXDH

`Android/core/src/androidTest/java/com/barkfluff/client/repository/PqxdhHandshakeInstrumentedTest.kt` использует настоящий libsignal JNI и production `PrekeyBundle.toLibsignal()` mapping: handshake/reply после повторного открытия store, optional EC one-time key, Kyber one-time и last-resort fallback для разных sender devices, отказ malformed/signature-invalid bundle, replay tuple и rollback failed decrypt. SecretChat сценарии проверяют prekey до invite и replay одного ciphertext под новым server ID для EC и Kyber-only вариантов, повтор PreKey после зашифрованного ответа отдельно от обычного SignalMessage после ответа, legacy accepted send при metadata v3 без binding с сохранением inviteIds, смену активной сессии на archived при расшифровке обычного SignalMessage B→A, открытый flow при server acceptance, обычный ratchet, повторное открытие store и сохранность исходного `initialEnvelopeHash`/обеих начальных историй на crossed invites. `ActiveSessionBindingTest` покрывает wire parsing pinned storage.proto, выбор только current session, пропуск неизвестных полей и fail-closed на неоднозначных/обрезанных записях. `Android/core/src/androidTest/java/com/barkfluff/client/crypto/PrekeyManagerInstrumentedTest.kt` покрывает stable registration/replenishment retry, подтверждение marker через own status, старый сервер, serialized bootstrap, rotation/retention, legacy identity/session migration, lost-ack rotation с reopen и отклонением несовпадающего ключа, no-change status RPC count и logout во время upload. `BarkFluffSignalStoreInstrumentedTest.kt` проверяет rollback с reopen после прерванной операции и сохранение старого snapshot плюс fail-closed поведение при отклонённом durable commit. Repository instrumentation дополнительно покрывает initial history handoff, прерывание после cache upsert до replay marker, delayed invite, pending accept RPC retry, expiry/reinvite с тем же chat ID, отсутствие resurrection после clear и logout во время bundle fetch/handoff, scrub pending initial при reject/reinvite с сохранением старого invite ID, ack вне history lock и восстановление после сбоя crypto scrub при clear. Store test проверяет failed cleanup/retry без credentials, изоляцию другого scope, очистку unmigrated legacy-файлов при пустом и null scope и независимый retry каждой записи журнала. JVM-тесты app (`CryptoExitSequenceTest`, `SecretSendOutcomeTest`) проверяют gating REJECTED/UNAVAILABLE, завершение logout после отмены и очистку подтверждённой версии до refresh; `ProtectedChatDraftEditorStateTest` и `ProtectedChatDraftWriteQueueTest` покрывают гонки редактора/очереди; `ChatCacheRepositoryClearTest` — сохранность исходного поколения до ACK, reopen после успеха/отказа и условную очистку только отправленной версии. Эти instrumentation tests требуют Android runtime; compile или assemble не доказывает, что JNI сценарии прошли.

Сборка и выборочный запуск на изолированном instrumentation target из `Android/`:

```powershell
.\gradlew.bat :core:assembleDebugAndroidTest
adb devices -l
.\gradlew.bat :core:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.barkfluff.client.repository.PqxdhHandshakeInstrumentedTest
```

Для двухустройственного smoke нужен отдельный dev Users/Messages/Updates backend с поддержкой PQXDH и два disposable Android устройства/эмулятора, авторизованных в тестовых аккаунтах. Собери `:app-v1:assembleNightlyDebug`, установи один и тот же build на оба устройства, включи `secretChatsEnabled` в Testing Settings (переключатель запускает bootstrap; без него bootstrap, retry и invite UI выключены), войди в отдельные аккаунты, дождись регистрации обоих prekey pools, затем на A создай secret chat к device B. На B явно прими приглашение; проверь доставку начального текста и двусторонних сообщений, force-stop/reopen обоих клиентов и повторный обмен. Для last-resort пути в изолированной среде исчерпай Kyber one-time pool перед новым приглашением; не выполняй этот шаг на production или рабочем аккаунте. Build и instrumentation compile проверяют клиентские границы, но только этот smoke проверяет реальные gRPC streams, Users status/fetch и Messages accept/send между устройствами.

Единый PR check `Tests passed` выполняется с `always()`: выбор должен завершиться успешно, каждый выбранный набор — иметь `success`, каждый невыбранный — `skipped`. Ошибка выбора, failure/cancellation или неожиданный skip блокируют merge. Для нескольких клиентских платформ используется matrix с `fail-fast: false`. Правило GitHub требует отдельной установки; порядок — [[Architecture#Развёртывание и CI]]. Для PR в `dev`/`master` наборы не выбираются, и gate требует только успеха `guard` (ветка-источник). Push-сборки тестов не повторяют: в `nightly` код попадает только через этот gate. Beacon/WebServer не имеют собственного test project; их покрывает только GrpcServer, это не тесты бизнес-логики этих сервисов.

```bash
dotnet test Tests/BarkFluff.Messages.Tests/BarkFluff.Messages.Tests.csproj
```

Для .NET нужен SDK из `global.json`. Клиентские проверки находятся в собственных деревьях; точки входа — [[Clients/Android-FileIndex]], [[Clients/macOS-ProjectMap]], [[Clients/iOS-ProjectMap]], Windows/Web-заметки.

## Swift auth tests

- `swift test --package-path Mac/Barkfluff/Packages/BFNetworking` — `SignInMappingTests`: Identity status/trailer, отмена Task/смена endpoint, wire enum, challenge reference и валидность токенов.
- `swift test --package-path Mac/Barkfluff/Packages/BFCore` — `SignInFlowTests`: challenge/recovery, polling с управляемыми async boundaries, retry Complete, resend cooldown с часами, гонки QR/challenge и откат реального AuthService при отмене во время saveTokens/loadCurrentUser.
- В BFCoreTests `MacLoginViewModel.swift` — относительный symlink на production LoginViewModel; `MacLoginViewModelTests` компилирует и проверяет реальные login actions и переход в main с тестовым AppCoordinator, включая Telegram polling и потерянный Complete. Это не сборка всего приложения и не UI/snapshot тест SwiftUI LoginView. Полная macOS сборка остаётся отдельной проверкой.

## Базы данных и ограничения провайдеров

Продакшн доменные БД используют PostgreSQL/Npgsql. EF InMemory не доказывает корректность SQL, транзакций, concurrency, `ExecuteDelete` и PostgreSQL operators. Выбирай provider по проверяемому поведению:

| Проверка | Источник и provider |
|----------|--------------------|
| Files storage/relational queries | `Tests/BarkFluff.Files.Tests/TestHelper.cs`: SQLite in-memory, открытое соединение и `EnsureCreated` |
| Messages обычные handler-тесты | `Tests/BarkFluff.Messages.Tests/TestHelper.cs`: EF InMemory |
| Messages transactional outbox | `Tests/BarkFluff.Messages.Tests/Persistence/MessagesStorageOutboxRelationalTests.cs`: SQLite; dispatcher unit tests используют InMemory/fakes |
| Messages encrypted-history pagination | `Tests/BarkFluff.Messages.Tests/Persistence/EncryptedMessagesStorageRelationalTests.cs`: SQLite relational translation; отдельного PostgreSQL fixture для этой пагинации нет |
| Messages read-range concurrency/outbox | `Tests/BarkFluff.Messages.Tests/Persistence/MessagesStorageReadPostgresTests.cs`: `BARKFLUFF_SEARCH_POSTGRES`, disposable PostgreSQL; concurrent range reads, rollback, persisted retry и приоритет NewMessage |
| Users handler-тесты | `Tests/BarkFluff.Users.Tests/TestHelper.cs`: EF InMemory |
| Users device concurrency | `Tests/BarkFluff.Users.Tests/Features/Devices/DevicesStorageConcurrencyTests.cs`: SQLite с несколькими соединениями |
| Users deletion claim concurrency | `Tests/BarkFluff.Users.Tests/Features/Prekeys/PrekeyPostgresTests.cs`: `BARKFLUFF_PREKEY_POSTGRES`, disposable PostgreSQL; concurrent account deletion claims and idempotent cleanup state |
| Users trigram search status filter | `Tests/BarkFluff.Users.Tests/Features/Search/SearchUsersServerPostgresTests.cs`: `BARKFLUFF_PREKEY_POSTGRES`, disposable PostgreSQL; `similarity()` и набор статусов до пагинации и total |
| Identity account deletion worker | `Tests/BarkFluff.Identity.Tests/Infrastructure/AccountDeletionWorkerTests.cs`: mocked Redis lease and service RPCs, SQLite for transactional identity cleanup and retry after Identity/Files/Bots failures |
| Bots account restriction and deletion | `Tests/BarkFluff.Bots.Tests/Consumers/AccountRestrictionTests.cs`: SQLite-backed status reconciliation/consumer idempotency and repeated owner deletion |
| Messages PostgreSQL search | `Tests/BarkFluff.Messages.Tests/Persistence/SearchMessagesPostgresTests.cs`: `BARKFLUFF_SEARCH_POSTGRES`, disposable DB и право CREATE DATABASE |
| Messages chat search/visibility | `Tests/BarkFluff.Messages.Tests/Persistence/ChatsStorageChatSearchPostgresTests.cs`: `BARKFLUFF_SEARCH_POSTGRES`, disposable DB; visibility, pending private invites, hidden/secret/non-member chats, literal wildcard/Unicode match and UUID keyset paging |
| Users chat peer matching | `Tests/BarkFluff.Users.Tests/Features/Search/MatchChatPeersPostgresTests.cs`: `BARKFLUFF_PREKEY_POSTGRES`, disposable DB; bounded candidate batches, literal wildcard/Unicode matching, active/draft/deactivated masking and bot matching |
| Developers concurrent seed | `Tests/BarkFluff.Developers.Tests/PostgresConcurrentSeedTests.cs`: `DEVELOPERS_TEST_POSTGRES`; инфраструктура — `TestInfrastructure.cs` |

Web script tests include `test-api-chat-search.js`, `test-mobile-navigation.js`, and regressions in deep-link, search, private-chat-ui, send-queue and service-worker-push; `.github/workflows/test-scripts.yml` runs every `test-*.js`. PostgreSQL integration-тесты условно пропускаются без соответствующих env; backend CI предоставляет обе переменные через изолированный PostgreSQL service. Их отсутствие в локальном прогоне не означает проверенную PostgreSQL-семантику. SQLite полезен и для Messages/Users, но не заменяет PostgreSQL-specific raw SQL.

`Tests/BarkFluff.Users.Tests/Features/Prekeys/PrekeyPostgresTests.cs` использует `BARKFLUFF_PREKEY_POSTGRES` как admin connection к disposable PostgreSQL с правом `CREATE DATABASE`; каждый сценарий создаёт и удаляет собственную тестовую БД. Набор проверяет конкурентный fetch, Kyber exhaustion/fallback, tombstone re-upload/conflicts для обоих пулов, регистрацию и replacement с повторным использованием consumed IDs обоих пулов под новой identity, fetch-races, own-device status/ownership, cascade deletion и upgrade старой Users-схемы. `.github/workflows/test-backend.yml` передаёт эту переменную из того же изолированного PostgreSQL 16 service. Без неё эти integration-тесты пропускаются; InMemory не доказывает блокировки, `UPDATE ... RETURNING` и миграцию PostgreSQL.

## Известные ограничения

- `Tests/BarkFluff.Users.Tests/Features/Prekeys/FetchPrekeyBundleQueryHandlerTests.cs` содержит явно пропущенный кейс: EF InMemory не выполняет raw SQL `UPDATE … RETURNING`. Для проверки этого поведения нужен PostgreSQL. Точный путь сверять по дереву тестов при переносе feature.
- `MarkAsReadCommandHandlerTests` в Messages — обычные активные unit tests без PostgreSQL Skip. Наличие unit tests само по себе не доказывает полный relational путь.
- Redis/MassTransit/gRPC проверки используют mocks/fakes; для каждого теста различай проверку доменной логики и реального транспорта. Moq требует виртуальных перехватываемых методов; нельзя объяснять каждый сбой этим ограничением без воспроизведения.
- GrpcServer Lognara-тесты меняют общие `Console.Out/Error`, `Log.Logger` и Serilog SelfLog; коллекция `Process logging` с `DisableParallelization` изолирует их от остальных тестовых хостов процесса.
- Карты компонентов описывают значимые тестовые области, а не процент покрытия. Отсутствие Skip или наличие test project не означает полноту покрытия.

## Проверки вспомогательных инструментов

Без отправки сообщений, публикации образов и обращения к production:

```bash
python3 .github/tests/test_docker_version.py
python3 .github/tests/test_client_version.py
python3 .github/tests/test_send_telegram.py
python3 .github/tests/test_project_references.py
python3 .github/tests/test_pr_tests.py
```

Наборы проверяют version promotion/pagination/error paths и Telegram helper через локальные фикстуры, точное совпадение регистра `ProjectReference` с путями Git, выбор PR-наборов, shallow merge diff и обработку результатов gate. Для PowerShell-кейсов WinUI нужен `pwsh` или `TEST_PWSH`; пропуск такого кейса сообщай отдельно. Эти команды не заменяют сборку приложений. Детали CI — [[Architecture]].
