/** Account-scoped native IndexedDB history. Only complete snapshots reach disk.
 * Multipart staging lives in the request, so cancellation/reload leaves no orphan parts.
 * Private records are allowlisted ciphertext envelopes; decrypted UI messages never enter this store.
 */
(function () {
    'use strict';
    window.BF = window.BF || {};

    function chatKey(id, type) {
        return JSON.stringify([String(id), Number(type)]);
    }
    function clone(value) {
        return structuredClone(value);
    }
    function envelope(message) {
        var result = {};
        [
            'id',
            'chatId',
            'senderId',
            'senderDeviceId',
            'sentAt',
            'ciphertext',
            'nonce',
            'associatedData',
            'isEdited',
            'editedAt',
            'isDeleted',
            'serverSequence',
            'historyRevision'
        ].forEach(function (key) {
            if (message[key] !== undefined) result[key] = clone(message[key]);
        });
        return result;
    }
    function content(message, type) {
        if (type === 1) return envelope(message);
        var result = clone(message);
        delete result.replyTo;
        delete result.readBy;
        delete result.federatedReadBy;
        function strip(attachments) {
            (attachments || []).forEach(function (a) {
                delete a.previewUrl;
                if (a.forwardedMessage) strip(a.forwardedMessage.attachments);
            });
        }
        strip(result.content && result.content.attachments);
        return result;
    }

    function create(options) {
        var name = 'bf_history_v1:' + JSON.stringify([new URL(options.endpoint).origin, String(options.account)]);
        var memory = new Map();
        var generations = new Map();
        var active = new Map();
        var stopped = false;
        var queue = Promise.resolve();
        var durable = !options.temporary && !!window.indexedDB;
        if (!options.temporary && !durable && options.onDegraded)
            options.onDegraded(new Error('history_indexeddb_unavailable'));
        var db = null;
        var accountGeneration;
        function newGeneration() {
            return String(Date.now()) + ':' + String(Math.random());
        }
        function degraded(error) {
            if (!durable) return;
            durable = false;
            if (options.onDegraded) options.onDegraded(error);
        }
        var opened = durable
            ? new Promise(function (resolve) {
                  try {
                      var request = window.indexedDB.open(name, 1);
                      request.onupgradeneeded = function () {
                          request.result.createObjectStore('meta');
                          request.result.createObjectStore('chunks');
                          request.result.createObjectStore('positions');
                          request.result.createObjectStore('catalog');
                      };
                      request.onsuccess = function () {
                          if (!durable) {
                              request.result.close();
                              resolve(null);
                              return;
                          }
                          db = request.result;
                          db.onversionchange = function () {
                              db.close();
                              degraded(new Error('history_version_changed'));
                          };
                          var tx = db.transaction(['meta', 'chunks', 'positions', 'catalog'], 'readwrite');
                          var generationRequest = tx.objectStore('meta').get('$generation');
                          generationRequest.onsuccess = function () {
                              if (options.purgeOnOpen) {
                                  ['meta', 'chunks', 'positions', 'catalog'].forEach(function (store) {
                                      tx.objectStore(store).clear();
                                  });
                                  accountGeneration = newGeneration();
                                  tx.objectStore('meta').put(accountGeneration, '$generation');
                                  return;
                              }
                              accountGeneration = generationRequest.result || newGeneration();
                              if (!generationRequest.result)
                                  tx.objectStore('meta').put(accountGeneration, '$generation');
                          };
                          tx.oncomplete = function () {
                              if (options.purgeOnOpen && options.onPurgeComplete) options.onPurgeComplete();
                              resolve(db);
                          };
                          tx.onabort = function () {
                              degraded(tx.error);
                              resolve(null);
                          };
                      };
                      request.onerror = request.onblocked = function () {
                          degraded(request.error || new Error('history_blocked'));
                          resolve(null);
                      };
                  } catch (error) {
                      degraded(error);
                      resolve(null);
                  }
              })
            : Promise.resolve(null);

        function generation(key) {
            return generations.get(key) || 0;
        }
        function valid(key, gen) {
            return !stopped && generation(key) === gen;
        }
        function serialize(action) {
            var result = queue.then(action);
            queue = result.catch(function () {});
            return result;
        }
        // No await inside a transaction: dependent requests are enqueued from success callbacks.
        function transaction(stores, mode, key, guard, action, force) {
            return opened.then(function (database) {
                if (!database || (!durable && !force) || (guard && !guard())) return null;
                return new Promise(function (resolve) {
                    var tx;
                    var value;
                    try {
                        tx = database.transaction(Array.from(new Set(stores.concat('meta'))), mode);
                        if (key) active.set(key, tx);
                        tx.oncomplete = function () {
                            if (key && active.get(key) === tx) active.delete(key);
                            resolve({ value: value });
                        };
                        tx.onabort = function () {
                            if (key && active.get(key) === tx) active.delete(key);
                            if (!guard || guard()) degraded(tx.error || new Error('history_transaction_aborted'));
                            resolve(null);
                        };
                        tx.onerror = function () {}; // Default IDB error handling aborts and rolls back the transaction.
                        var session = tx.objectStore('meta').get('$generation');
                        session.onsuccess = function () {
                            if (session.result !== accountGeneration) {
                                stopped = true;
                                return;
                            }
                            if (guard && !guard()) return;
                            action(tx, function (result) {
                                value = result;
                            });
                        };
                    } catch (error) {
                        if (tx) {
                            try {
                                tx.abort();
                            } catch {}
                        }
                        degraded(error);
                        resolve(null);
                    }
                });
            });
        }
        function invalidate(key) {
            generations.set(key, generation(key) + 1);
            var tx = active.get(key);
            if (tx) {
                try {
                    tx.abort();
                } catch {}
            }
            return generation(key);
        }
        function blank() {
            return {
                scopeId: '',
                revision: 0,
                lastChunkId: 0,
                lastChunkHash: '',
                hasCache: false,
                highWater: 0,
                lastFormed: 0,
                ready: false,
                chunks: {}
            };
        }
        function load(id, type, chunkIds) {
            var key = chatKey(id, type);
            var gen = generation(key);
            chunkIds = chunkIds || [];
            return serialize(function () {
                if (!valid(key, gen)) return blank();
                var previous = memory.get(key);
                if (
                    previous &&
                    chunkIds.every(function (chunkId) {
                        return !!previous.chunks[chunkId];
                    })
                )
                    return clone(previous);
                return transaction(
                    ['meta', 'chunks'],
                    'readonly',
                    key,
                    function () {
                        return valid(key, gen);
                    },
                    function (tx, done) {
                        var req = tx.objectStore('meta').get(key);
                        req.onsuccess = function () {
                            var meta = req.result || blank();
                            var sameRevision =
                                previous &&
                                previous.cacheToken === meta.cacheToken &&
                                previous.revision === meta.revision;
                            // После коммита другой вкладки уже видимые чанки перечитываются вместе с запрошенными.
                            var wanted = sameRevision
                                ? chunkIds
                                : Array.from(
                                      new Set(chunkIds.concat(Object.keys(previous ? previous.chunks : {}).map(Number)))
                                  );
                            meta.chunks = sameRevision ? Object.assign({}, previous.chunks) : {};
                            var remaining = wanted.length;
                            if (!remaining) {
                                done(meta);
                                return;
                            }
                            wanted.forEach(function (chunkId) {
                                var chunk = tx.objectStore('chunks').get([key, meta.scopeId, chunkId]);
                                chunk.onsuccess = function () {
                                    if (chunk.result) meta.chunks[chunkId] = chunk.result;
                                    if (!--remaining) done(meta);
                                };
                            });
                        };
                    }
                ).then(function (result) {
                    var record = result ? result.value : previous || blank();
                    if (valid(key, gen)) memory.set(key, record);
                    return valid(key, gen) ? clone(record) : blank();
                });
            });
        }
        async function findPosition(id, type, messageId, snapshot) {
            var record = snapshot || (await load(id, type));
            var key = chatKey(id, type);
            var gen = generation(key);
            var result = await serialize(function () {
                return transaction(
                    ['positions'],
                    'readonly',
                    key,
                    function () {
                        return valid(key, gen);
                    },
                    function (tx, done) {
                        var request = tx.objectStore('positions').get([key, record.scopeId, messageId]);
                        request.onsuccess = function () {
                            done(request.result || null);
                        };
                    }
                );
            });
            if (!valid(key, gen)) return null;
            if (result) return result.value;
            for (var chunkId of Object.keys(record.chunks)) {
                var message = record.chunks[chunkId].messages.find(function (m) {
                    return m.id === messageId;
                });
                if (message) return { serverSequence: message.serverSequence };
            }
            return null;
        }
        function save(id, type, snapshot, guard) {
            var key = chatKey(id, type);
            var gen = generation(key);
            function current() {
                return valid(key, gen) && (!guard || guard());
            }
            return serialize(function () {
                if (!current()) return false;
                var previous = memory.get(key) || blank();
                if (
                    snapshot.revision < previous.revision ||
                    (previous.scopeId && previous.scopeId !== snapshot.scopeId)
                )
                    return false;
                var next = Object.assign({}, previous, snapshot.meta, {
                    scopeId: snapshot.scopeId,
                    revision: snapshot.revision,
                    cacheToken: previous.cacheToken || newGeneration()
                });
                next.chunks = Object.assign({}, previous.chunks);
                var changed = [];
                snapshot.chunks.forEach(function (chunk) {
                    if (next.chunks[chunk.id] && next.chunks[chunk.id].hash === chunk.hash) return;
                    var stored = Object.assign({}, chunk, {
                        messages: chunk.messages.map(function (m) {
                            return content(m, Number(type));
                        })
                    });
                    next.chunks[chunk.id] = stored;
                    changed.push(stored);
                });
                var meta = Object.assign({}, next);
                delete meta.chunks;
                return transaction(['meta', 'chunks', 'positions'], 'readwrite', key, current, function (tx, done) {
                    var latest = tx.objectStore('meta').get(key);
                    latest.onsuccess = function () {
                        var persisted = latest.result || blank();
                        if (
                            (persisted.cacheToken || '') !== (previous.cacheToken || '') ||
                            persisted.revision !== previous.revision
                        ) {
                            done(false);
                            return;
                        }
                        changed.forEach(function (chunk) {
                            tx.objectStore('chunks').put(chunk, [key, next.scopeId, chunk.id]);
                            chunk.messages.forEach(function (message) {
                                tx.objectStore('positions').put({ serverSequence: message.serverSequence }, [
                                    key,
                                    next.scopeId,
                                    message.id
                                ]);
                            });
                        });
                        tx.objectStore('meta').put(meta, key);
                        done(true);
                    };
                }).then(function (result) {
                    if (!current()) return false;
                    if (result && result.value === false) {
                        memory.delete(key);
                        invalidate(key);
                        return false;
                    }
                    memory.set(key, next);
                    return true;
                });
            });
        }
        function purge(id, type) {
            var key = chatKey(id, type);
            invalidate(key);
            memory.delete(key);
            return serialize(function () {
                return transaction(
                    ['meta', 'chunks', 'positions'],
                    'readwrite',
                    null,
                    null,
                    function (tx) {
                        tx.objectStore('meta').put(Object.assign(blank(), { cacheToken: newGeneration() }), key);
                        ['chunks', 'positions'].forEach(function (store) {
                            var req = tx.objectStore(store).openCursor(IDBKeyRange.bound([key], [key, []]));
                            req.onsuccess = function () {
                                var cursor = req.result;
                                if (cursor) {
                                    cursor.delete();
                                    cursor.continue();
                                }
                            };
                        });
                    },
                    true
                );
            });
        }
        function catalog(value) {
            return serialize(function () {
                if (stopped) return [];
                if (value) {
                    return transaction(
                        ['catalog'],
                        'readwrite',
                        null,
                        function () {
                            return !stopped;
                        },
                        function (tx) {
                            tx.objectStore('catalog').put(
                                value.map(function (chat) {
                                    var item = clone(chat);
                                    if (item.lastMessage) {
                                        var last = item.lastMessage;
                                        item.lastMessage = {
                                            id: last.id,
                                            senderId: last.senderId,
                                            sentAt: last.sentAt,
                                            serverSequence: last.serverSequence,
                                            historyRevision: last.historyRevision,
                                            type: last.type,
                                            isDeleted: last.isDeleted,
                                            content: {
                                                text: last.content ? (last.content.text || '').slice(0, 200) : '',
                                                attachments: last.content
                                                    ? (last.content.attachments || [])
                                                          .slice(0, 1)
                                                          .map(function (attachment) {
                                                              return {
                                                                  type: attachment.type,
                                                                  fileId: attachment.fileId,
                                                                  fileName: attachment.fileName
                                                              };
                                                          })
                                                    : []
                                            }
                                        };
                                        if (Number(item.chatType) === 1) item.lastMessage = null;
                                    }
                                    return item;
                                }),
                                'all'
                            );
                        }
                    );
                }
                return transaction(
                    ['catalog'],
                    'readonly',
                    null,
                    function () {
                        return !stopped;
                    },
                    function (tx, done) {
                        var req = tx.objectStore('catalog').get('all');
                        req.onsuccess = function () {
                            done(req.result || []);
                        };
                    }
                ).then(function (result) {
                    return result ? result.value : [];
                });
            });
        }
        function stop(purgeAll) {
            stopped = true;
            active.forEach(function (tx) {
                try {
                    tx.abort();
                } catch {}
            });
            memory.clear();
            return serialize(function () {
                return opened.then(function (database) {
                    if (!database) return;
                    if (!purgeAll) {
                        database.close();
                        return;
                    }
                    // Purge this account's database only, including after a quota failure.
                    return new Promise(function (resolve) {
                        var tx = database.transaction(['meta', 'chunks', 'positions', 'catalog'], 'readwrite');
                        var session = tx.objectStore('meta').get('$generation');
                        session.onsuccess = function () {
                            if (session.result !== accountGeneration) return;
                            ['meta', 'chunks', 'positions', 'catalog'].forEach(function (store) {
                                tx.objectStore(store).clear();
                            });
                            tx.objectStore('meta').put(newGeneration(), '$generation');
                        };
                        tx.oncomplete = tx.onabort = function () {
                            database.close();
                            resolve();
                        };
                    });
                });
            });
        }
        return {
            load: load,
            findPosition: findPosition,
            save: save,
            purge: purge,
            catalog: catalog,
            stop: stop,
            generation: function (id, type) {
                return generation(chatKey(id, type));
            },
            invalidate: function (id, type) {
                return invalidate(chatKey(id, type));
            },
            isDurable: function () {
                return durable;
            }
        };
    }
    BF.historyCache = { create: create, chatKey: chatKey };
})();
