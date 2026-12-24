# BarkFluff macOS

SwiftUI-клиент для macOS. Исходники приложения — Mac/Barkfluff/Barkfluff/, общие Swift-пакеты с iOS — Mac/Barkfluff/Packages/.

> UI/UX-сценарии: [[Clients/DesignDocument]]
> Карта точек входа и исходников: [[Clients/macOS-ProjectMap]]
> Общие контракты с iOS: [[Clients/iOS]]

## Платформа и пакеты

- App target: macOS 26.0, Swift 6.0; локальные Swift-пакеты используют tools-version 6.2 и объявляют macOS/iOS 26.
- BFNetworking/Package.swift задаёт grpc-swift-2 от 2.3.0, grpc-swift-protobuf от 2.0.0 и grpc-swift-nio-transport от 2.0.0. BFProto также требует swift-protobuf от 1.28.0. Это нижние границы Package.swift, не точные версии lock-файла.
- BFNetworking управляет gRPC-транспортом и репозиториями; BFCore содержит сервисы, модели и GRDB-кеш; BFMarkdown рендерит общий Markdown; BFCalls связывает сигнализацию с LiveKit.
- Зависимости пакетов: BFNetworking → BFProto, BFCore → BFNetworking, BFMarkdown → BFCore, BFCalls → BFNetworking.
- BFProto хранит сгенерированный Swift в репозитории (`Sources/BFProto/Generated/`). `make generate` в `Mac/Barkfluff/Packages/BFProto` генерирует его из клиентских файлов `Shared/BarkFluff.Proto` (список `PROTO_NAMES` в Makefile); нужны protoc, protoc-gen-swift и protoc-gen-grpc-swift. Сборка Xcode и CI код не перегенерируют, поэтому после изменения этих proto в Shared генерацию запускают вручную.

## Запуск, состояние и кеш

BarkfluffApp создаёт DependencyContainer и AppCoordinator. Coordinator ведёт состояния loading → serverSelection → authentication → main.

- Без сохранённого Beacon host клиент открывает выбор сервера. С сохранённым host, но без refresh-токена, пробует переподключиться и показывает вход либо выбор сервера.
- При наличии refresh-токена приложение сразу открывает main и в фоне выполняет Beacon reconnect и tryRestoreSession. isConnectionReady становится true только после готовых service endpoints и действующего access-токена; истёкшая сессия возвращает на вход.
- ChatListView ждёт waitForConnectionReady до 30 секунд с опросом каждые 100 мс и лишь затем запускает загрузку чатов, папок и текущего пользователя. На успешном соединении ChatListViewModel сначала показывает SQLite-кеш, затем обновляет его с сервера. DependencyContainer.loadCurrentUser аналогично поднимает cached_current_user и запускает сетевую ревалидацию отдельно.
- Ограничение текущего потока: если gate истёк или Beacon недоступен, загрузчики не запускаются и локальный список из SQLite не читается. Индикатор снимается, но отдельная ошибка подключения при этом не задаётся.
- BFCore хранит локальный кеш в GRDB/SQLite в Application Support. Миграции v1–v6 создают кеш файлов, чатов, сообщений, стикеров, папок и текущего пользователя. v7 добавляет в cached_chat время закрепления и ручную отметку непрочитанного чата. Имена полей CachedChatRecord явно сопоставлены со столбцами SQLite в snake_case. Файловый и оперативный кеши управляются через MediaCacheManager и CacheProtocol.
- OnlineStatusService — единственный источник статуса для наблюдаемых пользователей. UI сначала читает currentStatus(for:), затем вызывает track и подписывается на личный statusStream; каждому track должен соответствовать untrack. Строка списка чатов использует .task(id:) и снимает tracking при отмене.
- UpdatesService передаёт новые, изменённые и удалённые сообщения независимым подписчикам. stop завершает потоки; последующий start создаёт новые AsyncStream, поэтому потребители должны подписаться заново. `UpdatesRepository.subscribeNewMessages` (общий BFNetworking для macOS и iOS) отбрасывает пустые heartbeat `NewMessageEvent` сервера (без chatID/message или с message.id <= 0).

