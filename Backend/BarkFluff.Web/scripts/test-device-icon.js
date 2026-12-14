const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function loadDevice() {
    const context = { window: {} };
    vm.createContext(context);
    vm.runInContext(
        fs.readFileSync(path.join(__dirname, '../wwwroot/js/app/device.js'), 'utf8'),
        context
    );
    return context.window.BF.device;
}

const device = loadDevice();

function icon(originalName, operationSystem, appName, customName) {
    return device.iconFor({
        originalName: originalName,
        operationSystem: operationSystem,
        appName: appName || 'BarkFluff Android',
        customName: customName || ''
    });
}

// Android присылает "$MANUFACTURER $MODEL": коды моделей Samsung, OnePlus, Nothing.
assert.equal(icon('Google Pixel 8', 'Android 15'), 'device-pixel-8');
assert.equal(icon('Google Pixel 9 Pro XL', 'Android 16'), 'device-pixel-9-pro-xl');
assert.equal(icon('samsung SM-S938B', 'Android 15'), 'device-galaxy-s25-ultra');
assert.equal(icon('samsung SM-F966B', 'Android 16'), 'device-galaxy-z-fold7');
assert.equal(icon('samsung SM-X826B', 'Android 15'), 'device-galaxy-tab-s10-plus');
assert.equal(icon('OnePlus CPH2653', 'Android 15'), 'device-oneplus-13');
assert.equal(icon('Nothing A059', 'Android 15'), 'device-nothing-phone-3a');

// Неизвестные модели получают иконку семейства или общую.
assert.equal(icon('Google Pixel 7', 'Android 14'), 'default-pixel');
assert.equal(icon('iPhone', 'iOS 26.2.0', 'BarkFluff iOS'), 'default-iphone');
assert.equal(icon('Xiaomi 2201117TG', 'Android 13'), 'default-phone');

// Пользовательское имя уточняет модель.
assert.equal(icon('iPhone', 'iOS 26.2.0', 'BarkFluff iOS', 'iPhone 15 Pro'), 'device-iphone-15-pro');

// Компьютеры: модель Mac по имени, ноутбук Windows по имени LAPTOP-XXXX.
assert.equal(icon('MacBook Pro', 'macOS 26.0.0', 'BarkFluff macOS'), 'device-macbook-pro');
assert.equal(icon('Mac', 'macOS 26.0.0', 'BarkFluff macOS'), 'default-macbook');
assert.equal(icon('LAPTOP-4F2K9', 'Windows 11', 'BarkFluff Desktop'), 'device-windows-laptop');
assert.equal(icon('DESKTOP-7QH1A', 'Windows 11', 'BarkFluff Desktop'), 'device-desktop');
assert.equal(icon('steamdeck', 'SteamOS 3.6', 'BarkFluff Desktop'), 'device-steam-deck');

// Веб-сессии: имя браузера вместо имени устройства.
assert.equal(icon('Chrome', 'Android', 'BarkFluff Web'), 'device-browser-chrome');
assert.equal(icon('Microsoft Edge', 'Windows 10/11', 'BarkFluff Web'), 'device-browser-edge');
assert.equal(icon('Safari', 'iOS', 'BarkFluff Web'), 'device-browser-safari');
assert.equal(icon('Yandex Browser', 'Windows 10/11', 'BarkFluff Web'), 'device-browser-generic');

// Каждая выбранная иконка существует в паке.
const iconsDir = path.join(__dirname, '../../../Icons');
const source = fs.readFileSync(path.join(__dirname, '../wwwroot/js/app/device.js'), 'utf8');
(source.match(/'(?:device|default)-[a-z0-9-]+'/g) || []).forEach(function (quoted) {
    const name = quoted.slice(1, -1);
    assert.ok(fs.existsSync(path.join(iconsDir, name + '.svg')), 'нет Icons/' + name + '.svg');
});

console.log('device icon tests passed');
