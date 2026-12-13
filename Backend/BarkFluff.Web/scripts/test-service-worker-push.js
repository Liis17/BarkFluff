const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function createIndexedDb() {
    const records = new Map();
    const storeName = 'read-message-ids';
    const database = {
        objectStoreNames: { contains: function (name) { return name === storeName && records.has('__store_created__'); } },
        createObjectStore: function (name) {
            assert.equal(name, storeName);
            records.set('__store_created__', true);
        },
        transaction: function () {
            const transaction = { pending: 0, completed: false };
            const scheduleComplete = function () {
                queueMicrotask(function () {
                    if (transaction.completed || transaction.pending !== 0) return;
                    transaction.completed = true;
                    if (transaction.oncomplete) transaction.oncomplete();
                });
            };
            const request = function (result) {
                const value = { result: undefined, onsuccess: null };
                transaction.pending++;
                queueMicrotask(function () {
                    value.result = result();
                    if (value.onsuccess) value.onsuccess();
                    transaction.pending--;
                    scheduleComplete();
                });
                return value;
            };
            transaction.objectStore = function () {
                return {
                    get: function (key) { return request(function () { return records.get(key); }); },
                    getAll: function () {
                        return request(function () {
                            return Array.from(records.entries())
                                .filter(function (entry) { return entry[0] !== '__store_created__'; })
                                .map(function (entry) { return entry[1]; });
                        });
                    },
                    put: function (value) { records.set(value.key, value); scheduleComplete(); },
                    delete: function (key) { records.delete(key); scheduleComplete(); }
                };
            };
            return transaction;
        },
        close: function () {}
    };

    return {
        open: function () {
            const request = { result: database, onupgradeneeded: null, onsuccess: null };
            queueMicrotask(function () {
                if (!records.has('__store_created__') && request.onupgradeneeded) request.onupgradeneeded();
                if (request.onsuccess) request.onsuccess();
            });
            return request;
        }
    };
}

function createWorker(indexedDB, notifications) {
    const handlers = new Map();
    const shown = [];
    const opened = [];
    const clients = [];
    const context = vm.createContext({
        URL,
        Promise,
        Set,
        Map,
        indexedDB,
        importScripts: function () {},
        caches: {},
        fetch: function () {},
        self: {
            location: { origin: 'https://barkfluff.test' },
            registration: {
                getNotifications: function () { return Promise.resolve(notifications); },
                showNotification: function (title, options) {
                    shown.push({ title: title, options: options });
                    notifications.push({ data: options.data, close: function () { this.closed = true; } });
                    return Promise.resolve();
                }
            },
            clients: {
                matchAll: function () { return Promise.resolve(clients); },
                openWindow: function (url) { opened.push(url); return Promise.resolve(); }
            },
            addEventListener: function (type, handler) { handlers.set(type, handler); }
        }
    });

    const workerPath = path.join(__dirname, '../wwwroot/service-worker.js');
    vm.runInContext(fs.readFileSync(workerPath, 'utf8'), context, { filename: workerPath });
    return { context: context, handlers: handlers, shown: shown, opened: opened, clients: clients };
}

async function sendMessage(worker, data) {
    let waitUntil;
    let reply;
    worker.handlers.get('message')({
        data: data,
        ports: [{ postMessage: function (value) { reply = value; } }],
        waitUntil: function (promise) { waitUntil = promise; }
    });
    if (waitUntil) await waitUntil;
    await Promise.resolve();
    return reply;
}

