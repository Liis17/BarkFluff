# BarkFluff.Files

Files хранит метаданные в PostgreSQL, объекты — в S3-совместимом хранилище. Сервис выдаёт upload reservations и временные capability-ссылки на скачивание. По умолчанию порты: 7005 (gRPC), 7006 (HTTP/1.1). Пути кода ниже указаны относительно `Backend/BarkFluff.Files/`; `Shared/` и `Tests/` — от корня репозитория.

## Загрузка и скачивание

- `FilesApi` (`TokenType.User`) в `Shared/BarkFluff.Proto/files_api.proto` выдаёт reservation через `GetUploadUrl`; клиент отправляет байты на `POST /upload/{uploadId}`. `client_operation_id` делает повторную выдачу reservation идемпотентной в пределах пользователя и типа файла.
- Reservation берётся с временной lease. Если продление reservation после успешного claim падает или отменяется, хранилище освобождает lease по токену владельца без использования отменённого токена запроса. Параллельные загрузки получают conflict/retry; повтор завершённой загрузки возвращает итоговый file ID. Состояние доступно через `GET /upload/{uploadId}/status`.
- `Host/UploadController` принимает HTTP-ввод и отображает результат. `Features/UploadFile/UploadFileOperation` получает lease, запускает обработку, завершает её с тем же lease owner и освобождает lease при ошибке или отмене; чтение статуса также проходит через него.
- Обработка определяет тип по содержимому, вычисляет hash для дедупликации, при необходимости сжимает изображения, создаёт preview и сохраняет объект с метаданными. При отмене/ошибке lease снимается, временные файлы удаляются.
- `GetTempDownloadUrl` выдаёт временную capability-ссылку. В текущем handler локальные file IDs проходят lookup без проверки членства/владения; отдельная проверка Messages применяется только к federated files. Нельзя считать выдачу локальных capabilities объектной авторизацией. Обычные вложения сообщений недоступны по публичному file ID; `/download/{fileId}` открыт для публичных типов вроде аватаров, картинок чата и постеров профиля.
- `MediaHost` — второй публичный media host, передаваемый через Beacon для прямой загрузки файлов в обход CDN. Files строит URL по `ExternalEndpoint`, сам не перенаправляет трафик между CDN и origin.
- Если `/download/{fileId}` не находит файл, в том числе по истёкшей временной ссылке, Files возвращает HTTP 404 и пишет предупреждение без увеличения `files_download_errors`.
- `/download/{fileId}` поддерживает один диапазон `Range` для локальных и федеративных файлов: 206 с `Content-Range` и `Content-Length` куска, в том числе на `bytes=0-`; диапазон за концом файла даёт 416 с `Content-Range: bytes */N`. Множественные и нераспознанные диапазоны игнорируются, файл отдаётся целиком (200). Для локальных файлов `Accept-Ranges: bytes` есть и на 200, а запрос с `If-Range` получает файл целиком, потому что валидаторы Files не выдаёт; федеративная ветка `If-Range` не учитывает. Превью и картинки бейджей отдаются только целиком: размер в записи относится к оригиналу, а не к превью. Каждый успешный ответ, включая 206, увеличивает `files_downloaded` и счётчики байтов.
- При скачивании с другой ноды `Unavailable` и `ResourceExhausted` (лимит запросов на origin) дают 503 с `Retry-After` (`Files:FedRetryAfterSeconds`), остальные отказы origin до начала ответа — 404. Лимит считается в `fed_download_total.rate_limited`.
- Отмена скачивания клиентом не считается ошибкой: она не пишется в лог как ошибка и не увеличивает `files_download_errors` и `fed_download_total.*`.

## Серверные и федеративные API

`FilesServerApi` (`TokenType.Service`) предоставляет метаданные файлов, сведения о хранилище, загрузку badge/avatar/poster/file, временные ссылки и управление стикерами. Bots использует серверную загрузку и временную ссылку.

`FilesServerApi.DeleteUserProfileImages(user_id)` идемпотентно снимает владельца с файлов типов avatar и profile poster и удаляет неиспользуемые записи Files и объекты S3, включая превью. Фильтр не включает типы изображений бейджей, поэтому очистка аккаунта их не захватывает. Identity вызывает RPC при окончательной очистке; Users к этому моменту уже очистил URL профиля.

