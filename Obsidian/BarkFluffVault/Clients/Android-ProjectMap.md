# Android — карта проекта

Parent: [[Clients/Android]]

Эта заметка показывает, как связаны основные точки входа и модули. Обзор контрактов и инвариантов — [[Clients/Android]]; перечень областей кода и тестов — [[Clients/Android-FileIndex|Android-FileIndex]].

Для краткости app/… обозначает Android/Barkfluff.Client.Android/app/src/main/java/com/barkfluff/client/…, core/… — Android/core/src/main/java/com/barkfluff/client/…. Пути Gradle, manifest, resources и proto указаны от корня репозитория.

## Gradle-модули

| Путь | Ответственность |
|---|---|
| Android/settings.gradle.kts | Единственный Gradle root; подключает :core и :app-v1 |
| Android/core | gRPC/proto, gateway contracts/adapters, security, repositories и общие data utilities |
| Android/Barkfluff.Client.Android/app | V1: UI, Hilt composition root, Room cache/outbox, notifications, widgets, calls orchestration |

## Потоки

### Запуск и выбор ноды

AndroidManifest.xml → SplashActivity → WelcomeActivity при первом запуске или SelectServerActivity → LoginActivity. При наличии сессии переход идёт в MainActivity. SelectServerActivity использует ServerDiscoveryGateway: Navigator возвращает каталог и Files media origin; Beacon возвращает service endpoints. ServerInfoPrefs.applyServerInfo сохраняет актуальную конфигурацию в GlobalParam. При включённом BFT прокси выбор из Navigator отключён: Beacon вызывается по service ID 1 через `bft.internal`, а ServerInfo по-прежнему сохраняется обычным способом.

`bft://` открывает `DeepLinkActivity` и требует подтверждения в `BftProxyLinkImporter` до записи. После согласия `BftProxyManager` сохраняет ссылку и включает прокси, затем запускается выбор ноды через Beacon; если текущая редакция соглашений не принята, `restartAtNodeSelection` сначала возвращает на WelcomeActivity с обязательным согласием. ProxySettingsActivity открывается с Welcome, SelectServer и профиля; настройки переживают logout.

LoginActivity делегирует challenge-поток AuthenticationChallengeController; серверная блокировка или ожидающее удаление показываются отдельным состоянием с причиной и, для удаления, локальной датой. Ограничение refresh/FastAuth по gRPC-коду завершает сессию и возвращает на вход с понятным сообщением.

Основные исходники: Android/Barkfluff.Client.Android/app/src/main/AndroidManifest.xml, app/SplashActivity.kt, app/SelectServerActivity.kt, app/LoginActivity.kt, app/utils/ServerInfoPrefs.kt, core/domain/gateway/DomainGateways.kt.

### RPC и TLS

Activities/ViewModels → typed gateway → production gateway adapter → GrpcApiTransport / repository → GrpcClientRegistry → gRPC stub. RPC registry не передаётся UI. RealtimeService использует registry для стримов и публикует events через RealtimeGateway; app-слой подключает NotificationHelper и WidgetUpdater через RealtimeSideEffects.

MediaHttpTransport обрабатывает Files upload/download отдельно от gRPC через OkHttp. При включённом прокси `TlsTransportFactory` связывает endpoint с логическим BFT service ID, подменяет DNS на loopback и создаёт внутренний TLS `bft.internal` с pin из HELLO. `GrpcClientRegistry`, `TlsCallFactory` и HTTP pools инвалидируются по transport generation; неизвестный BarkFluff host не уходит напрямую. Только LiveKit и FCM используют явные прямые исключения. TLS политика сосредоточена в core/security/TlsTransportFactory.kt, core/security/TlsTrustStore.kt и core/security/TlsCertificateProbe.kt; процессный туннель и маршрутизация — в core/bft/BftProxyManager.kt и core/bft/BftServiceRouter.kt.