## Сеть и безопасность

- NavigatorRepository подключается к navigator.barkfluff.com:443 через TLS.
- ConnectionManager.bootstrap сначала запрашивает Beacon по plaintext и при ошибке пробует TLS. Для остальных сервисов TLS выбирается по tlsEnabled из ответа Beacon.
- Авторизованные gRPC-запросы получают x-auth-token и метаданные устройства через интерсепторы; публичный клиент пропускает auth-интерсептор. AuthInterceptor обновляет скоро истекающий токен через сериализованный TokenRefreshCoordinator.
- Beacon может объявить отдельный files_media_endpoint. ConnectionManager.rewriteHost подменяет только origin файловых URL; репозитории сообщений, пользователей, обновлений, стикеров и файлов должны применять его ко всем URL-файлам из ответа сервиса.
- В клиенте нет реализации E2E-шифрования/secret chat или проверки собственного certificate pin. Транспортная защита — конфигурация gRPC TLS; она не заменяет E2E.
- Тип хранения токенов выбирается в Settings → Безопасность. Начальное значение — UserDefaults; доступны Keychain и Keychain+iCloud. При переключении клиент переносит экспортированные данные, очищает старое хранилище (сохраняя device ID) и требует перезапуска. Keychain использует after-first-unlock доступ. Локальной блокировки приложения PIN/Face ID/Touch ID нет. GRDB открывает обычный SQLite DatabasePool без SQLCipher.
- Переключатель серверной 2FA показан, но `enable2FA` и `disable2FA` пока TODO в SettingsViewModel на macOS и iOS; переключатель сейчас не включает серверную защиту. ChangePasswordSheet тоже остаётся заглушкой, кнопка сохранения только закрывает окно.
- PrivacySettingsViewModel оптимистично меняет отображаемые настройки и откатывает их при ошибке сохранения на сервере.
- Logout сначала вызывает серверный Identity.Logout; при ошибке локальные данные остаются. После успеха AuthService вызывает purgeAll, который удаляет токены, device_id и сохранённый адрес сервера. DependencyContainer.reset очищает базы и кеши, сбрасывает тему, персонализацию и язык. Поэтому текущий код возвращает к выбору сервера. Force logout выполняет тот же локальный wipe без серверного вызова; удалённая сессия остаётся до её истечения или отзыва на сервере. Настройка типа token storage сохраняется.

## Сообщения и ввод

- ConversationViewModel редактирует только подтверждённые сообщения текущего пользователя. При редактировании исходные fileID обычных вложений сохраняются; изменение применяется оптимистично и повторно загружает сообщения при ошибке. Удаление также оптимистично, с rollback при ошибке.
- Realtime-события редактирования и удаления обновляют диалог, список чатов и локальный кеш.
- Ответ использует идентификатор исходного сообщения. Пересылка отправляет Message.forwardSourceID; повторная пересылка вложения сворачивается к id оригинала, а сервер создаёт пересланный snapshot.
- Исходный Markdown-текст не переписывается при сохранении/отправке. BFCore строит AST, BFMarkdown отображает его; URL и HTML-изображения проверяются allowlist-санитайзером.
- Перед отправкой оптимизируются только вложения-изображения: длинная сторона ограничивается 2500 px, данные кодируются в JPEG с качеством 0.9 → 0.5 до 2 MiB. Имя становится .jpg, чтобы multipart Content-Type соответствовал байтам. Видео, GIF, аудио и документы этот путь обходят.
- UpdatePersonalization записывает вместе posterFileID и полный список chatBackgroundFileIDs. При изменении только фонов клиент обязан передать текущий posterFileID, иначе серверная запись постера будет потеряна.
- Папки чатов и их GRDB-кеш общие с iOS; выбор папки фильтрует sidebar и бейджи непрочитанных.

