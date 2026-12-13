package com.barkfluff.client

import com.barkfluff.client.grpc.isPrivacyRestricted
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface AddGroupMemberState {
    data object Idle : AddGroupMemberState
    data class Adding(val userId: Long) : AddGroupMemberState
    data class Added(val userId: Long) : AddGroupMemberState
    data class Uncertain(val userId: Long) : AddGroupMemberState
    /** Сервер отказал: пользователь запретил добавлять себя в группы. */
    data class PrivacyRestricted(val userId: Long) : AddGroupMemberState
}

@HiltViewModel
class AddGroupMemberViewModel @Inject constructor(
    private val chatDirectoryGateway: ChatDirectoryGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<AddGroupMemberState> = _state.asStateFlow()
    private var uncertainNoticeClaimed = false
    private var privacyNoticeClaimed = false
    private var successNoticeClaimed = false

    fun addMember(chatId: String, userId: Long) {
        if (_state.value != AddGroupMemberState.Idle && _state.value !is AddGroupMemberState.PrivacyRestricted) return
        savedStateHandle[KEY_PENDING_USER_ID] = userId
        _state.value = AddGroupMemberState.Adding(userId)
        viewModelScope.launch {
            val result = try {
                chatDirectoryGateway.addMember(chatId, userId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            result?.fold(
                onSuccess = {
                    savedStateHandle.remove<Long>(KEY_PENDING_USER_ID)
                    savedStateHandle[KEY_COMPLETED_USER_ID] = userId
                    _state.value = AddGroupMemberState.Added(userId)
                },
                onFailure = { error ->
                    if (error.isPrivacyRestricted()) {
                        savedStateHandle.remove<Long>(KEY_PENDING_USER_ID)
                        privacyNoticeClaimed = false
                        _state.value = AddGroupMemberState.PrivacyRestricted(userId)
                    } else {
                        // The server may have added the member before the response was lost.
                        _state.value = AddGroupMemberState.Uncertain(userId)
                    }
                },
            ) ?: run { _state.value = AddGroupMemberState.Uncertain(userId) }
        }
    }

    fun claimPrivacyNotice(): Boolean {
        if (_state.value !is AddGroupMemberState.PrivacyRestricted || privacyNoticeClaimed) return false
        privacyNoticeClaimed = true
        return true
    }

    fun claimUncertainNotice(): Boolean {
        if (_state.value !is AddGroupMemberState.Uncertain || uncertainNoticeClaimed) return false
        uncertainNoticeClaimed = true
        return true
    }

    fun claimSuccessNotice(): Boolean {
        if (_state.value !is AddGroupMemberState.Added || successNoticeClaimed) return false
        successNoticeClaimed = true
        return true
    }

    private fun restoreState(): AddGroupMemberState {
        savedStateHandle.get<Long>(KEY_COMPLETED_USER_ID)?.let { return AddGroupMemberState.Added(it) }
        savedStateHandle.get<Long>(KEY_PENDING_USER_ID)?.let { return AddGroupMemberState.Uncertain(it) }
        return AddGroupMemberState.Idle
    }

    private companion object {
        const val KEY_PENDING_USER_ID = "add_group_member_pending_user"
        const val KEY_COMPLETED_USER_ID = "add_group_member_completed_user"
    }
}
