const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function makeElement() {
    const classes = new Set();
    const element = {
        hidden: false,
        disabled: false,
        value: '',
        textContent: '',
        className: '',
        style: {},
        children: [],
        listeners: {},
        parentElement: null,
        classList: {
            add: function (name) {
                classes.add(name);
            },
            remove: function () {
                Array.from(arguments).forEach(function (name) {
                    classes.delete(name);
                });
            },
            toggle: function (name, enabled) {
                if (enabled) classes.add(name);
                else classes.delete(name);
                return !!enabled;
            },
            contains: function (name) {
                return classes.has(name);
            }
        },
        addEventListener: function (name, callback) {
            this.listeners[name] = callback;
        },
        removeEventListener: function () {},
        appendChild: function (child) {
            this.children.push(child);
            return child;
        },
        replaceChildren: function () {
            this.children = [];
        },
        querySelector: function () {
            return makeElement();
        },
        querySelectorAll: function () {
            return [];
        },
        setAttribute: function () {},
        removeAttribute: function () {},
        focus: function () {},
        scrollIntoView: function () {}
    };
    let html = '';
    Object.defineProperty(element, 'innerHTML', {
        get: function () {
            return html;
        },
        set: function (value) {
            html = value;
            element.children = [];
        }
    });
    return element;
}

function makeModule(name, captured) {
    const methods = {};
    return new Proxy(methods, {
        get: function (target, key) {
            if (Object.prototype.hasOwnProperty.call(target, key)) return target[key];
            if (key === 'init') {
                return function (options) {
                    captured[name] = options;
                };
            }
            if (key === 'isChatMuted')
                return function (chat) {
                    return !!chat.muted;
                };
            if (key === 'isSavedMessages')
                return function (chat) {
                    return !!chat && chat.id === 'saved';
                };
            if (key === 'isOpen')
                return function () {
                    return false;
                };
            if (key === 'load' || key === 'refreshQuiet')
                return function () {
                    return Promise.resolve();
                };
            if (key === 'render') return function () {};
            return function () {};
        }
    });
}

