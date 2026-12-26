# Android — указатель по исходникам

Parent: [[Clients/Android]]

Индекс помогает перейти к нужной области, а не пересказывает каждый класс и helper. Актуальные потоки — [[Clients/Android-ProjectMap|Android-ProjectMap]]; поведение и ограничения — [[Clients/Android]]. Исходники и конфигурация — источник истины. Пакеты ниже указаны относительно Android/core/src/main/java/com/barkfluff/client/ и Android/Barkfluff.Client.Android/app/src/main/java/com/barkfluff/client/.

## Модули и конфигурация

| Область | Основные пути |
|---|---|
| Gradle root | Android/settings.gradle.kts, Android/build.gradle.kts, Android/gradle/libs.versions.toml |
| V1 UI | Android/Barkfluff.Client.Android/app/src/main/java/com/barkfluff/client |
| Shared Android core | Android/core/src/main/java/com/barkfluff/client |
| Android manifest/resources | Android/Barkfluff.Client.Android/app/src/main/AndroidManifest.xml, Android/Barkfluff.Client.Android/app/src/main/res |
| RPC schemas | Shared/BarkFluff.Proto: клиентские файлы из `sharedProtoFiles` в Android/core/build.gradle.kts |
| App Room schemas | Android/Barkfluff.Client.Android/app/schemas |

## :core

| Пакет / вход | Назначение |
|---|---|
| grpc | GrpcClientRegistry, GrpcApiTransport, TokenCoordinator, MediaHttpTransport, RealtimeService |
| domain/gateway | DomainGateways contracts, включая UserBadgeGateway, и GrpcGatewayAdapters production mapping |
| domain/auth, domain/model | Challenge controller, AuthenticationChallengeModels, AccountStatus и UserBadgeInfo с маппингом серверных статусов |
| security | TlsTransportFactory и TlsCallFactory, TlsTrustStore, TlsCertificateProbe, endpoint policy |
| bft | BftProxyManager, BftServiceRouter, BftReconnectPolicy, BftTunnel и виртуальные сокеты |
| data | GlobalParam, включая стабильные socket* endpoints, BFT service map и отдельные зашифрованные app-lock grants/snapshots |
| repository | ChatRepository, PrivateChatRepository, SecretChatRepository, SecretChatMetadataCodec (версии метаданных и миграция), SecretChatInviteRules (срок 24 ч) |
| crypto | PrivateChatCrypto, BarkFluffSignalStore, PrekeyManager |
| calls | CallsApi repository/event service |
| utils | FileCache/ScopedMediaFileCache (LRU, staging, ключи вложений), OfflineMediaStore, MediaSessionGate, VideoStreamDownloader (загрузка видео по диапазонам) |

## :app-v1

| Пакет / вход | Назначение |
|---|---|
| Корень package com.barkfluff.client | Activities/Fragments и controllers, включая `NewEncryptedChatActivity.kt` (базовый экран и `NewPrivateChatActivity`, `NewSecretChatActivity`), `SecretInviteText`, `PrivacySettingsActivity` с `privacyUpdateRequest`, ArchiveActivity и ArchiveViewModel, AppLockActivity/AppLockSettingsActivity, PrivateChatController, OutgoingMessagesActivity, DeepLinkActivity/BftProxyLinkImporter, ProxySettingsActivity и composition root BarkFluffApplication |
| di/AppModule.kt | Hilt wiring для transport, gateways, cache и фоновых сервисов |
| ChatViewModel.kt, ChatStateModules.kt | State/effect/intent и reducers обычного чата |
| chat | RegularChatSession, PrivateChatTimeline, PrivateHistoryPagination, MessageNavigator и timeline coordination |
| chat/MessageTextSelection.kt, chat/MessageTextSelectionController.kt, view/MessageTextView.kt | Диапазон в блоке Markdown, восстановление при прокрутке, системное выделение, копирование, пункт «Цитировать» и подсветка фрагмента |
| utils/MarkdownSourceMap.kt | Перевод диапазона показанного текста в отрезок исходного Markdown и обратно |
| adapter | MessageRowProjector, MessageAdapter, GroupMemberPickerAdapter, SelectedGroupMemberAdapter и UI lists |
| viewer | MediaGallery, MediaPagerAdapter и GalleryFileSource единого просмотрщика медиа |
| cache | SQLCipher Room v15, статус peer и federation identity, UserBadgeRepository, exact read journal, `protected_chat_drafts`, migrations 6→7→8→9→10→11→12→13→14→15 (состояние чата в списке, `folderIconKey`, `muted` и `mutedUntil`), outbox records и выборочная очистка (ClearCacheOptions, clearHistoryCache/clearSecretHistory/clearOutgoingKeepReads, compact); история по чанкам: `RoomMessageHistoryStore`, `MessageHistoryCacheEntities` ([[Clients/Android-ChunkHistory]]) |
| history (core) | Чистая логика истории по чанкам: типы, разбор страниц, движок, координатор, gRPC-адаптер `GrpcMessageHistoryRemote`, окно `HistoryWindow` и `ChatHistoryTimeline<T>`, вид слотов `HistorySlotKinds.kt` (обычный и приватный), прочтения `HistoryReadStates` (только обычный чат), превью ответов `HistoryReplyPreviews`, маршрутизация realtime `HistoryRealtimeRoute` |
| history (app) | `MessageHistoryHub`: координатор на активный аккаунт, realtime-инвалидация, старт из `BarkFluffApplication`, остановка при выходе; `chat/ChunkChatHistory`: окно обычного чата для `ChatViewModel`; `chat/PrivateChunkChatHistory`: окно приватного чата для `PrivateChatController` |
| badges | BadgeViewerSheet, BadgeIconAdapter, BadgeGridAdapter, PrimaryBadgeView (основной бейдж рядом с именем) и Coil image loading для бейджей |
| chatlist | ChatListLogic (зоны и действия свайпа, пункты меню, страницы папок, каталог иконок папок), ChatRowGestures (жесты строки), ArchivePullGesture (вытягивание строки «Архив»), FolderUnderlineDecoration (полоса вкладок папок), ChatListActions и ChatActionsBottomSheet (меню и диалоги), ChatPreviewDialogFragment, ChatPreviewRecyclerView и ChatPreviewHistory (предпросмотр чата из кеша), FolderIconBinder, FolderTabStylePreview |
| drafts | ChatDraftRepository и ComposerAttachmentStore для обычных чатов; ProtectedChatDraftRepository и ProtectedChatComposerDraft для локальных private/secret текстов |
| send | OutgoingMessageQueue, OutgoingMessagesAdapter, OutgoingMessageWorker и retry policy; GrpcOutgoingFailure помечает UserUnavailable постоянной ошибкой |
| auth | Activity-retained challenge state и диалог; AccountRestrictionUi обрабатывает статус входа и завершение сессии |
| security | AppLockController/AppLockGate lifecycle gate, AppLockResultLifecycleOwner для Activity+Fragment callbacks, AppLockWindowCoordinator/AppLockWindowCover для живых окон, AppLockPolicy и entry-point policy, AppLockStore, platform device authenticator |
| search | Compose user/chat/message search, SearchUserNavigation и view models; первая chat-вкладка показывает до пяти глобальных пользователей перед чатами; ограниченные профили локально маскируются |
| notifications | FCM service, NotificationHelper, direct Activity notification actions, encrypted PendingNotificationActionStore/LockedNotificationSnapshotStore, receivers, realtime side effects |
| calls | LiveKit engine, call screens, Telecom bridge, foreground service |
| media | VideoStreamSource: потоковое видео для ExoPlayer поверх VideoStreamDownloader |
| voice, audio | Voice capture, playback, waveform, MediaSession and proximity routing via VoiceEarpieceController / EarpieceGate |
| share | ACTION_SEND receiver and confirmation |
| widget | Pinned chats App Widget |
| editor | Image drawing and video trimming screens |

