const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

// Минимальный DOM: только то, что использует feed.js.
class FakeElement {
    constructor(tagName, doc) {
        this.tagName = tagName;
        this.ownerDocument = doc;
        this.parentNode = null;
        this.children = [];
        this.attributes = {};
        this.dataset = {};
        this.style = {};
        this.listeners = {};
        this.className = '';
        this.textContent = '';
        this.offsetTop = 0;
        this.offsetHeight = 40;
        var self = this;
        this.classList = {
            names: function () {
                return self.className.split(/\s+/).filter(Boolean);
            },
            contains: function (name) {
                return this.names().indexOf(name) >= 0;
            },
            add: function (name) {
                if (!this.contains(name)) self.className = this.names().concat(name).join(' ');
            },
            remove: function (name) {
                self.className = this.names()
                    .filter(function (n) {
                        return n !== name;
                    })
                    .join(' ');
            },
            toggle: function (name, force) {
                if (force === undefined ? !this.contains(name) : force) this.add(name);
                else this.remove(name);
            }
        };
    }

    set innerHTML(value) {
        this.children.forEach(function (child) {
            child.parentNode = null;
        });
        this.children = [];
        this._html = value;
        this.resetFocusIfDetached();
    }

    get tabIndex() {
        return this.attributes.tabindex === undefined ? -1 : Number(this.attributes.tabindex);
    }

    set tabIndex(value) {
        this.attributes.tabindex = String(value);
    }

    get isConnected() {
        for (var cur = this; cur; cur = cur.parentNode) if (cur === this.ownerDocument) return true;
        return false;
    }

    get firstElementChild() {
        return this.children[0] || null;
    }

    get lastElementChild() {
        return this.children[this.children.length - 1] || null;
    }

    get firstChild() {
        return this.firstElementChild;
    }

    sibling(offset) {
        if (!this.parentNode) return null;
        var list = this.parentNode.children;
        return list[list.indexOf(this) + offset] || null;
    }

    get nextElementSibling() {
        return this.sibling(1);
    }

    get previousElementSibling() {
        return this.sibling(-1);
    }

    setAttribute(name, value) {
        this.attributes[name] = String(value);
        if (name === 'id') this.id = String(value);
    }

    getAttribute(name) {
        return this.attributes[name] === undefined ? null : this.attributes[name];
    }

    hasAttribute(name) {
        return this.attributes[name] !== undefined;
    }

    removeAttribute(name) {
        delete this.attributes[name];
    }

    appendChild(child) {
        return this.insertBefore(child, null);
    }

    insertBefore(child, ref) {
        var nodes = child.isFragment ? child.children.slice() : [child];
        var self = this;
        nodes.forEach(function (node) {
            if (node.parentNode) node.parentNode.children.splice(node.parentNode.children.indexOf(node), 1);
            node.parentNode = self;
            var index = ref ? self.children.indexOf(ref) : -1;
            if (index < 0) self.children.push(node);
            else self.children.splice(index, 0, node);
        });
        if (child.isFragment) child.children = [];
        return child;
    }

    remove() {
        if (!this.parentNode) return;
        this.parentNode.children.splice(this.parentNode.children.indexOf(this), 1);
        this.parentNode = null;
        this.resetFocusIfDetached();
    }

    replaceWith(node) {
        var parent = this.parentNode;
        parent.insertBefore(node, this);
        this.remove();
    }

    resetFocusIfDetached() {
        var doc = this.ownerDocument;
        if (doc && doc.activeElement && !doc.activeElement.isConnected) doc.activeElement = doc.body;
    }

    contains(node) {
        for (var cur = node; cur; cur = cur.parentNode) if (cur === this) return true;
        return false;
    }

