# Паритет функций клиентов BarkFluff

Снимок состояния на 2026-12-05, коммит `c7b8b96e8` (`nightly`). Заменяет устаревшую матрицу `Docs/clients-feature-matrix.md` от 2026-07-29, в которой нет WinUI.

Документ — рабочий бэклог: какие клиенты отстают и какие функции в какие клиенты нужно добавить. После переноса функции в клиент обновляй соответствующую строку матрицы.

## Методика

- Взяты все клиентские RPC из `Shared/BarkFluff.Proto` (сервисы без `Server`/`External`), около 180 методов.
- Для каждого клиента искались вызовы этих RPC в исходниках без сгенерированного кода. Пробелы перепроверены вручную по UI-коду и заметкам `Obsidian/BarkFluffVault/Clients/`.
- Дата появления функции — первое появление RPC в `Shared/BarkFluff.Proto` по `git log -S`.
- Сборка и запуск клиентов не выполнялись: проверено, подключён ли API и есть ли UI, а не поведение.
- Вызовы через обёртки с другими именами могли быть пропущены. Ключевые пробелы (Apple, группы в WinUI, Delete/Leave в Android, секретные чаты в Web) проверены вручную.

## Активность и состояние клиентов

| Клиент | Исходники | Коммитов с 2026-09-01 | Последнее изменение | Состояние |
|---|---|---|---|---|
| Android | `Android/` | 262 | 2026-12-05 | Эталон по функциям |
| Web | `Backend/BarkFluff.Web/wwwroot/` | 91 | 2026-12-04 | Почти паритет с Android, в части функций впереди |
| WinUI | `Windows/BarkFluff.Client.WinUI/`, `Windows/BarkFluff.Client.Core/` | ~39 | 2026-11-25 | Сильно отстаёт по группам и безопасности |
| macOS | `Mac/Barkfluff/` | 16 | 2026-10-24 | Сильно отстаёт по сообщениям |
| iOS | `iOS/Barkfluff/` + пакеты `Mac/Barkfluff/Packages/` | 6 | 2026-09-19 | Отстаёт сильнее macOS, нет нового входа |
| Linux Qt | `Linux/` | 0 | 2026-06-29 | Заброшен, не собирается в monorepo |
| WPF V2 | `Windows/BarkFluff.ClientV2.WPF/` | 1 | 2026-10-11 | Заморожен, заменён WinUI |
| WPF legacy | `Windows/BarkFluff.Client.WPF/` | 1 | 2026-10-11 | Заморожен |

## Корневые причины отставания

1. **Apple: ручная копия proto.** `Mac/Barkfluff/Protos/` последний раз синхронизирована 2026-10-21 (`feat(macos): sync identity challenge proto`). В `messages_api.proto` 32 RPC против 62 в Shared, в `users_api.proto` 63 против 93. `BFProto` генерируется из этой копии (`Mac/Barkfluff/Packages/BFProto/Makefile`), поэтому macOS и iOS физически не имеют stubs для черновиков, поиска, приватных и секретных чатов, удаления чатов и т.д.
2. **Android: ручная копия proto.** В `Android/core/src/main/proto/` отсутствуют `DeleteChat`, `LeaveChat`, `GetChat`, `SearchChats`, `ListMyStickerPacks`/`AddMyStickerPack`/`RemoveMyStickerPack`, `GetStickerPackByFile`/`GetStickerPackByName`, `ClearFirebaseTokenIfMatches`.
3. **Linux: сломана сборка.** `Linux/CMakeLists.txt` задаёт `PROTO_DIR` как `../BarkFluffBackend/Shared/BarkFluff.Proto`, такого каталога нет.
4. Web генерирует proto из `Shared/BarkFluff.Proto` (`Backend/BarkFluff.Web/scripts/generate-proto.sh`), Windows — через `<Protobuf Include>` из Shared. У них расхождения контракта нет.

## Матрица функций

✓ есть · ◐ частично · — нет

