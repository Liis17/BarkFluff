package com.barkfluff.client.notifications

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal sealed interface NotificationActionExecution {
    data object Idle : NotificationActionExecution
    data class Running(val actionId: String) : NotificationActionExecution
    data class Finished(val actionId: String, val succeeded: Boolean) : NotificationActionExecution
    data class Uncertain(val actionId: String) : NotificationActionExecution
}

internal class NotificationActionViewModel(
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {
    private val _execution = MutableStateFlow(restoredExecution())
    val execution: StateFlow<NotificationActionExecution> = _execution

    fun startDirectAction(actionId: String, action: suspend () -> Boolean) {
        if (actionId.isBlank() || _execution.value != NotificationActionExecution.Idle) return
        savedStateHandle[STATE_ACTION_ID] = actionId
        savedStateHandle[STATE_STARTED] = true
        _execution.value = NotificationActionExecution.Running(actionId)
        viewModelScope.launch {
            val succeeded = try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            savedStateHandle[STATE_FINISHED] = true
            savedStateHandle[STATE_SUCCEEDED] = succeeded
            _execution.value = NotificationActionExecution.Finished(actionId, succeeded)
        }
    }

    fun clear(actionId: String) {
        if (_execution.value.actionIdOrNull() != actionId) return
        savedStateHandle.remove<String>(STATE_ACTION_ID)
        savedStateHandle.remove<Boolean>(STATE_STARTED)
        savedStateHandle.remove<Boolean>(STATE_FINISHED)
        savedStateHandle.remove<Boolean>(STATE_SUCCEEDED)
        _execution.value = NotificationActionExecution.Idle
    }

    private fun restoredExecution(): NotificationActionExecution {
        if (savedStateHandle.get<Boolean>(STATE_STARTED) != true) return NotificationActionExecution.Idle
        val actionId = savedStateHandle.get<String>(STATE_ACTION_ID)
            ?.takeIf(String::isNotBlank)
            ?: return NotificationActionExecution.Idle
        return if (savedStateHandle.get<Boolean>(STATE_FINISHED) == true) {
            NotificationActionExecution.Finished(
                actionId = actionId,
                succeeded = savedStateHandle.get<Boolean>(STATE_SUCCEEDED) == true,
            )
        } else {
            NotificationActionExecution.Uncertain(actionId)
        }
    }

    private fun NotificationActionExecution.actionIdOrNull(): String? = when (this) {
        NotificationActionExecution.Idle -> null
        is NotificationActionExecution.Running -> actionId
        is NotificationActionExecution.Finished -> actionId
        is NotificationActionExecution.Uncertain -> actionId
    }

    private companion object {
        const val STATE_ACTION_ID = "notification_action_execution_id"
        const val STATE_STARTED = "notification_action_execution_started"
        const val STATE_FINISHED = "notification_action_execution_finished"
        const val STATE_SUCCEEDED = "notification_action_execution_succeeded"
    }
}