    matches(selector) {
        var self = this;
        return selector.split(',').some(function (part) {
            var m = part.trim().match(/^([a-z]*)((?:\.[\w-]+)*)(?:\[([\w-]+)="([^"]*)"\])?$/);
            if (!m) throw new Error('unsupported selector ' + part);
            if (m[1] && self.tagName !== m[1]) return false;
            var classes = m[2].split('.').filter(Boolean);
            if (
                !classes.every(function (c) {
                    return self.classList.contains(c);
                })
            )
                return false;
            if (m[3]) {
                var key = m[3].replace(/^data-/, '').replace(/-(\w)/g, function (_, c) {
                    return c.toUpperCase();
                });
                var value = m[3].indexOf('data-') === 0 ? self.dataset[key] : self.attributes[m[3]];
                if (String(value) !== m[4]) return false;
            }
            return true;
        });
    }

    querySelectorAll(selector) {
        var out = [];
        (function walk(node) {
            node.children.forEach(function (child) {
                if (child.matches(selector)) out.push(child);
                walk(child);
            });
        })(this);
        return out;
    }

    querySelector(selector) {
        return this.querySelectorAll(selector)[0] || null;
    }

    closest(selector) {
        for (var cur = this; cur && cur.matches; cur = cur.parentNode) if (cur.matches(selector)) return cur;
        return null;
    }

    addEventListener(type, callback) {
        (this.listeners[type] = this.listeners[type] || []).push(callback);
    }

    dispatchEvent(event) {
        if (!event.target) event.target = this;
        (this.listeners[event.type] || []).forEach(function (callback) {
            callback(event);
        });
        if (this.parentNode && this.parentNode.dispatchEvent) this.parentNode.dispatchEvent(event);
    }

    focus() {
        this.ownerDocument.activeElement = this;
    }

    scrollIntoView() {}

    getBoundingClientRect() {
        return { top: 0, bottom: 0, left: 0, right: 0 };
    }
}

function keydown(key) {
    return {
        type: 'keydown',
        key: key,
        defaultPrevented: false,
        preventDefault: function () {
            this.defaultPrevented = true;
        }
    };
}

async function settle() {
    for (var i = 0; i < 20; i++) await new Promise((resolve) => setImmediate(resolve));
}

// Проигрывает удаление: окончание выхода (opacity), затем схлопывания (height) на узле сообщения.
async function endLeave(h, id) {
    h.endTransition(id, 'opacity');
    await settle();
    h.endTransition(id, 'height');
    await settle();
}

function createHarness(count, dateFor, reduceMotion) {
    var doc = new FakeElement('#document');
    doc.ownerDocument = doc;
    doc.body = new FakeElement('body', doc);
    doc.appendChild(doc.body);
    doc.activeElement = doc.body;
    doc.createElement = function (tag) {
        return new FakeElement(tag, doc);
    };
    doc.createDocumentFragment = function () {
        var frag = new FakeElement('#fragment', doc);
        frag.isFragment = true;
        return frag;
    };
    var ids = {};
    ['messagesArea', 'messagesInner', 'loadingMessages', 'feedLiveRegion'].forEach(function (id) {
        ids[id] = new FakeElement('div', doc);
    });
    doc.body.appendChild(ids.messagesArea);
    ids.messagesArea.appendChild(ids.messagesInner);
    doc.body.appendChild(ids.loadingMessages);
    doc.body.appendChild(ids.feedLiveRegion);
    ids.messagesArea.clientHeight = 500;
    ids.messagesArea.scrollHeight = 10000;
    ids.messagesArea.scrollTop = 5000;
    doc.querySelector = function (selector) {
        return ids[selector.replace('#', '')] || null;
    };

    var nextId = 1000;
    function makeMessages(n, senderFor) {
        var list = [];
        for (var i = 0; i < n; i++) {
            var id = nextId++;
            list.push({ id: id, senderId: senderFor(id), sentAt: id * 1000, type: 1, content: { text: 'm' + id } });
        }
        return list;
    }
    var messages = makeMessages(count, function (id) {
        return id % 2 ? 1 : 2;
    });
    var olderPage = null;
    var timers = [];
    var builds = [];
    var resizeCallbacks = [];
    var BF = {
        messages: {
            buildMessageElement: function (msg, myId, getUser, showMedia, options) {
                builds.push({ id: msg.id, options: options });
                var group = doc.createElement('div');
                group.className = 'msg-group ' + (msg.senderId === 1 ? 'outgoing' : 'incoming');
                group.dataset.msgId = String(msg.id); // настоящий dataset хранит строки
                var bubble = doc.createElement('div');
                bubble.className = 'msg-bubble';
                group.appendChild(bubble);
                group.offsetTop = Number(msg.id) * 40;
                return Promise.resolve(group);
            }
        },
        files: {
            getCachedFileUrl: function () {
                return null;
            },
            getFileUrls: function () {
                return Promise.resolve();
            }
        },
        api: {
            listMessages: function () {
                return Promise.resolve({ messages: olderPage || [] });
            }
        },
        i18n: {
            t: function (key, params) {
                return params ? key + ' ' + JSON.stringify(params) : key;
            },
            tp: function (key, n) {
                return key + ':' + n;
            }
        },
        utils: {
            formatDate: function (ts) {
                return dateFor ? dateFor(ts) : 'today';
            },
            formatTime: function (ts) {
                return 't' + ts;
            },
            escapeHtml: String,
            truncate: function (value) {
                return value;
            },
            markdownToPlainText: function (value) {
                return value;
            },
            attachmentEmoji: function (type) {
                return '[' + type + ']';
            }
        }
    };
    var context = vm.createContext({
        BF: BF,
        document: doc,
        Promise: Promise,
        setTimeout: function (callback) {
            timers.push(callback);
            return timers.length;
        },
        ResizeObserver: function (callback) {
            resizeCallbacks.push(callback);
            return {
                observe: function () {}
            };
        },
        matchMedia: function () {
            return { matches: !!reduceMotion };
        }
    });
    context.window = context;
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../wwwroot/js/app/feed.js'), 'utf8'), context);
    BF.feed.init({
        getCurrentChatId: function () {
            return 7;
        },
        getCurrentChatType: function () {
            return 0;
        },
        getCurrentChatInfo: function () {
            return { isGroupChat: true };
        },
        getMyUserId: function () {
            return 1;
        },
        getMessages: function () {
            return messages;
        },
        setMessages: function (value) {
            messages = value;
        },
        getUser: function (userId) {
            return Promise.resolve({ firstName: 'User', lastName: String(userId) });
        },
        showMediaOverlay: function () {},
        mergePendingUploads: function () {},
        onPendingCancel: function () {},
        onPendingRetry: function () {},
        decryptPrivateBatch: function () {},
        showToast: function () {}
    });

    var inner = ids.messagesInner;
    return {
        BF: BF,
        doc: doc,
        inner: inner,
        area: ids.messagesArea,
        liveRegion: ids.feedLiveRegion,
        articles: function () {
            return inner.querySelectorAll('.msg-group');
        },
        article: function (id) {
            return inner.querySelector('[data-msg-id="' + id + '"]');
        },
        rovers: function () {
            return inner.querySelectorAll('.msg-group').filter(function (el) {
                return el.hasAttribute('tabindex');
            });
        },
        messages: function () {
            return messages;
        },
        setOlderPage: function (n) {
            var oldest = messages[0].id;
            olderPage = [];
            for (var i = n; i > 0; i--) {
                olderPage.push({ id: oldest - i, senderId: 2, sentAt: (oldest - i) * 1000, type: 1, content: {} });
            }
        },
        runTimers: function () {
            timers.splice(0).forEach(function (callback) {
                callback();
            });
        },
        // Запасные таймеры переходов: пока есть запланированные, выполняем их волнами.
        flushTimers: async function () {
            for (var i = 0; i < 10 && timers.length > 0; i++) {
                timers.splice(0).forEach(function (callback) {
                    callback();
                });
                await settle();
            }
        },
        endTransition: function (id, propertyName) {
            var el = inner.querySelector('[data-msg-id="' + id + '"]');
            if (el) el.dispatchEvent({ type: 'transitionend', target: el, propertyName: propertyName });
        },
        buildCount: function () {
            return builds.length;
        },
        lastOptions: function (id) {
            for (var i = builds.length - 1; i >= 0; i--) if (builds[i].id === id) return builds[i].options;
            return null;
        },
        resize: function () {
            resizeCallbacks.forEach(function (callback) {
                callback();
            });
        }
    };
}

// Сравниваем id, а не узлы: диф упавшего assert по фейковым узлам с циклическими ссылками съедает память.
function focusedId(h) {
    var el = h.doc.activeElement;
    return el && el.dataset ? el.dataset.msgId : undefined;
}

function dateSeparators(h) {
    return h.inner.querySelectorAll('.msg-date-separator').map(function (el) {
        return el.dataset.date;
    });
}

async function test(name, fn) {
    await fn();
    console.log('PASS: ' + name);
}

async function main() {
    await test('history pages use chunk coverage flags and cached content renders without waiting for file URLs', async function () {
        var h = createHarness(3);
        var calls = [];
        h.messages().forEach(function (m, i) {
            m.serverSequence = i + 1;
            m.historyRevision = 1;
        });
        h.messages()[0].content.attachments = [{ fileId: 'file' }];
        h.BF.files.getFileUrls = function () {
            return new Promise(function () {});
        };
        h.BF.history = {
            enabled: function () {
                return true;
            },
            page: function (chat, type, target, before, after) {
                calls.push([chat, type, target, before, after]);
                return Promise.resolve({
                    cached: true,
                    messages: h.messages().slice(),
                    noMoreOlder: false,
                    hasNewer: true,
                    firstSequence: 1,
                    lastSequence: 3
                });
            },
            restoreReads: function (_, __, messages) {
                return Promise.resolve(messages);
            }
        };
        await h.BF.feed.render();
        assert.equal(h.articles().length, 3);
        var builds = h.buildCount();
        await h.BF.feed.refreshHistory();
        assert.equal(h.buildCount(), builds, 'same authoritative content leaves the DOM alone');
        var data = await h.BF.feed.loadPage(7, 1001, 30, 0);
        assert.equal(data.cached, true);
        assert.equal(data.noMoreOlder, false);
        assert.equal(calls[calls.length - 1][2], 1001);
    });

    await test('loading newer history retains the older coverage edge for the next upward scroll', async function () {
        var h = createHarness(3);
        h.messages().forEach(function (m, i) {
            m.serverSequence = i + 101;
        });
        var requests = [];
        h.BF.history = {
            enabled: function () {
                return true;
            },
            page: function (chat, type, target, before, after, options) {
                requests.push({
                    before: before,
                    after: after,
                    olderEdge: options.olderEdge,
                    newerEdge: options.newerEdge
                });
                return Promise.resolve({
                    cached: true,
                    messages: h.messages().slice(),
                    noMoreOlder: false,
                    hasNewer: true,
                    firstSequence: 101,
                    lastSequence: 150
                });
            },
            restoreReads: function (_, __, list) {
                return Promise.resolve(list);
            }
        };
        await h.BF.feed.render();
        h.BF.feed.adoptWindow({
            cached: true,
            noMoreOlder: false,
            hasNewer: true,
            firstSequence: 51,
            lastSequence: 103
        });
        h.area.scrollTop = h.area.scrollHeight - h.area.clientHeight;
        h.area.dispatchEvent({ type: 'scroll' });
        await settle();
        h.area.scrollTop = 0;
        h.area.dispatchEvent({ type: 'scroll' });
        await settle();
        assert.equal(requests[0].newerEdge, 103);
        assert.equal(requests[1].olderEdge, 51);
    });

    await test('refreshing a window that is cut at its head makes the cut-off older history reachable again', async function () {
        var h = createHarness(3);
        var full = Array.from({ length: 210 }, function (_, i) {
            return {
                id: i + 1,
                serverSequence: i + 1,
                historyRevision: 1,
                senderId: 2,
                sentAt: (i + 1) * 1000,
                type: 1,
                content: { text: 'h' + (i + 1) }
            };
        });
        var requests = [];
        h.BF.history = {
            enabled: function () {
                return true;
            },
            page: function (chat, type, target, before, after, options) {
                requests.push({ target: target, before: before, olderEdge: options && options.olderEdge });
                return Promise.resolve({
                    cached: true,
                    messages: full.slice(),
                    noMoreOlder: true,
                    hasNewer: false,
                    firstSequence: 1,
                    lastSequence: 210
                });
            },
            restoreReads: function (_, __, list) {
                return Promise.resolve(list);
            }
        };
        await h.BF.feed.render();
        h.BF.feed.adoptWindow({ cached: true, noMoreOlder: true, hasNewer: false, firstSequence: 1, lastSequence: 3 });
        await h.BF.feed.refreshHistory();
        assert.equal(h.messages().length, 200);
        assert.equal(h.messages()[0].serverSequence, 11, 'the refresh trims the head of the window');
        h.area.scrollTop = 0;
        h.area.dispatchEvent({ type: 'scroll' });
        await settle();
        assert.equal(requests.length, 2, 'scrolling up requests the messages cut by the refresh');
        assert.equal(requests[1].target, 11);
        assert.equal(requests[1].before, 30);
        assert.equal(requests[1].olderEdge, 11, 'the older edge starts at the trimmed window head');
    });

    await test('rendered messages are ARIA articles with author/time labels and a single rover', async function () {
        var h = createHarness(4);
        await h.BF.feed.render();
        await settle();
        var list = h.articles();
        assert.equal(list.length, 4);
        list.forEach(function (el) {
            assert.equal(el.getAttribute('role'), 'article');
            var bubble = el.querySelector('.msg-bubble');
            assert.equal(el.getAttribute('aria-describedby'), bubble.id);
            assert.equal(bubble.id, 'feed-msg-' + el.dataset.msgId);
        });
        assert.equal(h.article(1001).getAttribute('aria-label'), 'call.you, t1001000');
        assert.equal(h.article(1000).getAttribute('aria-label'), 'User 2, t1000000');
        assert.deepEqual(
            h.rovers().map(function (el) {
                return el.dataset.msgId;
            }),
            ['1003'],
            'only the newest message is tabbable'
        );
        assert.equal(h.inner.getAttribute('aria-busy'), null, 'aria-busy is cleared after rendering');
    });

    await test('arrow keys, Home and End move focus and the roving tabindex', async function () {
        var h = createHarness(5);
        await h.BF.feed.render();
        h.article(1004).focus();
        h.article(1004).dispatchEvent(keydown('ArrowUp'));
        assert.equal(focusedId(h), '1003');
        assert.equal(h.rovers().length, 1);
        assert.equal(h.article(1003).getAttribute('tabindex'), '0');
        h.article(1003).dispatchEvent(keydown('Home'));
        assert.equal(focusedId(h), '1000');
        h.article(1000).dispatchEvent(keydown('End'));
        await settle();
        assert.equal(focusedId(h), '1004');
        assert.equal(h.rovers().length, 1);
    });

    await test('a full re-render keeps focus on the same message, or its neighbour if it was deleted', async function () {
        var h = createHarness(5);
        await h.BF.feed.render();
        h.article(1002).focus();
        await h.BF.feed.render();
        assert.equal(focusedId(h), '1002');
        h.messages().splice(2, 1); // удалено сообщение с фокусом
        await h.BF.feed.render();
        assert.equal(focusedId(h), '1003', 'focus moves to the following message');
    });

    await test('trimming the sliding window moves focus off a dropped message', async function () {
        var h = createHarness(200);
        await h.BF.feed.render();
        h.article(1199).focus();
        h.setOlderPage(30);
        h.area.scrollTop = 0;
        h.area.dispatchEvent({ type: 'scroll' });
        await settle();
        assert.equal(h.messages().length, 200);
        assert.ok(!h.article(1199), 'the newest messages were trimmed');
        assert.equal(focusedId(h), '1169', 'focus lands on the newest surviving message');
        assert.equal(h.rovers().length, 1);
    });

    await test('replaceElement and removeElement preserve focus and the rover', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        var old = h.article(1001);
        old.focus();
        var replacement = await h.BF.feed.buildElement({ id: 5000, senderId: 1, sentAt: 1, type: 1, content: {} });
        h.BF.feed.replaceElement(old, replacement);
        assert.equal(focusedId(h), '5000');
        assert.equal(replacement.getAttribute('tabindex'), '0');
        h.BF.feed.removeElement(replacement);
        assert.equal(focusedId(h), '1002');
        assert.equal(h.rovers().length, 1);
    });