function createHarness(historyModule) {
    const captured = {};
    const listeners = {};
    const elements = new Map();
    const apiCalls = { getChat: [], getChatInfo: [], personChat: [], listLoads: [] };
    const realtimeHandlers = {};
    const modules = [
        'mediaViewer',
        'chatCalls',
        'attention',
        'chatList',
        'presence',
        'feed',
        'sendQueue',
        'composer',
        'markRead',
        'connection',
        'search',
        'chatMedia',
        'chatBackground',
        'profile',
        'groupInfo',
        'settings',
        'attach',
        'sidebarResize',
        'pendingSends',
        'pendingFiles',
        'drafts',
        'imageEditor',
        'callHistory',
        'stickerPicker',
        'forward',
        'messageMenu',
        'privateChatUI',
        'pinned',
        'push',
        'newchat',
        'cmdPalette',
        'stickerPack',
        'calls',
        'personalization',
        'userBadges',
        'pages',
        'sound',
        'icons',
        'node',
        'clients'
    ];
    const BF = {};
    modules.forEach(function (name) {
        BF[name] = makeModule(name, captured);
    });
    if (historyModule) BF.history = historyModule;
    BF.tokens = {
        get: function () {
            return 'test-token';
        },
        getAccessToken: function () {
            return 'test-token';
        },
        isAccessExpired: function () {
            return false;
        }
    };
    BF.i18n = {
        ready: Promise.resolve(),
        t: function (key) {
            return key;
        },
        tp: function (key) {
            return key;
        },
        onChange: function () {}
    };
    BF.utils = {
        parseJwtPayload: function () {
            return { 'x-user-id': '7' };
        },
        createFeedSkeleton: function () {
            return { clear: function () {}, schedule: function () {} };
        },
        escapeHtml: String,
        isRestrictedUser: function () {
            return false;
        },
        restrictedUserName: function () {
            return 'Unavailable';
        },
        formatChatListTime: function () {
            return '12:00';
        },
        closeOverlay: function () {},
        openOverlay: function () {}
    };
    BF.api = {
        getChat: function (chatId) {
            apiCalls.getChat.push(String(chatId));
            return Promise.reject(new Error('unavailable'));
        },
        getChatInfo: function (chatId) {
            apiCalls.getChatInfo.push(String(chatId));
            return Promise.resolve({ id: chatId, title: 'Details', isGroupChat: false, membersId: [] });
        },
        listMessages: function () {
            return Promise.resolve({ messages: [] });
        },
        getPersonChatId: function (userId) {
            apiCalls.personChat.push(userId);
            return Promise.resolve({ chatId: userId === 7 ? 'saved' : 'person-' + userId });
        },
        getUser: function () {
            return Promise.resolve({ user: null });
        },
        getOnlineStatus: function () {
            return Promise.resolve({ statuses: [] });
        },
        searchUsers: function () {
            return Promise.resolve({ users: [] });
        }
    };
    BF.realtime = {
        on: function (name, callback) {
            (realtimeHandlers[name] || (realtimeHandlers[name] = [])).push(callback);
        },
        emit: function (name, data) {
            (realtimeHandlers[name] || []).forEach(function (callback) {
                callback(data);
            });
        },
        startAll: function () {},
        unsubscribeTyping: function () {},
        subscribeTyping: function () {}
    };
    BF.chatList.isSavedMessages = function (chat) {
        return !!chat && chat.id === 'saved';
    };
    BF.chatList.load = function (reset) {
        apiCalls.listLoads.push(reset);
        return Promise.resolve();
    };
    BF.chatList.render = function () {};
    BF.chatList.refreshQuiet = function () {
        return Promise.resolve();
    };
    BF.chatCalls.setChatButtonsVisible = function () {};
    BF.chatCalls.setProfileButtonsVisible = function () {};
    BF.messageEvents = undefined;
    BF.deepLink = undefined;
    BF.mobileNavigation = undefined;

    const document = {
        cookie: '',
        documentElement: { style: { setProperty: function () {} } },
        querySelector: function (selector) {
            if (!elements.has(selector)) {
                const element = makeElement();
                if (selector === '#messagesArea') element.parentElement = makeElement();
                elements.set(selector, element);
            }
            return elements.get(selector);
        },
        getElementById: function (id) {
            return document.querySelector('#' + id);
        },
        createElement: function () {
            return makeElement();
        },
        addEventListener: function () {}
    };
    const history = {
        state: null,
        replaceState: function (state) {
            this.state = state;
        },
        pushState: function (state) {
            this.state = state;
        },
        back: function () {}
    };
    const window = {
        BF: BF,
        innerWidth: 1200,
        location: { href: 'https://web.test/messenger' },
        history: history,
        addEventListener: function (name, callback) {
            (listeners[name] || (listeners[name] = [])).push(callback);
        },
        confirm: function () {
            return false;
        }
    };
    const navigator = { serviceWorker: { addEventListener: function () {} } };
    const context = vm.createContext({
        BF: BF,
        window: window,
        document: document,
        navigator: navigator,
        URL: URL,
        Map: Map,
        Promise: Promise,
        AbortController: AbortController,
        setTimeout: function (callback) {
            callback();
            return 1;
        },
        clearTimeout: function () {},
        setInterval: function () {
            return 1;
        },
        MutationObserver: function () {
            this.observe = function () {};
        },
        console: { error: function () {} }
    });
    const appPath = path.join(__dirname, '../wwwroot/js/app');
    ['deep-link.js', 'mobile-navigation.js', 'message-events.js', 'newchat.js', 'main.js'].forEach(function (file) {
        const fullPath = path.join(appPath, file);
        vm.runInContext(fs.readFileSync(fullPath, 'utf8'), context, { filename: fullPath });
    });
    return {
        BF: BF,
        captured: captured,
        apiCalls: apiCalls,
        window: window,
        document: document,
        element: function (selector) {
            return document.querySelector(selector);
        },
        settle: async function () {
            for (let i = 0; i < 12; i++) await new Promise((resolve) => setImmediate(resolve));
        }
    };
}

async function test(name, fn) {
    try {
        await fn();
        console.log('PASS: ' + name);
    } catch (error) {
        console.error('FAIL: ' + name + ': ' + error.message);
        failures.push(error);
    }
}

const failures = [];

