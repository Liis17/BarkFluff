/** One snapshot writer and bounded shared-channel sync for all regular/private chats. */
(function () {
    'use strict';
    window.BF = window.BF || {};
    var cache;
    var options;
    var epoch = 0;
    var stopped = true;
    var unsupported = false;
    var catalog = new Map();
    var dirty = new Set();
    var observed = new Map();
    var waiters = new Map();
    var reads = new Map();
    var watermarks = new Map();
    var validations = new Map();
    var validationQueue = Promise.resolve();
    var replyPreviews = new Map();
    var replyJobs = new Map();
    var replyQueue = [];
    var activeReplies = 0;
    var syncHandle;
    var controller;
    var running = false;
    var timer;
    var rotation;
    var catalogRequest;
    var catalogAgain = false;
    var catalogTimer;
    var rotationIndex = 0;
    var catalogSnapshot = [];
    function logoutKey(config) {
        return 'bf_history_logout:' + JSON.stringify([new URL(config.endpoint).origin, String(config.account)]);
    }
    var backoff = 1000;
    var keyOf = function (id, type) {
        return BF.historyCache.chatKey(id, type);
    };
    function failure(message) {
        return new Error('history_protocol:' + message);
    }
    function enabled(type) {
        return !!cache && !stopped && !unsupported && (type === 0 || type === 1);
    }
    function eligible(chat) {
        return (
            Number(chat.chatType || 0) === 0 || (Number(chat.chatType) === 1 && Number(chat.privateInviteState) === 1)
        );
    }
    function settle(key, error) {
        (waiters.get(key) || []).forEach(function (item) {
            if (error) item.reject(error);
            else item.resolve();
        });
        waiters.delete(key);
    }
    function notify(id, type) {
        if (options.onChange) options.onChange(String(id), Number(type));
    }
    function schedule(delay) {
        if (stopped || unsupported || timer) return;
        timer = setTimeout(
            function () {
                timer = null;
                flush();
            },
            delay == null ? 100 : delay
        );
    }
    function invalidate(id, type, revision) {
        if (!enabled(type)) return;
        var key = keyOf(id, type);
        if (revision) observed.set(key, Math.max(observed.get(key) || 0, revision));
        cache.invalidate(id, type);
        dirty.add(key);
        schedule();
        if (options.getVisibleMessages && String(options.getVisibleChat()) === String(id)) {
            refreshVisible(id, type, options.getVisibleMessages()).catch(function () {});
        }
    }
    function register(chat) {
        if (!cache || stopped || !chat) return;
        var type = Number(chat.chatType || 0);
        var key = keyOf(chat.id, type);
        if (!eligible(chat)) {
            if (catalog.delete(key)) {
                observed.delete(key);
                cache.purge(chat.id, type);
            }
            return;
        }
        var fresh = !catalog.has(key);
        catalog.set(key, chat);
        if (fresh) {
            dirty.add(key);
            schedule();
        }
    }
    function remove(id, type) {
        if (!cache) return Promise.resolve();
        var run = epoch;
        var key = keyOf(id, type);
        catalog.delete(key);
        catalogSnapshot = catalogSnapshot.filter(function (chat) {
            return keyOf(chat.id, Number(chat.chatType || 0)) !== key;
        });
        cache.catalog(catalogSnapshot);
        dirty.delete(key);
        reads.delete(key);
        watermarks.delete(key);
        observed.delete(key);
        settle(key, failure('unavailable'));
        return cache.purge(id, type).then(function () {
            if (run !== epoch || stopped) return;
            if (options.onUnavailable) options.onUnavailable(String(id), Number(type));
        });
    }
    function refreshCatalog() {
        if (stopped || unsupported) return Promise.resolve(false);
        if (catalogRequest) {
            catalogAgain = true;
            return catalogRequest;
        }
        var run = epoch;
        var all = [];
        function next(offset) {
            return BF.api.listChats(offset, 50, controller.signal).then(function (data) {
                if (run !== epoch) return;
                all = all.concat(data.chats || []);
                (data.chats || []).forEach(register);
                if (data.chats.length && all.length < data.totalCount) return next(offset + data.chats.length);
                var keys = new Set(
                    all.filter(eligible).map(function (chat) {
                        return keyOf(chat.id, Number(chat.chatType || 0));
                    })
                );
                catalog.forEach(function (chat, key) {
                    if (!keys.has(key)) remove(chat.id, Number(chat.chatType || 0));
                });
                catalogSnapshot = all;
                cache.catalog(all);
                if (options.onCatalog) options.onCatalog(all, false);
                schedule();
                return true;
            });
        }
        catalogRequest = next(0)
            .catch(function () {
                return false;
            })
            .finally(function () {
                if (run !== epoch) return;
                catalogRequest = null;
                if (catalogAgain && run === epoch) {
                    catalogAgain = false;
                    requestCatalog();
                }
            });
        return catalogRequest;
    }
    function requestCatalog() {
        if (catalogTimer || stopped) return;
        catalogTimer = setTimeout(function () {
            catalogTimer = null;
            refreshCatalog();
        }, 300);
    }
    function cursor(chat, record, revision) {
        var durable = cache.isDurable();
        return {
            chatId: String(chat.id),
            chatType: Number(chat.chatType || 0),
            scopeId: durable ? record.scopeId : '',
            hasCache: durable && record.hasCache,
            lastChunkId: durable ? record.lastChunkId : 0,
            lastChunkHash: durable ? record.lastChunkHash : '',
            expectedRevision: revision || 0
        };
    }
    // A page is staged entirely in memory. No cursor, formed chunk or authoritative
    // tail is committed before complete, and all_complete must cover every requested chat.
    function receiver(chats, validation) {
        var run = epoch;
        var pages = new Map();
        var chain = Promise.resolve();
        var allComplete = false;
        var frameError;
        var resolveBatch;
        var rejectBatch;
        var batch = new Promise(function (resolve, reject) {
            resolveBatch = resolve;
            rejectBatch = reject;
        });
        var continuations = [];
        chats.forEach(function (entry) {
            pages.set(keyOf(entry.chatId, entry.chatType), {
                cursor: entry,
                generation: cache.generation(entry.chatId, entry.chatType),
                chunks: [],
                part: null,
                header: null,
                complete: false,
                stale: false
            });
        });
        function current(page) {
            return (
                run === epoch &&
                !stopped &&
                !page.stale &&
                page.generation === cache.generation(page.cursor.chatId, page.cursor.chatType)
            );
        }
        function frame(data) {
            if (run !== epoch || stopped) return;
            if (data.heartbeat) return;
            var key = keyOf(data.chatId, data.chatType);
            if (data.invalidated) {
                requestCatalog();
                if (!pages.has(key)) {
                    rejectBatch(failure('foreign_invalidation'));
                    return;
                }
                if (data.result === 3) remove(data.chatId, data.chatType);
                else invalidate(data.chatId, data.chatType, data.revision);
                return;
            }
            chain = chain
                .then(async function () {
                    if (frameError) return;
                    if (run !== epoch || stopped) throw failure('cancelled_generation');
                    if (data.allComplete) {
                        if (
                            allComplete ||
                            Array.from(pages.values()).some(function (page) {
                                return !page.complete;
                            })
                        )
                            throw failure('incomplete_batch');
                        for (var completed of pages.values()) {
                            if (!completed.saved || !current(completed)) continue;
                            var header = completed.header;
                            var readySaved = await cache.save(
                                completed.cursor.chatId,
                                completed.cursor.chatType,
                                {
                                    scopeId: header.scopeId,
                                    revision: header.revision,
                                    chunks: [],
                                    meta: { ready: !header.nextChunkId }
                                },
                                function () {
                                    return current(completed);
                                }
                            );
                            if (!readySaved || !current(completed)) {
                                dirty.add(keyOf(completed.cursor.chatId, completed.cursor.chatType));
                                continue;
                            }
                            if (!header.nextChunkId) {
                                dirty.delete(keyOf(completed.cursor.chatId, completed.cursor.chatType));
                                settle(keyOf(completed.cursor.chatId, completed.cursor.chatType));
                            }
                            if (completed.changed) notify(completed.cursor.chatId, completed.cursor.chatType);
                        }
                        allComplete = true;
                        resolveBatch(continuations);
                        return;
                    }
                    var page = pages.get(key);
                    if (!page || page.complete || allComplete) throw failure('unexpected_frame');
                    if (!current(page)) {
                        page.stale = true;
                        if (data.complete) page.complete = true;
                        return;
                    }
                    if (data.result === 3) {
                        page.complete = true;
                        await remove(data.chatId, data.chatType);
                        return;
                    }
                    if (data.result === 4) {
                        page.complete = true;
                        observed.delete(key);
                        await cache.purge(data.chatId, data.chatType);
                        notify(data.chatId, data.chatType);
                        dirty.add(key);
                        continuations.push({ chatId: data.chatId, chatType: data.chatType });
                        schedule();
                        return;
                    }
                    if (data.result === 6) {
                        page.complete = true;
                        dirty.add(key);
                        continuations.push({ chatId: data.chatId, chatType: data.chatType });
                        schedule();
                        return;
                    }
                    if (data.result === 5 && validation) {
                        page.complete = true;
                        return;
                    }
                    if (data.result !== 1 && data.result !== 2) throw failure('unknown_result');
                    if (data.lastFormed !== Math.max(0, Math.floor((data.highWater - 20) / 50)))
                        throw failure('formed_bounds');
                    // Without durable storage the cursor carries no scope, so the server cannot answer
                    // ResetRequired: a new scope resets the in-memory history and revision floor here.
                    if (data.scopeId && !cache.isDurable()) {
                        var known = await cache.load(data.chatId, data.chatType);
                        if (known.scopeId && known.scopeId !== data.scopeId) {
                            observed.delete(key);
                            await cache.purge(data.chatId, data.chatType);
                            notify(data.chatId, data.chatType);
                            page.stale = true;
                            dirty.add(key);
                            if (data.complete) page.complete = true;
                            return;
                        }
                    }
                    if (!data.scopeId || data.revision < (observed.get(key) || 0)) {
                        page.stale = true;
                        dirty.add(key);
                        if (data.complete) page.complete = true;
                        return;
                    }
                    var record = await cache.load(data.chatId, data.chatType, data.chunk ? [data.chunk.id] : []);
                    if (!current(page)) {
                        page.stale = true;
                        if (data.complete) page.complete = true;
                        return;
                    }
                    if (record.scopeId && record.scopeId !== data.scopeId) throw failure('scope_without_reset');
                    if (
                        page.header &&
                        (page.header.scopeId !== data.scopeId ||
                            page.header.revision !== data.revision ||
                            page.header.highWater !== data.highWater ||
                            page.header.lastFormed !== data.lastFormed)
                    )
                        throw failure('mixed_snapshot');
                    page.header = data;
                    observed.set(key, Math.max(observed.get(key) || 0, data.revision));
                    if (data.chunk) {
                        var part = data.chunk;
                        if (!page.part) {
                            var previousChunk = page.chunks[page.chunks.length - 1];
                            if (!part.hash || (previousChunk && previousChunk.id === 0) || part.id > data.lastFormed)
                                throw failure('chunk_order');
                            if (validation) {
                                if (
                                    !part.id ||
                                    (page.cursor.chunkId && part.id !== page.cursor.chunkId) ||
                                    previousChunk
                                )
                                    throw failure('validation_chunk');
                            } else if (part.id === 0) {
                                if (data.lastFormed && (!previousChunk || previousChunk.id !== data.lastFormed))
                                    throw failure('tail_before_formed');
                            } else {
                                var expectedChunk = previousChunk
                                    ? previousChunk.id + 1
                                    : page.cursor.hasCache
                                      ? Math.max(1, page.cursor.lastChunkId)
                                      : Math.max(1, data.lastFormed);
                                if (part.id !== expectedChunk) throw failure('chunk_order');
                            }
                        }
                        if (data.result === 2) {
                            var old = record.chunks[part.id];
                            if (
                                !old ||
                                old.hash !== part.hash ||
                                old.first !== part.first ||
                                old.last !== part.last ||
                                page.part ||
                                part.partIndex !== 0 ||
                                !part.lastPart ||
                                part.messages.length
                            )
                                throw failure('unchanged_without_chunk');
                            page.chunks.push(old);
                        } else {
                            if (!page.part) {
                                if (
                                    part.partIndex !== 0 ||
                                    page.chunks.some(function (chunk) {
                                        return chunk.id === part.id;
                                    })
                                )
                                    throw failure('part_start');
                                page.part = Object.assign({}, part, { messages: [], nextPart: 0 });
                            }
                            var staged = page.part;
                            if (
                                staged.id !== part.id ||
                                staged.hash !== part.hash ||
                                staged.first !== part.first ||
                                staged.last !== part.last ||
                                staged.nextPart !== part.partIndex
                            )
                                throw failure('part_order');
                            staged.messages = staged.messages.concat(part.messages);
                            staged.nextPart++;
                            if (part.lastPart) {
                                var first = part.id ? (part.id - 1) * 50 + 1 : data.lastFormed * 50 + 1;
                                var last = part.id ? part.id * 50 : data.highWater;
                                if (
                                    part.first !== first ||
                                    part.last !== last ||
                                    staged.messages.length !== Math.max(0, last - first + 1) ||
                                    staged.messages.length > (part.id ? 50 : 69)
                                )
                                    throw failure('chunk_bounds');
                                staged.messages.forEach(function (m, index) {
                                    if (m.serverSequence !== first + index || !m.id) throw failure('message_sequence');
                                });
                                page.chunks.push({
                                    id: part.id,
                                    first: first,
                                    last: last,
                                    hash: part.hash,
                                    messages: staged.messages
                                });
                                page.part = null;
                            }
                        }
                    }
                    if (!data.complete) return;
                    if (page.part || !page.header) throw failure('incomplete_parts');
                    var tail = page.chunks.find(function (chunk) {
                        return chunk.id === 0;
                    });
                    if (!validation && !data.nextChunkId && !tail) throw failure('missing_tail');
                    if (data.nextChunkId && tail) throw failure('tail_before_continuation');
                    var formed = page.chunks.filter(function (chunk) {
                        return chunk.id > 0;
                    });
                    var anchor = formed.length ? formed[formed.length - 1] : null;
                    if (
                        !validation &&
                        data.nextChunkId &&
                        (!anchor || anchor.id < data.nextChunkId - 1 || anchor.id <= page.cursor.lastChunkId)
                    )
                        throw failure('continuation_without_progress');
                    var meta = validation
                        ? {}
                        : {
                              hasCache: true,
                              ready: false,
                              highWater: data.highWater,
                              lastFormed: data.lastFormed,
                              lastChunkId: anchor ? anchor.id : record.lastChunkId,
                              lastChunkHash: anchor ? anchor.hash : record.lastChunkHash
                          };
                    var changed = page.chunks.some(function (chunk) {
                        return !record.chunks[chunk.id] || record.chunks[chunk.id].hash !== chunk.hash;
                    });
                    var saved = await cache.save(
                        data.chatId,
                        data.chatType,
                        { scopeId: data.scopeId, revision: data.revision, chunks: page.chunks, meta: meta },
                        function () {
                            return current(page) && data.revision >= (observed.get(key) || 0);
                        }
                    );
                    page.complete = true;
                    page.chunks = [];
                    if (!saved) {
                        dirty.add(key);
                        return;
                    }
                    page.saved = true;
                    page.changed = changed;
                    if (data.nextChunkId)
                        continuations.push({
                            chatId: data.chatId,
                            chatType: data.chatType,
                            expectedRevision: data.revision
                        });
                    if (changed && validation) notify(data.chatId, data.chatType);
                })
                .catch(function (error) {
                    frameError = error;
                    rejectBatch(error);
                });
        }
        return {
            frame: frame,
            batch: batch,
            end: function () {
                return chain.then(function () {
                    if (frameError) throw frameError;
                    if (validation) {
                        if (
                            Array.from(pages.values()).some(function (p) {
                                return !p.complete || p.stale || !current(p);
                            })
                        )
                            throw failure('incomplete_validation');
                        resolveBatch([]);
                    } else if (!allComplete) throw failure('missing_all_complete');
                    return batch;
                });
            },
            fail: rejectBatch
        };
    }
    async function flush() {
        if (running || stopped || unsupported) return;
        // Ключи вне каталога никогда не выбираются; оставленные в dirty они отменяли бы follow без работы.
        dirty.forEach(function (key) {
            if (catalog.has(key)) return;
            dirty.delete(key);
            settle(key, failure('unavailable'));
        });
        if (!dirty.size) return;
        running = true;
        var run = epoch;
        if (syncHandle) {
            syncHandle.cancel();
            syncHandle = null;
        }
        var selected = Array.from(dirty)
            .map(function (key) {
                return catalog.get(key);
            })
            .filter(Boolean);
        selected.sort(function (a, b) {
            return (
                (String(b.id) === String(options.getVisibleChat && options.getVisibleChat()) ? 1 : 0) -
                (String(a.id) === String(options.getVisibleChat && options.getVisibleChat()) ? 1 : 0)
            );
        });
        try {
            for (var offset = 0; offset < selected.length && run === epoch; offset += 100) {
                var group = selected.slice(offset, offset + 100).map(function (chat) {
                    return { chatId: String(chat.id), chatType: Number(chat.chatType || 0) };
                });
                var retries = 0;
                while (group.length && run === epoch) {
                    if (++retries > 1000) throw failure('continuation_limit');
                    let cursors = await Promise.all(
                        group.map(async function (entry) {
                            var record = await cache.load(entry.chatId, entry.chatType);
                            return cursor(
                                { id: entry.chatId, chatType: entry.chatType },
                                record,
                                entry.expectedRevision
                            );
                        })
                    );
                    if (run !== epoch) return;
                    let receiverState = receiver(cursors, false);
                    let follow = offset + 100 >= selected.length;
                    let handle = BF.api.syncMessageHistory(cursors, receiverState.frame, {
                        follow: follow,
                        signal: controller.signal
                    });
                    syncHandle = handle;
                    handle.done
                        .then(async function () {
                            await receiverState.end();
                            if (follow && run === epoch && !stopped && syncHandle === handle) {
                                cursors.forEach(function (c) {
                                    if (catalog.has(keyOf(c.chatId, c.chatType)))
                                        dirty.add(keyOf(c.chatId, c.chatType));
                                });
                                schedule(backoff);
                            }
                        })
                        .catch(function (error) {
                            receiverState.fail(error);
                            if (run === epoch && !stopped && syncHandle === handle) {
                                cursors.forEach(function (c) {
                                    if (catalog.has(keyOf(c.chatId, c.chatType)))
                                        dirty.add(keyOf(c.chatId, c.chatType));
                                });
                                schedule(backoff);
                            }
                        });
                    group = await receiverState.batch;
                    if (group.length || !follow) {
                        handle.cancel();
                        if (syncHandle === handle) syncHandle = null;
                    }
                }
            }
            backoff = 1000;
        } catch (error) {
            if (run !== epoch) return;
            if (error.code === 12) {
                unsupported = true;
                if (syncHandle) syncHandle.cancel();
            }
            selected.forEach(function (chat) {
                settle(keyOf(chat.id, Number(chat.chatType || 0)), error);
            });
            backoff = Math.min(backoff * 2, 30000);
            if (!unsupported) schedule(backoff);
        } finally {
            if (run === epoch) {
                running = false;
                if (dirty.size && !timer) schedule(backoff);
            }
        }
    }
    function ensure(id, type) {
        if (stopped || !cache) return Promise.reject(failure('session_ended'));
        var key = keyOf(id, type);
        if (!catalog.has(key)) register({ id: id, chatType: type, privateInviteState: 1 });
        dirty.add(key);
        var done = new Promise(function (resolve, reject) {
            if (!waiters.has(key)) waiters.set(key, []);
            waiters.get(key).push({ resolve: resolve, reject: reject });
        });
        schedule(0);
        return done;
    }
    function validate(id, type, chunkId) {
        var key = keyOf(id, type) + ':' + cache.generation(id, type) + ':' + chunkId;
        if (validations.has(key)) return validations.get(key);
        var run = epoch;
        var result = validationQueue
            .then(async function () {
                if (run !== epoch || stopped) throw failure('cancelled_generation');
                var record = await cache.load(id, type, [chunkId]);
                if (run !== epoch || stopped) throw failure('cancelled_generation');
                var old = record.chunks[chunkId];
                var received = receiver([{ chatId: String(id), chatType: type, chunkId: chunkId }], true);
                // Attach before data can arrive, including synchronous test transports.
                received.batch.catch(function () {});
                var handle = BF.api.validateMessageChunk(
                    String(id),
                    type,
                    record.scopeId,
                    chunkId,
                    old ? old.hash : '',
                    received.frame,
                    controller.signal
                );
                try {
                    await handle.done;
                    await received.end();
                    await received.batch;
                } finally {
                    handle.cancel();
                }
            })
            .finally(function () {
                if (validations.get(key) === result) validations.delete(key);
            });
        validationQueue = result.catch(function () {});
        validations.set(key, result);
        return result;
    }
    async function refreshVisible(id, type, messages) {
        if (!enabled(type)) return;
        var run = epoch;
        var selectedCache = cache;
        var record = await selectedCache.load(id, type);
        var referencePositions = await Promise.all(
            (messages || [])
                .filter(function (m) {
                    return !!m.replyToMessageId;
                })
                .map(function (m) {
                    return selectedCache.findPosition(id, type, m.replyToMessageId);
                })
        );
        if (run !== epoch) return;
        var originals = allMessages(record);
        var chunks = new Set();
        (messages || []).forEach(function (m) {
            [
                m,
                m.replyToMessageId &&
                    originals.find(function (original) {
                        return original.id === m.replyToMessageId;
                    })
            ]
                .filter(Boolean)
                .forEach(function (item) {
                    if (item.serverSequence > 0) {
                        var chunkId = Math.floor((item.serverSequence - 1) / 50) + 1;
                        if (chunkId <= record.lastFormed) chunks.add(chunkId);
                    }
                });
        });
        referencePositions.filter(Boolean).forEach(function (position) {
            var chunkId = Math.floor((position.serverSequence - 1) / 50) + 1;
            if (chunkId <= record.lastFormed) chunks.add(chunkId);
        });
        for (var chunkId of chunks) await validate(id, type, chunkId);
    }
    function receipt(id, type, messageId, readBy, federated) {
        var key = keyOf(id, type);
        if (!reads.has(key)) reads.set(key, new Map());
        var map = reads.get(key);
        var old = map.get(String(messageId)) || { readBy: [], federatedReadBy: [] };
        map.set(String(messageId), {
            readBy: Array.from(new Set(old.readBy.concat(readBy || []))),
            federatedReadBy: Array.from(new Set(old.federatedReadBy.concat(federated || [])))
        });
    }
    function privateReceipt(id, userId, watermark) {
        var key = keyOf(id, 1);
        if (!watermarks.has(key)) watermarks.set(key, new Map());
        var map = watermarks.get(key);
        map.set(userId, Math.max(map.get(userId) || 0, watermark || 0));
    }
    function withReads(id, type, messages) {
        var key = keyOf(id, type);
        return messages.map(function (m) {
            var state = reads.get(key) && reads.get(key).get(String(m.id));
            var readBy = state ? state.readBy.slice() : [];
            if (type === 1 && watermarks.has(key))
                watermarks.get(key).forEach(function (watermark, userId) {
                    if (m.id <= watermark && !readBy.includes(userId)) readBy.push(userId);
                });
            return Object.assign({}, m, {
                readBy: readBy,
                federatedReadBy: state ? state.federatedReadBy.slice() : []
            });
        });
    }
    async function restoreReads(id, type, messages) {
        if (!enabled(type) || !messages.length) return messages;
        var gen = cache.generation(id, type);
        var run = epoch;
        async function batch(ids) {
            try {
                var response = await BF.api.getMessageReadStates(String(id), type, ids, controller.signal);
                if (run !== epoch || gen !== cache.generation(id, type)) return;
                if (response.chatId !== String(id) || response.chatType !== type) throw failure('foreign_reads');
                if (response.result === 3) {
                    await remove(id, type);
                    return;
                }
                (response.readStates || []).forEach(function (state) {
                    receipt(id, type, state.messageId, state.readBy, state.federatedReadBy);
                });
            } catch (error) {
                if (error.code === 8 && ids.length > 1) {
                    var half = Math.ceil(ids.length / 2);
                    await batch(ids.slice(0, half));
                    await batch(ids.slice(half));
                } else if (error.code !== 12) throw error;
            }
        }
        for (var i = 0; i < messages.length; i += 100)
            await batch(
                messages.slice(i, i + 100).map(function (m) {
                    return m.id;
                })
            );
        return run === epoch && gen === cache.generation(id, type) ? withReads(id, type, messages) : [];
    }
    function allMessages(record) {
        var bySequence = new Map();
        Object.keys(record.chunks)
            .map(Number)
            .sort(function (a, b) {
                return a - b;
            })
            .forEach(function (id) {
                record.chunks[id].messages.forEach(function (m) {
                    bySequence.set(m.serverSequence, m);
                });
            });
        return Array.from(bySequence.values()).sort(function (a, b) {
            return a.serverSequence - b.serverSequence;
        });
    }
    function replyPreview(original, id) {
        return {
            messageId: id,
            senderId: original ? original.senderId : 0,
            senderName: '',
            isDeleted: !original || !!original.isDeleted,
            textPreview: original && !original.isDeleted && original.content ? original.content.text.slice(0, 200) : '',
            firstAttachmentType:
                original && !original.isDeleted && original.content && original.content.attachments[0]
                    ? original.content.attachments[0].type
                    : null
        };
    }
    // The legacy API is used only for unresolved reply metadata. Deduplicate original
    // IDs and run at most two bounded lookups, independently of the number of messages.
    function resolveReply(id, originalId, generation, revision) {
        var key = keyOf(id, 0) + ':' + generation + ':' + revision + ':' + originalId;
        if (replyJobs.has(key) || replyPreviews.has(key)) return;
        var run = epoch;
        var selectedCache = cache;
        var job = async function () {
            if (run !== epoch || generation !== selectedCache.generation(id, 0)) return;
            try {
                var position = await selectedCache.findPosition(id, 0, originalId);
                var known = await selectedCache.load(id, 0);
                var original;
                if (position) {
                    var chunkId =
                        position.serverSequence <= known.lastFormed * 50
                            ? Math.floor((position.serverSequence - 1) / 50) + 1
                            : 0;
                    known = await selectedCache.load(id, 0, [chunkId]);
                    original =
                        known.chunks[chunkId] &&
                        known.chunks[chunkId].messages.find(function (m) {
                            return m.id === originalId;
                        });
                    if (chunkId) validate(id, 0, chunkId).catch(function () {});
                }
                if (run !== epoch || generation !== selectedCache.generation(id, 0)) return;
                var data = original ? { messages: [original] } : await legacy(id, 0, originalId, 1, 0);
                if (run !== epoch || generation !== selectedCache.generation(id, 0)) return;
                original = data.messages.find(function (m) {
                    return m.id === originalId;
                });
                replyPreviews.set(key, replyPreview(original, originalId));
                if (replyPreviews.size > 200) replyPreviews.delete(replyPreviews.keys().next().value);
                notify(id, 0);
            } catch {
                /* A transport error is not proof that the original was deleted. */
            }
        };
        replyJobs.set(key, job);
        replyQueue.push({ key: key, job: job });
        drainReplies();
    }
    function drainReplies() {
        while (activeReplies < 2 && replyQueue.length && !stopped) {
            let item = replyQueue.shift();
            activeReplies++;
            item.job().finally(function () {
                activeReplies--;
                if (replyJobs.get(item.key) === item.job) replyJobs.delete(item.key);
                drainReplies();
            });
        }
    }
    async function page(id, type, targetId, before, after, pageOptions) {
        pageOptions = pageOptions || {};
        if (!enabled(type)) return legacy(id, type, targetId, before, after);
        var run = epoch;
        var selectedCache = cache;
        var record = await selectedCache.load(id, type);
        if (pageOptions.localOnly && !record.hasCache)
            return {
                messages: [],
                cached: true,
                firstSequence: 1,
                lastSequence: 0,
                noMoreOlder: true,
                hasNewer: false
            };
        if (!record.hasCache) {
            try {
                await ensure(id, type);
            } catch (error) {
                if (error.code === 12) return legacy(id, type, targetId, before, after);
                throw error;
            }
            record = await selectedCache.load(id, type);
        } else if (!pageOptions.localOnly) {
            if (!catalog.has(keyOf(id, type))) register({ id: id, chatType: type, privateInviteState: 1 });
            dirty.add(keyOf(id, type));
            schedule();
        }
        if (run !== epoch) throw failure('cancelled_generation');
        record = await selectedCache.load(
            id,
            type,
            [0, record.lastChunkId].filter(function (chunkId, index, ids) {
                return ids.indexOf(chunkId) === index;
            })
        );
        if (run !== epoch) throw failure('cancelled_generation');
        var target =
            targetId &&
            allMessages(record).find(function (m) {
                return String(m.id) === String(targetId);
            });
        if (targetId && !target) {
            var savedPosition = await selectedCache.findPosition(id, type, Number(targetId));
            if (savedPosition) target = { id: Number(targetId), serverSequence: savedPosition.serverSequence };
            else {
                var lookup = await legacy(id, type, targetId, 1, 1);
                target = lookup.messages.find(function (m) {
                    return String(m.id) === String(targetId);
                });
            }
            if (!target || !target.serverSequence) return { messages: [], noMoreOlder: false, hasNewer: true };
        }
        var sequence = target ? target.serverSequence : record.highWater;
        var first = Math.max(1, sequence - Math.min(before || 0, 50));
        var last = Math.min(record.highWater, sequence + Math.min(after || 0, 50));
        if (targetId) {
            first = Math.floor((first - 1) / 50) * 50 + 1;
            last = Math.min(record.highWater, Math.ceil(last / 50) * 50);
        }
        if (pageOptions.olderEdge) first = Math.max(1, pageOptions.olderEdge - 50);
        if (pageOptions.newerEdge) last = Math.min(record.highWater, pageOptions.newerEdge + 50);
        if (!targetId) first = Math.max(1, record.lastFormed ? (record.lastFormed - 1) * 50 + 1 : 1);
        if (!targetId && !record.ready && (!record.chunks[0] || record.chunks[0].last !== record.highWater)) {
            var available = allMessages(record);
            last = available.length ? available[available.length - 1].serverSequence : 0;
            first = Math.max(1, last - 99);
        }
        if (pageOptions.firstSequence != null) first = pageOptions.firstSequence;
        if (pageOptions.lastSequence != null) last = Math.min(record.highWater, pageOptions.lastSequence);
        for (
            var chunkId = Math.floor((first - 1) / 50) + 1;
            !pageOptions.localOnly &&
            chunkId <= Math.min(record.lastFormed, Math.floor((Math.max(first, last) - 1) / 50) + 1);
            chunkId++
        ) {
            if (run !== epoch) throw failure('cancelled_generation');
            record = await selectedCache.load(id, type, [chunkId]);
            if (record.chunks[chunkId]) {
                validate(id, type, chunkId).catch(function () {});
                continue;
            }
            try {
                await validate(id, type, chunkId);
            } catch (error) {
                if (!record.chunks[chunkId]) throw error;
            }
        }
        if (run !== epoch) throw failure('cancelled_generation');
        record = await selectedCache.load(id, type);
        var list = allMessages(record).filter(function (m) {
            return !m.isDeleted && m.serverSequence >= first && m.serverSequence <= last;
        });
        // Replies are dynamic references. Resolve from current content, never persist an embedded preview.
        if (type === 0) {
            var originals = allMessages(record);
            list = list.map(function (m) {
                if (!m.replyToMessageId) return m;
                var original = originals.find(function (candidate) {
                    return candidate.id === m.replyToMessageId;
                });
                var generation = selectedCache.generation(id, 0);
                var preview = original
                    ? replyPreview(original, m.replyToMessageId)
                    : replyPreviews.get(
                          keyOf(id, 0) + ':' + generation + ':' + record.revision + ':' + m.replyToMessageId
                      );
                if (!original && !preview && !pageOptions.localOnly)
                    resolveReply(id, m.replyToMessageId, generation, record.revision);
                if (original && !pageOptions.localOnly && original.serverSequence <= record.lastFormed * 50)
                    validate(id, 0, Math.floor((original.serverSequence - 1) / 50) + 1).catch(function () {});
                return Object.assign({}, m, {
                    replyTo: preview || {
                        messageId: m.replyToMessageId,
                        senderId: 0,
                        senderName: '',
                        textPreview: '',
                        isDeleted: false
                    }
                });
            });
        }
        list = withReads(id, type, list);
        return {
            messages: list,
            noMoreOlder: first <= 1,
            hasNewer: last < record.highWater,
            firstSequence: first,
            lastSequence: last,
            cached: true
        };
    }
    function legacy(id, type, target, before, after) {
        return type === 1
            ? BF.api.listPrivateMessages(id, target, before, after)
            : BF.api.listMessages(id, target, before, after);
    }
    function start(config) {
        stop(false);
        options = config;
        if (BF.api.supportsHistory && !BF.api.supportsHistory()) {
            unsupported = true;
            if (config.onDegraded) config.onDegraded(new Error('history_browser_proto_outdated'));
            return;
        }
        try {
            var marker = window.localStorage && window.localStorage.getItem(logoutKey(config));
            if (marker && !config.temporary)
                config = Object.assign({}, config, {
                    purgeOnOpen: true,
                    onPurgeComplete: function () {
                        if (window.localStorage.getItem(logoutKey(config)) === marker)
                            window.localStorage.removeItem(logoutKey(config));
                    }
                });
        } catch {}
        options = config;
        stopped = false;
        unsupported = false;
        controller = new AbortController();
        cache = BF.historyCache.create(config);
        var run = epoch;
        cache.catalog().then(function (chats) {
            if (run !== epoch) return;
            catalogSnapshot = chats;
            chats.forEach(register);
            if (config.onCatalog) config.onCatalog(chats, true);
        });
        requestCatalog();
        rotation = setInterval(function () {
            if (stopped || !catalog.size) return;
            var chats = Array.from(catalog.values());
            var selected = chats.slice(rotationIndex, rotationIndex + 100);
            rotationIndex = rotationIndex + 100 >= chats.length ? 0 : rotationIndex + 100;
            selected.forEach(function (chat) {
                dirty.add(keyOf(chat.id, Number(chat.chatType || 0)));
            });
            schedule(0);
        }, 15000);
    }
    function stop(purge) {
        if (purge && options && !options.temporary) {
            try {
                if (window.localStorage) window.localStorage.setItem(logoutKey(options), String(Date.now()));
            } catch {}
        }
        epoch++;
        stopped = true;
        clearTimeout(timer);
        clearTimeout(catalogTimer);
        clearInterval(rotation);
        timer = catalogTimer = rotation = null;
        if (controller) controller.abort();
        if (syncHandle) syncHandle.cancel();
        syncHandle = null;
        running = false;
        waiters.forEach(function (_, key) {
            settle(key, failure('session_ended'));
        });
        catalog.clear();
        dirty.clear();
        observed.clear();
        reads.clear();
        watermarks.clear();
        validations.clear();
        replyPreviews.clear();
        replyJobs.clear();
        replyQueue = [];
        catalogSnapshot = [];
        catalogRequest = null;
        catalogAgain = false;
        rotationIndex = 0;
        validationQueue = Promise.resolve();
        var old = cache;
        cache = null;
        return old ? old.stop(!!purge) : Promise.resolve();
    }
    BF.history = {
        start: start,
        stop: stop,
        enabled: enabled,
        register: register,
        remove: remove,
        invalidate: invalidate,
        refreshCatalog: requestCatalog,
        page: page,
        restoreReads: restoreReads,
        receipt: receipt,
        privateReceipt: privateReceipt,
        refresh: function () {
            catalog.forEach(function (chat, key) {
                dirty.add(key);
            });
            requestCatalog();
            schedule(0);
        },
        sync: ensure,
        validate: validate,
        refreshVisible: refreshVisible,
        _receiver: receiver
    };
    BF.history.cachedCatalog = function () {
        return catalogSnapshot.slice();
    };
})();
