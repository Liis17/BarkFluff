package com.barkfluff.client.calls

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import barkfluff.calls.CallsApiOuterClass
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.domain.gateway.CallGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface IncomingCallActionState {
    data object Idle : IncomingCallActionState
    data object Accepting : IncomingCallActionState
    data class Accepted(val response: CallsApiOuterClass.AcceptCallResponse) : IncomingCallActionState
    data object Rejecting : IncomingCallActionState
    data object Rejected : IncomingCallActionState
    data object Failed : IncomingCallActionState
    data object Uncertain : IncomingCallActionState
}

@HiltViewModel
class IncomingCallViewModel @Inject constructor(
    private val authGateway: AuthGateway,
    private val callGateway: CallGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<IncomingCallActionState> = _state.asStateFlow()
    private var acceptedResultClaimed = false
    private var rejectedResultClaimed = false
    private var noticeClaimed = false

    fun accept(callId: String) {
        if (_state.value != IncomingCallActionState.Idle && _state.value != IncomingCallActionState.Failed) return
        if (callId.isBlank()) return
        _state.value = IncomingCallActionState.Accepting
        viewModelScope.launch {
            val authorized = try {
                authGateway.ensureValid()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!authorized) {
                savedStateHandle.remove<String>(KEY_PENDING_ACTION)
                _state.value = IncomingCallActionState.Failed
                return@launch
            }
            savedStateHandle[KEY_PENDING_ACTION] = ACCEPT
            try {
                callGateway.accept(callId).fold(
                    onSuccess = { response ->
                        savedStateHandle[KEY_PENDING_ACTION] = ACCEPTED
                        _state.value = IncomingCallActionState.Accepted(response)
                    },
                    onFailure = {
                        _state.value = IncomingCallActionState.Uncertain
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.value = IncomingCallActionState.Uncertain
            }
        }
    }

    fun reject(callId: String) {
        if (_state.value != IncomingCallActionState.Idle && _state.value != IncomingCallActionState.Failed) return
        if (callId.isBlank()) return
        savedStateHandle[KEY_PENDING_ACTION] = REJECT
        _state.value = IncomingCallActionState.Rejecting
        viewModelScope.launch {
            try {
                callGateway.reject(callId).fold(
                    onSuccess = {
                        savedStateHandle[KEY_PENDING_ACTION] = REJECTED
                        _state.value = IncomingCallActionState.Rejected
                    },
                    onFailure = {
                        _state.value = IncomingCallActionState.Uncertain
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.value = IncomingCallActionState.Uncertain
            }
        }
    }

    fun claimAcceptedResult(): CallsApiOuterClass.AcceptCallResponse? {
        val response = (_state.value as? IncomingCallActionState.Accepted)?.response ?: return null
        if (acceptedResultClaimed) return null
        acceptedResultClaimed = true
        return response
    }

    fun claimRejectedResult(): Boolean {
        if (_state.value != IncomingCallActionState.Rejected || rejectedResultClaimed) return false
        rejectedResultClaimed = true
        return true
    }

    fun claimNotice(): IncomingCallActionState? {
        if ((_state.value != IncomingCallActionState.Failed && _state.value != IncomingCallActionState.Uncertain) || noticeClaimed) return null
        noticeClaimed = true
        return _state.value
    }

    private fun restoreState(): IncomingCallActionState = when (savedStateHandle.get<String>(KEY_PENDING_ACTION)) {
        null -> IncomingCallActionState.Idle
        REJECTED -> IncomingCallActionState.Rejected
        else -> IncomingCallActionState.Uncertain
    }

    private companion object {
        const val KEY_PENDING_ACTION = "incoming_call_pending_action"
        const val ACCEPT = "accept"
        const val ACCEPTED = "accepted"
        const val REJECT = "reject"
        const val REJECTED = "rejected"
    }
}
