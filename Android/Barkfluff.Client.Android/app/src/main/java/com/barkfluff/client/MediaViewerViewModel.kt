package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.MediaSessionToken
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface MediaViewerLoadState {
    data object Idle : MediaViewerLoadState
    data object Loading : MediaViewerLoadState
    data class Ready(val file: File) : MediaViewerLoadState
    data object Failed : MediaViewerLoadState
    data object Interrupted : MediaViewerLoadState
}

@HiltViewModel
class MediaViewerViewModel @Inject constructor(
    private val fileMediaGateway: FileMediaGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val wasRestoredAfterProcessDeath: Boolean = savedStateHandle.get<Boolean>(STATE_ACTIVITY_CREATED) == true
    private val _loadState = MutableStateFlow<MediaViewerLoadState>(
        if (savedStateHandle.get<Boolean>(STATE_DOWNLOAD_IN_PROGRESS) == true) {
            MediaViewerLoadState.Interrupted
        } else {
            MediaViewerLoadState.Idle
        },
    )
    val loadState: StateFlow<MediaViewerLoadState> = _loadState.asStateFlow()
    private var requestedFileId: String? = null
    private var requestedSession: MediaSessionToken? = null

    init {
        savedStateHandle[STATE_ACTIVITY_CREATED] = true
        savedStateHandle[STATE_DOWNLOAD_IN_PROGRESS] = false
    }

    fun download(fileId: String, sessionToken: MediaSessionToken) {
        if (_loadState.value == MediaViewerLoadState.Interrupted) return
        val existingSession = requestedSession
        if (requestedFileId == fileId && existingSession?.scopeId == sessionToken.scopeId &&
            existingSession.generation == sessionToken.generation && _loadState.value != MediaViewerLoadState.Idle
        ) return

        requestedFileId = fileId
        requestedSession = sessionToken
        savedStateHandle[STATE_DOWNLOAD_IN_PROGRESS] = true
        _loadState.value = MediaViewerLoadState.Loading
        viewModelScope.launch {
            val file = runCatching { fileMediaGateway.download(fileId) }.getOrNull()
            savedStateHandle[STATE_DOWNLOAD_IN_PROGRESS] = false
            _loadState.value = if (
                file != null && MediaSessionGate.isCurrent(sessionToken) &&
                FileCache.isValidOpenFile(fileId, file, sessionToken.scopeId, sessionToken)
            ) {
                MediaViewerLoadState.Ready(file)
            } else {
                MediaViewerLoadState.Failed
            }
        }
    }

    private companion object {
        const val STATE_ACTIVITY_CREATED = "media_viewer_activity_created"
        const val STATE_DOWNLOAD_IN_PROGRESS = "media_viewer_download_in_progress"
    }
}
