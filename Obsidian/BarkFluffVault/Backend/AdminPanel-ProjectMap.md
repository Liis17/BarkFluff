# AdminPanel — карта проекта

Подробное поведение и ограничения: [[Backend/AdminPanel]]. Исходники: Backend/Barkfluff.AdminPanel/.

## Основные части

- Program.cs поднимает ASP.NET Minimal API на 51888, подключает TokenAuthMiddleware и маппит endpoint-группы.
- Data/: TokenDbContext хранит токены, администраторов и приглашения; отдельные контексты обслуживают аудит, кэш метрик, SSH-серверы и сохранённые команды.
- Models/: AdminRole/AdminPermissions задают RBAC; PendingAuthRequest и PendingStepUp — временные процессы входа и подтверждения.
- Services/: AuthService, TokenService, AdminService, AdminInvitationService, TelegramBotService и StepUpService реализуют доступ; прочие сервисы интегрируют Users, Identity, Files, Messages, Bots, Federation, Seq, S3, SSH/Compose и SMTP.
- Pages/v2/: веб-страницы текущей панели.

## Endpoint-группы

Program.cs регистрирует /api/auth, /api/stepup, /api/admins, /api/audit, /api/seq, /api/seq/export, /api/seq/clear, /api/seq/compress-metrics, /api/badges, /api/stickers, /api/users, /api/chats, /api/files, /api/bots, /api/federation, /api/configuration, /api/reserved-names, /api/remote, /api/notifications и /api/mail. Локальная Docker API-группа удалена; /api/remote выполняет SSH и ограниченные по проекту Compose-действия. Мутации защищены permission и step-up; подтверждения попадают в аудит. Актуальные проверки доступа находятся в соответствующих Endpoints/*.cs и AdminPermissions.cs.

## Подтверждённые ограничения

- Telegram:Admins задаёт ровно одного неизменяемого Owner; записи остальных администраторов и их изменяемые роли хранятся в LiteDB.
- Запросы входа и step-up живут в памяти процесса. Step-up однократный и привязан к session token, action key и хэшу параметров; после использования сессия 10 минут выполняет step-up действия без повторного подтверждения.
- SSH-подключения используют заданного ограниченного пользователя; `root`, неполные параметры проекта и fallback на локальный Docker заблокированы. Сервер определяет полномочия пользователя. Compose-список и действия ограничены явными именем, каталогом и файлами проекта.
- Новые endpoint-группы могут добавляться в Program.cs; не следует трактовать этот список как весь API-контракт.
