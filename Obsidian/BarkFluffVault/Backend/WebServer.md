# Barkfluff.WebServer

Публичный HTTP/MVC сайт, порт WEBSERVER_PORT или fallback 64641. Program явно настраивает Kestrel; launchSettings объявляет 5186/7208, но не задаёт фактический listener. Deployment передаёт `WEBSERVER_PORT` через конфигурацию окружения. Код: Backend/Barkfluff.WebServer/, карта: [[Backend/WebServer-ProjectMap]].

## Страницы и API

HomeController отдаёт / и /about. FallbackController обслуживает /legal/{privacy-policy,terms-of-service,account-deletion,encryption}, /selfhosted и публичные profile pages; прочие пути завершаются HTML 404. Profile path допускает только ^[a-zA-Z0-9_]{3,32}$ и HTML-экранируется перед подстановкой. /api/user/{username} возвращает публичные данные через UsersServerApi, с 30-минутным кешем найденных профилей и 5-минутным negative cache.

Другие endpoints: /api/versions (Android, Windows/WinUI и macOS, четыре release channels), /api/support/send и /api/support/messages/{chatId}. Support API принимает до 4000 символов и держит локальную историю в памяти процесса WebServer; перезапуск процесса её теряет. В коде нет графика очистки локальной истории. Пересылка в Telegram может не пройти, при этом сообщение остаётся в памяти процесса. По сообщению оператора, Telegram-чат поддержки очищается автоматически раз в неделю. /install*.ps1/.sh и /download/installer сохраняют legacy установочные маршруты.

## Клиенты и содержимое

На главной нет галереи скриншотов клиентов; удалённые `barkfluff.android.jpg`, `barkfluff.web.png`
и `barkfluff.windows.png` не входят в публикацию приложения.

UsersServerApi client вручную прикладывает plain x-auth-token service token. VersionPollingService опрашивает ClientStorage каждые 10 минут по Android Kotlin, WinUI и macOS для release/beta/dev/nightly; iOS не входит в /api/versions.

LegalPageService обслуживает ровно четыре маршрута — /legal/privacy-policy, /legal/terms-of-service, /legal/account-deletion и /legal/encryption — из соответствующих HTML-файлов в html/legal; неизвестный slug даёт 404. Markdown-файлы PRIVACY_POLICY.*.md и TERMS_OF_SERVICE.*.md напрямую не маршрутизируются: Web-проект копирует их в свои wwwroot/legal, а Android-клиент читает их из assets. Android LegalDocsRepository и Web legal.js берут версию согласия из заголовка TERMS_OF_SERVICE.ru.md в первых восьми строках; при изменении этой строки требуют повторного согласия. Cookie notice имеет отдельную версию в files/cookie-notice.js, зеркальную для Web в legal.js. Статические страницы и юридические тексты лежат в html/.

Все страницы сайта, включая публичный профиль и 404, оформлены одинаково: белый лист, обычный Arial, чёрный текст, жёлтый акцент и название, нарисованное мышкой (`files/title.png`). Исключение: персональная страница `html/UniqueUsers/paws.page.html` с собственным оформлением. Общий стиль лежит в `files/site-landing.css`, поведение языка в `files/site-landing.js`, уведомление о cookie в `files/cookie-notice.js`; эти файлы входят в whitelist AssetsController и публикацию csproj.

Для обхода устаревшего кеша CDN страницы указывают в URL этих трёх файлов параметр `v`: первые 12 символов SHA-256 файла с переводами строк LF. При изменении файла обнови ссылки, ожидаемое значение выводит `.github/tests/test_landing_styles.py`. Скрипт языка сохраняет выбор в bf_lang, ставит lang на <html>, переписывает элементы с data-ru/data-en и отправляет событие bf:langchange; window.bfLang() возвращает текущий язык. Двуязычные фрагменты: элементы lang="ru"/lang="en", которые скрывает CSS по атрибуту lang у <html>. Публичный профиль только на русском.

О том, что проект не связан с прежним магазином на barkfluff.com, сообщает постоянная строка в подвале со ссылкой на /about#domain-history. Юридические страницы делят разметку: .legal-nav с aria-current, .hero, секции .sec с парными блоками lang="ru"/lang="en".

На главной по умолчанию выбран канал master (release). Параметр `branch` принимает master, dev или nightly. Выбор меняет версии и ссылки загрузок Windows, Android и macOS; оформление от канала не зависит. При ошибке загрузки версий ссылки продолжают работать без параметра `v`, показывается кнопка повтора.

Главная содержит чат поддержки и загрузку версий по каналам (/api/versions, storage.barkfluff.com/get/barkfluff{slug}/{channel}?v={version}; query ClientStorage игнорирует, он нужен для уникального URL каждой версии, чтобы браузер не предлагал ранее скачанный файл); скрипты находятся внутри html/barkfluff.html. Чат поддержки встроен в главную: форма отправляет сообщение, переписка показывается только из ответа сервера, опрос каждые 3 секунды начинается с фокуса поля или отправки. Блоки кода на /selfhosted копируются кнопкой .copy-btn. Compose-файлы страницы — действующий отдельный release kit из `files/selfhosted/`, который AssetsController отдаёт по `/selfhosted/kit/{file}` (whitelist имён, text/plain); при изменении сервисов, переменных или bootstrap в Builder проверяй совместимость этого комплекта. При правке текста меняются обе языковые версии.

Сборка: dotnet build Backend/Barkfluff.WebServer/Barkfluff.WebServer.csproj.