    await test('incoming messages are announced in the live region, a burst as one phrase', async function () {
        var h = createHarness(1);
        h.BF.feed.announceIncoming({ id: 1, senderId: 2, content: { text: 'hello' } });
        h.runTimers();
        await settle();
        h.runTimers();
        assert.equal(h.liveRegion.textContent, 'a11y.newMessage {"name":"User 2","text":"hello"}');
        h.BF.feed.announceIncoming({ id: 2, senderId: 2, content: { attachments: [{ type: 'IMAGE' }] } });
        h.BF.feed.announceIncoming({ id: 3, senderId: 2, content: { text: 'x' } });
        h.runTimers();
        await settle();
        h.runTimers();
        assert.equal(h.liveRegion.textContent, 'a11y.newMessages:2');
    });

    await test('deleting a message removes only its node: far messages keep their nodes and the scroll position', async function () {
        var h = createHarness(5);
        await h.BF.feed.render();
        var first = h.article(1000);
        var last = h.article(1004);
        h.area.scrollTop = 1234;
        h.messages().splice(2, 1);
        var removal = h.BF.feed.removeMessage(1002);
        await endLeave(h, 1002);
        await removal;
        assert.equal(h.article(1002), null);
        assert.equal(h.article(1000), first, 'a message away from the deleted one is not rebuilt');
        assert.equal(h.article(1004), last);
        assert.equal(h.area.scrollTop, 1234);
    });

