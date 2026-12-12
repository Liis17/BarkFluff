package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass.GetMessageReadStatesResponse
import barkfluff.messages.MessagesApiOuterClass.MessageHistoryResult
import barkfluff.messages.MessagesApiOuterClass.MessageReadState
import barkfluff.shared.Shared
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HistoryReadStatesTest {

    private fun message(id: Long, readBy: List<Long> = emptyList()): Shared.Message =
        Shared.Message.newBuilder().setId(id).addAllReadBy(readBy).build()

    private fun snapshotOf(vararg states: Pair<Long, List<Long>>): GetMessageReadStatesResponse =
        GetMessageReadStatesResponse.newBuilder()
            .setResult(MessageHistoryResult.MESSAGE_HISTORY_RESULT_SNAPSHOT)
            .addAllReadStates(states.map { (id, readers) ->
                MessageReadState.newBuilder().setMessageId(id).addAllReadBy(readers).build()
            })
            .build()

    private fun readBy(states: HistoryReadStates, id: Long): List<Long> =
        states.apply(listOf(message(id))).single().readByList

    @Test
    fun largeWindowIsRequestedInBatchesOfAtMostOneHundredIds() = runBlocking {
        val requested = mutableListOf<List<Long>>()
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        remote.readStatesHandler = { _, ids ->
            requested += ids
            snapshotOf()
        }
        val states = HistoryReadStates(regular, remote)

        states.refresh((1L..250L).toList())

        assertEquals(listOf(100, 100, 50), requested.map { it.size })
        assertEquals((1L..250L).toList(), requested.flatten())
    }

    @Test
    fun resourceExhaustedSplitsBatchUntilEveryIdIsRead() = runBlocking {
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        remote.readStatesHandler = { _, ids ->
            if (ids.size > 30) throw StatusRuntimeException(Status.RESOURCE_EXHAUSTED)
            snapshotOf(*ids.map { it to listOf(7L) }.toTypedArray())
        }
        val states = HistoryReadStates(regular, remote)

        val changed = states.refresh((1L..100L).toList())

        assertTrue(changed)
        (1L..100L).forEach { id -> assertEquals(listOf(7L), readBy(states, id)) }
    }

    @Test
    fun resourceExhaustedAsCheckedStatusExceptionSplitsBatch() = runBlocking {
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        val requested = mutableListOf<List<Long>>()
        remote.readStatesHandler = { _, ids ->
            requested += ids
            // grpc-kotlin 1.4.1 отдаёт статус как StatusException, а не StatusRuntimeException.
            if (ids.size > 30) throw StatusException(Status.RESOURCE_EXHAUSTED)
            snapshotOf(*ids.map { it to listOf(5L) }.toTypedArray())
        }

        val changed = HistoryReadStates(regular, remote).refresh((1L..100L).toList())

        assertTrue(changed)
        assertTrue(requested.any { it.size <= 30 })
        assertEquals((1L..100L).toSet(), requested.filter { it.size <= 30 }.flatten().toSet())
    }

    @Test
    fun liveReadersAreNotOverwrittenByOlderSnapshot() = runBlocking {
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        remote.readStatesHandler = { _, _ -> snapshotOf(5L to listOf(2L)) }
        val states = HistoryReadStates(regular, remote)

        states.applyLive(5L, listOf(2L, 3L))
        states.refresh(listOf(5L))

        assertEquals(listOf(2L, 3L), readBy(states, 5L))
    }

    @Test
    fun responseFromPreviousGenerationIsDiscardedAfterReset() = runBlocking {
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        lateinit var states: HistoryReadStates
        remote.readStatesHandler = { _, _ ->
            // Сброс (выход или смена аккаунта) приходит, пока ответ в пути.
            states.reset()
            snapshotOf(9L to listOf(4L))
        }
        states = HistoryReadStates(regular, remote)

        val changed = states.refresh(listOf(9L))

        assertFalse(changed)
        assertEquals(emptyList<Long>(), readBy(states, 9L))
    }

    @Test
    fun unavailableChatSurfacesAsChatUnavailable() = runBlocking {
        val remote = ScriptedRemote { _, _, _ -> emptyList() }
        remote.readStatesHandler = { _, _ ->
            GetMessageReadStatesResponse.newBuilder()
                .setResult(MessageHistoryResult.MESSAGE_HISTORY_RESULT_UNAVAILABLE)
                .build()
        }

        try {
            HistoryReadStates(regular, remote).refresh(listOf(1L))
            fail("недоступный чат должен очищаться, а не давать пустые прочтения")
        } catch (expected: HistoryChatUnavailableException) {
            assertEquals(regular, expected.chat)
        }
    }

    @Test
    fun applyLeavesMessagesWithoutKnownReadersUntouched() {
        val states = HistoryReadStates(regular, ScriptedRemote { _, _, _ -> emptyList() })
        val original = message(3L, readBy = listOf(8L))

        assertEquals(original, states.apply(listOf(original)).single())
    }
}
