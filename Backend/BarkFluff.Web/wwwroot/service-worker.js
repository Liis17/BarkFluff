/* BarkFluff PWA shell and Firebase background notifications. */
try {
    importScripts('/pwa-config.js');
} catch (error) {
    console.warn('[pwa] optional push config unavailable', error);
}
try {
    importScripts('/js/vendor/firebase-messaging-compat.bundle.js');
} catch (error) {
    console.warn('[pwa] optional Firebase messaging unavailable', error);
}

const CACHE_NAME = 'barkfluff-shell-1d85f466';
const APP_SHELL = [
    '/', '/index.html', '/messenger', '/messenger.html', '/offline.html', '/manifest.webmanifest', '/favicon.ico',
    '/js/proto/barkfluff.bundle.js', '/js/vendor/livekit-client.bundle.js', '/js/vendor/hash-wasm.umd.min.js',
    '/js/i18n/ru.json', '/js/i18n/en.json', '/js/i18n/es.json', '/js/i18n/de.json', '/js/i18n/zh-Hans.json',
    '/css/icons.css', '/css/messenger.css', '/css/auth-confirmation.css', '/css/login-flow.css',
    '/js/app/i18n.js',
    '/js/app/app-loader.js',
    '/js/app/login-page.js', '/js/app/auth-confirmation.js',
    '/icons/pwa-icon-192.png', '/icons/pwa-icon-512.png'
];

function cacheCurrentAppBundle(cache) {
    return fetch('/js/app/app-manifest.json', { cache: 'no-store' })
        .then(function (response) {
            if (!response.ok) throw new Error('Could not load the messenger app manifest');
            var manifestResponse = response.clone();
            return response.json().then(function (manifest) {
                return cache.put('/js/app/app-manifest.json', manifestResponse).then(function () {
                    return manifest;
                });
            });
        })
        .then(function (manifest) {
            if (!manifest || typeof manifest.src !== 'string') throw new Error('Invalid messenger app manifest');
            return cache.add(manifest.src);
        });
}

self.addEventListener('install', function (event) {
    event.waitUntil(caches.open(CACHE_NAME).then(function (cache) {
        return cache.addAll(APP_SHELL).then(function () {
            return cacheCurrentAppBundle(cache);
        }).then(function () {
            return cache.add('/js/vendor/firebase-messaging-compat.bundle.js').catch(function () {});
        });
    }));
});

self.addEventListener('activate', function (event) {
    event.waitUntil(caches.keys().then(function (keys) {
        return Promise.all(keys.filter(function (key) {
            return key.startsWith('barkfluff-shell-') && key !== CACHE_NAME;
        }).map(function (key) { return caches.delete(key); }));
    }));
});

self.addEventListener('message', function (event) {
    if (event.data && event.data.type === 'SKIP_WAITING') self.skipWaiting();
});

self.addEventListener('fetch', function (event) {
    const request = event.request;
    const url = new URL(request.url);
    if (url.origin !== self.location.origin || request.method !== 'GET') return;
    if (url.pathname.startsWith('/barkfluff.') || url.pathname.startsWith('/api/') ||
        url.pathname === '/pwa-config.js' || url.pathname === '/node-config.js' ||
        url.pathname.startsWith('/legal/')) return;

    if (url.pathname === '/js/app/app-manifest.json') {
        event.respondWith(fetch(request).then(function (response) {
            if (response.ok) {
                var cachedResponse = response.clone();
                caches.open(CACHE_NAME).then(function (cache) {
                    return cache.put('/js/app/app-manifest.json', cachedResponse);
                });
            }
            return response;
        }).catch(function () {
            return caches.match('/js/app/app-manifest.json');
        }));
        return;
    }

    if (request.mode === 'navigate') {
        event.respondWith(fetch(request).catch(function () { return caches.match('/offline.html'); }));
        return;
    }

    if (url.pathname.startsWith('/icons/')) {
        event.respondWith(caches.match(request, { ignoreSearch: true }).then(function (cached) {
            if (cached) return cached;
            return fetch(request).then(function (response) {
                if (response.ok) {
                    var copy = response.clone();
                    caches.open(CACHE_NAME).then(function (cache) { return cache.put(request, copy); });
                }
                return response;
            });
        }));
        return;
    }

    if (url.pathname.startsWith('/js/') || url.pathname.startsWith('/css/') ||
        url.pathname === '/favicon.ico' || url.pathname === '/manifest.webmanifest') {
        event.respondWith(caches.match(request, { ignoreSearch: true }).then(function (cached) {
            return cached || fetch(request);
        }));
    }
});