Точки входа: core/grpc/GrpcClientRegistry.kt, core/grpc/GrpcApiTransport.kt, core/grpc/TokenCoordinator.kt, core/grpc/MediaHttpTransport.kt; core/utils/VideoStreamDownloader.kt и app/media/VideoStreamSource.kt (потоковое видео); core/domain/gateway/DomainGateways.kt и core/domain/gateway/GrpcGatewayAdapters.kt; core/bft/BftProxyManager.kt, core/bft/BftServiceRouter.kt, core/security/TlsTransportFactory.kt; app/di/AppModule.kt.

### Профиль и бейджи

`ProfileFragment` открывает `BadgesSettingsActivity` для просмотра и выбора primary; `UserProfileActivity` показывает primary у имени и остальные бейджи отдельной карточкой. Оба экрана используют `UserBadgeRepository`: поток Room-кеша отображается первым, полный список пользователя затем обновляется через `UserBadgeGateway`/`GrpcApiTransport`. Успешный SetPrimaryBadge меняет флаги в `cached_user_badges` транзакционно; ошибка сохраняет текущее выделение и показывается Snackbar. `BadgeViewerSheet` общий для профиля и настроек, а Coil использует ImageLoader/OkHttp аватаров с TLS ноды и URL-ключами обоих кешей.

Основной бейдж собеседника в списках, поиске, шапке чата и группах рисует `badges/PrimaryBadgeView.kt` через in-memory кеш `UserBadgeRepository` с TTL и объединением запросов `GetUserBadges`.

Основные исходники: core/domain/model/UserBadgeInfo.kt, core/domain/gateway/DomainGateways.kt, core/domain/gateway/GrpcGatewayAdapters.kt, core/grpc/GrpcApiTransport.kt; app/BadgesSettingsActivity.kt, app/UserProfileActivity.kt, app/badges/BadgeViewerSheet.kt, app/badges/PrimaryBadgeView.kt, app/cache/UserBadgeRepository.kt, app/cache/ChatCacheRepository.kt.

### Обычный чат

MainActivity → ChatsFragment → ChatActivity. ChatActivity создаёт ChatViewModel; ViewModel управляет ChatUiState через intents/effects и делегирует историю RegularChatSession. MessageRowProjector строит immutable rows для MessageAdapter.

В обычном чате ChatActivity определяет текстовый блок и смещение при открытии меню сообщения. После закрытия меню MessageTextSelectionController включает штатное выделение в MessageTextView. При отсоединении строки контроллер хранит последний непустой диапазон, а представление возвращает обработку ссылок и жестов. MessageRowEventSink сообщает о привязке после подсветки поиска и о возврате строки из кеша. До закрытия панели current() возвращает MessageTextSelection с ID сообщения, индексом блока, полуинтервалом UTF-16 в видимом тексте блока и выделенным фрагментом. Смещения в исходном Markdown для цитаты вычисляет utils/MarkdownSourceMap.kt.

ComposerAttachmentStore сохраняет preview-файлы и metadata. ChatDraftRepository синхронизирует текстовый черновик; OutgoingMessageQueue передаёт принятый текст/media в SQLCipher outbox. WorkManager запускает OutgoingMessageWorker, который использует ChatRepository через MessageGateway/FileMediaGateway. Идемпотентность send/upload обеспечивается стабильным client operation ID.

Кнопка в списке чатов открывает `OutgoingMessagesActivity`: экран наблюдает активные записи только текущего `CacheScope`, закрывается при смене scope, показывает статус/прогресс и локализованную причину сбоя, а по тапу открывает чат по ID. Для списка используется компактный Room-запрос без путей и превью вложений. Retry атомарно переводит только `FAILED` в `QUEUED`; локальное удаление доступно до и во время `SENDING`. ACK подтверждается одной Room-транзакцией только для существующей строки с текущим SENDING lease и scope: она записывает историю и `SENT` вместе, поэтому гонку с очисткой или отменой решает порядок DB-транзакций. Удаление не обращается к серверу; если оно произошло первым, поздний ACK не восстанавливает локальные строки, а если первым завершился ACK — отмена не удаляет `SENT`.

Для ограниченного peer ChatDisplayResolver и Room сохраняют статус аккаунта; UI показывает локализованное имя и заглушку аватара. В direct-чате отключены отправка, вложения, голосовые и звонок, история остаётся доступной. UserUnavailable считается постоянной ошибкой outbox.

