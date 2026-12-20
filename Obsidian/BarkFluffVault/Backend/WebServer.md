# Barkfluff.WebServer

Публичный HTTP/MVC сайт, порт WEBSERVER_PORT или fallback 64641. Program явно настраивает Kestrel; launchSettings объявляет 5186/7208, но не задаёт фактический listener. Docker/nightly/website/docker-compose.yml задаёт runtime port через environment. Код: Backend/Barkfluff.WebServer/, карта: [[Backend/WebServer-ProjectMap]].

## Страницы и API

HomeController отдаёт / и /about. FallbackController обслуживает /legal/{privacy-policy,terms-of-service,account-deletion,encryption}, /selfhosted и публичные profile pages; прочие пути завершаются HTML 404. Profile path допускает только ^[a-zA-Z0-9_]{3,32}$ и HTML-экранируется перед подстановкой. /api/user/{username} возвращает публичные данные через UsersServerApi, с 30-минутным кешем найденных профилей и 5-минутным negative cache.

Другие endpoints: /api/versions (Android, Windows/WinUI и macOS, четыре release channels), /api/support/send и /api/support/messages/{chatId}. Support API принимает до 4000 символов и держит локальную историю в памяти процесса WebServer; перезапуск процесса её теряет. В коде нет графика очистки локальной истории. Пересылка в Telegram может не пройти, при этом сообщение остаётся в памяти процесса. По сообщению оператора, Telegram-чат поддержки очищается автоматически раз в неделю. /install*.ps1/.sh и /download/installer сохраняют legacy установочные маршруты.

## Клиенты и содержимое

На главной нет галереи скриншотов клиентов; удалённые `barkfluff.android.jpg`, `barkfluff.web.png`
и `barkfluff.windows.png` не входят в публикацию приложения.

UsersServerApi client вручную прикладывает plain x-auth-token service token. VersionPollingService опрашивает ClientStorage каждые 10 минут по Android Kotlin, WinUI и macOS для release/beta/dev/nightly; iOS не входит в /api/versions.

LegalPageService обслуживает ровно четыре маршрута — /legal/privacy-policy, /legal/terms-of-service, /legal/account-deletion и /legal/encryption — из соответствующих HTML-файлов в html/legal; неизвестный slug даёт 404. Markdown-файлы PRIVACY_POLICY.*.md и TERMS_OF_SERVICE.*.md напрямую не маршрутизируются: Web-проект копирует их в свои wwwroot/legal, а Android-клиент читает их из assets. Android LegalDocsRepository и Web legal.js берут версию согласия из заголовка TERMS_OF_SERVICE.ru.md в первых восьми строках; при изменении этой строки требуют повторного согласия. Cookie notice имеет отдельную версию в files/cookie-notice.js, зеркальную для Web в legal.js. Статические страницы и юридические тексты лежат в html/.

/, /about, /selfhosted и все страницы /legal/* построены по шаблону: общие токены, шапка, уведомление и подвал лежат в files/site-landing.css, поведение языка — в files/site-landing.js (оба в whitelist AssetsController и публикации csproj). Для обхода устаревшего кеша CDN все семь страниц указывают в URL CSS параметр `v` — первые 12 символов SHA-256 файла с переводами строк LF. При изменении стилей обнови ссылки, ожидаемое значение выводит `.github/tests/test_landing_styles.py`. Скрипт сохраняет выбор в bf_lang, ставит lang на <html>, переписывает элементы с data-ru/data-en и отправляет событие bf:langchange; window.bfLang() возвращает текущий язык. Двуязычные фрагменты — элементы lang="ru"/lang="en", которые скрывает CSS по атрибуту lang у <html>. Стили конкретной страницы — в её <style>. domain-notice.js и cookie-notice.js подключены на всех этих страницах. Юридические страницы делят разметку encryption.html: .legal-nav с aria-current, .hero, секции .sec с парными блоками lang="ru"/lang="en".

На главной «Орбита» по умолчанию активна master (release). Параметр `branch` принимает master, dev или nightly. Выбор меняет логотип, фон, версии и ссылки загрузок Windows, Android и macOS. В `files/orbit-*.png` лежат копии ресурсов Android app-v1 из `main` (ic_launcher_glyph_master), `dev` и `nightly` (launcher_dev и launcher_nightly). Публичные страницы используют светлую тему, а профили и 404 — тёмно-синюю.

Главная содержит чат поддержки и загрузку версий по каналам (/api/versions, storage.barkfluff.com/get/barkfluff{slug}/{channel}?v={version}; query ClientStorage игнорирует, он нужен для уникального URL каждой версии, чтобы браузер не предлагал ранее скачанный файл); скрипты находятся внутри html/barkfluff.html. Блоки кода на /selfhosted копируются кнопкой .copy-btn. Compose-файлы на странице не дублируются: AssetsController отдаёт по /selfhosted/kit/{file} согласованный комплект релизной ноды из files/selfhosted/ (docker-compose.setup.yml, docker-compose.yml, env.example, livekit.yaml; whitelist имён, text/plain). Оба compose-файла в одной папке делят проект Compose, том pgdata и сеть; SETTINGS_USERNAME/PASSWORD берутся из POSTGRES_*, LiveKit вынесен в профиль calls. При изменении сервисов, переменных или bootstrap в Docker/nightly/barkfluff проверяй и этот комплект. При правке текста меняются обе языковые версии.

Сборка: dotnet build Backend/Barkfluff.WebServer/Barkfluff.WebServer.csproj.
