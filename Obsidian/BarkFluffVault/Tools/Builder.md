# BarkFluff Builder

`Tools/BarkFluff.Builder/` — Windows WPF-приложение на `net10.0-windows` для генерации и повторного открытия конфигурации self-hosted ноды. `BuilderModel` хранит параметры; `BuilderModelValidator` проверяет их; `BuilderConfigLoader` загружает конфигурацию из папки Builder.

## Источники и защита от дрейфа

- `ComposeGenerator` генерирует Compose; guard-тесты сравнивают сервисы, environment, mounts и dependencies с baseline-фикстурами `Tests/DeploymentFixtures/nightly/barkfluff/`. AdminPanel в Builder не получает Docker socket, host Compose и `.env`. Nginx guard-тесты сравнивают маршруты `NginxGenerator` с оставшимися рабочими файлами `Docker/nightly/nginx/`.
- Версия и контрольные суммы Lognara agent, встроенные в `ComposeGenerator`, проверяются относительно `Docker/Lognara/agent/install-agent.sh` и `Docker/Lognara/agent/SHA256SUMS`.
- `Backend/BarkFluff.Settings/Catalog/NodeSubdomains.cs` подключён в Builder как исходный файл и используется для доменов сайтов nginx. Источники публичных URL и заполнение defaults описаны в [[Backend/Settings]].
- `Tests/BarkFluff.Builder.Tests/NginxAndTemplateGuardTests.cs` проверяет дрейф compose и nginx; `BuilderCoreTests` — согласованность Lognara agent; `BuilderConfigLoaderTests` — round-trip конфигурации. Подробности CI — в [[Testing]] и `.github/workflows/ci.yml`.

## Выходные файлы и владение

`BuilderOutputWriter.Write` записывает файлы из своего списка `OwnedFiles` и при повторной генерации удаляет устаревшие файлы только из этого списка. Перед записью UI требует подтверждение для папки без обоих ключей-маркеров `BUILDER_IMAGE_CHANNEL` и `BUILDER_NGINX_MODE`, если найдены `.env`, Compose-файл или другой файл Builder (`nginx/sites/*.conf`, `lognara/*.Dockerfile`, `certs/barkfluff-*.pem`). Пустая папка и каталоги `data/`, `backups/`, `admindata/` сами по себе подтверждения не требуют. Маркеры читаются и из неквотированных `.env` с BOM или CRLF.

- Всегда создаются `.env`, `docker-compose.yml`, `docker-compose.setup.yml`, `update-all.sh`, `secrets/setup_token`, `livekit/livekit.yaml` и `NEXT_STEPS.md`. В `.env` находятся параметры сервисов и секция `BUILDER_*` для повторного открытия конфигурации; spool paths Lognara не задаются через `.env`.
- `NginxGenerator.BuildFiles` добавляет `nginx/sites/*.conf`; `nginx/nginx.conf` создаётся для режима Compose, а `nginx/sites/00-real-ip.conf` — при включённом Cloudflare. В режиме Compose исходные TLS-файлы копируются как `certs/barkfluff-crt.pem` и `certs/barkfluff-key.pem`.
- Для включённых Lognara-агентов создаётся подмножество `lognara/*.Dockerfile`.
- Builder не владеет и не удаляет `data/`, `backups/` и `admindata/`; это каталоги постоянных данных, на которые ссылаются Compose-файлы.

Оба Compose-файла имеют проект `barkfluff`. Все сервисы используют стабильные `container_name`; при включённом Lognara агенты получают stop grace period 90 с для завершения и flush. Сервисы подключаются к заранее созданной внешней Docker-сети, имя которой задаётся через `.env`. Если на хосте уже работает Compose-проект `barkfluff`, `update-all.sh` может затронуть его контейнеры; `NEXT_STEPS.md` и UI предупреждают о развёртывании на отдельном хосте.

Порты PostgreSQL, Seq и MinIO, а также Setup привязываются к `127.0.0.1`. Для удалённого доступа требуется SSH-туннель; значения host ports находятся в `.env`.

## Nginx

| `BuilderModel.NginxMode` | Сгенерированные файлы и upstream |
|---|---|
| `None` | Nginx-файлы не создаются; ingress настраивается отдельно. |
| `Compose` | Полная конфигурация и сайты в `nginx/`; upstream доступны через Docker DNS. Исходные сертификат и ключ копируются в `certs/`. |
| `ExternalContainer` | Сайты для `conf.d` внешнего контейнера; upstream через Docker DNS, пути сертификата и ключа задаются внутри этого контейнера. |
| `Host` | Сайты для nginx на хосте; upstream — `127.0.0.1`, порты backend привязываются к loopback, пути сертификата и ключа задаются на хосте. |

В режимах `Compose` и `ExternalContainer` сайты резолвят upstream через Docker DNS с `valid=5s`; сервисные sites сохраняют короткий timeout на установку соединения.

