package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.repository.PrivateChatRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface PrivateChatCreationState {
    data object Idle : PrivateChatCreationState
    data object Creating : PrivateChatCreationState
    data class Created(
        val peerUserId: Long,
        val chatId: String,
        val displayName: String,
        val accountStatusName: String,
    ) : PrivateChatCreationState
    data class Uncertain(val error: Throwable? = null) : PrivateChatCreationState
}

@HiltViewModel
class PrivateChatCreationViewModel @Inject constructor(
    private val privateChatRepository: PrivateChatRepository,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<PrivateChatCreationState> = _state.asStateFlow()
    private var resultClaimed = savedStateHandle.get<Boolean>(KEY_RESULT_CLAIMED) == true

    fun create(user: UserProfile, displayName: String, passphrase: String, rememberKey: Boolean) {
        val peerUserId = user.userId
        if (_state.value != PrivateChatCreationState.Idle || peerUserId <= 0L) return
        savedStateHandle[KEY_PEER_USER_ID] = peerUserId
        savedStateHandle[KEY_DISPLAY_NAME] = displayName
        savedStateHandle[KEY_ACCOUNT_STATUS] = user.accountStatus.name
        savedStateHandle[KEY_STARTED] = true
        _state.value = PrivateChatCreationState.Creating
        viewModelScope.launch {
            val result = try {
                privateChatRepository.createPrivateChat(peerUserId, passphrase, rememberKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            result.fold(
                onSuccess = { created ->
                    val chatId = created.chat.id
                    if (chatId.isBlank()) {
                        _state.value = PrivateChatCreationState.Uncertain()
                    } else {
                        savedStateHandle[KEY_CHAT_ID] = chatId
                        savedStateHandle[KEY_COMPLETED] = true
                        savedStateHandle.remove<Boolean>(KEY_STARTED)
                        _state.value = PrivateChatCreationState.Created(
                            peerUserId,
                            chatId,
                            displayName,
                            user.accountStatus.name,
                        )
                    }
                },
                onFailure = {
                    // The server may have created the private chat before its response was lost.
                    _state.value = PrivateChatCreationState.Uncertain(it)
                },
            )
        }
    }

    fun claimCreatedResult(): Boolean {
        if (_state.value !is PrivateChatCreationState.Created || resultClaimed) return false
        resultClaimed = true
        savedStateHandle[KEY_RESULT_CLAIMED] = true
        return true
    }

    private fun restoreState(): PrivateChatCreationState {
        if (savedStateHandle.get<Boolean>(KEY_COMPLETED) == true) {
            val peerUserId = savedStateHandle.get<Long>(KEY_PEER_USER_ID) ?: 0L
            val chatId = savedStateHandle.get<String>(KEY_CHAT_ID).orEmpty()
            val displayName = savedStateHandle.get<String>(KEY_DISPLAY_NAME).orEmpty()
            val accountStatusName = savedStateHandle.get<String>(KEY_ACCOUNT_STATUS).orEmpty()
            if (peerUserId > 0L && chatId.isNotBlank()) {
                return PrivateChatCreationState.Created(
                    peerUserId,
                    chatId,
                    displayName,
                    accountStatusName.ifBlank { "ACTIVE" },
                )
            }
        }
        return if (savedStateHandle.get<Boolean>(KEY_STARTED) == true) {
            PrivateChatCreationState.Uncertain()
        } else {
            PrivateChatCreationState.Idle
        }
    }

    private companion object {
        const val KEY_PEER_USER_ID = "private_chat_creation_peer_user_id"
        const val KEY_DISPLAY_NAME = "private_chat_creation_display_name"
        const val KEY_ACCOUNT_STATUS = "private_chat_creation_account_status"
        const val KEY_STARTED = "private_chat_creation_started"
        const val KEY_COMPLETED = "private_chat_creation_completed"
        const val KEY_CHAT_ID = "private_chat_creation_chat_id"
        const val KEY_RESULT_CLAIMED = "private_chat_creation_result_claimed"
    }
}
