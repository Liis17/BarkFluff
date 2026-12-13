const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function makeHarness(width, initialUrl) {
    const stack = [{ state: null, url: initialUrl || '/messenger' }];
    let index = 0;
    const listeners = {};
    const opened = [];
    const closed = [];
    const cancelledOpens = [];
    const pendingChats = [];
    const pendingUserSearches = [];
    const personChatRequests = [];
    const classNames = new Set();
    const app = {
        classList: {
            add: function (name) {
                classNames.add(name);
            },
            remove: function () {
                Array.from(arguments).forEach(function (name) {
                    classNames.delete(name);
                });
            },
            toggle: function (name, enabled) {
                if (enabled) classNames.add(name);
                else classNames.delete(name);
                return !!enabled;
            },
            contains: function (name) {
                return classNames.has(name);
            }
        }
    };
    const backButton = {
        listeners: {},
        addEventListener: function (name, fn) {
            this.listeners[name] = fn;
        }
    };
    const headerClassNames = new Set();
    const chatHeader = {
        classList: {
            add: function (name) {
                headerClassNames.add(name);
            },
            remove: function (name) {
                headerClassNames.delete(name);
            },
            contains: function (name) {
                return headerClassNames.has(name);
            }
        }
    };
    const history = {
        get state() {
            return stack[index].state;
        },
        get length() {
            return stack.length;
        },
        pushState: function (state, title, url) {
            stack.splice(index + 1);
            stack.push({ state: state, url: url });
            index++;
        },
        replaceState: function (state, title, url) {
            stack[index] = { state: state, url: url };
        },
        back: function () {
            if (index > 0) {
                index--;
                emit('popstate');
            }
        },
        forward: function () {
            if (index + 1 < stack.length) {
                index++;
                emit('popstate');
            }
        }
    };
    function emit(type) {
        (listeners[type] || []).forEach(function (listener) {
            listener({ state: history.state });
        });
    }
    const window = {
        innerWidth: width,
        location: { href: 'https://web.test' + (initialUrl || '/messenger') },
        history: history,
        visualViewport: {
            height: 700,
            offsetTop: 0,
            scale: 1,
            addEventListener: function (type, fn) {
                listeners['visual:' + type] = [fn];
            }
        },
        addEventListener: function (type, fn) {
            (listeners[type] || (listeners[type] = [])).push(fn);
        }
    };
    const document = {
        cookie: '',
        querySelector: function () {
            return app;
        },
        getElementById: function () {
            return backButton;
        },
        documentElement: {
            style: {
                values: {},
                setProperty: function (key, value) {
                    this.values[key] = value;
                }
            }
        }
    };
    const BF = {
        api: {
            getChat: function (chatId) {
                return new Promise(function (resolve) {
                    pendingChats.push({ chatId: chatId, resolve: resolve });
                });
            },
            searchUsers: function (query) {
                return new Promise(function (resolve) {
                    pendingUserSearches.push({ query: query, resolve: resolve });
                });
            },
            getPersonChatId: function (userId) {
                personChatRequests.push(userId);
                return Promise.resolve({ chatId: 'person-chat-' + userId });
            }
        }
    };
    const context = vm.createContext({
        window: window,
        document: document,
        location: window.location,
        BF: BF,
        URL: URL,
        Promise: Promise,
        AbortController: AbortController
    });
    context.window.BF = BF;
    const deepLinkPath = path.join(__dirname, '../wwwroot/js/app/deep-link.js');
    vm.runInContext(fs.readFileSync(deepLinkPath, 'utf8'), context, { filename: deepLinkPath });
    const modulePath = path.join(__dirname, '../wwwroot/js/app/mobile-navigation.js');
    vm.runInContext(fs.readFileSync(modulePath, 'utf8'), context, { filename: modulePath });
    BF.mobileNavigation.init({
        app: app,
        backButton: backButton,
        chatHeader: chatHeader,
        getCurrentChatId: function () {
            return opened.length ? opened[opened.length - 1] : null;
        },
        openChat: function (chatId, options) {
            opened.push(String(chatId));
            if (options) options.fromHistory = true;
        },
        closeChat: function (options) {
            closed.push(options && options.fromHistory === true);
        },
        cancelPendingOpen: function () {
            cancelledOpens.push(true);
            BF.deepLink.cancelPending();
        },
        window: window,
        document: document
    });
    BF.deepLink.init({
        getChats: function () {
            return [];
        },
        getChat: BF.api.getChat,
        addChat: function () {},
        openChat: function (chatId) {
            opened.push(String(chatId));
        }
    });
    return {
        BF: BF,
        app: app,
        backButton: backButton,
        chatHeader: chatHeader,
        history: history,
        document: document,
        opened: opened,
        closed: closed,
        cancelledOpens: cancelledOpens,
        pendingChats: pendingChats,
        pendingUserSearches: pendingUserSearches,
        personChatRequests: personChatRequests,
        setWidth: function (value) {
            window.innerWidth = value;
            emit('resize');
        },
        resizeViewport: function (height, scale) {
            window.visualViewport.height = height;
            window.visualViewport.scale = scale === undefined ? 1 : scale;
            (listeners['visual:resize'] || []).forEach(function (fn) {
                fn();
            });
        },
        scrollViewport: function (offsetTop, scale) {
            window.visualViewport.offsetTop = offsetTop;
            window.visualViewport.scale = scale === undefined ? 1 : scale;
            (listeners['visual:scroll'] || []).forEach(function (fn) {
                fn();
            });
        },
        settle: async function () {
            for (let i = 0; i < 10; i++) await new Promise((resolve) => setImmediate(resolve));
        }
    };
}