async function checkLogoutWithOldWorker() {
    const posted = [];
    const timers = new Set();
    const registration = {
        active: { postMessage: function (message) { posted.push(message); } },
        addEventListener: function () {}
    };
    const window = {
        BF: { node: { key: function (key) { return key; } } },
        BF_PWA_CONFIG: { firebase: {}, vapidKey: 'test' },
        isSecureContext: true,
        Notification: { permission: 'granted' },
        firebase: {},
        MessageChannel: function () {
            this.port1 = { close: function () {} };
            this.port2 = {};
        },
        addEventListener: function () {}
    };
    const pushPath = path.join(__dirname, '../wwwroot/js/app/push.js');
    vm.runInNewContext(fs.readFileSync(pushPath, 'utf8'), {
        window: window,
        BF: window.BF,
        MessageChannel: window.MessageChannel,
        navigator: {
            serviceWorker: {
                register: function () { return Promise.resolve(registration); },
                addEventListener: function () {}
            }
        },
        localStorage: { getItem: function () { return null; } },
        setTimeout: function (callback) { timers.add(callback); return callback; },
        clearTimeout: function (callback) { timers.delete(callback); }
    });

    const accountId = '9223372036854775807';
    window.BF.push.init(accountId);
    await new Promise(setImmediate);
    assert.equal(posted[0].accountId, accountId, 'push identity must preserve all digits of the JWT user ID');

    const logout = window.BF.push.clearOnLogout();
    await new Promise(setImmediate);
    assert.equal(posted[1].type, 'BF_PUSH_LOGOUT');
    assert.ok(timers.size > 0, 'an old worker without an acknowledgement must not hang logout');
    timers.forEach(function (expire) { expire(); });
    await logout;
}

async function checkInstallRegistrationWithoutPushConfiguration() {
    let registrations = 0;
    const registration = { active: {}, waiting: null, installing: null, addEventListener: function () {} };
    const window = {
        BF: { node: { key: function (key) { return key; } } },
        isSecureContext: true,
        addEventListener: function () {}
    };
    const pushPath = path.join(__dirname, '../wwwroot/js/app/push.js');
    vm.runInNewContext(fs.readFileSync(pushPath, 'utf8'), {
        window: window,
        BF: window.BF,
        navigator: {
            serviceWorker: {
                register: function () { registrations++; return Promise.resolve(registration); },
                addEventListener: function () {}
            }
        },
        localStorage: { getItem: function () { return null; }, removeItem: function () {} },
        setTimeout: setTimeout,
        clearTimeout: clearTimeout,
        Promise: Promise,
        console: { warn: function () {} }
    });

    window.BF.push.init();
    await new Promise(setImmediate);
    assert.equal(registrations, 1, 'PWA install/offline support registers without Notification, Firebase, VAPID, or push permission');
    assert.equal(window.BF.push.isSupported(), false, 'push enrollment remains unavailable without its optional configuration');
}

async function checkSynchronousRegistrationFailureIsOptional() {
    let registrations = 0;
    let warned = false;
    const window = {
        BF: { node: { key: function (key) { return key; } } },
        isSecureContext: true,
        addEventListener: function () {}
    };
    const pushPath = path.join(__dirname, '../wwwroot/js/app/push.js');
    vm.runInNewContext(fs.readFileSync(pushPath, 'utf8'), {
        window: window,
        BF: window.BF,
        navigator: {
            serviceWorker: {
                register: function () { registrations++; throw new Error('registration blocked'); },
                addEventListener: function () {}
            }
        },
        localStorage: { getItem: function () { return null; }, removeItem: function () {} },
        setTimeout: setTimeout,
        clearTimeout: clearTimeout,
        Promise: Promise,
        console: { warn: function () { warned = true; } }
    });

    assert.doesNotThrow(function () { window.BF.push.init(); });
    await new Promise(setImmediate);
    assert.equal(registrations, 1);
    assert.equal(warned, true, 'service worker registration exceptions are logged and remain optional');
}

