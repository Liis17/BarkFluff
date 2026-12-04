package com.barkfluff.client.share

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.send.OutgoingMessageQueue
import com.barkfluff.client.send.SendJob
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface ShareEnqueueState {
    data object Ready : ShareEnqueueState
    data object Staging : ShareEnqueueState
    data object Queued : ShareEnqueueState
    data object Uncertain : ShareEnqueueState
    data class Failed(val message: String) : ShareEnqueueState
}

@HiltViewModel
class ShareConfirmViewModel @Inject constructor(
    private val outgoingMessageQueue: OutgoingMessageQueue,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<ShareEnqueueState> = _state.asStateFlow()
    private var completionClaimed = false
    private var failureNoticeClaimed = false

    fun enqueue(job: SendJob) {
        if (_state.value !in setOf(ShareEnqueueState.Ready) && _state.value !is ShareEnqueueState.Failed) return

        savedStateHandle[KEY_STAGING] = true
        savedStateHandle[KEY_QUEUED] = false
        _state.value = ShareEnqueueState.Staging
        viewModelScope.launch {
            try {
                outgoingMessageQueue.enqueue(job)
                savedStateHandle[KEY_STAGING] = false
                savedStateHandle[KEY_QUEUED] = true
                _state.value = ShareEnqueueState.Queued
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                savedStateHandle[KEY_STAGING] = false
                _state.value = ShareEnqueueState.Failed(error.message.orEmpty())
            }
        }
    }

    fun claimCompletion(): Boolean {
        if (_state.value != ShareEnqueueState.Queued || completionClaimed) return false
        completionClaimed = true
        return true
    }

    fun claimFailureNotice(): String? {
        val failure = _state.value as? ShareEnqueueState.Failed ?: return null
        if (failureNoticeClaimed) return null
        failureNoticeClaimed = true
        return failure.message
    }

    private fun restoreState(): ShareEnqueueState = when {
        savedStateHandle.get<Boolean>(KEY_QUEUED) == true -> ShareEnqueueState.Queued
        savedStateHandle.get<Boolean>(KEY_STAGING) == true -> ShareEnqueueState.Uncertain
        else -> ShareEnqueueState.Ready
    }

    private companion object {
        const val KEY_STAGING = "share_enqueue_staging"
        const val KEY_QUEUED = "share_enqueue_queued"
    }
}
