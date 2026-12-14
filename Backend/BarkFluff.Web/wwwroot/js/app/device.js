/**
 * Device identification and browser/OS detection.
 * Exposes: BF.device
 */
(function () {
    'use strict';

    window.BF = window.BF || {};

    function getDeviceId() {
        let id = localStorage.getItem('barkfluff_device_id');
        if (!id) {
            id = crypto.randomUUID();
            localStorage.setItem('barkfluff_device_id', id);
        }
        return id;
    }

    function getBrowserName() {
        const ua = navigator.userAgent;
        if (ua.includes('Firefox')) return 'Firefox';
        if (ua.includes('Edg/')) return 'Microsoft Edge';
        if (ua.includes('OPR/') || ua.includes('Opera')) return 'Opera';
        if (ua.includes('YaBrowser')) return 'Yandex Browser';
        if (ua.includes('Chrome')) return 'Chrome';
        if (ua.includes('Safari')) return 'Safari';
        return 'Unknown';
    }

    function getOsName() {
        const ua = navigator.userAgent;
        if (ua.includes('Windows NT 10')) return 'Windows 10/11';
        if (ua.includes('Windows')) return 'Windows';
        if (ua.includes('Mac OS X')) return 'macOS';
        if (ua.includes('Android')) return 'Android';
        if (ua.includes('iPhone') || ua.includes('iPad')) return 'iOS';
        if (ua.includes('Linux')) return 'Linux';
        return 'Unknown';
    }

    // Иконка сессии из пака Icons/ по имени устройства, ОС и приложению.
    // Правила совпадают с Android (DeviceAdapter.getDeviceIcon): первое совпадение в
    // списке моделей, затем семейства и категории. Android присылает "$MANUFACTURER $MODEL",
    // поэтому для Samsung, OnePlus и Nothing указаны коды моделей.
    var MODEL_ICONS = [
        [['pixel 9 pro xl'], 'device-pixel-9-pro-xl'],
        [['pixel 10'], 'device-pixel-10'],
        [['pixel 8'], 'device-pixel-8'],
        [['pixel 2 xl'], 'device-pixel-2-xl'],
        [['sm-s938', 'galaxy s25 ultra'], 'device-galaxy-s25-ultra'],
        [['sm-a566', 'galaxy a56'], 'device-galaxy-a56'],
        [['sm-f966', 'fold7', 'fold 7'], 'device-galaxy-z-fold7'],
        [['sm-f766', 'flip7', 'flip 7'], 'device-galaxy-z-flip7'],
        [['sm-x820', 'sm-x826', 'sm-x828', 'tab s10+', 'tab s10 plus'], 'device-galaxy-tab-s10-plus'],
        [['redmi note 14 pro'], 'device-redmi-note-14-pro-5g'],
        [['xiaomi 15 ultra'], 'device-xiaomi-15-ultra'],
        [['oneplus 13', 'cph2653', 'cph2655', 'pjz110'], 'device-oneplus-13'],
        [['nothing a059', 'phone (3a)', 'phone 3a'], 'device-nothing-phone-3a'],
        [['iphone 17 pro'], 'device-iphone-17-pro'],
        [['iphone air'], 'device-iphone-air'],
        [['iphone 16'], 'device-iphone-16'],
        [['iphone 15 pro'], 'device-iphone-15-pro'],
        [['iphone 13'], 'device-iphone-13'],
        [['iphone se'], 'device-iphone-se-3'],
        [['ipad'], 'device-ipad-a16'],
        [['macbook pro'], 'device-macbook-pro'],
        [['macbook air'], 'device-macbook-air'],
        [['imac'], 'device-imac'],
        [['mac mini', 'macmini'], 'device-mac-mini'],
        [['mac studio'], 'device-mac-studio']
    ];

    var BROWSER_ICONS = [
        ['firefox', 'device-browser-firefox'],
        ['edge', 'device-browser-edge'],
        ['opera', 'device-browser-opera'],
        ['brave', 'device-browser-brave'],
        ['chrome', 'device-browser-chrome'],
        ['safari', 'device-browser-safari']
    ];

    function has(text, keys) {
        return keys.some(function (key) { return text.indexOf(key) !== -1; });
    }

    function isDesktop(os, name) {
        return (os.indexOf('windows') !== -1 && os.indexOf('phone') === -1) ||
            has(os, ['macos', 'mac os', 'ubuntu', 'fedora', 'debian']) ||
            (os.indexOf('linux') !== -1 && os.indexOf('android') === -1) ||
            has(name, ['desktop', ' pc', 'pc ', 'computer', 'macbook', 'imac', 'macmini']) ||
            (name.indexOf('windows') !== -1 && name.indexOf('phone') === -1);
    }

    /** session: { originalName, customName, appName, operationSystem } из getActiveSessions. */
    function iconFor(session) {
        var original = String(session.originalName || '').toLowerCase();
        var name = original + ' ' + String(session.customName || '').toLowerCase();
        var os = String(session.operationSystem || '').toLowerCase();
        var app = String(session.appName || '').toLowerCase();
        var i;

        if (app.indexOf('web') !== -1) {
            for (i = 0; i < BROWSER_ICONS.length; i++) {
                if (original.indexOf(BROWSER_ICONS[i][0]) !== -1) return BROWSER_ICONS[i][1];
            }
            return 'device-browser-generic';
        }

        for (i = 0; i < MODEL_ICONS.length; i++) {
            if (has(name, MODEL_ICONS[i][0])) return MODEL_ICONS[i][1];
        }

        if (has(name, ['steam deck', 'steamdeck']) || has(os, ['steamos', 'steam os'])) return 'device-steam-deck';
        if (has(name, ['quest', 'oculus', 'pico', 'vive', 'valve index', 'vision pro']) ||
            has(os, ['vr', 'xros', 'quest'])) return 'default-vr-headset';
        if (original.indexOf('pixel') !== -1) return 'default-pixel';
        if (original.indexOf('sm-s9') !== -1 || (original.indexOf('galaxy') !== -1 && original.indexOf('ultra') !== -1)) {
            return 'default-samsung-ultra';
        }
        if (original.indexOf('iphone') !== -1) return 'default-iphone';
        if (os.indexOf('ipad') !== -1) return 'device-ipad-a16';
        if (os.indexOf('tablet') !== -1 || has(name, ['tablet', 'планшет'])) return 'default-tablet';
        if (has(os, ['macos', 'mac os']) || name.indexOf('macbook') !== -1) return 'default-macbook';
        if (isDesktop(os, name)) {
            return has(name, ['laptop', 'notebook', 'ноутбук']) ? 'device-windows-laptop' : 'device-desktop';
        }
        return 'default-phone';
    }

    window.BF.device = {
        iconFor: iconFor,
        getDeviceId: getDeviceId,
        getBrowserName: getBrowserName,
        getOsName: getOsName,
        getAppName: function () { return 'BarkFluff Web'; },
        getAppVersion: function () { return '1.0.0'; }
    };
})();
