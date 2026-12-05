package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.domain.gateway.FastAuthGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface FastAuthActionState {
    data object Idle : FastAuthActionState
    data object Accepting : FastAuthActionState
    data object Rejecting : FastAuthActionState
    data object Accepted : FastAuthActionState
    data object Rejected : FastAuthActionState
    data class Uncertain(val message: String = "", val error: Throwable? = null) : FastAuthActionState
}

@HiltViewModel
class FastAuthConfirmViewModel @Inject constructor(
    private val fastAuthGateway: FastAuthGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val wasRestoredAfterProcessDeath: Boolean = savedStateHandle.get<Boolean>(KEY_ACTIVITY_CREATED) == true

    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<FastAuthActionState> = _state.asStateFlow()
    private var resultClaimed = false
    private var noticeClaimed = false
    private var confirmationCode: String = ""

    init {
        savedStateHandle[KEY_ACTIVITY_CREATED] = true
    }

    fun setConfirmationCode(code: String) {
        if (confirmationCode.isBlank()) confirmationCode = code
    }

    fun hasConfirmationCode(): Boolean = confirmationCode.isNotBlank()

    fun accept(fastAuthId: String) {
        runAction(ACCEPT, fastAuthId)
    }

    fun reject(fastAuthId: String) {
        runAction(REJECT, fastAuthId)
    }

    fun claimResult(): Boolean {
        if (_state.value != FastAuthActionState.Accepted && _state.value != FastAuthActionState.Rejected) return false
        if (resultClaimed) return false
        resultClaimed = true
        return true
    }

    fun claimUncertainNotice(): FastAuthActionState.Uncertain? {
        val state = _state.value as? FastAuthActionState.Uncertain ?: return null
        if (noticeClaimed) return null
        noticeClaimed = true
        return state
    }

    override fun onCleared() {
        confirmationCode = ""
        super.onCleared()
    }

    private fun runAction(action: String, fastAuthId: String) {
        if (_state.value != FastAuthActionState.Idle) return
        if (confirmationCode.isBlank()) {
            _state.value = FastAuthActionState.Uncertain()
            return
        }
        savedStateHandle[KEY_PENDING_ACTION] = action
        _state.value = if (action == ACCEPT) FastAuthActionState.Accepting else FastAuthActionState.Rejecting
        viewModelScope.launch {
            val result = try {
                if (action == ACCEPT) {
                    fastAuthGateway.accept(fastAuthId, confirmationCode)
                } else {
                    fastAuthGateway.reject(fastAuthId, confirmationCode)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            result.fold(
                onSuccess = {
                    confirmationCode = ""
                    savedStateHandle[KEY_RESULT] = action
                    savedStateHandle.remove<String>(KEY_PENDING_ACTION)
                    _state.value = if (action == ACCEPT) FastAuthActionState.Accepted else FastAuthActionState.Rejected
                },
                onFailure = { error ->
                    confirmationCode = ""
                    _state.value = FastAuthActionState.Uncertain(error.message.orEmpty(), error)
                },
            )
        }
    }

    private fun restoreState(): FastAuthActionState {
        return when (savedStateHandle.get<String>(KEY_RESULT)) {
            ACCEPT -> FastAuthActionState.Accepted
            REJECT -> FastAuthActionState.Rejected
            else -> if (savedStateHandle.get<String>(KEY_PENDING_ACTION) != null) {
                FastAuthActionState.Uncertain()
            } else {
                FastAuthActionState.Idle
            }
        }
    }

    private companion object {
        const val KEY_PENDING_ACTION = "fast_auth_pending_action"
        const val KEY_RESULT = "fast_auth_result"
        const val KEY_ACTIVITY_CREATED = "fast_auth_activity_created"
        const val ACCEPT = "accept"
        const val REJECT = "reject"
    }
}