## UI и функции macOS

- RootView показывает MainSplitView с боковым списком чатов и detail-панелью. Вкладка профиля открывает общие настройки или последнюю выбранную категорию. Окно Settings и вкладка профиля используют один список SettingsRows и общий SettingsCategoryView. Заголовок открытого чата с переходом в профиль находится в системной панели инструментов.
- ServerSelectionView показывает каталог и ручной ввод host:port. На широком экране заголовок и список расположены рядом. Допустимый порт от 1 до 65535.
- Из пустого диалога и меню создания доступны поиск собеседника и новая группа. PeoplePicker использует SearchUsers, исключает текущего пользователя и показывает первые 20 результатов. При выборе собеседника проверяется локальный список, затем GetPersonChatId. Только отсутствие чата ведёт к новому диалогу. CreateGroupChat возвращает группу, которая сразу открывается в списке всех чатов.
- Контекстное меню чата вызывает SetChatPinned и SetChatMarkedUnread. Закреплённые чаты идут первыми по времени закрепления. Фильтр непрочитанных учитывает счётчик сообщений и ручную отметку внутри текущей папки. При открытии чата клиент отдельно снимает ручную отметку, даже если новых сообщений нет.
- В приватности доступны запрет личных сообщений с других нод и разрешения на приглашения в группы, личные и секретные чаты. При отсутствии опциональных разрешений в ответе старой ноды клиент скрывает их и не добавляет при сохранении. Настройка приглашений не реализует сами секретные чаты.
- LoginView начинает вход с username/email. LoginViewModel использует BFCore SignInFlowController: ResolveSignIn выбирает password, Telegram login или password + second factor; BeginSignIn и challenge RPC обрабатывают подтверждение и recovery codes. Автоматическое подтверждение Telegram login (`needsCode=false`, без recovery) проверяется каждые две секунды только на переднем плане; Telegram second factor с кодом не опрашивается. Для Telegram challenge с кодом показана инструкция ввести код из Telegram, для challenge без кода — подтверждение запроса в Telegram. Polling не блокирует форму; pause отменяет текущий запрос без ошибки, resume использует тот же reference. Отменённый в фоне Complete сохраняет APPROVED/COMPLETED challenge и без ошибки повторяет Get/Complete с тем же reference после возврата. Успешный WAITING очищает временную ошибку, неретрайные статусы удалённого/недоступного challenge останавливают polling и предлагают начать заново. Потерянный Complete без кода можно повторить кнопкой Retry. Переключение фактора/recovery сериализует Cancel → Begin с индикатором занятости; уже выбранный фактор ничего не перезапускает; recovery допускает `Unknown=0`, когда доступных delivery factors нет. Ожидающий Email/Telegram challenge получает начальный и повторный cooldown resend 60 секунд, включая Telegram approval без кода.
- SignInRepository вызывает Identity challenge RPC через публичный ConnectionManager client с device metadata и привязывает challenge к endpoint, который его создал. Ошибки gRPC status и `x-error-code` преобразуются в локализованные категории, серверный текст не показывается как UI-строка.
- FastAuthViewModel и SignInFlowController передают полученные сессии через общий AuthService admission boundary. Первая актуальная попытка предварительно сохраняет токены; AuthService сериализует запись и откат через очередь, удерживаемую через await token provider. Отмена до перехода в main очищает только принадлежащую этой попытке предварительную сессию и освобождает admission; поздний откат старой попытки не удаляет токены новой. QR, временно проигравший незавершённой попытке, повторяет сохранение полученных в памяти токенов; после принятия победителя конкурентная попытка отменяется. Refresh при восстановлении очищает только ту сессию, чей refresh token он проверял, под общей блокировкой токенов. Общий SignInNavigationCompletion загружает текущего пользователя, повторно проверяет receipt и на MainActor синхронно принимает попытку перед переходом в main. Принятую сессию уход со страницы login уже не отменяет. Callback SignInFlowController.onAuthenticated доставляет также асинхронный результат polling в LoginViewModel. Некорректные QR-токены/даты показывают локализованную ошибку и Retry для нового QR; проигравшая или отменённая попытка остаётся без сообщения об ошибке.
- Авторизованный iOS-сканер отправляет Accept/Reject с confirmationCode. Старые AuthService login/registration API остаются для iOS и существующих сценариев.
- В Settings → Общие доступен локальный выбор формата времени последнего присутствия: относительное (по умолчанию) или точное время. `LastSeenFormat` и форматирование находятся в BFCore `Models/OnlineStatus.swift`; `@AppStorage` сохраняет выбор по ключу `presence.lastSeenFormat` между запусками и выходами из аккаунта. Изменение сразу применяется в заголовках чатов и профилях. Точное время за текущий день показывается без даты, за другие дни — с датой; используются выбранная локаль и часовой пояс устройства. Неизвестное время последнего присутствия остаётся скрытым. Форматтер явно выбирает локализованный bundle по переданной локали, чтобы язык текста соответствовал настройке приложения.
- AppearanceSettings применяет выбранную тему через NSApplication.appearance, чтобы AppKit-заголовки окна, sidebar и SwiftUI-контент переключались вместе.
- ImageCropperView принимает NSImage: аватар — 1:1/1024×1024, постер — 3:1/1500×500. Кроп ограничивает pan так, чтобы изображение всегда покрывало выделенную область.
- NotificationService публикует локальные уведомления из Updates stream только в состоянии main и скрывает активный открытый чат. При logout снимает уже доставленные уведомления; remote push для macOS-клиента не реализован.
- Звонки используют BFCalls, CallsRepository и LiveKit. Оверлей плавающий, сворачиваемый и перетаскиваемый. Камера начинается выключенной и включается пользователем. В App Sandbox нужны audio-input, camera и network.server: последний требуется WebRTC UDP-медиа.
- Правила Liquid Glass — `Mac/Barkfluff/LiquidGlassGuide.md`.

