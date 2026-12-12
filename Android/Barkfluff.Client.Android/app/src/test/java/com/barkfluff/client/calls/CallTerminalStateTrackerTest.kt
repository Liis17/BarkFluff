package com.barkfluff.client.calls

import barkfluff.calls.CallsApiOuterClass
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallTerminalStateTrackerTest {
    @Test
    fun terminalStatePublishedBetweenActivityCollectorsIsConsumedOnceAfterReattach() = runTest {
        val callId = "call-42"
        val current = MutableStateFlow(callState(callId, terminal = false))
        val tracker = CallTerminalStateTracker().apply { bind(callId) }
        val terminalTransitions = mutableListOf<String>()
        val collectorDispatcher = UnconfinedTestDispatcher(testScheduler)

        val firstActivityCollector = launch(collectorDispatcher) {
            current.collect { if (tracker.observe(it)) terminalTransitions += it.callId }
        }
        firstActivityCollector.cancelAndJoin()

        current.value = callState(callId, terminal = true)
        val reattachedActivityCollector = launch(collectorDispatcher) {
            current.collect { if (tracker.observe(it)) terminalTransitions += it.callId }
        }

        assertEquals(listOf(callId), terminalTransitions)
        assertFalse(tracker.observe(current.value))
        reattachedActivityCollector.cancelAndJoin()
    }

    @Test
    fun terminalStateAlreadyPresentAtInitialCollectionIsObservedOnce() = runTest {
        val callId = "call-43"
        val current = MutableStateFlow(callState(callId, terminal = true))
        val tracker = CallTerminalStateTracker().apply { bind(callId) }
        val transitions = mutableListOf<String>()

        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            current.collect { if (tracker.observe(it)) transitions += it.callId }
        }

        assertEquals(listOf(callId), transitions)
        collector.cancelAndJoin()
    }

    private fun callState(callId: String, terminal: Boolean) = CallEventsService.CallState(
        callId = callId,
        phase = if (terminal) CallEventsService.Phase.ENDED else CallEventsService.Phase.ACTIVE,
        mediaType = CallsApiOuterClass.CallMediaType.CALL_MEDIA_TYPE_UNKNOWN,
    )
}