async function main() {
    await test('paging known chats preserves sidebar precedence without a catalog reload', async function () {
        const registered = [];
        let refreshes = 0;
        let history;
        const h = createHarness({
            start: (options) => (history = options),
            register: (chat) => registered.push(chat.id),
            refreshCatalog: () => refreshes++
        });
        const first = { id: 1, title: 'First' };
        const second = { id: 2, title: 'Second' };
        h.captured.chatList.setChats([first]);
        history.onCatalog(
            [
                { id: '2', title: 'Old' },
                { id: '3', title: 'Third' }
            ],
            false
        );
        await h.settle();
        registered.length = 0;
        h.captured.chatList.setChats([first, second], [second]);
        assert.equal(refreshes, 1);
        assert.deepEqual(registered, [2]);
        const known = h.captured.attention.getChats();
        assert.deepEqual(
            Array.from(known, (chat) => chat.title),
            ['First', 'Second', 'Third']
        );
        assert.equal(known[1], second);
        history.onCatalog([{ id: '2', title: 'New' }], false);
        await h.settle();
        assert.equal(second.title, 'New');
        const unknown = { id: 4 };
        h.captured.chatList.setChats([first, second, unknown], [unknown]);
        assert.equal(refreshes, 2);
    });

    await test('main metadata updates preserve an incoming message and sidebar order', async function () {
        const h = createHarness();
        const first = { id: 'first', title: 'First', countUnread: 0, muted: false, lastMessage: null };
        const second = { id: 'second', title: 'Second', countUnread: 2, muted: true, lastMessage: { id: 'old' } };
        h.captured.chatList.setChats([first, second]);
        h.captured.search.updateChatMetadata(second);
        h.BF.realtime.emit('new_message', {
            chatId: 'second',
            message: { id: 'new', senderId: 99 }
        });
        assert.equal(second.countUnread, 3, 'a new incoming message increments the current unread count');
        assert.equal(second.lastMessage.id, 'new', 'the new message remains the last message');
        assert.equal(second.muted, true, 'the current mute setting remains available to notification handling');
    });

    await test('a realtime message reorders the actual loaded sidebar array', async function () {
        const h = createHarness();
        const first = { id: 'first', title: 'First', countUnread: 0, muted: false, lastMessage: null };
        const second = { id: 'second', title: 'Second', countUnread: 0, muted: true, lastMessage: null };
        h.captured.chatList.setChats([first, second]);
        h.BF.realtime.emit('new_message', {
            chatId: 'second',
            message: { id: 'new', senderId: 99 }
        });
        assert.deepEqual(
            h.captured.chatList.getChats().map(function (chat) {
                return chat.id;
            }),
            ['second', 'first'],
            'the actual sidebar array moves an active chat to the top'
        );
    });

    await test('resolved-only message refreshes server pagination without injecting a local sidebar row', async function () {
        const h = createHarness();
        await h.settle();
        const loadsBeforeMessage = h.apiCalls.listLoads.length;
        h.captured.chatList.setChats([
            { id: 'first', title: 'First' },
            { id: 'second', title: 'Second' }
        ]);
        h.captured.search.updateChatMetadata({
            id: 'resolved-only',
            title: 'Resolved',
            countUnread: 0,
            muted: true,
            lastMessage: null
        });
        h.BF.realtime.emit('new_message', {
            chatId: 'resolved-only',
            message: { id: 'new', senderId: 99 }
        });
        assert.equal(
            h.apiCalls.listLoads.length,
            loadsBeforeMessage + 1,
            'a new message refreshes the server sidebar page'
        );
        assert.equal(h.apiCalls.listLoads.at(-1), true, 'refresh resets the server offset consistently');
        assert.equal(h.captured.chatList.getChats().length, 2, 'resolved metadata does not change server page count');
        assert.deepEqual(
            h.captured.chatList.getChats().map(function (chat) {
                return chat.id;
            }),
            ['first', 'second'],
            'resolved metadata does not change sidebar pagination order'
        );
    });

    await test('the authorized self-chat creation path opens before any history entry exists', async function () {
        const h = createHarness();
        h.element('#savedMessagesBtn').listeners.click();
        await h.settle();
        assert.deepEqual(h.apiCalls.personChat, [7], 'Saved Messages uses GetPersonChatId');
        assert.equal(
            h.apiCalls.getChat.includes('saved'),
            false,
            'the authorized empty self-chat is not rejected by GetChat'
        );
        assert.ok(h.apiCalls.getChatInfo.includes('saved'), 'the normal detail path still loads chat information');
    });

    await test('the real new-chat user flow opens a newly created regular chat through the authorized path', async function () {
        const h = createHarness();
        h.BF.api.searchUsers = function () {
            return Promise.resolve({ users: [{ id: 11, username: 'alice', firstName: 'Alice' }] });
        };
        h.BF.newchat.open('message');
        const searchInput = h.element('#newChatSearch');
        searchInput.value = 'alice';
        searchInput.listeners.input();
        await h.settle();
        h.element('#newChatResults').children[0].listeners.click();
        await h.settle();
        assert.deepEqual(h.apiCalls.personChat, [11], 'the selection first resolves through GetPersonChatId');
        assert.equal(
            h.apiCalls.getChat.includes('person-11'),
            false,
            'the new regular chat is not sent through the visibility lookup'
        );
        assert.ok(h.apiCalls.getChatInfo.includes('person-11'), 'the regular chat detail path loads normally');
    });

    await test('the main bootstrap wires authorized person-chat openers to search and call-history', async function () {
        const h = createHarness();
        assert.ok(
            h.captured.search.openPersonChat && h.captured.callHistory.openPersonChat,
            'search and call-history receive the authorized person-chat opener'
        );
    });

    await test('mobile Back invalidates an unresolved person-chat lookup intent in the main bootstrap', async function () {
        const h = createHarness();
        h.window.innerWidth = 390;
        let resolvePersonChat;
        h.BF.api.getPersonChatId = function () {
            return new Promise(function (resolve) {
                resolvePersonChat = resolve;
            });
        };
        const intentId = h.captured.search.beginOpenIntent();
        const response = h.BF.api.getPersonChatId(11).then(function (result) {
            h.captured.search.openPersonChat(result.chatId, null, { intentId: intentId });
        });
        h.element('#btnBackToList').listeners.click();
        resolvePersonChat({ chatId: 'late-person-chat' });
        await response;
        await h.settle();
        assert.equal(h.apiCalls.getChatInfo.includes('late-person-chat'), false, 'Back leaves the list selected');
    });

    await test('a late new-chat lookup does not hide the list after returning from an existing chat', async function () {
        const h = createHarness();
        await h.settle();
        h.window.innerWidth = 390;
        h.captured.chatList.setChats([{ id: 'existing', title: 'Existing', chatType: 0 }]);
        h.captured.search.openChat('existing');
        let resolvePersonChat;
        h.BF.api.getPersonChatId = function () {
            return new Promise(function (resolve) {
                resolvePersonChat = resolve;
            });
        };
        h.BF.api.searchUsers = function () {
            return Promise.resolve({ users: [{ id: 11, username: 'alice', firstName: 'Alice' }] });
        };
        h.BF.newchat.open('message');
        const input = h.element('#newChatSearch');
        input.value = 'alice';
        input.listeners.input();
        await h.settle();
        h.element('#newChatResults').children[0].listeners.click();
        h.BF.mobileNavigation.showList();
        resolvePersonChat({ chatId: 'late-person' });
        await h.settle();
        assert.equal(h.element('.app').classList.contains('mobile-show-list'), true, 'the list remains selected');
        assert.equal(h.apiCalls.getChatInfo.includes('late-person'), false, 'the stale target stays unopened');
    });

    await test('closing with no current chat still invalidates an unresolved open intent', async function () {
        const h = createHarness();
        let resolvePersonChat;
        h.BF.api.getPersonChatId = function () {
            return new Promise(function (resolve) {
                resolvePersonChat = resolve;
            });
        };
        const intentId = h.captured.search.beginOpenIntent();
        const response = h.BF.api.getPersonChatId(12).then(function (result) {
            h.captured.search.openPersonChat(result.chatId, null, { intentId: intentId });
        });
        h.captured.privateChatUI.closeCurrentChat();
        resolvePersonChat({ chatId: 'late-closed-person' });
        await response;
        await h.settle();
        assert.equal(
            h.apiCalls.getChatInfo.includes('late-closed-person'),
            false,
            'the closed intent cannot open later'
        );
    });

    if (failures.length) throw new Error(failures.length + ' main chat-state regression test(s) failed');
}

main().catch(function (error) {
    console.error('FAIL: ' + error.message);
    process.exitCode = 1;
});