async function checkOptionalFirebaseFailuresDoNotBreakWorkerInstallOrOfflineNavigation() {
    const handlers = new Map();
    let shellPaths = [];
    let warnings = 0;
    const cache = {
        addAll: function (paths) { shellPaths = paths; return Promise.resolve(); },
        put: function () { return Promise.resolve(); },
        add: function (url) {
            return url.indexOf('firebase-messaging') >= 0 ? Promise.reject(new Error('optional vendor unavailable')) : Promise.resolve();
        }
    };
    const firebase = {
        apps: [],
        initializeApp: function () { throw new Error('optional config invalid'); },
        messaging: function () { throw new Error('messaging must not initialize'); }
    };
    const context = vm.createContext({
        URL,
        Promise,
        Set,
        Map,
        firebase,
        console: { warn: function () { warnings++; } },
        importScripts: function () { throw new Error('optional push script unavailable'); },
        caches: {
            open: function () { return Promise.resolve(cache); },
            match: function (url) { return Promise.resolve(url === '/offline.html' ? 'offline page' : undefined); }
        },
        fetch: function (request) {
            if (request === '/js/app/app-manifest.json') {
                return Promise.resolve({
                    ok: true,
                    clone: function () { return {}; },
                    json: function () { return Promise.resolve({ src: '/js/app/app-hash.js' }); }
                });
            }
            return Promise.reject(new Error('offline'));
        },
        self: {
            location: { origin: 'https://barkfluff.test' },
            BF_PWA_CONFIG: { firebase: {} },
            firebase: firebase,
            addEventListener: function (type, handler) { handlers.set(type, handler); }
        }
    });

    const workerPath = path.join(__dirname, '../wwwroot/service-worker.js');
    vm.runInContext(fs.readFileSync(workerPath, 'utf8'), context, { filename: workerPath });

    let install;
    handlers.get('install')({ waitUntil: function (promise) { install = promise; } });
    await install;
    assert.ok(shellPaths.includes('/offline.html'), 'offline page remains in the required app shell');
    assert.ok(warnings >= 3, 'optional imports and Firebase initialization failures are contained');

    let navigation;
    handlers.get('fetch')({
        request: { url: 'https://barkfluff.test/messenger', mode: 'navigate', method: 'GET' },
        respondWith: function (promise) { navigation = promise; }
    });
    assert.equal(await navigation, 'offline page', 'offline fallback still works without Firebase');
}

