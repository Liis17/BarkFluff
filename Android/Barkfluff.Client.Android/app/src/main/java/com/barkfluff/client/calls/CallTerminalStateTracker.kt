package com.barkfluff.client.calls

/** Turns the current-call snapshot into one terminal transition for the retained call session. */
internal class CallTerminalStateTracker {
    private var boundCallId: String? = null
    private var terminalCallId: String? = null

    fun bind(callId: String) {
        if (boundCallId == callId) return
        boundCallId = callId
        terminalCallId = null
    }

    fun observe(state: CallEventsService.CallState?): Boolean {
        val callId = boundCallId ?: return false
        if (state?.callId != callId || !state.isTerminal || terminalCallId == callId) return false
        terminalCallId = callId
        return true
    }
}
