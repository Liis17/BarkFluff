const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const { IDBFactory, IDBKeyRange, IDBObjectStore } = require('fake-indexeddb');
const source = fs.readFileSync(require('node:path').join(__dirname, '../wwwroot/js/app/history-cache.js'), 'utf8');
function harness(indexedDB = new IDBFactory()) {
    const BF = {};
    const window = { BF, indexedDB };
    vm.runInNewContext(source, { window, BF, URL, structuredClone, IDBKeyRange, console });
    return { create: BF.historyCache.create, indexedDB };
}
const config = { endpoint: 'https://node.test/', account: '1' };
function message(sequence, extra = {}) {
    return {
        id: sequence * 3,
        serverSequence: sequence,
        historyRevision: 1,
        content: { text: 'text' + sequence, attachments: [] },
        ...extra
    };
}
function snapshot(revision, chunks, meta = {}) {
    return {
        scopeId: 'scope-a',
        revision,
        chunks,
        meta: { hasCache: true, lastChunkId: 1, lastChunkHash: 'one', ...meta }
    };
}
function chunk(id, hash, messages) {
    return { id, hash, messages, first: id ? (id - 1) * 50 + 1 : 51, last: id ? id * 50 : 70 };
}
async function main() {
    const { create, indexedDB } = harness();
    let cache = create(config);
    await cache.load('chat', 0);
    await cache.save('chat', 0, snapshot(1, [chunk(1, 'one', [message(1)])]));
    await cache.stop(false);
    cache = create(config);
    const cold = await cache.load('chat', 0);
    assert.equal(Object.keys(cold.chunks).length, 0, 'cursor load does not read old history');
    assert.equal((await cache.findPosition('chat', 0, 3)).serverSequence, 1);
    const reopened = await cache.load('chat', 0, [1]);
    assert.equal(reopened.lastChunkId, 1);
    assert.equal(reopened.chunks[1].messages[0].content.text, 'text1');
    await cache.save(
        'chat',
        0,
        snapshot(2, [chunk(1, 'one', [message(1, { content: { text: 'must not replace' } })])])
    );
    assert.equal((await cache.load('chat', 0)).chunks[1].messages[0].content.text, 'text1');
    await cache.save(
        'chat',
        0,
        snapshot(3, [
            chunk(1, 'edit', [
                message(1, { content: { text: 'edited', attachments: [] } }),
                message(2, { isDeleted: true, content: null })
            ])
        ])
    );
    assert.equal((await cache.load('chat', 0)).chunks[1].messages[1].isDeleted, true);
    const generation = cache.generation('chat', 0);
    const late = cache.save(
        'chat',
        0,
        snapshot(4, [chunk(1, 'late', [message(1)])]),
        () => cache.generation('chat', 0) === generation
    );
    await cache.purge('chat', 0);
    assert.equal(await late, false);
    assert.equal((await cache.load('chat', 0)).hasCache, false);
    await cache.save(
        'chat',
        1,
        snapshot(1, [
            chunk(1, 'private', [
                message(1, {
                    ciphertext: new Uint8Array([1, 2]),
                    nonce: new Uint8Array([3]),
                    associatedData: new Uint8Array([4]),
                    plaintext: 'secret',
                    key: 'key',
                    text: 'text'
                })
            ])
        ])
    );
    const privateRecord = (await cache.load('chat', 1)).chunks[1].messages[0];
    assert.equal(privateRecord.content, undefined);
    assert.equal(privateRecord.plaintext, undefined);
    assert.equal(privateRecord.key, undefined);
    assert.deepEqual(Array.from(privateRecord.ciphertext), [1, 2]);
    const other = create({ ...config, account: '2' });
    assert.equal((await other.load('chat', 1)).hasCache, false);
    const otherNode = create({ ...config, endpoint: 'https://another.test' });
    assert.equal((await otherNode.load('chat', 1)).hasCache, false);
    await cache.catalog([
        { id: 'chat', chatType: 0, lastMessage: message(1, { replyTo: { text: 'stale' }, readBy: [5] }) }
    ]);
    await cache.stop(true);
    cache = create(config);
    assert.equal((await cache.load('chat', 1)).hasCache, false);
    assert.equal((await cache.catalog()).length, 0);
    const temp = create({ ...config, temporary: true });
    await temp.load('temp', 0);
    await temp.save('temp', 0, snapshot(1, [chunk(1, 'temp', [message(1)])]));
    await temp.stop(false);
    assert.equal((await create({ ...config, temporary: true }).load('temp', 0)).hasCache, false);

    // Exercise real transaction rollback, not a Map replacement pretending to be IndexedDB.
    await cache.load('quota', 0);
    await cache.save('quota', 0, snapshot(1, [chunk(1, 'before', [message(1)])]));
    await cache.load('remove-after-quota', 0);
    await cache.save('remove-after-quota', 0, snapshot(1, [chunk(1, 'remove', [message(1)])]));
    const put = IDBObjectStore.prototype.put;
    IDBObjectStore.prototype.put = function (...args) {
        if (this.name === 'meta') throw new DOMException('full', 'QuotaExceededError');
        return put.apply(this, args);
    };
    try {
        await cache.save('quota', 0, snapshot(2, [chunk(1, 'after', [message(2)])], { lastChunkId: 2 }));
    } finally {
        IDBObjectStore.prototype.put = put;
    }
    assert.equal(cache.isDurable(), false);
    await cache.purge('remove-after-quota', 0);
    await cache.stop(false);
    cache = harness(indexedDB).create(config);
    assert.equal((await cache.load('remove-after-quota', 0)).hasCache, false);
    const disk = await cache.load('quota', 0, [1]);
    assert.equal(disk.lastChunkId, 1);
    assert.equal(disk.chunks[1].hash, 'before');
    assert.equal(disk.chunks[1].messages[0].id, 3);
    assert.equal(await cache.findPosition('quota', 0, 6), null, 'aborted chunk cannot leave a position index');
    await cache.stop(false);
    await other.stop(false);
    await otherNode.stop(false);
    const firstTab = create(config);
    const secondTab = create(config);
    await firstTab.load('race', 0);
    await secondTab.load('race', 0);
    await firstTab.save('race', 0, snapshot(10, [chunk(1, 'newer', [message(1)])]));
    assert.equal(await secondTab.save('race', 0, snapshot(9, [chunk(1, 'older', [message(2)])])), false);
    assert.equal((await secondTab.load('race', 0)).revision, 10);
    await secondTab.purge('race', 0);
    assert.equal(await firstTab.save('race', 0, snapshot(11, [chunk(1, 'late-tab', [message(3)])])), false);
    assert.equal((await firstTab.load('race', 0)).hasCache, false);
    await firstTab.stop(true);
    assert.equal(
        await secondTab.save('race', 0, snapshot(12, [])),
        false,
        'account generation fences another tab after logout'
    );
    await secondTab.stop(false);
    const disabled = harness(null).create(config);
    await disabled.load('chat', 0);
    assert.equal(await disabled.save('chat', 0, snapshot(1, [chunk(1, 'memory', [message(1)])])), true);
    assert.equal(disabled.isDurable(), false);
    console.log(
        'history-cache: persistence assertions passed (fake-indexeddb transactions, persistence, privacy, rollback, scopes)'
    );
}
main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
});