function notificationDetails(data, account) {
    const type = data.type || '';
    const name = data.sender_name || data.inviter_name || data.caller_name || 'BarkFluff';
    if (type === 'new_message') return {
        title: 'BarkFluff',
        body: name + ': новое сообщение',
        tag: 'bf-chat-' + account + '-' + data.chat_id
    };
    if (type === 'private_chat_invite') return {
        title: 'BarkFluff',
        body: name + ' приглашает в приватный чат',
        tag: 'bf-chat-' + data.chat_id + '-invite'
    };
    if (type === 'incoming_call') return { title: 'BarkFluff', body: 'Входящий звонок от ' + name, tag: 'bf-call-' + data.call_id };
    if (type === 'admin_broadcast') return { title: 'BarkFluff', body: 'Новое системное уведомление', tag: 'bf-admin-broadcast' };
    return null;
}

function isDismiss(data) {
    if (data.type === 'dismiss_chat_notifications') return 'chat';
    if (data.type === 'dismiss_call') return 'bf-call-' + data.call_id;
    return null;
}

function isVisibleChatOpen(client, chatId) {
    if (client.visibilityState !== 'visible') return false;
    const url = new URL(client.url);
    return (url.pathname === '/messenger' || url.pathname === '/messenger.html') &&
        url.searchParams.get('chat') === String(chatId);
}

const pushReadDatabaseName = 'barkfluff-push-read-state';
const pushReadStoreName = 'read-message-ids';
const pushReadMemory = new Map();
const pushDeliveryQueues = new Map();
// Match the default Firebase message lifespan and cover requests already in flight.
const pushReadRetentionMs = (28 * 24 * 60 + 15) * 60 * 1000;
const activePushAccountKey = 'active-account';
let nextPushReadCleanupAt = 0;

function positiveInt64(value) {
    if (typeof value !== 'string' || !/^[0-9]+$/.test(value)) return null;
    const normalized = value.replace(/^0+(?=\d)/, '');
    if (normalized === '0' || normalized.length > 19 ||
        normalized.length === 19 && normalized > '9223372036854775807') return null;
    return normalized;
}

function compareInt64(left, right) {
    if (left.length !== right.length) return left.length < right.length ? -1 : 1;
    return left === right ? 0 : left < right ? -1 : 1;
}

function accountId(data) {
    return String(data.recipient_user_id || 'legacy');
}

function hasRecipientAccount(data) {
    return typeof data.recipient_user_id === 'string' && data.recipient_user_id.length > 0;
}

function isExactReadEvent(data) {
    return Object.prototype.hasOwnProperty.call(data, 'message_ids');
}

function readKey(account, chatId, messageId) {
    return 'message|' + account + '|' + chatId + '|' + messageId;
}

function boundaryKey(account, chatId) {
    return 'boundary|' + account + '|' + chatId;
}

function openPushReadDatabase() {
    if (typeof indexedDB === 'undefined') return Promise.resolve(null);
    return new Promise(function (resolve, reject) {
        const request = indexedDB.open(pushReadDatabaseName, 1);
        request.onupgradeneeded = function () {
            if (!request.result.objectStoreNames.contains(pushReadStoreName)) {
                request.result.createObjectStore(pushReadStoreName, { keyPath: 'key' });
            }
        };
        request.onsuccess = function () { resolve(request.result); };
        request.onerror = function () { reject(request.error || new Error('Could not open push read state')); };
    });
}

function wasMessageRead(account, chatId, messageId) {
    const exactKey = readKey(account, chatId, messageId);
    const rangeKey = boundaryKey(account, chatId);
    if (pushReadMemory.has(exactKey)) return Promise.resolve(true);
    if (typeof indexedDB === 'undefined') {
        const boundary = pushReadMemory.get(rangeKey);
        return Promise.resolve(boundary !== undefined && compareInt64(messageId, boundary) <= 0);
    }

    return openPushReadDatabase().then(function (database) {
        return new Promise(function (resolve, reject) {
            const transaction = database.transaction(pushReadStoreName, 'readonly');
            const store = transaction.objectStore(pushReadStoreName);
            const exactRequest = store.get(exactKey);
            const boundaryRequest = store.get(rangeKey);
            let exact;
            let boundary;
            exactRequest.onsuccess = function () { exact = exactRequest.result; };
            boundaryRequest.onsuccess = function () { boundary = boundaryRequest.result; };
            transaction.oncomplete = function () {
                resolve(Boolean(exact) || Boolean(boundary && compareInt64(messageId, boundary.messageId) <= 0));
                database.close();
            };
            transaction.onerror = function () {
                reject(transaction.error || new Error('Could not read push read state'));
                database.close();
            };
        });
    });
}