async function main() {
    await checkLogoutWithOldWorker();
    await checkInstallRegistrationWithoutPushConfiguration();
    await checkSynchronousRegistrationFailureIsOptional();
    await checkOptionalFirebaseFailuresDoNotBreakWorkerInstallOrOfflineNavigation();
    const uninitialized = createWorker(createIndexedDb(), []);
    await uninitialized.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '1', recipient_user_id: '7'
    });
    assert.equal(uninitialized.shown.length, 1, 'an uninitialized worker must accept an addressed push before page code sends account state');
    assert.equal(uninitialized.shown[0].options.data.accountId, '7');
    assert.equal(uninitialized.shown[0].options.tag, 'bf-chat-7-chat-a', 'regular chats keep one account-scoped notification tag');

    const legacyCard = { data: { chatId: 'chat-a' }, close: function () { this.closed = true; } };
    const legacyWorker = createWorker(createIndexedDb(), [legacyCard]);
    await legacyWorker.context.handlePushData({
        type: 'dismiss_chat_notifications', chat_id: 'chat-a', message_ids: '["1"]', recipient_user_id: '7'
    });
    assert.equal(legacyCard.closed, undefined, 'an exact addressed dismiss must not guess which account or message an old unscoped card represents');
    await legacyWorker.context.handlePushData({
        type: 'dismiss_chat_notifications', chat_id: 'chat-a', message_id: '1'
    });
    assert.equal(legacyCard.closed, true, 'legacy coarse dismiss still clears its old unscoped chat card');

    const database = createIndexedDb();
    const notifications = [
        { data: { type: 'new_message', chatId: 'chat-a', messageId: '100', accountId: '7' }, close: function () { this.closed = true; } },
        { data: { type: 'new_message', chatId: 'chat-a', messageId: '101', accountId: '7' }, close: function () { this.closed = true; } },
        { data: { type: 'new_message', chatId: 'chat-a', messageId: '9223372036854775807', accountId: '7' }, close: function () { this.closed = true; } },
        { data: { type: 'private_chat_invite', chatId: 'chat-a', messageId: '100', accountId: '7' }, close: function () { this.closed = true; } },
        { data: { type: 'new_message', chatId: 'chat-a', messageId: '101', accountId: '8' }, close: function () { this.closed = true; } }
    ];
    const first = createWorker(database, notifications);

    assert.equal((await sendMessage(first, { type: 'BF_PUSH_ACCOUNT', accountId: '7' })).ok, true);
    await first.context.handlePushData({
        type: 'dismiss_chat_notifications', chat_id: 'chat-a', message_ids: '["100"]', message_id: '100', recipient_user_id: '7'
    });
    assert.equal(notifications[0].closed, true, 'exactly read message 100 must be dismissed');
    assert.equal(notifications[1].closed, undefined, 'dismissing message 100 must leave newer message 101 visible');
    assert.equal(notifications[2].closed, undefined, 'large int64 message IDs must remain distinct');
    assert.equal(notifications[3].closed, undefined, 'chat dismiss must leave a private-chat invitation visible');
    assert.equal(notifications[4].closed, undefined, 'chat dismiss must not close another account notification');
    const oldUnscopedCard = { data: { chatId: 'chat-a' }, close: function () { this.closed = true; } };
    notifications.push(oldUnscopedCard);

    await first.context.handlePushData({
        type: 'dismiss_chat_notifications', chat_id: 'chat-a', message_ids: '["101","100","101"]', recipient_user_id: '7'
    });
    assert.equal(notifications[1].closed, true, 'reordered and duplicate exact read IDs must close their matching notification');
    assert.equal(notifications[2].closed, undefined, 'exact IDs must not be treated as a high-water mark');
    assert.equal(oldUnscopedCard.closed, undefined, 'an addressed exact dismiss must leave an old card with no account or message identity alone');

    await first.context.handlePushData({
        type: 'dismiss_chat_notifications', chat_id: 'chat-a', message_ids: '[]', message_id: '9223372036854775807', recipient_user_id: '7'
    });
    assert.equal(notifications[2].closed, undefined, 'an exact event must never fall back to the legacy coarse threshold');

    const restarted = createWorker(database, notifications);
    await restarted.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '100', recipient_user_id: '7'
    });
    assert.equal(restarted.shown.length, 0, 'dismissed exact message IDs must survive a service-worker restart');
    await restarted.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '102', recipient_user_id: '7'
    });
    assert.equal(restarted.shown.length, 1, 'unread messages must still be shown after restart');

    assert.equal((await sendMessage(restarted, { type: 'BF_PUSH_ACCOUNT', accountId: '8' })).ok, true);
    await restarted.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '103', recipient_user_id: '7'
    });
    assert.equal(restarted.shown.length, 1, 'a push for the previous account must be ignored after an account switch');
    await restarted.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '103', recipient_user_id: '8'
    });
    assert.equal(restarted.shown.length, 2, 'the active account must continue to receive its own notifications');
    await restarted.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '104', recipient_user_id: '8'
    });
    await restarted.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '105', recipient_user_id: '8'
    });
    assert.equal(restarted.shown[2].options.tag, restarted.shown[3].options.tag, 'new messages for one account/chat replace the same visible notification');
    await restarted.context.handlePushData({
        type: 'dismiss_chat_notifications', chat_id: 'chat-a', message_ids: '["104"]', recipient_user_id: '8'
    });
    const message104 = notifications.find(function (item) { return item.data.messageId === '104'; });
    const message105 = notifications.find(function (item) { return item.data.messageId === '105'; });
    assert.equal(message104.closed, true);
    assert.equal(message105.closed, undefined, 'reading an earlier message must leave the latest per-chat card visible');
    assert.equal((await sendMessage(restarted, { type: 'BF_PUSH_LOGOUT', accountId: '8' })).ok, true);
    const loggedOutState = await restarted.context.pushAccountState();
    assert.equal(loggedOutState.state, 'logged_out');
    assert.equal(loggedOutState.accountId, '8');
    await sendMessage(restarted, { type: 'BF_PUSH_ACCOUNT', accountId: '9' });
    await sendMessage(restarted, { type: 'BF_PUSH_LOGOUT', accountId: '8' });
    const activeState = await restarted.context.pushAccountState();
    assert.equal(activeState.state, 'active');
    assert.equal(activeState.accountId, '9', 'a delayed logout must not clear a newly active account');

    const loggedOut = createWorker(database, []);
    await loggedOut.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '104', recipient_user_id: '8'
    });
    assert.equal(loggedOut.shown.length, 0, 'a trusted-account push must be ignored after logout clears the active account');

    const clickNotifications = [];
    const clickWorker = createWorker(database, clickNotifications);
    await sendMessage(clickWorker, { type: 'BF_PUSH_ACCOUNT', accountId: '8' });
    const openedClient = {
        url: 'https://barkfluff.test/messenger',
        focused: false,
        message: null,
        postMessage: function (message) { this.message = message; },
        focus: function () { this.focused = true; return Promise.resolve(); }
    };
    clickWorker.clients.push(openedClient);
    let clickWait;
    let closed = false;
    clickWorker.handlers.get('notificationclick')({
        notification: { data: { chatId: 'chat-route', accountId: '8' }, close: function () { closed = true; } },
        waitUntil: function (promise) { clickWait = promise; }
    });
    await clickWait;
    assert.equal(closed, true, 'clicking a notification must close it');
    assert.equal(openedClient.message.type, 'bf-push-open', 'clicking a notification must preserve the existing route message');
    assert.equal(openedClient.message.chatId, 'chat-route', 'clicking a notification must preserve the selected chat');
    assert.equal(openedClient.focused, true, 'an existing messenger window must be focused');

    clickWorker.handlers.get('notificationclick')({
        notification: { data: { callId: 'incoming-call' }, close: function () {} },
        waitUntil: function (promise) { clickWait = promise; }
    });
    await clickWait;
    assert.equal(openedClient.message.callId, 'incoming-call', 'an unscoped call still opens for the signed-in user');

    let beginReadCheck;
    let finishReadCheck;
    const checkingReadState = new Promise(function (resolve) { beginReadCheck = resolve; });
    clickWorker.context.wasMessageRead = function () {
        return new Promise(function (resolve) {
            finishReadCheck = function () { resolve(false); };
            beginReadCheck();
        });
    };
    const pendingPush = clickWorker.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '106', recipient_user_id: '8'
    });
    await checkingReadState;
    await sendMessage(clickWorker, { type: 'BF_PUSH_LOGOUT', accountId: '8' });
    await sendMessage(clickWorker, { type: 'BF_PUSH_ACCOUNT', accountId: '9' });
    finishReadCheck();
    await pendingPush;
    assert.equal(clickWorker.shown.length, 0, 'an in-flight push must recheck the account before display');

    const retentionDb = createIndexedDb();
    const oldWorker = createWorker(retentionDb, []);
    await sendMessage(oldWorker, { type: 'BF_PUSH_ACCOUNT', accountId: '7' });
    await oldWorker.context.handlePushData({
        type: 'dismiss_chat_notifications', chat_id: 'chat-a', message_ids: '["100"]', recipient_user_id: '7'
    });
    const laterWorker = createWorker(retentionDb, []);
    vm.runInContext('Date.now = function () { return ' + (Date.now() + 2 * 86400000) + '; }', laterWorker.context);
    await laterWorker.context.handlePushData({
        type: 'dismiss_chat_notifications', chat_id: 'chat-a', message_ids: '["101"]', recipient_user_id: '7'
    });
    await laterWorker.context.handlePushData({
        type: 'new_message', chat_id: 'chat-a', message_id: '100', recipient_user_id: '7'
    });
    assert.equal(laterWorker.shown.length, 0, 'read IDs must survive delayed FCM delivery on a restarted worker');

    console.log('PASS: exact dismiss, restart persistence, account scoping, invitations, and notification click routes');
}

main().catch(function (error) {
    console.error(error);
    process.exitCode = 1;
});
