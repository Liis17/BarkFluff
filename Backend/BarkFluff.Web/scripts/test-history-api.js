const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
async function main() {
    const sandbox = { console, URL, Uint8Array, AbortController, Promise, Date, setTimeout, clearTimeout };
    sandbox.window = sandbox;
    vm.createContext(sandbox);
    const load = (file) =>
        vm.runInContext(fs.readFileSync(path.join(__dirname, '../wwwroot/js', file), 'utf8'), sandbox);
    load('proto/barkfluff.bundle.js');
    sandbox.proto = sandbox.barkfluff.proto;
    const pb = sandbox.proto.barkfluff.messages;
    const shared = sandbox.proto.barkfluff.shared;
    for (const method of ['syncMessageHistory', 'validateMessageChunk', 'getMessageReadStates'])
        assert.equal(typeof sandbox.barkfluff.MessagesApiClient.prototype[method], 'function');
    let lastRequest, streamCallback, streamOptions;
    const client = { syncMessageHistory() {}, validateMessageChunk() {}, getMessageReadStates() {} };
    const BF = (sandbox.BF = {
        clients: {
            messages: client,
            authStream(method, request, callback, signal) {
                lastRequest = request;
                streamCallback = callback;
                streamOptions = signal;
                return { cancel() {}, done: Promise.resolve() };
            },
            authCall(method, request, policy) {
                lastRequest = request;
                assert.equal(policy.name, 'read');
                const response = new pb.GetMessageReadStatesResponse();
                response.setChatId('chat');
                response.setChatType(1);
                response.setResult(1);
                const read = new pb.MessageReadState();
                read.setMessageId(81);
                read.setReadByList([4]);
                read.setFederatedReadByList(['remote']);
                response.setReadStatesList([read]);
                return Promise.resolve(response);
            }
        },
        network: {
            POLICIES: { READ: { name: 'read' } },
            withSignal(policy, signal) {
                return { ...policy, signal };
            }
        }
    });
    load('app/api.js');
    assert.equal(BF.api.supportsHistory(), true);
    const historyRequest = pb.SyncMessageHistoryRequest;
    pb.SyncMessageHistoryRequest = undefined;
    assert.equal(BF.api.supportsHistory(), false);
    pb.SyncMessageHistoryRequest = historyRequest;
    const abort = new AbortController();
    let mapped;
    BF.api.syncMessageHistory(
        [
            {
                chatId: 'chat',
                chatType: 1,
                scopeId: 'scope',
                lastChunkId: 2,
                lastChunkHash: 'hash',
                hasCache: true,
                expectedRevision: 11
            }
        ],
        (frame) => {
            mapped = frame;
        },
        { follow: true, signal: abort.signal }
    );
    const wire = pb.SyncMessageHistoryRequest.deserializeBinary(lastRequest.serializeBinary());
    assert.equal(wire.getChatsList()[0].getExpectedRevision(), 11);
    assert.equal(wire.getChatsList()[0].getLastChunkId(), 2);
    assert.equal(wire.getFollow(), true);
    assert.equal(wire.getMaxChunksPerChat(), 4);
    assert.equal(streamOptions, abort.signal);
    const envelope = new shared.EncryptedMessage();
    envelope.setId(81);
    envelope.setServerSequence(51);
    envelope.setHistoryRevision(12);
    envelope.setSenderDeviceId('device');
    envelope.setCiphertext(new Uint8Array([4, 5]));
    envelope.setNonce(new Uint8Array([6]));
    envelope.setAssociatedData(new Uint8Array([7]));
    envelope.setIsDeleted(true);
    const part = new pb.MessageHistoryChunkPart();
    part.setChunkId(2);
    part.setFirstSequence(51);
    part.setLastSequence(100);
    part.setHash('next');
    part.setPartIndex(3);
    part.setLastPart(true);
    part.setPrivateMessagesList([envelope]);
    const frame = new pb.MessageHistoryFrame();
    frame.setChatId('chat');
    frame.setChatType(1);
    frame.setScopeId('scope');
    frame.setRevision(12);
    frame.setHighWaterSequence(120);
    frame.setLastFormedChunkId(2);
    frame.setResult(1);
    frame.setChunk(part);
    streamCallback(pb.MessageHistoryFrame.deserializeBinary(frame.serializeBinary()));
    assert.equal(mapped.chunk.partIndex, 3);
    assert.equal(mapped.chunk.messages[0].serverSequence, 51);
    assert.equal(mapped.chunk.messages[0].senderDeviceId, 'device');
    assert.deepEqual(Array.from(mapped.chunk.messages[0].ciphertext), [4, 5]);
    assert.equal(mapped.chunk.messages[0].isDeleted, true);
    BF.api.validateMessageChunk('chat', 1, 'scope', 2, 'known', () => {}, abort.signal);
    assert.equal(lastRequest.getKnownHash(), 'known');
    assert.equal(lastRequest.getChunkId(), 2);
    const response = await BF.api.getMessageReadStates('chat', 1, [81], abort.signal);
    assert.equal(response.readStates[0].messageId, 81);
    assert.deepEqual(Array.from(response.readStates[0].readBy), [4]);
    const m = new shared.Message();
    m.setId(7);
    m.setServerSequence(61);
    m.setHistoryRevision(16);
    m.setIsDeleted(true);
    m.setReplyToMessageId(3);
    m.setClientOperationId('operation');
    const regular = BF.api._mapMessage(m);
    assert.equal(regular.serverSequence, 61);
    assert.equal(regular.replyToMessageId, 3);
    assert.equal(regular.isDeleted, true);
    assert.equal(regular.historyRevision, 16);

    // Exercise the real auth-stream wrapper with a transport mock, without making network requests.
    let refreshes = 0;
    let listener;
    let cancels = 0;
    let metadata;
    class Client {}
    class Identity extends Client {
        createToken(request, meta, callback) {
            refreshes++;
            callback(null, {
                getAccessToken: () => ({
                    getValue: () => 'renewed',
                    getExpirationDate: () => ({ toDate: () => new Date(Date.now() + 900000) })
                })
            });
        }
    }
    sandbox.barkfluff = { IdentityApiClient: Identity };
    for (const name of ['Messages', 'Users', 'Files', 'Updates', 'Onliner', 'FastAuth', 'Calls'])
        sandbox.barkfluff[name + 'ApiClient'] = Client;
    Object.assign(BF, {
        node: { origin: () => 'https://node.test' },
        tokens: {
            isAccessExpired: () => false,
            getAccessToken: () => 'token',
            getRefreshToken: () => 'refresh',
            get: () => ({}),
            save() {}
        },
        metadata: { build: (token) => ({ 'x-auth-token': token }) },
        network: {
            POLICIES: { REFRESH: {} },
            unary: (method, request, meta) =>
                new Promise((resolve, reject) =>
                    method(request, meta, (error, value) => (error ? reject(error) : resolve(value)))
                )
        }
    });
    load('app/clients.js');
    function transport(request, meta) {
        metadata = meta;
        listener = {};
        return {
            on(name, callback) {
                listener[name] = callback;
            },
            cancel() {
                cancels++;
            }
        };
    }
    const cancelled = new AbortController();
    let dataCount = 0;
    const stream = BF.clients.authStream(transport, {}, () => dataCount++, cancelled.signal);
    await Promise.resolve();
    assert.equal(metadata['x-auth-token'], 'token');
    assert.ok(Number(metadata.deadline) > Date.now());
    listener.data({});
    cancelled.abort();
    await assert.rejects(stream.done, (error) => error.code === 1);
    listener.data({});
    assert.equal(dataCount, 1);
    assert.equal(cancels, 1);
    const failed = BF.clients.authStream(transport, {}, () => {});
    await Promise.resolve();
    listener.status({ code: 16 });
    await assert.rejects(failed.done, (error) => error.code === 16);
    assert.equal(refreshes, 1);
    const completed = BF.clients.authStream(transport, {}, () => {});
    await Promise.resolve();
    listener.end();
    await completed.done;
    let finishRefresh;
    let staleSaves = 0;
    BF.tokens.save = () => staleSaves++;
    BF.network.unary = () =>
        new Promise((resolve) => {
            finishRefresh = resolve;
        });
    const lateRefresh = BF.clients.refreshToken();
    BF.tokens.getRefreshToken = () => null;
    finishRefresh({
        getAccessToken: () => ({ getValue: () => 'stale', getExpirationDate: () => ({ toDate: () => new Date() }) })
    });
    assert.equal(await lateRefresh, null);
    assert.equal(staleSaves, 0, 'refresh started before logout cannot restore the old account');

    console.log(
        'history-api: regenerated binary round trips, new methods/fields, read batching, stream auth/refresh/cancellation passed'
    );
}
main().catch((error) => {
    console.error(error);
    process.exitCode = 1;
});