function parseReadIds(data) {
    if (Array.isArray(data.message_ids)) return Array.from(new Set(data.message_ids.map(positiveInt64).filter(Boolean)));
    if (typeof data.message_ids === 'string') {
        try {
            const parsed = JSON.parse(data.message_ids);
            if (Array.isArray(parsed)) return Array.from(new Set(parsed.map(positiveInt64).filter(Boolean)));
        } catch (_) {
            return Array.from(new Set(data.message_ids.split(',').map(positiveInt64).filter(Boolean)));
        }
    }
    return [];
}

function pushAccountState() {
    if (typeof indexedDB === 'undefined') {
        return Promise.resolve(pushReadMemory.get(activePushAccountKey) || { state: 'uninitialized', accountId: '' });
    }
    return openPushReadDatabase().then(function (database) {
        return new Promise(function (resolve, reject) {
            const transaction = database.transaction(pushReadStoreName, 'readonly');
            const request = transaction.objectStore(pushReadStoreName).get(activePushAccountKey);
            request.onsuccess = function () {
                const record = request.result;
                if (!record) resolve({ state: 'uninitialized', accountId: '' });
                else resolve({
                    state: record.state || 'active',
                    accountId: record.accountId || ''
                });
            };
            transaction.onerror = function () {
                reject(transaction.error || new Error('Could not read active push account'));
                database.close();
            };
            transaction.oncomplete = function () { database.close(); };
        });
    });
}

function setActiveAccount(account) {
    const normalized = String(account || '');
    if (typeof indexedDB === 'undefined') {
        if (normalized) pushReadMemory.set(activePushAccountKey, { state: 'active', accountId: normalized });
        else pushReadMemory.delete(activePushAccountKey);
        return Promise.resolve();
    }
    return openPushReadDatabase().then(function (database) {
        return new Promise(function (resolve, reject) {
            const transaction = database.transaction(pushReadStoreName, 'readwrite');
            const store = transaction.objectStore(pushReadStoreName);
            if (normalized) store.put({ key: activePushAccountKey, state: 'active', accountId: normalized });
            else store.delete(activePushAccountKey);
            transaction.oncomplete = function () { resolve(); database.close(); };
            transaction.onerror = function () {
                reject(transaction.error || new Error('Could not update active push account'));
                database.close();
            };
        });
    });
}

function clearPushAccountOnLogout(account) {
    const normalized = String(account || '');
    if (typeof indexedDB === 'undefined') {
        const current = pushReadMemory.get(activePushAccountKey);
        if (!current || current.state !== 'active' || current.accountId !== normalized) return Promise.resolve();
        Array.from(pushReadMemory.keys()).forEach(function (key) {
            if (key.startsWith('message|' + normalized + '|') || key.startsWith('boundary|' + normalized + '|')) {
                pushReadMemory.delete(key);
            }
        });
        pushReadMemory.set(activePushAccountKey, { state: 'logged_out', accountId: normalized });
        return Promise.resolve();
    }

    return openPushReadDatabase().then(function (database) {
        return new Promise(function (resolve, reject) {
            const transaction = database.transaction(pushReadStoreName, 'readwrite');
            const store = transaction.objectStore(pushReadStoreName);
            const activeRequest = store.get(activePushAccountKey);
            activeRequest.onsuccess = function () {
                const current = activeRequest.result;
                if (!current || current.state === 'logged_out' || current.accountId !== normalized) return;
                const recordsRequest = store.getAll();
                recordsRequest.onsuccess = function () {
                    recordsRequest.result.filter(function (item) {
                        return item.accountId === normalized && item.key !== activePushAccountKey;
                    }).forEach(function (item) { store.delete(item.key); });
                    store.put({ key: activePushAccountKey, state: 'logged_out', accountId: normalized });
                };
            };
            transaction.oncomplete = function () { resolve(); database.close(); };
            transaction.onerror = function () {
                reject(transaction.error || new Error('Could not clear push account state'));
                database.close();
            };
        });
    });
}

