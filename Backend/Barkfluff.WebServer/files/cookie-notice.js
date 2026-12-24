/*
 * Информационное уведомление об использовании cookie.
 * Подключается строкой <script src="/assets/cookie-notice.js" defer> на каждой странице сайта:
 * общего layout у html/ нет, поэтому баннер живёт отдельным самодостаточным файлом.
 *
 * Уведомление не управляет категориями cookie; их назначение описано в разделе 10
 * Политики конфиденциальности.
 */
(function () {
    'use strict';

    /* Версия текста уведомления; новая версия показывается повторно. */
    var VERSION = '2';
    var COOKIE = 'bf_cookie_notice';

    var S = {
        ru: {
            text: 'Сайт использует cookie для чата поддержки, перехода из публичного профиля к чату и запоминания версии уведомления. BarkFluff не устанавливает cookie аналитики или рекламы.',
            more: 'Подробнее',
            ok: 'Понятно'
        },
        en: {
            text: 'The site uses cookies for the support chat, opening a chat from a public profile, and remembering the notice version. BarkFluff does not set analytics or advertising cookies.',
            more: 'Learn more',
            ok: 'Got it'
        }
    };

    function accepted() {
        return document.cookie.indexOf(COOKIE + '=' + VERSION) !== -1;
    }

    function remember() {
        /* Домен общий с web.barkfluff.com, чтобы уведомление не всплыло там повторно.
           Условие то же, что у bf_open_chat в userpage.html. */
        var base = COOKIE + '=' + VERSION + '; path=/; max-age=31536000; SameSite=Lax';
        document.cookie = location.hostname.indexOf('barkfluff.com') !== -1
            ? base + '; domain=.barkfluff.com'
            : base;
    }

    function currentLang() {
        var explicit = document.documentElement.lang || localStorage.getItem('bf_lang');
        if (explicit) return explicit === 'ru' ? 'ru' : 'en';
        return (navigator.language || '').indexOf('ru') === 0 ? 'ru' : 'en';
    }

    if (accepted()) return;

    var style = document.createElement('style');
    style.textContent = [
        '#bfCookieNotice{position:fixed;left:16px;right:16px;bottom:16px;z-index:9999;box-sizing:border-box;',
        'display:flex;flex-wrap:wrap;gap:12px 20px;align-items:center;max-width:920px;padding:14px 18px;',
        'border:2px solid #000;background:#fff;color:#000;font:18px/1.4 Arial,Helvetica,sans-serif}',
        '#bfCookieNotice p{margin:0;flex:1 1 320px}',
        '#bfCookieNotice a{color:#000}',
        '#bfCookieNoticeOk{padding:6px 18px;border:2px solid #000;border-radius:0;background:#ffc42e;color:#000;font:inherit;cursor:pointer}'
    ].join('');

    var box = document.createElement('section');
    box.id = 'bfCookieNotice';
    box.setAttribute('role', 'region');
    box.innerHTML = '<p><span id="bfCookieNoticeText"></span> '
        + '<a href="/legal/privacy-policy" id="bfCookieNoticeMore"></a></p>'
        + '<button type="button" id="bfCookieNoticeOk"></button>';

    function render() {
        var s = S[currentLang()];
        box.querySelector('#bfCookieNoticeText').textContent = s.text;
        box.querySelector('#bfCookieNoticeMore').textContent = s.more;
        box.querySelector('#bfCookieNoticeOk').textContent = s.ok;
        box.setAttribute('aria-label', s.text);
    }

    document.head.appendChild(style);
    document.body.appendChild(box);
    render();

    box.querySelector('#bfCookieNoticeOk').addEventListener('click', function () {
        remember();
        box.remove();
    });

    /* Переключатель языка есть не на всех страницах; свой обработчик нужен, потому что
       applyLang главной страницы работает по фиксированному списку id и баннер не знает. */
    var langToggle = document.getElementById('langToggle');
    if (langToggle) {
        langToggle.addEventListener('click', function () {
            requestAnimationFrame(render);
        });
    }
})();
