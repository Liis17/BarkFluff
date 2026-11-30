package com.barkfluff.client.send

import com.barkfluff.client.cache.OutgoingMessageState

internal enum class OutgoingMessageAction {
    RETRY,
    REMOVE,
}

internal val outgoingListStates = setOf(
    OutgoingMessageState.QUEUED,
    OutgoingMessageState.PREPARING,
    OutgoingMessageState.UPLOADING,
    OutgoingMessageState.SENDING,
    OutgoingMessageState.FAILED,
)

internal val outgoingCancelableStates = setOf(
    OutgoingMessageState.QUEUED,
    OutgoingMessageState.PREPARING,
    OutgoingMessageState.UPLOADING,
    OutgoingMessageState.SENDING,
    OutgoingMessageState.FAILED,
)

internal fun canApplyOutgoingMessageAction(
    action: OutgoingMessageAction,
    state: OutgoingMessageState,
    expectedScopeId: String?,
    currentScopeId: String?,
): Boolean {
    if (currentScopeId.isNullOrBlank() || (expectedScopeId != null && expectedScopeId != currentScopeId)) {
        return false
    }
    if (state !in outgoingListStates) return false
    return when (action) {
        OutgoingMessageAction.RETRY -> state == OutgoingMessageState.FAILED
        OutgoingMessageAction.REMOVE -> state in outgoingCancelableStates
    }
}