function canUsePushAccount(state, account) {
    if (state.state === 'uninitialized') return true;
    return state.state === 'active' && state.accountId === account;
}

function rememberReadMessages(data) {
    const account = accountId(data);
    const chatId = String(data.chat_id || '');
    const exactIds = Array.from(new Set(parseReadIds(data)));
    const legacyBoundary = !isExactReadEvent(data) && exactIds.length === 0
        ? positiveInt64(data.message_id)
        : null;
    if (!chatId || exactIds.length === 0 && !legacyBoundary) return Promise.resolve();

    if (typeof indexedDB === 'undefined') {
        exactIds.forEach(function (messageId) {
            pushReadMemory.set(readKey(account, chatId, messageId), true);
        });
        if (legacyBoundary) {
            const key = boundaryKey(account, chatId);
            const previous = pushReadMemory.get(key);
            if (!previous || compareInt64(legacyBoundary, previous) > 0) pushReadMemory.set(key, legacyBoundary);
        }
        return Promise.resolve();
    }

    return openPushReadDatabase().then(function (database) {
        return new Promise(function (resolve, reject) {
            const transaction = database.transaction(pushReadStoreName, 'readwrite');
            const store = transaction.objectStore(pushReadStoreName);
            exactIds.forEach(function (messageId) {
                store.put({
                    key: readKey(account, chatId, messageId),
                    accountId: account,
                    chatId: chatId,
                    messageId: messageId,
                    readAt: Date.now()
                });
            });
            if (legacyBoundary) {
                const key = boundaryKey(account, chatId);
                const request = store.get(key);
                request.onsuccess = function () {
                    const previous = request.result && request.result.messageId;
                    if (!previous || compareInt64(legacyBoundary, previous) > 0) {
                        store.put({ key: key, accountId: account, chatId: chatId, messageId: legacyBoundary });
                    }
                };
            }

            const now = Date.now();
            if (now >= nextPushReadCleanupAt) {
                nextPushReadCleanupAt = now + 60 * 60 * 1000;
                const cleanupRequest = store.getAll();
                cleanupRequest.onsuccess = function () {
                    cleanupRequest.result
                        .filter(function (item) {
                            return item.key.startsWith('message|') && item.readAt < now - pushReadRetentionMs;
                        })
                        .forEach(function (item) { store.delete(item.key); });
                };
            }
            transaction.oncomplete = function () {
                resolve();
                database.close();
            };
            transaction.onerror = function () {
                reject(transaction.error || new Error('Could not persist push read state'));
                database.close();
            };
        });
    });
}

function handleChatDismiss(data) {
    return pushAccountState().then(function (state) {
        const account = accountId(data);
        if (hasRecipientAccount(data) && !canUsePushAccount(state, account)) return [];
        if (!hasRecipientAccount(data) && state.state === 'logged_out') return [];
        return rememberReadMessages(data).then(function () {
            return self.registration.getNotifications();
        });
    }).then(function (items) {
        if (!items) return;
        const account = accountId(data);
        const chatId = String(data.chat_id || '');
        const exactIds = new Set(parseReadIds(data));
        const exactEvent = isExactReadEvent(data);
        const legacyBoundary = !exactEvent ? positiveInt64(data.message_id) : null;
        items.forEach(function (item) {
            const details = item.data || {};
            if (String(details.chatId || '') !== chatId) return;
            if (details.type && details.type !== 'new_message') return;
            if (String(details.accountId || 'legacy') !== account) return;
            if (!details.messageId) {
                if (!exactEvent && !hasRecipientAccount(data) && account === 'legacy' && legacyBoundary !== null) {
                    item.close();
                }
                return;
            }
            const notificationMessageId = positiveInt64(details.messageId);
            if (!notificationMessageId) return;
            const shouldClose = exactEvent
                ? exactIds.has(notificationMessageId)
                : legacyBoundary !== null && compareInt64(notificationMessageId, legacyBoundary) <= 0;
            if (shouldClose) item.close();
        });
    });
}

function serializeChatDelivery(data, action) {
    const key = accountId(data) + '|' + String(data.chat_id || '');
    const previous = pushDeliveryQueues.get(key) || Promise.resolve();
    const current = previous.catch(function () {}).then(action);
    pushDeliveryQueues.set(key, current);
    return current.finally(function () {
        if (pushDeliveryQueues.get(key) === current) pushDeliveryQueues.delete(key);
    });
}

