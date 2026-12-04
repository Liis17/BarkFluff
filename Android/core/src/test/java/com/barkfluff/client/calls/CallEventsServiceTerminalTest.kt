package com.barkfluff.client.calls

import barkfluff.calls.CallsApiOuterClass
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class CallEventsServiceTerminalTest {
    @Test
    fun rejectedOutgoingCallDuringActivityGapIsAvailableAfterBinding() = runBlocking {
        val service = CallEventsService()
        val callId = "outgoing-rejected"
        service.trackCall(callId)

        service.dispatchEvent(rejected(callId))

        val terminal = service.terminalCallStates.value.singleOrNull { it.callId == callId }
        assertNotNull("REJECTED must be retained while no Activity is collecting", terminal)
        assertEquals(CallEventsService.Phase.ENDED, terminal?.phase)
        assertEquals(CallsApiOuterClass.CallEndReason.CALL_END_REJECTED, terminal?.endedReason)
    }

    @Test
    fun endedPreviousCallBeforeActivityBindsIsRetainedWithoutReplacingUnrelatedIncomingCall() = runBlocking {
        val service = CallEventsService()
        val incomingId = "active-incoming"
        service.dispatchEvent(incoming(incomingId))
        val incoming = service.currentCall.value

        service.dispatchEvent(ended("previous-outgoing"))
        service.trackCall("previous-outgoing")

        assertEquals(incoming, service.currentCall.value)
        val terminal = service.terminalCallStates.value.singleOrNull { it.callId == "previous-outgoing" }
        assertNotNull("ENDED must be available to the later Activity bind", terminal)
        assertEquals(CallEventsService.Phase.ENDED, terminal?.phase)
    }

    @Test
    fun terminalStateCacheRemainsBounded() = runBlocking {
        val service = CallEventsService()

        repeat(24) { index -> service.dispatchEvent(ended("call-$index")) }

        assertEquals(16, service.terminalCallStates.value.size)
        assertEquals("call-23", service.terminalCallStates.value.last().callId)
    }

    @Test
    fun trackedTerminalCallSurvivesUnrelatedEventsAndLogoutClearsIt() = runBlocking {
        val service = CallEventsService()
        service.trackCall("outgoing-call")
        service.dispatchEvent(ended("outgoing-call"))

        repeat(24) { index -> service.dispatchEvent(ended("unrelated-$index")) }

        assertNotNull(service.terminalCallStates.value.singleOrNull { it.callId == "outgoing-call" })
        service.shutdown()
        assertEquals(emptyList<CallEventsService.CallState>(), service.terminalCallStates.value)
        assertEquals(null, service.currentCall.value)
    }

    @Test
    fun shutdownRejectsTerminalHandlerAlreadyInFlight() {
        assertShutdownRejectsBlockedHandler(incomingCall = false, event = ::ended)
    }

    @Test
    fun shutdownDoesNotRestoreIncomingSnapshotFromBlockedTerminalHandler() {
        assertShutdownRejectsBlockedHandler(incomingCall = true, event = ::ended)
    }

    @Test
    fun shutdownRejectsIncomingHandlerAlreadyInFlight() {
        assertShutdownRejectsBlockedHandler(incomingCall = false, event = ::incoming)
    }

    private fun assertShutdownRejectsBlockedHandler(
        incomingCall: Boolean,
        event: (String) -> CallsApiOuterClass.CallEvent,
    ) {
        val service = CallEventsService()
        val callId = "old-account-call"
        if (incomingCall) runBlocking { service.dispatchEvent(incoming(callId)) }
        val lockField = CallEventsService::class.java.getDeclaredField("terminalCallStatesLock")
        lockField.isAccessible = true
        val stateLock = lockField.get(service)
        val failure = AtomicReference<Throwable?>()
        val worker: Thread
        synchronized(stateLock) {
            worker = thread(name = "blocked-call-terminal") {
                try {
                    runBlocking { service.dispatchEvent(event(callId)) }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (worker.state != Thread.State.BLOCKED && worker.isAlive && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals("handler must reach the publication lock", Thread.State.BLOCKED, worker.state)
            service.shutdown()
            assertTrue(service.terminalCallStates.value.isEmpty())
            assertEquals(null, service.currentCall.value)
        }
        worker.join(5_000L)
        assertTrue("handler must finish after the lock is released", !worker.isAlive)
        failure.get()?.let { throw AssertionError("terminal handler failed", it) }
        assertTrue("old handler must not republish terminal state after logout", service.terminalCallStates.value.isEmpty())
        assertEquals("old handler must not republish incoming state after logout", null, service.currentCall.value)
    }

    private fun incoming(callId: String) = CallsApiOuterClass.CallEvent.newBuilder()
        .setIncoming(
            CallsApiOuterClass.IncomingCallEvent.newBuilder()
                .setCallId(callId)
                .setMediaType(CallsApiOuterClass.CallMediaType.CALL_MEDIA_AUDIO)
        )
        .build()

    private fun rejected(callId: String) = CallsApiOuterClass.CallEvent.newBuilder()
        .setRejected(CallsApiOuterClass.CallRejectedEvent.newBuilder().setCallId(callId))
        .build()

    private fun ended(callId: String) = CallsApiOuterClass.CallEvent.newBuilder()
        .setEnded(CallsApiOuterClass.CallEndedEvent.newBuilder().setCallId(callId))
        .build()
}