async function main() {
    const asyncBackFailures = [];
    function checkAsyncBack(name, assertion) {
        try {
            assertion();
        } catch (error) {
            asyncBackFailures.push(error);
            console.error('FAIL: ' + name + ': ' + error.message);
        }
    }
    const h = makeHarness(390, '/messenger?chat=direct-target');
    assert.equal(h.history.length, 1, 'a direct link seeds one replaceable list root');
    assert.equal(h.history.state.kind, 'list');
    h.BF.mobileNavigation.openChat('direct-target');
    assert.equal(h.history.length, 2, 'opening the direct target adds one chat entry');
    h.history.back();
    assert.deepEqual(h.closed, [true], 'browser Back returns to the list');
    assert.equal(h.app.classList.contains('mobile-show-list'), true);
    h.history.forward();
    assert.deepEqual(h.opened, ['direct-target'], 'Forward restores the same chat once');

    h.BF.mobileNavigation.openChat('other-chat');
    assert.equal(h.history.length, 2, 'switching chats replaces the current chat entry');
    assert.equal(h.history.state.chatId, 'other-chat');
    h.backButton.listeners.click();
    assert.deepEqual(h.closed, [true, true], 'header Back uses the same list history entry');

    const pending = makeHarness(390, '/messenger');
    pending.BF.mobileNavigation.showPending();
    assert.equal(pending.history.length, 1, 'a loading target does not create a duplicate history entry');
    assert.equal(pending.app.classList.contains('mobile-show-chat'), true);
    assert.equal(pending.chatHeader.classList.contains('deep-link-pending'), true);
    pending.backButton.listeners.click();
    assert.equal(
        pending.app.classList.contains('mobile-show-list'),
        true,
        'Back returns from pending state to the list'
    );
    assert.equal(pending.chatHeader.classList.contains('deep-link-pending'), false);

    const pendingTarget = makeHarness(390, '/messenger');
    pendingTarget.BF.deepLink.openFromPush('slow-target');
    await pendingTarget.settle();
    pendingTarget.backButton.listeners.click();
    pendingTarget.pendingChats[0].resolve({ id: 'slow-target' });
    await pendingTarget.settle();
    checkAsyncBack('Back cancels a pending GetChat before its late response', function () {
        assert.deepEqual(pendingTarget.opened, []);
    });

    const pendingPerson = makeHarness(390, '/messenger');
    pendingPerson.document.cookie = 'bf_open_chat=alice';
    const cookieOpen = pendingPerson.BF.deepLink.openFromCookie();
    pendingPerson.backButton.listeners.click();
    pendingPerson.pendingUserSearches[0].resolve({ users: [{ id: 7, username: 'alice' }] });
    await cookieOpen;
    checkAsyncBack('Back cancels the asynchronous public-profile lookup before GetPersonChatId', function () {
        assert.deepEqual(pendingPerson.personChatRequests, []);
    });
    if (pendingPerson.pendingChats.length) {
        pendingPerson.pendingChats[0].resolve({ id: 'person-chat-7' });
        await pendingPerson.settle();
    }
    checkAsyncBack('Back prevents the cookie lookup from opening after the chat id resolves', function () {
        assert.deepEqual(pendingPerson.opened, []);
    });
    checkAsyncBack('history Back invalidates pending opens', function () {
        assert.equal(h.cancelledOpens.length, 3, 'Back and Forward history transitions invalidate older opens');
    });
    checkAsyncBack('Back from pending deep-link state cancels its open intent', function () {
        assert.equal(pending.cancelledOpens.length, 1);
    });

    const beforeResize = h.history.length;
    h.setWidth(900);
    assert.equal(h.history.length, beforeResize, 'resizing never changes navigation history');
    assert.equal(h.app.classList.contains('mobile-show-chat'), false, 'desktop layout removes mobile panel classes');
    h.setWidth(390);
    assert.equal(h.history.length, beforeResize);

    const viewport = makeHarness(390, '/messenger');
    viewport.resizeViewport(420);
    assert.equal(viewport.document.documentElement.style.values['--bf-visual-height'], '420px');
    viewport.scrollViewport(20);
    assert.equal(viewport.document.documentElement.style.values['--bf-visual-top'], '20px');
    viewport.resizeViewport(300, 1.5);
    assert.equal(
        viewport.document.documentElement.style.values['--bf-visual-height'],
        '420px',
        'pinch zoom does not overwrite keyboard viewport sizing'
    );
    viewport.scrollViewport(40, 1.5);
    assert.equal(
        viewport.document.documentElement.style.values['--bf-visual-top'],
        '20px',
        'pinch zoom does not change visual viewport positioning'
    );
    if (asyncBackFailures.length)
        throw new Error(asyncBackFailures.length + ' async Back regression assertion(s) failed');
    console.log('PASS: mobile list/chat history, replacement, back/forward, responsive layout, and visual viewport');
}

main().catch(function (error) {
    console.error('FAIL: ' + error.message);
    process.exitCode = 1;
});
