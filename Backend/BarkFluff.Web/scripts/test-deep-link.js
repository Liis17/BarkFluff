const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

async function settle() {
    for (var i = 0; i < 10; i++) await new Promise((resolve) => setImmediate(resolve));
}

function createHarness(options) {
    var chats = (options && options.chats) || [];
    var opened = [];
    var authorizedOpened = [];
    var loadCalls = 0;
    var replaced = [];
    var cookieValue = (options && options.cookie) || '';
    var cookieWrites = [];
    var document = {};
    Object.defineProperty(document, 'cookie', {
        get: function () {
            return cookieValue;
        },
        set: function (value) {
            cookieWrites.push(value);
            cookieValue = value;
        }
    });
    var users = (options && options.users) || [];
    var getCalls = [];
    var resolvedChats = [];
    var getChat = options && options.getChat;
    var BF = {
        api: {
            searchUsers: function () {
                return Promise.resolve({ users: users });
            },
            getPersonChatId: function (userId) {
                return Promise.resolve({ chatId: 'chat-of-' + userId });
            },
            getChat: function (chatId, signal) {
                getCalls.push({ chatId: chatId, signal: signal });
                return getChat ? getChat(chatId, signal) : Promise.resolve({ id: chatId });
            }
        }
    };
    var location = { href: (options && options.href) || 'https://web.test/messenger', hostname: (options && options.hostname) || 'web.test' };
    var context = vm.createContext({
        BF: BF,
        document: document,
        location: location,
        URL: URL,
        Promise: Promise,
        console: { error: function () {} }
    });
    context.window = {
        BF: BF,
        location: location,
        history: {
            replaceState: function (state, title, url) {
                replaced.push(url);
            }
        }
    };
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../wwwroot/js/app/deep-link.js'), 'utf8'), context);
    BF.deepLink.init({
        getChats: function () {
            return chats;
        },
        loadChats: function () {
            loadCalls++;
            // Защита от зацикливания: без неё регрессия «перезагружать список при каждом промахе» вешала бы тест.
            if (loadCalls > 3) return Promise.reject(new Error('loadChats is called in a loop'));
            return Promise.resolve().then(function () {
                if (options && options.afterLoad) chats = chats.concat(options.afterLoad);
            });
        },
        getChat: function (chatId, signal) {
            return BF.api.getChat(chatId, signal);
        },
        addChat: function (chat) {
            resolvedChats.push(chat);
            var existing = chats.findIndex(function (item) { return String(item.id) === String(chat.id); });
            if (existing >= 0) chats[existing] = Object.assign({}, chats[existing], chat);
            else chats = chats.concat(chat);
        },
        openChat: function (chatId) {
            opened.push(chatId);
        },
        openAuthorizedChat:
            options && options.openAuthorizedChat
                ? function (chatId) {
                      authorizedOpened.push(chatId);
                      options.openAuthorizedChat(chatId);
                  }
                : null
    });
    return {
        BF: BF,
        document: document,
        cookieWrites: cookieWrites,
        opened: opened,
        authorizedOpened: authorizedOpened,
        replaced: replaced,
        loadCalls: function () {
            return loadCalls;
        },
        getCalls: getCalls,
        resolvedChats: resolvedChats,
        addChat: function (chat) {
            chats = chats.concat(chat);
        }
    };
}

async function test(name, fn) {
    await fn();
    console.log('PASS: ' + name);
}

