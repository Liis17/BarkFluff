package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.domain.gateway.ChatFolderGateway
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface FolderEditOperationState {
    data object Idle : FolderEditOperationState
    data object Saving : FolderEditOperationState
    data object Deleting : FolderEditOperationState
    data object Saved : FolderEditOperationState
    data object Deleted : FolderEditOperationState
    data object Failed : FolderEditOperationState
    data object Uncertain : FolderEditOperationState
}

@HiltViewModel
class FolderEditViewModel @Inject constructor(
    private val chatFolderGateway: ChatFolderGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _state = MutableStateFlow(restoreState())
    val state: StateFlow<FolderEditOperationState> = _state.asStateFlow()
    private var resultClaimed = false
    private var noticeClaimed = false

    /** [iconKey] — векторная иконка из пака; [icon] — emoji-фолбэк для старых клиентов. */
    fun save(folderId: String?, name: String, icon: String, chatIds: List<String>, iconKey: String = "") {
        if (_state.value != FolderEditOperationState.Idle && _state.value != FolderEditOperationState.Failed) return
        val knownFolderId = folderId ?: savedStateHandle.get<String>(KEY_CREATED_FOLDER_ID)
        _state.value = FolderEditOperationState.Saving
        savedStateHandle[KEY_OPERATION] = if (knownFolderId == null) OP_CREATE else OP_UPDATE
        viewModelScope.launch {
            if (knownFolderId != null) {
                updateKnownFolder(knownFolderId, name, icon, chatIds, iconKey)
                return@launch
            }

            val createResult = try {
                chatFolderGateway.create(name, icon, iconKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            createResult?.fold(
                onSuccess = { created ->
                    savedStateHandle[KEY_CREATED_FOLDER_ID] = created.folderId
                    if (chatIds.isEmpty()) {
                        completeSave()
                    } else {
                        savedStateHandle[KEY_OPERATION] = OP_UPDATE
                        updateKnownFolder(created.folderId, name, icon, chatIds, iconKey)
                    }
                },
                onFailure = {
                    // The server may have committed the create before the response was lost.
                    _state.value = FolderEditOperationState.Uncertain
                },
            ) ?: run { _state.value = FolderEditOperationState.Uncertain }
        }
    }

    fun delete(folderId: String) {
        if (_state.value != FolderEditOperationState.Idle && _state.value != FolderEditOperationState.Failed) return
        savedStateHandle[KEY_OPERATION] = OP_DELETE
        _state.value = FolderEditOperationState.Deleting
        viewModelScope.launch {
            val deleteResult = try {
                chatFolderGateway.delete(folderId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            deleteResult.fold(
                onSuccess = {
                    savedStateHandle.remove<String>(KEY_OPERATION)
                    savedStateHandle[KEY_COMPLETED] = RESULT_DELETED
                    _state.value = FolderEditOperationState.Deleted
                },
                onFailure = {
                    savedStateHandle.remove<String>(KEY_OPERATION)
                    _state.value = FolderEditOperationState.Failed
                },
            )
        }
    }

    fun claimResult(): Boolean {
        if (_state.value != FolderEditOperationState.Saved && _state.value != FolderEditOperationState.Deleted) return false
        if (resultClaimed) return false
        resultClaimed = true
        return true
    }

    fun claimNotice(): FolderEditOperationState? {
        if ((_state.value != FolderEditOperationState.Failed && _state.value != FolderEditOperationState.Uncertain) || noticeClaimed) return null
        noticeClaimed = true
        return _state.value
    }

    private suspend fun updateKnownFolder(
        folderId: String,
        name: String,
        icon: String,
        chatIds: List<String>,
        iconKey: String,
    ) {
        val updateResult = try {
            chatFolderGateway.update(folderId, name, icon, chatIds, iconKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
        updateResult.fold(
            onSuccess = { completeSave() },
            onFailure = {
                // Updating a known folder is a replace-style operation and can be retried safely.
                savedStateHandle.remove<String>(KEY_OPERATION)
                _state.value = FolderEditOperationState.Failed
            },
        )
    }

    private fun completeSave() {
        savedStateHandle.remove<String>(KEY_OPERATION)
        savedStateHandle[KEY_COMPLETED] = RESULT_SAVED
        _state.value = FolderEditOperationState.Saved
    }

    private fun restoreState(): FolderEditOperationState {
        when (savedStateHandle.get<String>(KEY_COMPLETED)) {
            RESULT_SAVED -> return FolderEditOperationState.Saved
            RESULT_DELETED -> return FolderEditOperationState.Deleted
        }
        return when (savedStateHandle.get<String>(KEY_OPERATION)) {
            OP_CREATE -> if (savedStateHandle.get<String>(KEY_CREATED_FOLDER_ID).isNullOrBlank()) {
                FolderEditOperationState.Uncertain
            } else {
                FolderEditOperationState.Failed
            }
            OP_UPDATE, OP_DELETE -> FolderEditOperationState.Failed
            else -> FolderEditOperationState.Idle
        }
    }

    private companion object {
        const val KEY_OPERATION = "folder_edit_pending_operation"
        const val KEY_CREATED_FOLDER_ID = "folder_edit_created_folder_id"
        const val KEY_COMPLETED = "folder_edit_completed_result"
        const val OP_CREATE = "create"
        const val OP_UPDATE = "update"
        const val OP_DELETE = "delete"
        const val RESULT_SAVED = "saved"
        const val RESULT_DELETED = "deleted"
    }
}
