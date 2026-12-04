package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MessageHistorySyncEngineTest {

    private fun engine(store: InMemoryHistoryStore, remote: ScriptedRemote) = MessageHistorySyncEngine(store, remote)

    private fun seedCache(store: InMemoryHistoryStore, scope: String, revision: Long) {
        store.anchors[regular] = HistoryAnchor(scope, lastChunkId = 1, lastChunkHash = "h1", observedRevision = revision, highWater = 70, ready = true)
        store.chunks[regular] = mutableMapOf(1L to HistoryChunk(1, 1, 50, "h1", messages = msgRange(1, 50)))
    }

    @Test
    fun firstSyncWritesFormedChunkAndAuthoritativeTailTogether() = runBlocking {
        val store = InMemoryHistoryStore()
        val remote = ScriptedRemote { _, _, _ ->
            listOf(
                snapshot("S", 5, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(1, 50))),
                snapshot("S", 5, 70, 1, chunk = part(0, 51, 70, "t0", msgRange(51, 70)), complete = true),
                allCompleteFrame(),
            )
        }

        val outcomes = engine(store, remote).sync(listOf(regular))

        assertEquals(mapOf(regular to HistoryChatOutcome.COMMITTED), outcomes)
        assertEquals(HistoryAnchor("S", 1, "h1", observedRevision = 5, highWater = 70, ready = true), store.anchors[regular])
        assertEquals(20, store.chunks[regular]!![0L]!!.messages.size)
        // Первый запрос без кеша: курсора нет, scope пустой.
        val cursor = remote.syncCalls.single().single()
        assertFalse(cursor.hasCache)
        assertEquals("", cursor.serverScopeId)
    }

    @Test
    fun partialStreamWithoutCompletionWritesNothing() = runBlocking {
        val store = InMemoryHistoryStore()
        val remote = ScriptedRemote { _, _, _ ->
            // Первая часть чанка, затем обрыв: staging существует только в памяти.
            listOf(snapshot("S", 5, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(1, 25), partIndex = 0, lastPart = false)))
        }

        try {
            engine(store, remote).sync(listOf(regular))
            fail("partial stream must not complete")
        } catch (expected: MessageHistoryProtocolException) {
            // ожидаемо
        }
        assertEquals(0, store.commitCount)
        assertNull(store.anchors[regular])
    }

    @Test
    fun multipartChunkIsAssembledAcrossPartsBeforeCommit() = runBlocking {
        val store = InMemoryHistoryStore()
        val remote = ScriptedRemote { _, _, _ ->
            listOf(
                snapshot("S", 5, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(1, 25), partIndex = 0, lastPart = false)),
                snapshot("S", 5, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(26, 50), partIndex = 1, lastPart = true)),
                snapshot("S", 5, 70, 1, chunk = part(0, 51, 70, "t0", msgRange(51, 70)), complete = true),
                allCompleteFrame(),
            )
        }

        engine(store, remote).sync(listOf(regular))

        assertEquals(50, store.chunks[regular]!![1L]!!.messages.size)
        assertEquals(1, store.commitCount)
    }

    @Test
    fun continuationResumesFromSavedAnchorWithPageRevision() = runBlocking {
        val store = InMemoryHistoryStore()
        // Кеш есть, но сформированных чанков ещё нет: сервер начинает с чанка 1 (has_cache=true, id=0).
        store.anchors[regular] = HistoryAnchor("S", lastChunkId = 0, lastChunkHash = "", observedRevision = 0, highWater = 0, ready = false)
        val remote = ScriptedRemote { call, _, _ ->
            if (call == 0) {
                listOf(
                    snapshot("S", 7, 120, 2, chunk = part(1, 1, 50, "h1", msgRange(1, 50)), next = 2, complete = true),
                    allCompleteFrame(),
                )
            } else {
                listOf(
                    // Anchor пересылается первым, затем новые чанки и хвост.
                    snapshot("S", 7, 120, 2, chunk = part(1, 1, 50, "h1", msgRange(1, 50))),
                    snapshot("S", 7, 120, 2, chunk = part(2, 51, 100, "h2", msgRange(51, 100))),
                    snapshot("S", 7, 120, 2, chunk = part(0, 101, 120, "t", msgRange(101, 120)), complete = true),
                    allCompleteFrame(),
                )
            }
        }

        val outcomes = engine(store, remote).sync(listOf(regular))

        assertEquals(HistoryChatOutcome.COMMITTED, outcomes[regular])
        assertEquals(2, remote.syncCalls.size)
        val second = remote.syncCalls[1].single()
        assertTrue(second.hasCache)
        assertEquals("S", second.serverScopeId)
        assertEquals(1L, second.lastChunkId)
        assertEquals("h1", second.lastChunkHash)
        assertEquals(7L, second.expectedRevision)
        assertEquals(HistoryAnchor("S", 2, "h2", observedRevision = 7, highWater = 120, ready = true), store.anchors[regular])
    }

    @Test
    fun resetRequiredPurgesOldScopeAndAcceptsNewScopeWithLowerRevision() = runBlocking {
        // Граница (1): после ResetRequired наблюдаемая ревизия сброшена, новый scope с меньшей ревизией принимается.
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S-old", revision = 10)
        val remote = ScriptedRemote { call, _, _ ->
            if (call == 0) {
                listOf(resultFrame(MessageHistoryResult.MESSAGE_HISTORY_RESULT_RESET_REQUIRED), allCompleteFrame())
            } else {
                listOf(
                    snapshot("S-new", 2, 10, 0, chunk = part(0, 1, 10, "tn", msgRange(1, 10)), complete = true),
                    allCompleteFrame(),
                )
            }
        }

        val outcomes = engine(store, remote).sync(listOf(regular))

        assertEquals(HistoryChatOutcome.COMMITTED, outcomes[regular])
        val retry = remote.syncCalls[1].single()
        assertFalse(retry.hasCache)
        assertEquals(HistoryAnchor("S-new", 0, "", observedRevision = 2, highWater = 10, ready = true), store.anchors[regular])
        assertNull(store.chunks[regular]!![1L])
    }

    @Test
    fun revisionChangedDiscardsStagedPartAndRetriesFromLastCompleteAnchor() = runBlocking {
        // Граница (5): незавершённый снимок не записывается, повтор идёт от последнего завершённого anchor.
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val remote = ScriptedRemote { call, _, _ ->
            if (call == 0) {
                listOf(
                    snapshot("S", 6, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(1, 25), lastPart = false)),
                    resultFrame(MessageHistoryResult.MESSAGE_HISTORY_RESULT_REVISION_CHANGED),
                    allCompleteFrame(),
                )
            } else {
                listOf(
                    snapshot("S", 6, 70, 1, chunk = part(1, 1, 50, "h1b", msgRange(1, 50))),
                    snapshot("S", 6, 70, 1, chunk = part(0, 51, 70, "t", msgRange(51, 70)), complete = true),
                    allCompleteFrame(),
                )
            }
        }

        engine(store, remote).sync(listOf(regular))

        assertEquals(1, store.commitCount)
        val retry = remote.syncCalls[1].single()
        assertEquals(0L, retry.expectedRevision)
        assertEquals("h1", retry.lastChunkHash)
        assertEquals("h1b", store.chunks[regular]!![1L]!!.hash)
    }

    @Test
    fun unavailableChatIsPurgedAndReported() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val remote = ScriptedRemote { _, _, _ ->
            listOf(resultFrame(MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNAVAILABLE), allCompleteFrame())
        }

        val outcomes = engine(store, remote).sync(listOf(regular))

        assertEquals(HistoryChatOutcome.UNAVAILABLE, outcomes[regular])
        assertNull(store.anchors[regular])
        assertTrue(store.chunks[regular].isNullOrEmpty())
    }

    @Test
    fun staleRevisionBelowObservedFloorIsRetriedNotCommitted() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val remote = ScriptedRemote { call, _, _ ->
            if (call == 0) {
                listOf(snapshot("S", 4, 70, 1, chunk = part(0, 51, 70, "stale", msgRange(51, 70)), complete = true), allCompleteFrame())
            } else {
                listOf(
                    snapshot("S", 5, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(1, 50))),
                    snapshot("S", 5, 70, 1, chunk = part(0, 51, 70, "t", msgRange(51, 70)), complete = true),
                    allCompleteFrame(),
                )
            }
        }

        engine(store, remote).sync(listOf(regular))

        assertEquals(1, store.commitCount)
        assertEquals("t", store.chunks[regular]!![0L]!!.hash)
    }

    @Test
    fun invalidationDuringStagingDropsPartialSnapshot() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val remote = ScriptedRemote { call, _, _ ->
            if (call == 0) {
                listOf(
                    snapshot("S", 6, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(1, 25), lastPart = false)),
                    invalidatedFrame(regular, revision = 6),
                    // Остаток старой страницы игнорируется.
                    snapshot("S", 6, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(26, 50), partIndex = 1)),
                    allCompleteFrame(),
                )
            } else {
                listOf(
                    snapshot("S", 6, 70, 1, chunk = part(1, 1, 50, "fresh", msgRange(1, 50))),
                    snapshot("S", 6, 70, 1, chunk = part(0, 51, 70, "t", msgRange(51, 70)), complete = true),
                    allCompleteFrame(),
                )
            }
        }

        engine(store, remote).sync(listOf(regular))

        assertEquals(1, store.commitCount)
        assertEquals("fresh", store.chunks[regular]!![1L]!!.hash)
    }

    @Test
    fun tombstonesKeepSlotsWithoutContent() = runBlocking {
        val store = InMemoryHistoryStore()
        val remote = ScriptedRemote { _, _, _ ->
            val tombstone = msg(sequence = 1, deleted = true)
            listOf(
                snapshot(
                    "S", 3, 2, 0,
                    chunk = part(0, 1, 2, "t", listOf(tombstone, msg(2))),
                    complete = true,
                ),
                allCompleteFrame(),
            )
        }

        engine(store, remote).sync(listOf(regular))

        val tail = store.chunks[regular]!![0L]!!
        assertEquals(2, tail.messages.size)
        assertTrue(tail.messages[0].isDeleted)
        assertEquals(1L, tail.messages[0].serverSequence)
    }

    @Test
    fun wrongChunkSizeIsProtocolErrorAndWritesNothing() = runBlocking {
        val store = InMemoryHistoryStore()
        val remote = ScriptedRemote { _, _, _ ->
            listOf(
                snapshot("S", 5, 70, 1, chunk = part(1, 1, 50, "h1", msgRange(1, 49)), complete = false),
                snapshot("S", 5, 70, 1, chunk = part(0, 51, 70, "t", msgRange(51, 70)), complete = true),
                allCompleteFrame(),
            )
        }

        try {
            engine(store, remote).sync(listOf(regular))
            fail("bounds mismatch must fail")
        } catch (expected: MessageHistoryProtocolException) {
            assertEquals(0, store.commitCount)
        }
    }

    @Test
    fun messageSequenceMismatchIsProtocolError() = runBlocking {
        val store = InMemoryHistoryStore()
        val remote = ScriptedRemote { _, _, _ ->
            val shifted = (2L..51L).map { msg(it) }
            listOf(
                snapshot("S", 5, 70, 1, chunk = part(1, 1, 50, "h1", shifted)),
                snapshot("S", 5, 70, 1, chunk = part(0, 51, 70, "t", msgRange(51, 70)), complete = true),
                allCompleteFrame(),
            )
        }

        try {
            engine(store, remote).sync(listOf(regular))
            fail("sequence mismatch must fail")
        } catch (expected: MessageHistoryProtocolException) {
            assertEquals(0, store.commitCount)
        }
    }

    @Test
    fun unchangedValidationDoesNotRewriteChunk() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val before = store.chunks[regular]!![1L]
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        remote.validateHandler = { _, _, _ ->
            listOf(
                unchangedFrame(regular, chunkId = 1, first = 1, last = 50, hash = "h1"),
            )
        }

        val outcome = engine(store, remote).validate(regular, 1)

        assertEquals(HistoryValidationOutcome.UNCHANGED, outcome)
        assertEquals(before, store.chunks[regular]!![1L])
        assertEquals(0, store.commitCount)
    }

    @Test
    fun changedValidationReplacesOnlyRequestedChunkAndKeepsAnchor() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val anchor = store.anchors[regular]
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        remote.validateHandler = { _, _, _ ->
            listOf(
                snapshot("S", 5, 70, 1, chunk = part(1, 1, 50, "h1-new", msgRange(1, 50)), complete = true),
            )
        }

        val outcome = engine(store, remote).validate(regular, 1)

        assertEquals(HistoryValidationOutcome.REPLACED, outcome)
        assertEquals("h1-new", store.chunks[regular]!![1L]!!.hash)
        assertEquals(anchor, store.anchors[regular])
    }

    @Test
    fun validationWithoutCachedAnchorIsRejected() = runBlocking {
        val store = InMemoryHistoryStore()
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        try {
            engine(store, remote).validate(regular, 1)
            fail("validation needs a cached anchor")
        } catch (expected: IllegalStateException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun followReturnsFirstInvalidatedChatAndNeverWritesContent() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val other = HistoryChatKey("chat-2", barkfluff.shared.Shared.ChatType.CHAT_TYPE_REGULAR)
        val remote = ScriptedRemote { _, _, _ ->
            listOf(heartbeatFrame(), invalidatedFrame(other, revision = 9), invalidatedFrame(regular, revision = 6))
        }

        val invalidated = engine(store, remote).follow(listOf(regular, other), timeoutMs = 5_000)

        assertEquals(setOf(other), invalidated)
        assertEquals(0, store.commitCount)
        assertEquals(5L, store.anchors[regular]!!.observedRevision)
    }

    @Test
    fun unchangedAnchorInSyncKeepsCachedChunkAndCommitsTail() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val cached = store.chunks[regular]!![1L]
        val remote = ScriptedRemote { _, _, _ ->
            listOf(
                unchangedFrame(regular, chunkId = 1, first = 1, last = 50, hash = "h1", complete = false),
                snapshot(scope = "S", revision = 5, highWater = 70, lastFormed = 1, chunk = part(0, 51, 70, "t0", msgRange(51, 70)), complete = true),
                allCompleteFrame(),
            )
        }

        val outcomes = engine(store, remote).sync(listOf(regular))

        assertEquals(HistoryChatOutcome.COMMITTED, outcomes[regular])
        assertEquals(cached, store.chunks[regular]!![1L])
        assertEquals(20, store.chunks[regular]!![0L]!!.messages.size)
        assertEquals(1L, store.anchors[regular]!!.lastChunkId)
        assertEquals(70L, store.anchors[regular]!!.highWater)
    }

    @Test
    fun unchangedAnchorWithForeignHashIsProtocolErrorAndWritesNothing() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val remote = ScriptedRemote { _, _, _ ->
            listOf(
                unchangedFrame(regular, chunkId = 1, first = 1, last = 50, hash = "foreign", complete = false),
                snapshot(scope = "S", revision = 5, highWater = 70, lastFormed = 1, chunk = part(0, 51, 70, "t0", msgRange(51, 70)), complete = true),
                allCompleteFrame(),
            )
        }

        val error = runCatching { engine(store, remote).sync(listOf(regular)) }.exceptionOrNull()

        assertTrue(error is MessageHistoryProtocolException)
        assertEquals(0, store.commitCount)
    }

    @Test
    fun followInitialPageOnObservedRevisionDoesNotMarkChat() = runBlocking {
        val store = InMemoryHistoryStore()
        seedCache(store, scope = "S", revision = 5)
        val remote = ScriptedRemote { _, _, _ ->
            listOf(snapshot(scope = "S", revision = 5, highWater = 70, lastFormed = 1, complete = false), heartbeatFrame())
        }

        val moved = engine(store, remote).follow(listOf(regular), timeoutMs = 50)

        assertTrue(moved.isEmpty())
        assertEquals(0, store.commitCount)
    }
}
