package com.barkfluff.client.dialog

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.domain.gateway.MessageGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface ForwardMessagesState {
    data object Ready : ForwardMessagesState
    data object Sending : ForwardMessagesState
    data object Interrupted : ForwardMessagesState
    data class Completed(val successCount: Int, val failCount: Int) : ForwardMessagesState
}

@HiltViewModel
class ForwardMessagesViewModel @Inject constructor(
    private val messageGateway: MessageGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<ForwardMessagesState> = _state.asStateFlow()
    private var completionClaimed = false
    private var interruptedNoticeClaimed = false

    fun forward(chatIds: List<String>, messageIds: List<Long>, comment: String) {
        if (_state.value != ForwardMessagesState.Ready || chatIds.isEmpty() || messageIds.isEmpty()) return
        savedStateHandle[KEY_STARTED] = true
        _state.value = ForwardMessagesState.Sending
        viewModelScope.launch {
            val results = try {
                chatIds.map { chatId ->
                    async {
                        messageGateway.sendMessage(
                            chatId = chatId,
                            text = comment,
                            forwardedMessageIds = messageIds,
                        )
                    }
                }.awaitAll()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                savedStateHandle[KEY_STARTED] = true
                _state.value = ForwardMessagesState.Interrupted
                return@launch
            }

            val successCount = results.count { it.isSuccess }
            val failCount = results.size - successCount
            savedStateHandle[KEY_SUCCESS_COUNT] = successCount
            savedStateHandle[KEY_FAIL_COUNT] = failCount
            savedStateHandle[KEY_COMPLETED] = true
            savedStateHandle.remove<Boolean>(KEY_STARTED)
            _state.value = ForwardMessagesState.Completed(successCount, failCount)
        }
    }

    fun claimCompletion(): Boolean {
        if (_state.value !is ForwardMessagesState.Completed || completionClaimed) return false
        completionClaimed = true
        return true
    }

    fun claimInterruptedNotice(): Boolean {
        if (_state.value != ForwardMessagesState.Interrupted || interruptedNoticeClaimed) return false
        interruptedNoticeClaimed = true
        return true
    }

    private fun restoreState(): ForwardMessagesState = when {
        savedStateHandle.get<Boolean>(KEY_COMPLETED) == true -> ForwardMessagesState.Completed(
            successCount = savedStateHandle.get<Int>(KEY_SUCCESS_COUNT) ?: 0,
            failCount = savedStateHandle.get<Int>(KEY_FAIL_COUNT) ?: 0,
        )
        savedStateHandle.get<Boolean>(KEY_STARTED) == true -> ForwardMessagesState.Interrupted
        else -> ForwardMessagesState.Ready
    }

    private companion object {
        const val KEY_STARTED = "forward_started"
        const val KEY_COMPLETED = "forward_completed"
        const val KEY_SUCCESS_COUNT = "forward_success_count"
        const val KEY_FAIL_COUNT = "forward_fail_count"
    }
}