| Функция (появилась в proto) | Android | Web | WinUI | macOS | iOS | Linux |
|---|---|---|---|---|---|---|
| Новый вход: `ResolveSignIn`, challenge, Telegram (2026-10) | ✓ | ✓ | ✓ | ✓ | — старый `AuthService` | — |
| Регистрация и восстановление пароля через challenge (`BeginRegistration`, `BeginPasswordRecovery`) | ✓ | ✓ | — старые `CreateAccount`/`ResetPassword` | — | — | — |
| Настройки безопасности: `GetSecuritySettings`, привязка Telegram и email, коды восстановления, `BeginReauthentication` (2026-09) | ✓ | ✓ | — | — переключатель 2FA TODO | — переключатель 2FA TODO | — |
| Уведомления о входе: `GetLoginNotificationSettings` (2026-09) | — | ✓ | — | — | — | — |
| Согласие с документами: `AcceptLegalConsent` (2026-07) | ◐ экран есть, RPC не вызывается | ✓ | — | — | — | — |
| Звонки | ✓ | ✓ | ✓ | ✓ | ✓ без CallKit | — |
| История звонков: `ListCallHistory` (2026-06) | ✓ | ✓ | ✓ | — | — | — |
| Папки чатов | ✓ | ✓ | ✓ | ✓ | ✓ | — |
| Закреплённые сообщения | ✓ | ✓ | ✓ | — | — | — |
| Черновики на сервере: `GetChatDraft` (2026-08) | ✓ | ✓ | ✓ | — | — | — |
| Индикатор набора: `SetTypingStatus` (2026-06) | ✓ | ✓ | ✓ | — | — | — |
| Правка и удаление сообщений | ✓ | ✓ | ✓ | ✓ | ✓ | — |
| Приватные чаты | ✓ | ◐ нет правки и удаления | ◐ нет правки и удаления | — | — | — |
| Защищённые вложения приватных чатов (`Docs/private-chat-attachments.md`) | — | — | — | — | — | — |
| Секретные чаты, E2E (2026-05) | ✓ | — | ✓ | — | — | — |
| Поиск сообщений: `SearchMessages` (2026-09) | ✓ | ✓ | ✓ | — | — | — |
| Поиск чатов: `SearchChats` (2026-12-04) | — только по кэшу | ✓ | — | — | — | — |
| Недавние профили: `AddRecentProfile` (2026-12-03) | ✓ | — | — | — | — | — |
| Управление группой: `AddUser`, `KickUser`, `UpdateGroupChat` | ✓ | ✓ | — нет даже `CreateGroupChat` | ◐ создание и `KickUser` | ◐ создание и `KickUser` | ◐ создание и `KickUser` |
| Удаление и выход из чата: `DeleteChat`, `LeaveChat` (2026-09-28) | — | ✓ | ◐ только `LeaveChat` | — | — | — |
| Своя коллекция стикеров: `ListMyStickerPacks` (2026-11-27) | — | ✓ | — | — | — | — |
| Фоны чатов на сервере: `SetChatBackground` (2026-08) | ✓ | ✓ | ◐ локальные настройки | ◐ через `UpdatePersonalization` | ◐ через `UpdatePersonalization` | — |
| Основной бейдж: `SetPrimaryBadge` (2026-11) | ✓ | ✓ | — | — | — | — |
| Отключение звука чата: `SetChatMuted` | ✓ | ✓ | ✓ | — | — | — |
| Прочтение до сообщения: `MarkChatAsReadUpTo` (2026-10) | ✓ | — | — | — | — | — |
| Скрытие чата между устройствами: `SubscribeChatHidden` (2026-09) | ✓ | ✓ | — | — | — | — |
| Отправка без дублей: `client_operation_id` (2026-08) | ✓ | ✓ | ✓ | — | — | — |
| Подтверждение FastAuth со сканера | ✓ | ✓ | n/a | n/a | ✓ | — |
| Push-уведомления | ✓ FCM | ✓ Web Push | системные из потока Updates | локальные из потока | — | D-Bus |
| Офлайн-кэш истории | ✓ SQLCipher | — | ✓ SQLite + DPAPI | ✓ GRDB | ✓ GRDB | ◐ |
| Блокировка приложения | ✓ | — | — | — | — | ◐ PIN хранилища |
| BFT-прокси | ✓ | — | — | — | — | — |
| Федеративные пользователи: `ResolveFederatedUser` | ✓ | — | — | — | — | — |
| Переименование устройства: `RenameDevice` | ✓ | ✓ | — | — | — | — |
| Постер профиля | ✓ | ✓ | — | ✓ | ✓ | — |

## Бэклог по клиентам

### iOS и macOS

Большая часть работы — в общих пакетах `Mac/Barkfluff/Packages/BFNetworking` и `BFCore`.

1. Синхронизировать `Mac/Barkfluff/Protos/` с `Shared/BarkFluff.Proto/` и перегенерировать `BFProto`. Блокирует остальные пункты.
2. iOS: перевести вход на `SignInFlowController` из `BFCore` (macOS уже использует его в `Features/Auth/ViewModels/LoginViewModel.swift`).
3. iOS: доделать `ForwardChatPickerView` — сейчас заглушка.
4. Реализовать 2FA и настройки безопасности вместо TODO `enable2FA`/`disable2FA` в `SettingsViewModel`.
5. Черновики, закреплённые сообщения, индикатор набора, отключение звука, поиск сообщений, история звонков, `client_operation_id`.
6. Удаление и выход из чата, `AddUser`, `UpdateGroupChat`.
7. iOS: push о сообщениях и CallKit.
8. Приватные и секретные чаты, совместимые с Android и WinUI (самый объёмный пункт).

### WinUI

1. Группы: `CreateGroupChat`, `AddUser`, `KickUser`, `UpdateGroupChat`, `DeleteChat`.
2. Настройки безопасности, регистрация и восстановление пароля через challenge API.
3. `SubscribeChatHidden`, `MarkChatAsReadUpTo`, правка и удаление приватных сообщений.
4. Коллекция стикеров, `SearchChats`, `SetPrimaryBadge`, постер профиля, `RenameDevice`. Методы `SetProfilePoster`, `UpdatePersonalization`, `RenameDevice` уже есть в `Windows/BarkFluff.WebApi.Core`, но WinUI их не вызывает.

### Web

1. Секретные чаты (libsignal в браузере, вероятно через WASM).
2. Правка и удаление приватных сообщений, `MarkChatAsReadUpTo`.
3. Офлайн-доступ к чатам (сейчас без сети только `offline.html`).

### Android

1. Синхронизировать `Android/core/src/main/proto/` с Shared.
2. Удаление и выход из чата (`DeleteChat`, `LeaveChat`).
3. Коллекция стикеров, серверный `SearchChats`.
4. Настройки уведомлений о входе, вызов `AcceptLegalConsent` из `LegalConsentBottomSheet`, `ClearFirebaseToken` при logout.

### Linux Qt

Требуется решение: развивать или заморозить. При развитии — сначала починить `PROTO_DIR` и перейти на новый вход. Сейчас нет звонков, папок, стикеров, закреплений, черновиков, правки и удаления сообщений; realtime — только новые сообщения и прочтения.

### WPF V2 и legacy WPF

Заменены WinUI. Рекомендация — официально заморозить и не догонять. V2 не подписан на новые сообщения, правки и удаления в реальном времени.