function handlePushData(data) {
    data = data || {};
    const dismissTag = isDismiss(data);
    if (dismissTag) {
        if (dismissTag === 'chat') return serializeChatDelivery(data, function () { return handleChatDismiss(data); });
        return self.registration.getNotifications({ tag: dismissTag }).then(function (items) {
            items.forEach(function (item) { item.close(); });
        });
    }

    const show = function () {
        return self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(function (clients) {
            if (data.type === 'new_message' && clients.some(function (client) {
                return isVisibleChatOpen(client, data.chat_id);
            })) return;

            const details = notificationDetails(data, 'legacy');
            if (!details) return;
            if (data.avatar_url && /^https:\/\//i.test(data.avatar_url)) details.icon = data.avatar_url;
            details.data = {
                type: data.type || '',
                chatId: data.chat_id || '',
                callId: data.call_id || '',
                messageId: data.message_id || '',
                accountId: hasRecipientAccount(data) ? accountId(data) : ''
            };

            if (data.type === 'new_message') {
                const messageId = positiveInt64(data.message_id);
                if (!messageId) return;
                return pushAccountState().then(function (state) {
                    let pushAccount;
                    if (hasRecipientAccount(data)) {
                        pushAccount = accountId(data);
                        if (!canUsePushAccount(state, pushAccount)) return;
                    } else {
                        // Unaddressed legacy messages are only safe before this worker knows an account.
                        if (state.state !== 'uninitialized') return;
                        pushAccount = 'legacy';
                    }
                    const messageDetails = notificationDetails(data, pushAccount);
                    if (!messageDetails) return;
                    if (data.avatar_url && /^https:\/\//i.test(data.avatar_url)) messageDetails.icon = data.avatar_url;
                    messageDetails.data = {
                        type: data.type || '',
                        chatId: data.chat_id || '',
                        callId: data.call_id || '',
                        messageId: data.message_id || '',
                        accountId: pushAccount
                    };
                    return wasMessageRead(pushAccount, String(data.chat_id || ''), messageId).then(function (alreadyRead) {
                        if (alreadyRead) return;
                        return pushAccountState().then(function (current) {
                            if (canUsePushAccount(current, pushAccount)) {
                                return self.registration.showNotification(messageDetails.title, messageDetails);
                            }
                        });
                    });
                });
            }
            return self.registration.showNotification(details.title, details);
        });
    };

    if (data.type === 'new_message') return serializeChatDelivery(data, show);
    return show();
}

self.addEventListener('message', function (event) {
    if (!event.data) return;
    const type = event.data.type;
    const account = String(event.data.accountId || '');
    let operation;
    if (type === 'BF_PUSH_ACCOUNT' && account) {
        operation = setActiveAccount(account);
    } else if (type === 'BF_PUSH_LOGOUT' && account) {
        operation = clearPushAccountOnLogout(account);
    } else {
        return;
    }

    if (event.waitUntil) event.waitUntil(operation);
    operation.then(function () {
        if (event.ports && event.ports[0]) event.ports[0].postMessage({ ok: true });
    }).catch(function () {
        if (event.ports && event.ports[0]) event.ports[0].postMessage({ ok: false });
    });
});

self.addEventListener('notificationclick', function (event) {
    event.notification.close();
    const data = event.notification.data || {};
    const target = new URL('/messenger', self.location.origin);
    if (data.chatId) target.searchParams.set('chat', data.chatId);
    if (data.callId) target.searchParams.set('call', data.callId);

    event.waitUntil(pushAccountState().then(function (state) {
        if (data.accountId && !canUsePushAccount(state, String(data.accountId))) return;
        return self.clients.matchAll({ type: 'window', includeUncontrolled: true }).then(function (clients) {
            const client = clients.find(function (item) {
                return new URL(item.url).pathname === '/messenger';
            });
            if (client) {
                client.postMessage({ type: 'bf-push-open', chatId: data.chatId, callId: data.callId });
                return client.focus();
            }
            return self.clients.openWindow(target.href);
        });
    }));
});

try {
    if (self.BF_PWA_CONFIG && self.BF_PWA_CONFIG.firebase && self.firebase) {
        if (!firebase.apps || firebase.apps.length === 0) firebase.initializeApp(self.BF_PWA_CONFIG.firebase);
        firebase.messaging().onBackgroundMessage(function (payload) {
            return handlePushData(payload && payload.data);
        });
    }
} catch (error) {
    console.warn('[pwa] optional background messaging initialization failed', error);
}