В режимах `Host` и `ExternalContainer` сайты включают `/etc/nginx/conf.d/01-ssl-params.conf`; этот файл нужно установить по указанному пути. При установке проверьте, не объявлены ли уже `default_server` из `00-default.conf` или `map $http_upgrade $connection_upgrade`.

При `BehindCloudflare` `NginxGenerator` создаёт `nginx/sites/00-real-ip.conf` со статическим списком `CloudflareCidrs`. Список IPv4/IPv6 CIDR нужно обновлять при изменении диапазонов Cloudflare.

## Setup и основной стек

Сначала создайте указанную в `.env` Docker-сеть (подставьте её значение из `DOCKER_NETWORK_NAME`). Затем выполните bootstrap, завершите Setup с токеном из `secrets/setup_token`, остановите bootstrap Compose без `-v` и запустите основной стек:

```sh
docker network create "<DOCKER_NETWORK_NAME>"
docker compose -f docker-compose.setup.yml up -d
# Откройте адрес Setup из NEXT_STEPS.md и введите токен из secrets/setup_token.
docker compose -f docker-compose.setup.yml down
   bash ./update-all.sh
```

До сборки и пересоздания контейнеров `update-all.sh` проверяет доступ к `/app/db` и файлам LiteDB от пользователя образа AdminPanel. Для перехода с root после резервного копирования данных есть отдельная команда `bash ./update-all.sh --repair-admin-db`. Она останавливает только панель, одноразово запускает shell с UID 0 внутри контейнера, меняет владельца каталога и обычных файлов `*.db` на 1654:1654, повторяет проверку и запускает панель без зависимостей. Режим требует уже загруженного образа.

Перед публикацией backend-образов `python3 Docker/Lognara/update-agent.py` обновляет закреплённые версию агента и контрольные суммы обеих архитектур в установщике и Builder. При обновлении `update-all.sh` проверяет конфигурацию, загружает актуальные образы, пересобирает buildable Lognara/infra образы с `--pull`, поднимает проект с `--pull never` и показывает `ps --all`. При включённом Lognara при обновлении аргумент `LOGNARA_REFRESH` сбрасывает кеш установки агента. Сборка выбирает последний стабильный релиз `agent-*` из 100 последних релизов GitHub и сверяет SHA-256 архива с digest для целевой архитектуры. При обычной сборке без аргумента используется закреплённая версия. При MinIO начальные S3 credentials берутся из `.env`; без MinIO в Setup вводятся credentials внешнего S3.

## Lognara

Lognara Relay общий для ноды и использует именованный том `barkfluff-lognara-relay-spool`. Каждый включённый агент использует отдельный именованный `barkfluff-lognara-agent-spool-<service>` для фиксированного пути `/var/lib/lognara-agent/spool`; host spool path в модели отсутствует. Для каждого включённого агента получите relay token в Core и внесите его в соответствующую переменную `*_LOGNARA_RELAY_TOKEN` файла `.env`. `ComposeGenerator.BuildEnv` записывает значения в двойных кавычках, экранирует буквальный `$` как `\$`, обратную косую черту и кавычки; перевод строки Firebase-ключа хранится как `\n`. `BuilderConfigLoader` декодирует эти escapes и правила Compose dotenv для неквотированных значений, включая `$$` и комментарий только после ` #`.

## Ограничения интерфейса и каналов

- Не подключайте Builder-стек к Docker-сети старого nightly-стека: Compose DNS имена сервисов совпадут.
- При выборе каналов Dev или Release необходимые изменения Settings и AdminPanel должны быть продвинуты в соответствующие образы канала; детали defaults Settings и разрешения контейнеров AdminPanel описаны в [[Backend/Settings]] и [[Backend/AdminPanel]].
- Кнопка «Открыть» загружает конфигурацию только из выбранной папки Builder с `.env` и compose-файлом; произвольный файл не открывается. Отдельная ссылка запускает `NEXT_STEPS.md`.

## Проверки и публикация

`Tests/BarkFluff.Builder.Tests/` — кроссплатформенный проект `net10.0` с проверками модели, генераторов, валидации, записи файлов и round-trip. `BuilderSampleOutputTests` создаёт примеры конфигураций для CI; `Tests/DeploymentFixtures/` хранит базовые Compose-снимки для guard-проверок и тестов Lognara. Проверки Builder убеждаются, что AdminPanel не получает socket и host-файлы, а `update-all.sh` содержит нужные шаги. `.github/scripts/pr_tests.py` относит `Tools/` и `Tests/BarkFluff.Builder.Tests/` к backend-набору.

`.github/workflows/ci.yml` в PR в `nightly` запускает тесты Builder на Windows и на Ubuntu проверяет `docker compose config`, `nginx -t` и bootstrap PostgreSQL на новой и повторно используемой БД. При push публикует Windows x64 ZIP в self-contained и framework-dependent вариантах; только push в `master` создаёт release `builder-<run_number>-<run_attempt>` с `latest=false`.
