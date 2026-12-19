const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { IDBFactory, IDBKeyRange } = require('fake-indexeddb');
function deferred() {
    let resolve, reject;
    const promise = new Promise((a, b) => {
        resolve = a;
        reject = b;
    });
    return { promise, resolve, reject };
}
function message(sequence, extra = {}) {
    return {
        id: 1000 - sequence,
        serverSequence: sequence,
        historyRevision: 1,
        sentAt: sequence % 2 ? 100 : 900000,
        senderId: 1,
        content: { text: 'm' + sequence, attachments: [] },
        ...extra
    };
}
function chunk(id, first, last, hash, extra = {}) {
    return {
        id,
        first,
        last,
        hash,
        partIndex: 0,
        lastPart: true,
        messages: Array.from({ length: Math.max(0, last - first + 1) }, (_, i) => message(first + i)),
        ...extra
    };
}
function frame(extra = {}) {
    return {
        chatId: 'chat',
        chatType: 0,
        result: 1,
        scopeId: 'scope',
        revision: 1,
        highWater: 70,
        lastFormed: 1,
        nextChunkId: 0,
        complete: false,
        ...extra
    };
}
function harness(indexedDB = new IDBFactory()) {
    const timers = new Map();
    let nextTimer = 0;
    const changes = [];
    let snapshotCopies = 0;
    const calls = [];
    const streams = [];
    let cache;
    const api = {
        listChats: async () => ({ chats: [], totalCount: 0 }),
        getMessageReadStates: async (id, type, ids) => ({
            chatId: id,
            chatType: type,
            result: 1,
            readStates: ids.map((messageId) => ({ messageId, readBy: [2], federatedReadBy: [] }))
        }),
        syncMessageHistory: (cursors, onFrame, opts) => {
            const done = deferred();
            const stream = {
                cursors,
                onFrame,
                opts,
                done: done.promise,
                finish: done.resolve,
                reject: done.reject,
                cancelled: false,
                cancel() {
                    if (!this.cancelled) {
                        this.cancelled = true;
                        done.reject(Object.assign(new Error('cancelled'), { code: 1 }));
                    }
                }
            };
            streams.push(stream);
            return stream;
        },
        validateMessageChunk: (id, type, scope, chunkId, knownHash, onFrame) => {
            calls.push({ id, type, scope, chunkId, knownHash });
            const record = dataForChunk(chunkId);
            onFrame(
                frame({
                    chatId: id,
                    chatType: type,
                    highWater: 170,
                    lastFormed: 3,
                    chunk: knownHash === record.hash ? { ...record, messages: [] } : record,
                    result: knownHash === record.hash ? 2 : 1
                })
            );
            onFrame(frame({ chatId: id, chatType: type, highWater: 170, lastFormed: 3, complete: true }));
            return { done: Promise.resolve(), cancel() {} };
        },
        listMessages: async (id, target) => ({ messages: [message(10, { id: target })] })
    };
    const BF = { api };
    const window = { BF, indexedDB };
    const context = {
        BF,
        window,
        URL,
        IDBKeyRange,
        structuredClone(value) {
            if (value && value.chunks) snapshotCopies++;
            return structuredClone(value);
        },
        AbortController,
        console,
        setTimeout: (fn, delay) => {
            timers.set(++nextTimer, { fn, delay });
            return nextTimer;
        },
        clearTimeout: (id) => timers.delete(id),
        setInterval: (fn, delay) => {
            timers.set(++nextTimer, { fn, delay, interval: true });
            return nextTimer;
        },
        clearInterval: (id) => timers.delete(id)
    };
    vm.createContext(context);
    for (const file of ['history-cache.js', 'history.js'])
        vm.runInContext(fs.readFileSync(path.join(__dirname, '../wwwroot/js/app', file), 'utf8'), context);
    const create = BF.historyCache.create;
    BF.historyCache.create = (options) => {
        cache = create(options);
        return cache;
    };
    BF.history.start({ endpoint: 'https://node.test', account: '1', onChange: (...args) => changes.push(args) });
    function dataForChunk(id) {
        return chunk(id, (id - 1) * 50 + 1, id * 50, 'hash' + id);
    }
    return {
        BF,
        api,
        calls,
        changes,
        streams,
        timers,
        indexedDB,
        cache: () => cache,
        dataForChunk,
        copies: () => snapshotCopies
    };
}
async function snapshot(h, frames, validation = false, chatId = 'chat') {
    await h.cache().load(chatId, 0);
    const receiver = h.BF.history._receiver([{ chatId, chatType: 0 }], validation);
    receiver.batch.catch(() => {});
    frames.forEach(receiver.frame);
    await receiver.end();
    return receiver.batch;
}
async function until(predicate) {
    for (let i = 0; i < 10000; i++) {
        if (predicate()) return;
        await new Promise((resolve) => setImmediate(resolve));
    }
    throw new Error('observable condition did not settle');
}
function fire(h, delay) {
    for (const [id, task] of h.timers)
        if (task.delay === delay && !task.interval) {
            h.timers.delete(id);
            task.fn();
            return true;
        }
    return false;
}
function emptyBatch(stream) {
    stream.cursors.forEach((cursor) => {
        const header = { chatId: cursor.chatId, chatType: cursor.chatType, highWater: 0, lastFormed: 0 };
        stream.onFrame(frame({ ...header, chunk: chunk(0, 1, 0, 'empty') }));
        stream.onFrame(frame({ ...header, complete: true }));
    });
    stream.onFrame({ allComplete: true });
}
async function main() {
    const replies = harness();
    await replies.cache().save('chat', 0, {
        scopeId: 'scope',
        revision: 1,
        meta: { lastFormed: 3, highWater: 171 },
        chunks: [replies.dataForChunk(1), chunk(0, 151, 171, 'tail')]
    });
    const visible = Array.from({ length: 20 }, (_, i) => message(152 + i, { replyToMessageId: message(151).id }));
    const before = replies.copies();
    await replies.BF.history.refreshVisible('chat', 0, visible);
    assert.equal(replies.copies() - before, 1, 'repeated replies share one history snapshot');
    assert.equal(replies.calls.length, 0, 'the tail is not validated as a formed chunk');
    await replies.BF.history.stop(false);
    const reopened = harness(replies.indexedDB);
    await reopened.cache().load('chat', 0, [0]);
    await reopened.BF.history.refreshVisible('chat', 0, [
        message(151, { replyToMessageId: message(10).id }),
        message(152, { replyToMessageId: message(10).id })
    ]);
    assert.deepEqual(
        reopened.calls.map((call) => call.chunkId),
        [1],
        'the position index locates a cold reply once'
    );
    await reopened.BF.history.stop(false);

    const h = harness();
    await snapshot(h, [
        frame({ chunk: chunk(1, 1, 50, 'one') }),
        frame({ chunk: chunk(0, 51, 70, 'tail') }),
        frame({ complete: true }),
        { allComplete: true }
    ]);
    let record = await h.cache().load('chat', 0);
    assert.equal(record.lastChunkId, 1);
    assert.equal(record.ready, true);
    const changes = h.changes.length;
    await snapshot(h, [
        frame({ result: 2, chunk: chunk(1, 1, 50, 'one', { messages: [] }) }),
        frame({ chunk: chunk(0, 51, 70, 'tail') }),
        frame({ complete: true }),
        { allComplete: true }
    ]);
    assert.equal(h.changes.length, changes);
    const validation = [
        frame({
            revision: 2,
            chunk: chunk(1, 1, 50, 'edit', {
                messages: Array.from({ length: 50 }, (_, i) =>
                    message(
                        i + 1,
                        i === 2
                            ? { isDeleted: true, content: null }
                            : i === 1
                              ? { content: { text: 'edited', attachments: [] } }
                              : {}
                    )
                )
            })
        }),
        frame({ revision: 2, complete: true })
    ];
    await snapshot(h, validation, true);
    record = await h.cache().load('chat', 0);
    assert.equal(record.chunks[1].messages[1].content.text, 'edited');
    assert.equal(record.chunks[1].messages[2].isDeleted, true);
    assert.equal(record.lastChunkHash, 'one', 'scroll validation must not advance sync anchor');

    // An interrupted multipart snapshot cannot replace content or advance the durable anchor.
    const partial = frame({
        revision: 3,
        chunk: chunk(2, 51, 100, 'two', {
            messages: Array.from({ length: 20 }, (_, i) => message(51 + i)),
            lastPart: false
        }),
        highWater: 120,
        lastFormed: 2
    });
    await assert.rejects(
        snapshot(h, [partial, frame({ revision: 3, highWater: 120, lastFormed: 2, complete: true })]),
        /incomplete_parts/
    );
    assert.equal((await h.cache().load('chat', 0)).lastChunkId, 1);
    await assert.rejects(
        snapshot(h, [frame({ revision: 3, chunk: chunk(1, 1, 50, 'bad', { partIndex: 1 }) })]),
        /part_start|missing_all_complete/
    );
    await assert.rejects(snapshot(h, [frame({ revision: 3, complete: true }), { allComplete: true }]), /missing_tail/);
    await assert.rejects(snapshot(h, [{ allComplete: true }]), /incomplete_batch/);

    // Invalidation received before the async writer runs fences the staged page.
    const stale = h.BF.history._receiver([{ chatId: 'chat', chatType: 0 }], false);
    stale.batch.catch(() => {});
    stale.frame(partial);
    stale.frame(frame({ revision: 4, invalidated: true }));
    stale.frame(frame({ revision: 3, complete: true, highWater: 120, lastFormed: 2 }));
    stale.frame({ allComplete: true });
    await stale.end();
    assert.equal((await h.cache().load('chat', 0)).lastChunkId, 1);

    // Old offline tail edited/deleted, then promoted. Catch up from formed chunk 1, not old tail's last ID.
    const promoted = chunk(2, 51, 100, 'promoted');
    promoted.messages[4] = message(55, { isDeleted: true, content: null });
    await snapshot(h, [
        frame({ revision: 4, highWater: 120, lastFormed: 2, chunk: promoted }),
        frame({ revision: 4, highWater: 120, lastFormed: 2, chunk: chunk(0, 101, 120, 'newtail') }),
        frame({ revision: 4, highWater: 120, lastFormed: 2, complete: true }),
        { allComplete: true }
    ]);
    assert.equal((await h.cache().load('chat', 0)).chunks[2].messages[4].isDeleted, true);
    assert.equal((await h.cache().load('chat', 0)).lastChunkId, 2);
    const page = await h.BF.history.page('chat', 0, 0, 30, 0, { localOnly: true });
    assert.equal(page.messages[0].serverSequence, 51);
    assert.equal(
        page.messages.some((m) => m.serverSequence === 55),
        false
    );
    assert.equal(
        page.messages[2].sentAt < page.messages[1].sentAt,
        true,
        'display order follows arrival sequence, not timestamps or IDs'
    );

    const reads = deferred();
    h.api.getMessageReadStates = () => reads.promise;
    const restoring = h.BF.history.restoreReads('chat', 0, [message(70)]);
    h.BF.history.receipt('chat', 0, 930, [3]);
    reads.resolve({
        chatId: 'chat',
        chatType: 0,
        result: 1,
        readStates: [{ messageId: 930, readBy: [2], federatedReadBy: [] }]
    });
    assert.deepEqual(Array.from((await restoring)[0].readBy).sort(), [2, 3]);
    const lateReads = deferred();
    h.api.getMessageReadStates = () => lateReads.promise;
    const late = h.BF.history.restoreReads('chat', 0, [message(70)]);
    await h.BF.history.remove('chat', 0);
    lateReads.resolve({ chatId: 'chat', chatType: 0, result: 1, readStates: [{ messageId: 930, readBy: [7] }] });
    assert.equal((await late).length, 0);
    assert.equal((await h.cache().load('chat', 0)).hasCache, false);
    await snapshot(h, [frame({ result: 4, complete: true }), { allComplete: true }]);
    assert.equal((await h.cache().load('chat', 0)).hasCache, false);
    const multipart = chunk(1, 1, 50, 'multipart');
    await snapshot(h, [
        frame({ revision: 10, chunk: { ...multipart, messages: multipart.messages.slice(0, 20), lastPart: false } }),
        frame({ revision: 10, chunk: { ...multipart, messages: multipart.messages.slice(20), partIndex: 1 } }),
        frame({ revision: 10, chunk: chunk(0, 51, 70, 'multipart-tail') }),
        frame({ revision: 10, complete: true }),
        { allComplete: true }
    ]);
    assert.equal((await h.cache().load('chat', 0)).chunks[1].messages.length, 50);
    const continuation = await snapshot(h, [frame({ result: 6, complete: true }), { allComplete: true }]);
    assert.equal(continuation.length, 1);
    assert.equal(continuation[0].expectedRevision, undefined);
    await assert.rejects(
        snapshot(h, [
            frame({ revision: 11, chunk: chunk(0, 51, 70, 'first-tail') }),
            frame({ revision: 11, complete: true }),
            { allComplete: true }
        ]),
        /tail_before_formed/
    );
    await h.BF.history.stop(false);
    const cold = harness(h.indexedDB);
    cold.api.listMessages = async () => {
        throw new Error('cached target must not use legacy lookup');
    };
    const coldMeta = await cold.cache().load('chat', 0);
    assert.equal(Object.keys(coldMeta.chunks).length, 0);
    const coldWindow = await cold.BF.history.page('chat', 0, 999, 30, 30);
    assert.equal(
        coldWindow.messages.some((m) => m.id === 999),
        true
    );
    await cold.BF.history.stop(false);

    const many = harness();
    const chats = Array.from({ length: 123 }, (_, i) => ({ id: 'chat' + i, chatType: i % 2, privateInviteState: 1 }));
    const catalogPages = [];
    many.api.listChats = async (offset, size) => {
        catalogPages.push(offset);
        return { chats: chats.slice(offset, offset + size), totalCount: chats.length };
    };
    fire(many, 300);
    await until(() => many.BF.history.cachedCatalog().length === 123);
    assert.deepEqual(catalogPages, [0, 50, 100]);
    assert.equal(fire(many, 100), true);
    await until(() => many.streams.length === 1);
    assert.equal(many.streams[0].cursors.length, 100);
    emptyBatch(many.streams[0]);
    await until(() => many.streams.length === 2);
    assert.equal(many.streams[1].cursors.length, 23);
    emptyBatch(many.streams[1]);
    await until(() => many.changes.length === 123);
    assert.equal(many.streams.filter((stream) => !stream.cancelled).length, 1);
    many.BF.history.register({ id: 'new-chat', chatType: 0 });
    assert.equal(fire(many, 100), true);
    await until(() => many.streams.length === 3);
    assert.equal(many.streams[2].cursors.length, 1);
    assert.equal(many.streams[2].cursors[0].chatId, 'new-chat');
    assert.equal(many.streams.filter((stream) => !stream.cancelled).length, 1);
    emptyBatch(many.streams[2]);
    await until(() => many.changes.length === 124);
    await many.BF.history.stop(false);
    assert.equal(many.streams.filter((stream) => !stream.cancelled).length, 0);
    const jump = harness();
    await snapshot(jump, [
        frame({ highWater: 170, lastFormed: 3, chunk: jump.dataForChunk(3) }),
        frame({ highWater: 170, lastFormed: 3, chunk: chunk(0, 151, 170, 'last-tail') }),
        frame({ highWater: 170, lastFormed: 3, complete: true }),
        { allComplete: true }
    ]);
    let targetLookups = 0;
    jump.api.listMessages = async (id, target, before, after) => {
        targetLookups++;
        assert.equal(before, 1);
        assert.equal(after, 1);
        return { messages: [message(10, { id: target })] };
    };
    const targetPage = await jump.BF.history.page('chat', 0, 990, 30, 30);
    assert.equal(targetLookups, 1);
    assert.equal(
        targetPage.messages.some((m) => m.id === 990),
        true
    );
    assert.equal(
        (await jump.cache().load('chat', 0)).lastChunkId,
        3,
        'search/deeplink/first-unread lookup never advances the catch-up cursor'
    );
    await jump.BF.history.stop(false);

    for (const code of [12, 7]) {
        const fallback = harness();
        let legacyCalls = 0;
        fallback.api.listMessages = async () => {
            legacyCalls++;
            return { messages: [] };
        };
        const opening = fallback.BF.history.page('legacy', 0, 0, 30, 0);
        opening.catch(() => {});
        await until(() => Array.from(fallback.timers.values()).some((task) => task.delay === 100));
        fire(fallback, 100);
        await until(() => fallback.streams.length === 1);
        fallback.streams[0].reject(Object.assign(new Error('server status'), { code }));
        if (code === 12) {
            await opening;
            assert.equal(legacyCalls, 1);
            assert.equal(fallback.BF.history.enabled(0), false);
        } else {
            await assert.rejects(opening, (error) => error.code === 7);
            assert.equal(legacyCalls, 0);
            assert.equal(fallback.BF.history.enabled(0), true);
        }
        await fallback.BF.history.stop(false);
    }
    const staleBundle = harness();
    staleBundle.api.supportsHistory = () => false;
    staleBundle.BF.history.start({ endpoint: 'https://node.test', account: '1' });
    assert.equal(
        staleBundle.BF.history.enabled(0),
        false,
        'a stale cached browser Proto bundle must not start chunk RPCs'
    );
    await staleBundle.BF.history.stop(false);

    // ResetRequired starts a new revision series: the old scope's observed revision must not reject it.
    const reset = harness();
    await snapshot(reset, [
        frame({ revision: 500, chunk: chunk(1, 1, 50, 'one') }),
        frame({ revision: 500, chunk: chunk(0, 51, 70, 'tail') }),
        frame({ revision: 500, complete: true }),
        { allComplete: true }
    ]);
    await snapshot(reset, [frame({ result: 4, complete: true }), { allComplete: true }]);
    let resetState = 'pending';
    reset.BF.history.sync('chat', 0).then(
        () => (resetState = 'resolved'),
        (error) => (resetState = 'rejected ' + error.message)
    );
    await until(() => Array.from(reset.timers.values()).some((task) => task.delay === 100));
    fire(reset, 100);
    await until(() => reset.streams.length === 1);
    const resetStream = reset.streams[0];
    resetStream.onFrame(
        frame({ scopeId: 'scopeB', revision: 3, highWater: 30, lastFormed: 0, chunk: chunk(0, 1, 30, 'tailB') })
    );
    resetStream.onFrame(frame({ scopeId: 'scopeB', revision: 3, highWater: 30, lastFormed: 0, complete: true }));
    resetStream.onFrame({ allComplete: true });
    await until(() => resetState !== 'pending');
    assert.equal(resetState, 'resolved');
    const resetRecord = await reset.cache().load('chat', 0);
    assert.equal(resetRecord.scopeId, 'scopeB');
    assert.equal(resetRecord.revision, 3);
    await reset.BF.history.stop(false);

    // Without IndexedDB the cursor has no scope and the server cannot answer ResetRequired:
    // a snapshot of a new scope with a lower revision must still replace the in-memory history.
    const memoryOnly = harness(null);
    await snapshot(memoryOnly, [
        frame({ revision: 500, chunk: chunk(1, 1, 50, 'one') }),
        frame({ revision: 500, chunk: chunk(0, 51, 70, 'tail') }),
        frame({ revision: 500, complete: true }),
        { allComplete: true }
    ]);
    let memoryState = 'pending';
    memoryOnly.BF.history.sync('chat', 0).then(
        () => (memoryState = 'resolved'),
        (error) => (memoryState = 'rejected ' + error.message)
    );
    for (let round = 0; round < 3 && memoryState === 'pending'; round++) {
        await until(
            () =>
                memoryState !== 'pending' ||
                Array.from(memoryOnly.timers.values()).some((task) => !task.interval && task.delay !== 300)
        );
        if (memoryState !== 'pending') break;
        const flushTimer = Array.from(memoryOnly.timers.values()).find((task) => !task.interval && task.delay !== 300);
        fire(memoryOnly, flushTimer.delay);
        await until(() => memoryOnly.streams.length === round + 1);
        const stream = memoryOnly.streams[round];
        assert.equal(stream.cursors[0].scopeId, '', 'a memory-only cursor carries no scope');
        stream.onFrame(
            frame({ scopeId: 'scopeB', revision: 3, highWater: 30, lastFormed: 0, chunk: chunk(0, 1, 30, 'tailB') })
        );
        stream.onFrame(frame({ scopeId: 'scopeB', revision: 3, highWater: 30, lastFormed: 0, complete: true }));
        stream.onFrame({ allComplete: true });
        await until(
            () =>
                memoryState !== 'pending' ||
                memoryOnly.streams.length > round + 1 ||
                Array.from(memoryOnly.timers.values()).some((task) => !task.interval && task.delay !== 300)
        );
    }
    assert.equal(memoryState, 'resolved');
    const memoryRecord = await memoryOnly.cache().load('chat', 0);
    assert.equal(memoryRecord.scopeId, 'scopeB');
    assert.equal(memoryRecord.revision, 3);
    await memoryOnly.BF.history.stop(false);

    // Invalidating a chat outside the catalog must neither cancel the open follow stream nor re-arm the scheduler.
    const ghost = harness();
    const ghostSync = ghost.BF.history.sync('chat', 0);
    await until(() => Array.from(ghost.timers.values()).some((task) => task.delay === 100));
    fire(ghost, 100);
    await until(() => ghost.streams.length === 1);
    const follow = ghost.streams[0];
    follow.onFrame(frame({ highWater: 30, lastFormed: 0, chunk: chunk(0, 1, 30, 't') }));
    follow.onFrame(frame({ highWater: 30, lastFormed: 0, complete: true }));
    follow.onFrame({ allComplete: true });
    await ghostSync;
    ghost.BF.history.invalidate('ghost', 1, 5);
    await until(() => Array.from(ghost.timers.values()).some((task) => task.delay === 100));
    fire(ghost, 100);
    for (let i = 0; i < 20; i++) await new Promise((resolve) => setImmediate(resolve));
    assert.equal(follow.cancelled, false, 'the follow stream of a synced chat survives an unknown invalidation');
    assert.equal(ghost.streams.length, 1);
    assert.equal(fire(ghost, 1000), false, 'no backoff flush may be armed when nothing is selected');
    // A waiter whose chat left the catalog before the flush is rejected instead of hanging.
    const leaving = ghost.BF.history.sync('leaving', 1);
    ghost.BF.history.register({ id: 'leaving', chatType: 1, privateInviteState: 2 });
    assert.ok(fire(ghost, 100), 'the waiter armed a flush');
    await assert.rejects(leaving, /unavailable/);
    await ghost.BF.history.stop(false);

    // Another tab committing a newer revision must not make this tab drop chunks already visible in its window.
    const shared = new IDBFactory();
    const tabA = harness(shared);
    await snapshot(tabA, [
        frame({ highWater: 170, lastFormed: 3, chunk: tabA.dataForChunk(3) }),
        frame({ highWater: 170, lastFormed: 3, chunk: chunk(0, 151, 170, 'tail') }),
        frame({ highWater: 170, lastFormed: 3, complete: true }),
        { allComplete: true }
    ]);
    await tabA.BF.history.validate('chat', 0, 2);
    const windowOf = async (h) =>
        (await h.BF.history.page('chat', 0, 0, 0, 0, { localOnly: true, firstSequence: 51, lastSequence: 170 }))
            .messages.length;
    assert.equal(await windowOf(tabA), 120);
    const tabB = harness(shared);
    await snapshot(tabB, [
        frame({ revision: 2, highWater: 170, lastFormed: 3, chunk: chunk(3, 101, 150, 'hash3') }),
        frame({ revision: 2, highWater: 170, lastFormed: 3, chunk: chunk(0, 151, 170, 'tail2') }),
        frame({ revision: 2, highWater: 170, lastFormed: 3, complete: true }),
        { allComplete: true }
    ]);
    await tabA.cache().load('chat', 0, [1]);
    assert.equal(await windowOf(tabA), 120, 'a chunk loaded after the other tab committed keeps the visible window');
    await tabA.BF.history.stop(false);
    await tabB.BF.history.stop(false);

    console.log('history: protocol, staging, promotion, tombstones, monotonic reads, sequence order and reset passed');
}
let finished = false;
// A promise that never settles drains the event loop and would otherwise exit with code 0.
process.on('exit', () => {
    if (!finished && !process.exitCode) {
        console.error('history: test stalled on an unsettled promise');
        process.exitCode = 1;
    }
});
main()
    .then(() => {
        finished = true;
    })
    .catch((error) => {
        console.error(error);
        process.exitCode = 1;
    });