    await test('grouping respects local midnight even with identical display labels', async function () {
        var h = createHarness(3);
        var midnight = new Date(2024, 0, 1).getTime();
        h.messages().forEach(function (message, i) {
            message.senderId = 2;
            message.sentAt = midnight + (i - 1) * 60000;
        });
        await h.BF.feed.render();
        assert.equal(h.lastOptions(1001).groupedWithPrevious, false);
        assert.equal(h.lastOptions(1002).groupedWithPrevious, true);
    });

    await test('a message that becomes next to its sender again is regrouped after the delete', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        assert.equal(h.lastOptions(1002).groupedWithPrevious, false);
        h.messages().splice(1, 1); // чужое сообщение между двумя сообщениями одного отправителя
        var removal = h.BF.feed.removeMessage(1001);
        await endLeave(h, 1001);
        await removal;
        assert.equal(h.lastOptions(1002).groupedWithPrevious, true);
    });

    await test('deleting the only message of a day also removes its date separator', async function () {
        var h = createHarness(3, function (ts) {
            return ts >= 1002000 ? 'day2' : 'day1';
        });
        await h.BF.feed.render();
        assert.deepEqual(dateSeparators(h), ['day1', 'day2']);
        h.messages().splice(2, 1);
        var removal = h.BF.feed.removeMessage(1002);
        await endLeave(h, 1002);
        await removal;
        assert.deepEqual(dateSeparators(h), ['day1']);
    });

    await test('a repeated delete of a message that is already gone changes nothing', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        h.messages().splice(1, 1);
        var removal = h.BF.feed.removeMessage(1001);
        await endLeave(h, 1001);
        await removal;
        var builds = h.buildCount();
        var ids = h.articles().map(function (el) {
            return el.dataset.msgId;
        });
        await h.BF.feed.removeMessage(1001);
        assert.equal(h.buildCount(), builds, 'no neighbour is rebuilt');
        assert.deepEqual(
            h.articles().map(function (el) {
                return el.dataset.msgId;
            }),
            ids
        );
    });

    await test('deleting the focused message moves focus to the following message', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        h.article(1001).focus();
        h.messages().splice(1, 1);
        var removal = h.BF.feed.removeMessage(1001);
        assert.equal(focusedId(h), '1002', 'focus moves at once, before the animation ends');
        await endLeave(h, 1001);
        await removal;
        assert.equal(focusedId(h), '1002');
        assert.equal(h.rovers().length, 1);
    });

    await test('a feed at the bottom stays there when its size changes; scrolled up it keeps its position', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        h.area.scrollHeight = 2000;
        h.area.scrollTop = 1500; // у низа: 2000 - 1500 - 500 = 0
        h.area.dispatchEvent({ type: 'scroll' });
        h.area.scrollHeight = 2600; // догрузилась картинка
        h.resize();
        assert.equal(h.area.scrollTop, 2600);
        h.area.scrollTop = 800;
        h.area.dispatchEvent({ type: 'scroll' });
        h.area.scrollHeight = 3000;
        h.resize();
        assert.equal(h.area.scrollTop, 800, 'scrolled up: the position is left alone');
    });

    function liveMessage(id) {
        return { id: id, senderId: 2, sentAt: id * 1000, type: 1, content: { text: 'm' + id } };
    }

    await test('only a live append with animate gets the enter class; render and an older page do not', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        var live = liveMessage(2000);
        h.messages().push(live);
        await h.BF.feed.append(live, null, { animate: true });
        assert.equal(h.article(2000).classList.contains('msg-enter'), true);

        var quiet = liveMessage(2001);
        h.messages().push(quiet);
        await h.BF.feed.append(quiet);
        assert.equal(h.article(2001).classList.contains('msg-enter'), false, 'resync-style append has no animation');

        await h.BF.feed.render();
        assert.equal(
            h.articles().some(function (el) {
                return el.classList.contains('msg-enter');
            }),
            false,
            'a full render does not animate'
        );
    });

    await test('an older page loaded above the feed does not animate', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        h.setOlderPage(2);
        h.area.scrollTop = 0;
        h.area.dispatchEvent({ type: 'scroll' });
        await settle();
        assert.equal(h.articles().length, 5);
        assert.equal(
            h.articles().some(function (el) {
                return el.classList.contains('msg-enter');
            }),
            false
        );
    });

    await test('the enter class ends with the message own animationend, not with an animation of its bubble', async function () {
        var h = createHarness(2);
        await h.BF.feed.render();
        var live = liveMessage(2000);
        h.messages().push(live);
        await h.BF.feed.append(live, null, { animate: true });
        var el = h.article(2000);
        el.dispatchEvent({ type: 'animationend', target: el.querySelector('.msg-bubble') });
        assert.equal(el.classList.contains('msg-enter'), true);
        el.dispatchEvent({ type: 'animationend', target: el });
        assert.equal(el.classList.contains('msg-enter'), false);
    });

    await test('a pending message confirmed by the server is replaced without animation; an edit is flashed briefly', async function () {
        var h = createHarness(2);
        await h.BF.feed.render();
        var confirmed = await h.BF.feed.buildElement(liveMessage(1001));
        h.BF.feed.replaceElement(h.article(1001), confirmed);
        assert.equal(confirmed.classList.contains('msg-enter'), false);
        assert.equal(confirmed.classList.contains('edited-flash'), false);

        var edited = await h.BF.feed.buildElement(liveMessage(1000));
        h.BF.feed.replaceElement(h.article(1000), edited, { flash: true });
        assert.equal(edited.classList.contains('edited-flash'), true);
        assert.equal(h.article(1000), edited, 'an edit does not scroll or move the message');
        h.runTimers();
        assert.equal(edited.classList.contains('edited-flash'), false);
    });

    await test('a deleted message stays until its exit and collapse end, then it is removed', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        var el = h.article(1001);
        h.messages().splice(1, 1);
        var removal = h.BF.feed.removeMessage(1001);
        assert.equal(el.classList.contains('msg-leaving'), true);
        assert.equal(el.getAttribute('aria-hidden'), 'true');
        assert.deepEqual(h.rovers().length, 1);

        h.endTransition(1001, 'opacity');
        await settle();
        assert.equal(h.article(1001), el, 'the node collapses, it is not removed yet');
        assert.equal(el.classList.contains('msg-collapsing'), true);
        assert.equal(el.style.height, '0px');

        h.endTransition(1001, 'height');
        await settle();
        await removal;
        assert.equal(h.article(1001), null);
    });

    await test('a removal whose transitions never end is still completed by its fallback timers', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        h.messages().splice(1, 1);
        var removal = h.BF.feed.removeMessage(1001);
        await h.flushTimers();
        await removal;
        assert.equal(h.article(1001), null);
        assert.equal(h.articles().length, 2);
    });

    await test('a repeated delete during the animation returns the same pending removal and rebuilds nothing', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        h.messages().splice(1, 1);
        var first = h.BF.feed.removeMessage(1001);
        var builds = h.buildCount();
        var second = h.BF.feed.removeMessage(1001);
        assert.equal(second, first);
        assert.equal(h.buildCount(), builds);
        await h.flushTimers();
        await first;
        assert.equal(h.article(1001), null);
    });

    await test('a re-render or a chat reset during the removal is safe and leaves the new nodes alone', async function () {
        var h = createHarness(3);
        await h.BF.feed.render();
        h.messages().splice(1, 1);
        var removal = h.BF.feed.removeMessage(1001);
        h.BF.feed.reset();
        await h.BF.feed.render();
        var kept = h.articles().map(function (el) {
            return el.dataset.msgId;
        });
        await h.flushTimers();
        await removal;
        assert.deepEqual(
            h.articles().map(function (el) {
                return el.dataset.msgId;
            }),
            kept,
            'the rendered feed is untouched'
        );
    });

    await test('with reduced motion a deleted message is removed at once, without a collapse', async function () {
        var h = createHarness(3, null, true);
        await h.BF.feed.render();
        h.messages().splice(1, 1);
        await h.BF.feed.removeMessage(1001);
        assert.equal(h.article(1001), null);
        assert.equal(h.articles().length, 2);
    });
}

main().catch(function (error) {
    console.error('FAIL: ' + error.message);
    process.exitCode = 1;
});
