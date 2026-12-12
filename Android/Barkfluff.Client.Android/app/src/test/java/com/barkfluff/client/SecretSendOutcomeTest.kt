package com.barkfluff.client

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretSendOutcomeTest {

    @Test
    fun historyFailureAfterServerAcceptedSendIsNotASendFailure() = runTest {
        var sends = 0
        val outcome = sendThenRefresh(send = { sends++; Result.success(Unit) }, refresh = { error("Room write failed") })
        assertTrue(outcome is SecretSendOutcome.HistoryFailed)
        assertEquals(1, sends)
    }

    @Test
    fun networkFailureSkipsHistoryRefresh() = runTest {
        var refreshed = false
        val outcome = sendThenRefresh(send = { Result.failure<Unit>(IllegalStateException("offline")) }, refresh = { refreshed = true })
        assertTrue(outcome is SecretSendOutcome.SendFailed)
        assertEquals(false, refreshed)
    }

    @Test
    fun successfulSendAndRefreshIsSent() = runTest {
        assertEquals(SecretSendOutcome.Sent, sendThenRefresh(send = { Result.success(Unit) }, refresh = {}))
    }

    @Test
    fun acceptedSendCallbackRunsBeforeBlockedHistoryRefreshAndSurvivesCallerCancellation() = runTest {
        val events = mutableListOf<String>()
        val refreshStarted = CompletableDeferred<Unit>()
        val refreshGate = CompletableDeferred<Unit>()
        val operation = async {
            sendThenRefresh(
                send = { events += "ack"; Result.success(Unit) },
                onServerAccepted = { events += "clear-draft" },
                refresh = { events += "refresh"; refreshStarted.complete(Unit); refreshGate.await() },
            )
        }

        refreshStarted.await()
        assertEquals(listOf("ack", "clear-draft", "refresh"), events)
        assertFalse(operation.isCompleted)
        operation.cancelAndJoin()
        assertEquals(listOf("ack", "clear-draft", "refresh"), events)
    }
}
