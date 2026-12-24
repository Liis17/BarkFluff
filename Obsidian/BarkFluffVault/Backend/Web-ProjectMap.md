# BarkFluff.Web — карта проекта

ASP.NET Core-хост браузерного клиента с режимами Node, Shell и Proxy. Пути `Program.cs`, `Infrastructure/`, `wwwroot/` и другие пути компонента ниже отсчитываются от `Backend/BarkFluff.Web/`; `Shared/` и `Docker/` — от корня репозитория.

## Сервер

- `Program.cs` собирает pipeline, сохраняя порядок: upload body limit → forwarded headers → метрики/логирование → CORS → security headers → gRPC-Web → статика → endpoints/YARP → SPA fallback.
- `Infrastructure/GatewayConfiguration.cs` задаёт YARP-маршруты и кластеры: Node связывает gRPC-Web и HTTP upload с сервисами ноды; Shell оставляет API Navigator для каталога и выбора ноды; Proxy передаёт запросы Node-хосту и релеирует разрешённые media-хосты.
- Node создаёт `/ping/{service}` для внутренних health probes. `/ping/navigator` использует отдельный `NavigatorService:HealthHost`; Shell не создаёт ping-маршруты, Proxy передаёт их на Node.
- `Infrastructure/GrpcWebGatewayMiddleware.cs` выполняет конвертацию gRPC-Web; `GrpcWebResponseStream.cs` кодирует потоковый ответ. `MediaRelayEndpoints.cs` регистрирует клиент media-relay и маршрут с allowlist; `WebClientEndpoints.cs` отвечает за статику, публичную конфигурацию клиента, страницы и SPA fallback.
- `Infrastructure/GrpcWebResponseTrailersFeature.cs` сохраняет trailers gRPC-Web. `nginx/web.conf` — конфигурация nginx рядом с приложением; внешний Proxy-деплой задаётся операторской конфигурацией вместе с активным шаблоном `Docker/nightly/proxy/nginx/sites/proxy.conf`; основной ingress ноды находится в service-блоке Web файла `Docker/nightly/nginx/sites/10-subdomains.conf`.
- `appsettings*.json`, переменные среды и Settings задают `Web:Mode`, адреса сервисов, CORS, `Web:Proxy:Target` и allowlist media-хостов. Shell и Proxy пропускают загрузку Settings и используют локальную конфигурацию.

## Browser client

- `wwwroot/index.html`, `wwwroot/messenger.html`, `wwwroot/legal/` и `wwwroot/offline.html` — страницы и оболочка приложения; `wwwroot/css/`, `wwwroot/icons/`, `wwwroot/js/proto/` — стили, ресурсы и сгенерированный proto-бандл.
- `wwwroot/js/app/` разделён по областям: авторизация, API и соединение, сообщения и realtime, файлы, presence и звонки, папки и закреплённые сообщения, профиль, настройки и поиск.
- `scripts/build-shell-version.js` задаёт версию кэша service worker, см. [[Backend/Web#Кэш PWA]].
- `scripts/build-app.js` собирает клиент; `scripts/generate-proto.*` обновляют proto-бандл из `Shared/BarkFluff.Proto`.

← [[Backend/Web]]