Основные исходники: app/ChatActivity.kt, app/ChatViewModel.kt, app/ChatStateModules.kt, app/OutgoingMessagesActivity.kt, app/chat/RegularChatSession.kt, app/adapter/MessageRowProjector.kt, app/adapter/MessageAdapter.kt, app/MediaViewerActivity.kt, app/viewer/MediaGallery.kt, app/viewer/MediaPagerAdapter.kt, app/viewer/GalleryFileSource.kt, app/drafts/ChatDraftRepository.kt, app/drafts/ComposerAttachmentStore.kt, app/send/OutgoingMessageQueue.kt, app/send/OutgoingMessagesAdapter.kt, app/send/OutgoingMessageWorker.kt, app/cache/ChatCacheRepository.kt.

### Список чатов, папки и архив

ChatsFragment получает состояние из ChatsViewModel. Действие над чатом (меню, свайп) сначала применяет оптимистичный `ChatStatePatch` через журнал `ChatListEventJournal`, затем вызывает шлюз; при ошибке откатываются только изменённые поля, а `ChatsEvent.ChatActionFailed` показывает сообщение. Чужие изменения состояния приходят из `ChatListStateChanged` и применяются тем же путём. ArchiveActivity использует собственную `ArchiveViewModel` без realtime и записи кеша и возвращает выбранный чат в ChatsFragment через результат активности (`EXTRA_OPEN_CHAT_ID`).

### Фоновые события и уведомления

BarkFluffApplication задаёт process lifecycle. RealtimeService при возобновлении поддерживает серверные стримы; FCM service обрабатывает data payload при фоне/убитом процессе. RealtimeSideEffectsImpl разделяет обработку событий и app UI побочные эффекты. Уведомления имеют receiver-ы с explicit PendingIntent; Direct Reply передаётся через scope-checked durable outbox.

Основные исходники: app/BarkFluffApplication.kt, core/grpc/RealtimeService.kt, app/notifications/RealtimeSideEffectsImpl.kt, app/notifications/NotificationHelper.kt, app/notifications/BarkFluffFirebaseMessagingService.kt, app/notifications/NotificationActionReceiver.kt, app/send/OutgoingMessageWorker.kt.

### Локальная блокировка приложения

BarkFluffApplication создаёт AppLockController до Activities. Lifecycle gate синхронно закрывает все живые защищённые окна и повторно закрывает окно при возврате фокуса; закрытие блокирует input и accessibility. Guarded Activity сохраняет вызывающую Activity и ActivityResultRegistry, а ожидающие registry payload выносит из обычного saved state в encrypted preferences по scope/device/session и восстанавливает только после unlock. Callback Fragment ждёт и lifecycle Fragment, и lifecycle Activity. Публичный onboarding и узкий экран активного звонка остаются доступны. AppLockActivity использует platform BiometricPrompt с strong biometric либо credential устройства; системная отмена оставляет экран закрытым.

Notification actions используют прямой Activity PendingIntent. Legacy receiver при обнаружении блокировки не запускает Activity: он сохраняет reply/cutoff в encrypted preferences и размещает пользовательское уведомление с Activity PendingIntent; после unlock требуется явное подтверждение. AppLockActivity visibility следует реальным lifecycle, а не попытке запуска.

Настройки по умолчанию выключены и хранятся локально для CacheScope. Фоновые интервалы используют elapsed realtime; обычный timeout требует повторной проверки после холодного старта. Режим «до перезагрузки» сохраняет зашифрованный grant, связанный с endpoint/user scope, device ID, локальным поколением входа и системным BOOT_COUNT. Logout очищает grant и скрытые снимки уведомлений. LockedNotificationSnapshotStore позволяет обновить только ещё активные карточки при разблокировке; dismissed карточки не восстанавливаются. Виджет при блокировке показывает общий экран и не запрашивает список чатов.