`UploadBadgeImage` требует `BadgeImageKind`: FULL принимает только PNG 256×256, MINI — PNG 32×32. Размер ограничен 256 KiB. Handler проверяет kind, формат и размер через ImageSharp до выбора S3 bucket и загрузки; неверный запрос получает gRPC `InvalidArgument`, не записывая объект или метаданные. AdminPanel передаёт kind при создании и обновлении бейджа.

Удалённое вложение также выдаётся по временной capability: Files проверяет право пользователя через Messages, затем получает файл через Federation и передаёт поток/диапазон байтов. `FetchFileStream` отдаёт разрешённые данные Federation; перед этим Messages проверяет доступ узла через `CheckFileFederationAccess`. Снимок метаданных федеративного вложения позволяет рендерить его без запроса в Files исходного узла.

## Наборы стикеров

Наборы стикеров (`StickerPack`, `Sticker`) создаёт и наполняет AdminPanel через `FilesServerApi`. У набора есть уникальное короткое имя `ShortName` (нижний регистр, `^[a-z][a-z0-9_]{2,63}$`) для ссылки `/addstickers/<short_name>`; если AdminPanel не передал имя, Files генерирует `pack_<12 hex из id>`, этим же правилом миграция `AddUserStickerPacks` заполнила существующие наборы. Пустое имя в `UpdateStickerPack` оставляет прежнее. Сравнение без учёта регистра; занятое или неверное имя — `StickerPackShortNameTakenException`/`StickerPackShortNameNotValidException`.

Клиент видит только наборы, которые пользователь добавил к себе: `UserStickerPack` (PK `UserId`+`StickerPackId`, каскад при удалении набора). `FilesApi.ListMyStickerPacks` отдаёт добавленные наборы вместе со стикерами одним ответом, недавно добавленные первыми; новый пользователь начинает с пустого списка. `AddMyStickerPack`/`RemoveMyStickerPack` идемпотентны; лимит — 200 наборов на пользователя (`StickerPackLimitExceededException`). `GetStickerPack`, `GetStickerPackByFile` (клик по стикеру в чате) и `GetStickerPackByName` (ссылка) в `FilesApi` заполняют `is_added` для текущего пользователя; ненайденный набор — `StickerPackNotFoundException`. `FilesApi.ListStickerPacks` (все наборы ноды) оставлен для старых клиентов и помечен устаревшим. Событий об изменении списка между устройствами нет: клиенты перечитывают список при открытии панели.

## Readiness

`S3BucketReadinessContributor` подключён как `IBarkFluffReadinessContributor`: для каждого бакета из `IS3BucketRegistry` выполняется `ListObjectsV2` с `MaxKeys=1`. Таймаут и ошибка бакета попадают в readiness Files (см. [[Backend/GrpcServer]]). Проверка касается доступности S3, а не содержимого бакетов.

## Хранение и обработка

- `UploadFile` содержит метаданные и связи с загрузившими пользователями; уникальный индекс SHA-256 используется для дедупликации.
- `UploadOperation` хранит ключ идемпотентности, зарезервированный и итоговый ID и состояние lease.
- `UserStickerPack` хранит наборы стикеров, добавленные пользователем; `StickerPack.ShortName` — уникальный индекс.
- `TempFile` содержит истекающие capability-ссылки для локальных и федеративных загрузок. `TempFileCleanupService` удаляет просроченные записи.
- `S3BucketRegistry` выбирает бакет по типу файла; инициализатор создаёт отсутствующие бакеты без публичной read-политики.
- `ImageCompressor`, `FileTypeDetector` и `VideoThumbnailExtractor` выполняют проверку/обработку; размеры графических файлов возвращаются в метаданных.

Источники: `Host/FilesApiService.cs`, `Host/FilesServerApiService.cs`, `Host/FilesController.cs`, `Features/UploadBadgeImage/`, `Features/GetUploadUrl/`, `Features/UploadFile/`, `Features/GetTempDownloadUrl/`, `Features/FetchFileStream/`, `Features/DownloadFile/FederatedDownloadService.cs`, `Features/ListMyStickerPacks/`, `Features/AddMyStickerPack/`, `Features/GetStickerPackByName/`, `Helpers/StickerPackShortName.cs`, `Persistence/UserStickerPacksStorage.cs`, `Infrastructure/S3Uploader.cs`, `Persistence/FilesContext.cs`.

Связанные сервисы: [[Backend/Users]], [[Backend/Messages]], [[Backend/Federation]], [[Backend/Beacon]]. Тесты: `Tests/BarkFluff.Files.Tests` (общий helper использует SQLite in-memory).
