package com.barkfluff.client

import com.barkfluff.client.grpc.isPrivacyRestricted
import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import barkfluff.files.FilesApiOuterClass
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.model.ChatSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface GroupCreationState {
    data object Idle : GroupCreationState
    data object Preparing : GroupCreationState
    data object Creating : GroupCreationState
    data object Uncertain : GroupCreationState
    data class Created(val chat: ChatSummary) : GroupCreationState
    data object Failed : GroupCreationState
    /** Сервер отказал: участник запретил добавлять себя в группы. Чат не создан. */
    data object PrivacyRestricted : GroupCreationState
}

@HiltViewModel
class CreateGroupChatViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val chatDirectoryGateway: ChatDirectoryGateway,
    private val fileMediaGateway: FileMediaGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<GroupCreationState> = _state.asStateFlow()
    private var createdResultClaimed = false
    private var uncertainNoticeConsumed = false
    private var privacyNoticeConsumed = false

    fun createGroup(
        userIds: List<Long>,
        title: String,
        pictureFileId: String?,
        avatarUri: Uri?,
    ) {
        if (
            _state.value != GroupCreationState.Idle && _state.value != GroupCreationState.Failed &&
            _state.value != GroupCreationState.PrivacyRestricted
        ) return

        savedStateHandle[KEY_PHASE] = PHASE_PREPARING
        _state.value = GroupCreationState.Preparing
        viewModelScope.launch {
            var finalPictureId = pictureFileId
            if (avatarUri != null && finalPictureId == null) {
                val bytes = try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(avatarUri)?.use { it.readBytes() }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failBeforeCreate()
                    return@launch
                }
                if (bytes == null) {
                    failBeforeCreate()
                    return@launch
                }
                val upload = try {
                    fileMediaGateway.upload(bytes, FilesApiOuterClass.UploadFileType.CHAT_PICTURE)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failBeforeCreate()
                    return@launch
                }
                finalPictureId = upload.getOrElse {
                    failBeforeCreate()
                    return@launch
                }
            }

            savedStateHandle[KEY_PHASE] = PHASE_CREATING
            _state.value = GroupCreationState.Creating
            val createResult = try {
                chatDirectoryGateway.createGroup(userIds, title, finalPictureId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            createResult
                .onSuccess { chat ->
                    savedStateHandle.remove<String>(KEY_PHASE)
                    savedStateHandle[KEY_CHAT_ID] = chat.id
                    savedStateHandle[KEY_CHAT_TITLE] = chat.title
                    _state.value = GroupCreationState.Created(chat)
                }
                .onFailure { error ->
                    if (error.isPrivacyRestricted()) {
                        // Definitive server refusal: nothing was created, the user may change members and retry.
                        savedStateHandle.remove<String>(KEY_PHASE)
                        privacyNoticeConsumed = false
                        _state.value = GroupCreationState.PrivacyRestricted
                        return@onFailure
                    }
                    // A failed RPC can have reached the server. Never silently submit this mutation again.
                    savedStateHandle[KEY_PHASE] = PHASE_CREATING
                    _state.value = GroupCreationState.Uncertain
                }
        }
    }

    fun claimCreatedResult(): Boolean {
        val created = _state.value as? GroupCreationState.Created ?: return false
        if (createdResultClaimed) return false
        createdResultClaimed = true
        return created.chat.id.isNotBlank()
    }

    fun consumePrivacyNotice(): Boolean {
        if (_state.value !is GroupCreationState.PrivacyRestricted || privacyNoticeConsumed) return false
        privacyNoticeConsumed = true
        return true
    }

    fun consumeUncertainNotice(): Boolean {
        if (_state.value !is GroupCreationState.Uncertain || uncertainNoticeConsumed) return false
        uncertainNoticeConsumed = true
        return true
    }

    private fun failBeforeCreate() {
        savedStateHandle.remove<String>(KEY_PHASE)
        _state.value = GroupCreationState.Failed
    }

    private fun restoreState(): GroupCreationState {
        val chatId = savedStateHandle.get<String>(KEY_CHAT_ID)
        if (!chatId.isNullOrBlank()) {
            val title = savedStateHandle.get<String>(KEY_CHAT_TITLE).orEmpty()
            return GroupCreationState.Created(
                ChatSummary(
                    id = chatId,
                    title = title,
                    picture = "",
                    isGroupChat = true,
                    lastMessage = null,
                    memberIds = emptyList(),
                    countUnread = 0,
                    firstUnreadMessageId = 0,
                ),
            )
        }
        return if (savedStateHandle.get<String>(KEY_PHASE) == PHASE_CREATING) {
            GroupCreationState.Uncertain
        } else {
            GroupCreationState.Idle
        }
    }

    private companion object {
        const val KEY_PHASE = "group_creation_phase"
        const val KEY_CHAT_ID = "group_creation_chat_id"
        const val KEY_CHAT_TITLE = "group_creation_chat_title"
        const val PHASE_PREPARING = "preparing"
        const val PHASE_CREATING = "creating"
    }
}