async function main() {
    await test('a push for a known chat opens it right away', async function () {
        var h = createHarness({ chats: [{ id: 5 }] });
        h.BF.deepLink.openFromPush('5'); // id из push приходит строкой
        assert.deepEqual(h.opened, ['5']);
        assert.equal(h.loadCalls(), 0);
    });

    await test('an unloaded push target is fetched directly and merged without reloading the chat list', async function () {
        var h = createHarness({ chats: [{ id: '1', title: 'Loaded' }] });
        h.BF.deepLink.openFromPush('9');
        await settle();
        assert.equal(h.loadCalls(), 0);
        assert.deepEqual(h.getCalls.map(function (call) { return call.chatId; }), ['9']);
        assert.deepEqual(h.opened, ['9']);
        assert.equal(h.resolvedChats[0].id, '9');
    });

    await test('only the latest unresolved chat intent opens', async function () {
        var pending = {};
        var h = createHarness({
            chats: [],
            getChat: function (id) {
                return new Promise(function (resolve) { pending[id] = resolve; });
            }
        });
        h.BF.deepLink.openFromPush('first');
        await settle();
        h.BF.deepLink.openFromPush('second');
        await settle();
        pending.first({ id: 'first' });
        await settle();
        assert.deepEqual(h.opened, []);
        pending.second({ id: 'second' });
        await settle();
        assert.deepEqual(h.opened, ['second']);
    });

    await test('the same unresolved target shares one GetChat request', async function () {
        var resolveTarget;
        var h = createHarness({
            chats: [],
            getChat: function (id) {
                return new Promise(function (resolve) { resolveTarget = function () { resolve({ id: id }); }; });
            }
        });
        h.BF.deepLink.openFromPush('same-target');
        await settle();
        h.BF.deepLink.openFromPush('same-target');
        assert.equal(h.getCalls.length, 1);
        resolveTarget();
        await settle();
        assert.deepEqual(h.opened, ['same-target']);
    });

    await test('choosing another chat cancels a pending deep link', async function () {
        var resolveTarget;
        var h = createHarness({
            chats: [],
            getChat: function () { return new Promise(function (resolve) { resolveTarget = resolve; }); }
        });
        h.BF.deepLink.openFromPush('target');
        await settle();
        h.BF.deepLink.cancelPending();
        resolveTarget({ id: 'target' });
        await settle();
        assert.deepEqual(h.opened, []);
    });

    await test('an unavailable target can be retried after GetChat fails', async function () {
        var attempt = 0;
        var h = createHarness({
            chats: [{ id: 1 }],
            getChat: function (id) {
                attempt++;
                return attempt === 1 ? Promise.reject(new Error('unavailable')) : Promise.resolve({ id: id });
            }
        });
        h.BF.deepLink.openFromPush('42');
        await settle();
        assert.equal(attempt, 1);
        h.BF.deepLink.openPending();
        await settle();
        assert.deepEqual(h.opened, ['42']);
        h.BF.deepLink.openPending();
        assert.deepEqual(h.opened, ['42'], 'the pending link is consumed');
    });

    await test('?chat= is removed from the address and the chat is opened', async function () {
        var h = createHarness({ chats: [{ id: 7 }], href: 'https://web.test/messenger?chat=7&call=1&x=y#top' });
        h.BF.deepLink.openFromUrl();
        assert.deepEqual(h.replaced, ['/messenger?x=y#top']);
        assert.deepEqual(h.opened, ['7']);

        var none = createHarness({ chats: [], href: 'https://web.test/messenger' });
        none.BF.deepLink.openFromUrl();
        assert.deepEqual(none.replaced, []);
        assert.deepEqual(none.opened, []);
    });

    await test('?stickers= is removed from the address and opens the sticker pack window', async function () {
        var h = createHarness({ chats: [], href: 'https://web.test/messenger?stickers=shark_liis' });
        var openedPacks = [];
        h.BF.stickerPack = {
            openByName: function (name) {
                openedPacks.push(name);
            }
        };
        h.BF.deepLink.openFromUrl();
        assert.deepEqual(h.replaced, ['/messenger']);
        assert.deepEqual(openedPacks, ['shark_liis']);
        assert.deepEqual(h.opened, []);
    });

    await test('the bf_open_chat cookie opens the chat of the exactly matching username and is consumed', async function () {
        var h = createHarness({
            cookie: 'a=1; bf_open_chat=Alice; b=2',
            openAuthorizedChat: function () {},
            users: [
                { id: 1, username: 'alice2' },
                { id: 2, username: 'ALICE' }
            ]
        });
        h.BF.deepLink.openFromCookie();
        await settle();
        assert.deepEqual(h.authorizedOpened, ['chat-of-2'], 'the resolved profile chat uses the trusted opener');
        assert.deepEqual(h.opened, [], 'the profile cookie does not re-fetch the newly created chat through GetChat');
        assert.deepEqual(h.getCalls, []);
        assert.match(h.document.cookie, /bf_open_chat=; path=\/; expires=Thu, 01 Jan 1970/, 'cookie is deleted');

        var noMatch = createHarness({ cookie: 'bf_open_chat=bob', users: [{ id: 3, username: 'bobby' }] });
        noMatch.BF.deepLink.openFromCookie();
        await settle();
        assert.deepEqual(noMatch.opened, [], 'no exact match — nothing is opened');
    });

    await test('the public-domain cookie is removed for BarkFluff subdomains only', async function () {
        var unrelated = createHarness({ cookie: 'bf_open_chat=alice', hostname: 'example.test', users: [] });
        unrelated.BF.deepLink.openFromCookie();
        await settle();
        assert.equal(
            unrelated.cookieWrites.some(function (value) {
                return value.indexOf('domain=') >= 0;
            }),
            false,
            'an unrelated hostname only deletes its host cookie'
        );

        var onDomain = createHarness({
            cookie: 'bf_open_chat=alice',
            hostname: 'web.barkfluff.com',
            users: []
        });
        onDomain.BF.deepLink.openFromCookie();
        await settle();
        assert.equal(
            onDomain.cookieWrites.filter(function (value) {
                return value.indexOf('domain=.barkfluff.com') >= 0;
            }).length,
            1,
            'a matching hostname expires the cookie at the shared domain once'
        );
    });
}

main().catch(function (error) {
    console.error('FAIL: ' + error.message);
    process.exitCode = 1;
});