Опция скрытия текста уведомлений действует только пока приложение заблокировано. Android может сохранить уже опубликованный текст и снимок Recents до timer callback или следующего события/старта; точный отзыв снимка не гарантируется. API 33+ отключает снимок Recents, Android 12/12L использует FLAG_SECURE на защищённых окнах. Activity регистрируют result launcher-ы через `AppLockGate.registerActivityResult` в инициализаторах полей, до `attachBaseContext`, поэтому `AppLockGate` берёт контроллер, установленный `BarkFluffApplication`, а не `applicationContext` неприкреплённой Activity. Исходники: app/security/AppLockController.kt, AppLockGate.kt, AppLockResultLifecycleOwner.kt, AppLockWindowCoordinator.kt, AppLockWindowCover.kt, AppLockPolicy.kt, AppLockStore.kt, AppLockActivity.kt, AppLockSettingsActivity.kt, app/notifications/LockedNotificationSnapshotStore.kt, app/notifications/NotificationActionActivity.kt, app/notifications/PendingNotificationActionStore.kt, app/widget/WidgetRenderer.kt.

### Другие области

- Calls: CallsFragment → CallActivity → LiveKitCallEngine; CallsApi и события принадлежат core/calls и app/calls orchestration. Incoming-call service связывает FCM/realtime, Android Telecom и foreground UI.
- Private/E2E: `PrivateChatController` владеет cache/server/realtime лентой приватного чата, видимыми read-through receipts и двунаправленной пагинацией; `PrivateChatRepository` расшифровывает passphrase-based private messages. `SecretChatRepository` и `PrekeyManager` реализуют PQXDH/Double Ratchet через EC и Kyber prekey поля в `users_api.proto`.
- Поиск: SearchActivity → SearchViewModel/SearchScreen; ограниченные результаты показываются с локальным статусным именем и без username/аватара. Первая вкладка ChatSearchActivity совмещает до пяти глобальных пользователей и локальную выдачу чатов; переход в личный чат общий через SearchUserNavigation. ChatSearchActivity → ChatSearchViewModel/MessageSearchViewModel/ChatSearchScreen.
- Создание группы: MainActivity → CreateGroupChatActivity (шаги «фото и название» → «участники») → GroupMemberPickerAdapter/SelectedGroupMemberAdapter; кандидаты без запроса — собеседники недавних личных чатов (GroupMemberCandidates.kt), фото проходит квадратный uCrop.
- Share: внешний ACTION_SEND → ShareReceiverActivity → ShareConfirmBottomSheet → OutgoingMessageQueue.

## Границы ответственности

- ChatViewModel — внешний state/effect/intent контракт регулярного чата; ChatActivity не владеет основным timeline/composer/presence state.
- PrivateChatTimeline владеет immutable snapshots расшифрованных строк одного приватного экрана; PrivateChatController объединяет версии, server tombstones и историю перед передачей снимка в MessageAdapter. PrivateHistoryPagination ведёт раздельные server/cache cursors, выбор fallback источника, строгий progress страниц и bounded продолжение, когда страница не добавляет видимых строк.
- MessageAdapter только отображает MessageRowUi и поднимает события через MessageRowEventSink. Projector определяет rows, отдельные контроллеры загружают вложения и воспроизводят audio.
- UI/background adapters зависят от gateways, не от generated RPC stubs.
- Room v15 владеет scoped cache, AccountStatus профиля чата и `cached_user_badges`, draft/composer metadata, outbox, точным журналом прочтений, федеративным first-message draft и protected private/secret drafts. `MIGRATION_6_7` добавляет кеш бейджей, `MIGRATION_7_8` — статус peer, `MIGRATION_8_9` — per-ID metadata прочтения, `MIGRATION_9_10` — федеративную identity чатов и first-message storage, `MIGRATION_10_11` — таблицу protected drafts, `MIGRATION_13_14` и `MIGRATION_14_15` — состояние чата в списке, `folderIconKey`, `muted` и `mutedUntil`; файлы composer/outbox находятся в app-private noBackup staging.
- Clear cache (StorageSettingsActivity) — выборочный диалог с подтверждением необратимых категорий. Границы очистки, account/server scope, синхронизация черновиков и сохранение worker для pending reads описаны в [[Clients/Android#Состояние обычного чата и durable отправка|Android — durable отправка]]. Logout использует полную очистку clearAll() и остаётся источником clearedEvents.
