package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.media.VideoStreamSource
import com.barkfluff.client.utils.MediaSessionToken
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

@HiltViewModel
class MediaViewerViewModel @Inject constructor(
    private val streamFactory: VideoStreamSource.Factory,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    val wasRestoredAfterProcessDeath: Boolean = savedStateHandle.get<Boolean>(STATE_ACTIVITY_CREATED) == true
    var stream: VideoStreamSource? = null
        private set
    private val saves = mutableMapOf<Int, Job>()
    private val _saveResults = Channel<Int>(Channel.UNLIMITED)
    val saveResults: Flow<Int> = _saveResults.receiveAsFlow()

    init {
        savedStateHandle[STATE_ACTIVITY_CREATED] = true
    }

    /** The source outlives activity recreation and is replaced only when the session changed. */
    fun openStream(fileId: String, originServer: String, sessionToken: MediaSessionToken): VideoStreamSource {
        stream?.let {
            if (it.sessionToken.scopeId == sessionToken.scopeId &&
                it.sessionToken.generation == sessionToken.generation) return it
            it.close()
        }
        return streamFactory.create(fileId, originServer, sessionToken).also { stream = it }
    }

    /** Waits for the streamed file, restarting a failed download first. */
    suspend fun awaitFile(): File? = stream?.run {
        retry()
        awaitFile()
    }

    /**
     * Runs one save per [action] at a time and reports the message resource through [saveResults].
     * [block] must not capture the activity: the save survives its recreation.
     */
    fun launchSave(action: Int, block: suspend () -> Int): Boolean {
        if (saves[action]?.isActive == true) return false
        saves[action] = viewModelScope.launch { _saveResults.send(block()) }
        return true
    }

    override fun onCleared() {
        stream?.close()
    }

    private companion object {
        const val STATE_ACTIVITY_CREATED = "media_viewer_activity_created"
    }
}
