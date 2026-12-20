# BarkFluff.Web

ASP.NET Core-хост браузерного клиента и gRPC-Web-шлюз. Режим задаётся `Web:Mode`. Пути внутри компонента ниже отсчитываются от `Backend/BarkFluff.Web/`; `Shared/` и `Docker/` — от корня репозитория.

## Режимы

- **Node** раздаёт клиент, проксирует gRPC-Web к сервисам ноды и предоставляет HTTP-маршруты загрузки Files. `/ping/{service}` проксирует анонимный `/ping` соответствующего сервиса.
- **Shell** раздаёт выбор ноды и проксирует только API Navigator. Он не публикует gRPC-маршруты сервисов ноды.
- **Proxy** направляет запросы к настроенному Node-шлюзу и релеирует `/media/{host}/...` только для хостов из allowlist.

`/ping/navigator` использует отдельный внутренний `NavigatorService:HealthHost`, поскольку публичный адрес Navigator предназначен для gRPC. `Proxy` передаёт `/ping/{service}` на Node; сам Shell маршрутов ping сервисов не создаёт.

## Шлюз и клиент

YARP перенаправляет gRPC-Web к внутренним gRPC-сервисам. Для потоков Updates, Onliner, FastAuth, Calls и Messages задан таймаут активности 24 часа; для остальных кластеров — 100 секунд. `GrpcWebTrailersMiddleware` сохраняет gRPC trailers для клиента. `/node-config.js` сообщает клиенту режим выбора ноды, а `/pwa-config.js` отдаёт публичную конфигурацию PWA.

`wwwroot/messenger.html` загружает модули из `wwwroot/js/app/`; основные области — авторизация, API и соединение, сообщения и realtime, файлы, presence и звонки, папки и закреплённые сообщения, профиль, настройки, поиск и PWA. Proto-бандл браузера находится в `wwwroot/js/proto/`; после изменений proto его генерируют `scripts/generate-proto.*`. Контракты задаёт `Shared/BarkFluff.Proto`. `GET /addstickers/{shortName}` перенаправляет на `/messenger?stickers=<shortName>` — ссылка на набор стикеров.

Настройка шлюза выделена в `Infrastructure/GatewayConfiguration.cs`, конвертация — в `GrpcWebGatewayMiddleware.cs` и `GrpcWebResponseStream.cs`, media relay — в `MediaRelayEndpoints.cs`, статика и клиентские маршруты — в `WebClientEndpoints.cs`. `Program.cs` задаёт порядок pipeline. Проверки `Tests/BarkFluff.Web.Tests/GatewayModuleTests.cs` поднимают изолированные Kestrel-хосты на случайных loopback-портах и проверяют HTTP/2-проксирование, загрузку, фреймы/trailers, Proxy pass-through, статику, кэш и ошибки.

## Кэш PWA

`wwwroot/service-worker.js` отдаёт `/icons/` сначала из кэша. Поэтому `scripts/build-shell-version.js` при сборке и публикации считает `CACHE_NAME` и по файлам `APP_SHELL`, и по общему паку `Icons/` в корне репозитория: после изменения иконки новый service worker при активации удаляет старый кэш. Скрипту нужен каталог `Icons/`.

## Развёртывание

`Dockerfile.slim` собирает образ Web. Параметры внешнего Proxy-режима задаёт операторская конфигурация развёртывания; активный ingress-шаблон находится в `Docker/nightly/proxy/nginx/sites/proxy.conf`. Основной Node ingress для Web находится в `Docker/nightly/nginx/sites/10-subdomains.conf`. Shell — режим того же Web-хоста; сервисные адреса, CORS и публичная конфигурация берутся из appsettings, переменных среды и Settings там, где он подключён. См. также [[Backend/Navigator]], [[Backend/Files]], [[Backend/Calls]], [[Backend/Updates]].