## Проверки

| Тип | Путь | Примеры покрытия |
|---|---|---|
| :core unit | Android/core/src/test | ClientSlotRegistry, BFT routing/reconnect/Exit interop, token refresh, endpoint/hostname/pin checks, auth challenge, download bounds |
| :core variant unit | Android/core/src/testDebug, Android/core/src/testRelease | TLS cleartext and variant policy |
| :core instrumentation | Android/core/src/androidTest | Registry/settings storage and production BFT tunnel transports |
| :app unit | Android/Barkfluff.Client.Android/app/src/test | ChatStateModules, ChatDraftJournal, MessageRowProjector, MessageNavigator, search/section ordering/avatar fallback, outgoing-list scope/action policy, notification policies |
| :app instrumentation | Android/Barkfluff.Client.Android/app/src/androidTest | SQLCipher migration/outbox, notification actions, voice, media, Compose UI, Markdown |

Representative test files:
- Android/core/src/test/java/com/barkfluff/client/grpc/ClientSlotRegistryTest.kt
- Android/core/src/test/java/com/barkfluff/client/grpc/GrpcTokenCoordinatorTest.kt
- Android/core/src/test/java/com/barkfluff/client/security/PinnedTrustManagerTest.kt
- Android/core/src/test/java/com/barkfluff/client/domain/model/UserBadgeInfoTest.kt
- Android/Barkfluff.Client.Android/app/src/test/java/com/barkfluff/client/ChatStateModulesTest.kt
- Android/Barkfluff.Client.Android/app/src/test/java/com/barkfluff/client/send/OutgoingMessagesPolicyTest.kt
- Android/Barkfluff.Client.Android/app/src/test/java/com/barkfluff/client/drafts/ChatDraftJournalTest.kt
- Android/Barkfluff.Client.Android/app/src/androidTest/java/com/barkfluff/client/cache/OutgoingMessageMigrationTest.kt
- Android/Barkfluff.Client.Android/app/src/androidTest/java/com/barkfluff/client/cache/UserBadgeMigrationTest.kt
- Android/Barkfluff.Client.Android/app/src/androidTest/java/com/barkfluff/client/cache/ChatCacheRepositoryClearTest.kt
- Android/Barkfluff.Client.Android/app/src/androidTest/java/com/barkfluff/client/cache/ProtectedChatDraftMigrationTest.kt
- Android/core/src/test/java/com/barkfluff/client/crypto/PrivateChatDraftCryptoTest.kt
- Android/core/src/androidTest/java/com/barkfluff/client/repository/PrivateChatSearchKeyInstrumentedTest.kt
- Android/Barkfluff.Client.Android/app/src/test/java/com/barkfluff/client/drafts/ProtectedChatDraftEditorStateTest.kt
- Android/Barkfluff.Client.Android/app/src/test/java/com/barkfluff/client/drafts/ProtectedChatDraftWriteQueueTest.kt
- Android/Barkfluff.Client.Android/app/src/test/java/com/barkfluff/client/chat/PrivateChatTimelineTest.kt

Локальный UI-resource checker: Android/tools/check_android_ui.py. Полный актуальный список файлов можно получить командой rg --files Android; каталог не должен превращаться в копию этого вывода.
