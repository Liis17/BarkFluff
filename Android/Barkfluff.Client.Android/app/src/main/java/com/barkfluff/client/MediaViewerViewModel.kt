package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.viewer.GalleryFileSource
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Состояние файла текущей страницы. Файлы соседних страниц не загружаются. */
sealed interface MediaViewerLoadState {
    val fileId: String?

    data object Idle : MediaViewerLoadState { override val fileId: String? = null }
    data class Loading(override val fileId: String) : MediaViewerLoadState
    data class Ready(override val fileId: String, val file: File) : MediaViewerLoadState
    data class Failed(override val fileId: String) : MediaViewerLoadState

    /** Файл удалён из кеша пользователем: загрузка начнётся только по его действию. */
    data class Removed(override val fileId: String) : MediaViewerLoadState
}

@HiltViewModel
class MediaViewerViewModel @Inject constructor(
    private val source: GalleryFileSource,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    // Процесс умер во время загрузки: не начинаем её заново без действия пользователя.
    private val _loadState = MutableStateFlow<MediaViewerLoadState>(
        savedStateHandle.get<String>(STATE_LOADING_FILE_ID)?.let(MediaViewerLoadState::Failed)
            ?: MediaViewerLoadState.Idle,
    )
    val loadState: StateFlow<MediaViewerLoadState> = _loadState.asStateFlow()
    private var requestId = 0
    private var job: Job? = null

    init {
        savedStateHandle[STATE_LOADING_FILE_ID] = null
    }

    /** Страница стала текущей. Повторный вызов для того же файла сохраняет его состояние. */
    fun open(fileId: String) {
        if (_loadState.value.fileId != fileId) load(fileId)
    }

    fun load(fileId: String) {
        cancelRequest()
        source.cached(fileId)?.let {
            _loadState.value = MediaViewerLoadState.Ready(fileId, it)
            return
        }
        val request = requestId
        savedStateHandle[STATE_LOADING_FILE_ID] = fileId
        _loadState.value = MediaViewerLoadState.Loading(fileId)
        job = viewModelScope.launch {
            val file = try {
                source.load(fileId)
            } catch (_: CancellationException) {
                // Закрытая медиасессия тоже приходит отменой, но для страницы это ошибка загрузки.
                currentCoroutineContext().ensureActive()
                null
            } catch (_: Exception) {
                null
            }
            if (request != requestId) return@launch
            savedStateHandle[STATE_LOADING_FILE_ID] = null
            _loadState.value = if (file != null) MediaViewerLoadState.Ready(fileId, file)
            else MediaViewerLoadState.Failed(fileId)
        }
    }

    /** Пользователь ушёл со страницы. */
    fun leave() {
        cancelRequest()
        _loadState.value = MediaViewerLoadState.Idle
    }

    /** Офлайн-копия остаётся доступной и после удаления обычного кеша. */
    fun onCacheRemoved(fileId: String) {
        cancelRequest()
        _loadState.value = source.cached(fileId)?.let { MediaViewerLoadState.Ready(fileId, it) }
            ?: MediaViewerLoadState.Removed(fileId)
    }

    private fun cancelRequest() {
        requestId++
        job?.cancel()
        job = null
        savedStateHandle[STATE_LOADING_FILE_ID] = null
    }

    private companion object {
        const val STATE_LOADING_FILE_ID = "media_viewer_loading_file_id"
    }
}