## Локализация

App catalog: Mac/Barkfluff/Barkfluff/Resources/Localizable.xcstrings (sourceLanguage en, переводы ru/en/es/zh-Hans/de). BFCore catalog находится в Mac/Barkfluff/Packages/BFCore/Sources/BFCore/Resources/Localizable.xcstrings; Swift Package обрабатывает его как ресурс, поэтому внутри пакета используется Bundle.module. Тесты BFCore запускаются с `swift test --package-path Mac/Barkfluff/Packages/BFCore --build-system xcode`, чтобы каталог был скомпилирован: native SwiftPM лишь копирует `.xcstrings` без переводов, доступных через Bundle.

LocalizationSettings применяется через environment locale на WindowGroup и Settings. Picker сейчас предлагает system, ru, en, es, zh-Hans и de, app catalog содержит переводы для этих языков; отсутствующие переводы отдельных ключей берутся из английского source fallback. При system код языка ru/es/de/zh мапится на соответствующую Locale, остальные — на en; наличие Locale для форматирования не добавляет отсутствующий перевод текста. После logout настройка сбрасывается на system.

## Сборка

Из корня репозитория запусти `sh Mac/Barkfluff/Packaging/build.sh -configuration Debug build`. Скрипт берёт ветку из Git или переменной BARKFLUFF_BRANCH, которую CI передаёт при архивировании. Для master используется AppIconStable, для dev — AppIconDev, для nightly и рабочих веток — AppIconNightly. При прямой сборке из Xcode без скрипта Debug использует Nightly, Release — Stable. Наборы Icon Composer находятся в Mac/Barkfluff/Barkfluff/Resources/*.icon и используют изображения соответствующих вариантов Android.
