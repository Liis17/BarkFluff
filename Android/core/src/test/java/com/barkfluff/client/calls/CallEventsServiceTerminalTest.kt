package com.barkfluff.client.calls

import barkfluff.calls.CallsApiOuterClass
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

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
