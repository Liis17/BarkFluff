const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

function createHarness() {
    const calls = [];
    const requests = [];
    class GetChatRequest {
        setChatId(value) {
            this.chatId = value;
        }
    }
    class SearchChatsRequest {
        setQuery(value) {
            this.query = value;
        }
        setPageSize(value) {
            this.pageSize = value;
        }
        setCursor(value) {
            this.cursor = value;
        }
        setIncludeSavedMessages(value) {
            this.includeSavedMessages = value;
        }
    }
    const messagesClient = {
        getChat: function (request) {
            requests.push(request);
            return makeChat('resolved-chat');
        },
        searchChats: function (request) {
            requests.push(request);
            return {
                getChatsList: function () {
                    return [makeChat('server-chat')];
                },
                getNextCursor: function () {
                    return 'next-page';
                }
            };
        }
    };
    const BF = {
        clients: {
            messages: messagesClient,
            authCall: function (method, request, policy) {
                calls.push({ method: method, request: request, policy: policy });
                return Promise.resolve(method(request));
            }
        },
        network: {
            POLICIES: { READ: { name: 'read' }, MUTATION: { name: 'mutation' } },
            withSignal: function (policy, signal) {
                return Object.assign({}, policy, { signal: signal });
            }
        }
    };
    const context = vm.createContext({
        BF: BF,
        window: { BF: BF, proto: { barkfluff: { messages: { GetChatRequest, SearchChatsRequest } } } },
        Uint8Array: Uint8Array,
        Promise: Promise
    });
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../wwwroot/js/app/api.js'), 'utf8'), context);
    return { api: BF.api, calls: calls, requests: requests };
}

function makeChat(id) {
    return {
        getId: function () {
            return id;
        },
        getTitle: function () {
            return 'title';
        },
        getPicture: function () {
            return '';
        },
        getIsGroupChat: function () {
            return false;
        },
        getMembersList: function () {
            return [];
        },
        getLastMessage: function () {
            return null;
        },
        getCountUnread: function () {
            return 3;
        },
        getFirstUnreadMessageId: function () {
            return 9;
        },
        getMuted: function () {
            return true;
        },
        getMutedUntil: function () {
            return null;
        },
        getChatType: function () {
            return 1;
        },
        getKdfSalt_asU8: function () {
            return new Uint8Array([1, 2]);
        },
        getPassphraseVerifier_asU8: function () {
            return new Uint8Array([3, 4]);
        },
        getLastActivityAt: function () {
            return null;
        },
        getPrivateInviteState: function () {
            return 0;
        },
        getPrivateInviterUserId: function () {
            return 7;
        },
        getHasDraft: function () {
            return true;
        },
        getIsFederated: function () {
            return true;
        }
    };
}

async function main() {
    const h = createHarness();
    const target = await h.api.getChat('target-id');
    assert.equal(h.requests[0].chatId, 'target-id');
    assert.equal(h.calls[0].policy.name, 'read');
    assert.equal(target.id, 'resolved-chat');
    assert.equal(target.chatType, 1);
    assert.deepEqual(Array.from(target.kdfSalt), [1, 2]);
    assert.equal(target.hasDraft, true);
    assert.equal(target.isFederated, true);

    const signal = { aborted: false };
    const result = await h.api.searchChats(' saved ', {
        pageSize: 99,
        cursor: 'cursor-one',
        includeSavedMessages: true,
        signal: signal
    });
    assert.deepEqual(
        {
            query: h.requests[1].query,
            pageSize: h.requests[1].pageSize,
            cursor: h.requests[1].cursor,
            includeSavedMessages: h.requests[1].includeSavedMessages
        },
        { query: ' saved ', pageSize: 50, cursor: 'cursor-one', includeSavedMessages: true }
    );
    assert.equal(h.calls[1].policy.name, 'read');
    assert.equal(h.calls[1].policy.signal, signal);
    assert.equal(result.chats[0].id, 'server-chat');
    assert.equal(result.nextCursor, 'next-page');
    console.log('PASS: GetChat and SearchChats map responses through the abortable read policy');
}

main().catch(function (error) {
    console.error('FAIL: ' + error.message);
    process.exitCode = 1;
});
