package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.viewer.GalleryFileSource
import com.barkfluff.client.viewer.GalleryVideoStream
import com.barkfluff.client.viewer.MediaGalleryItem
import com.barkfluff.client.viewer.MediaKind
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Состояние файла текущей страницы. Файлы соседних страниц не загружаются. */
sealed interface MediaViewerLoadState {
    /** [MediaGalleryItem.cacheKey] страницы, к которой относится состояние. */
    val key: String?

    data object Idle : MediaViewerLoadState { override val key: String? = null }
    data class Loading(override val key: String) : MediaViewerLoadState
    data class Ready(override val key: String, val file: File) : MediaViewerLoadState

    /** Видео воспроизводится, пока загружается. */
    data class Streaming(override val key: String, val stream: GalleryVideoStream) : MediaViewerLoadState
    data class Failed(override val key: String) : MediaViewerLoadState

    /** Файл удалён из кеша пользователем: загрузка начнётся только по его действию. */
    data class Removed(override val key: String) : MediaViewerLoadState
}

@HiltViewModel
class MediaViewerViewModel @Inject constructor(
    private val source: GalleryFileSource,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    internal var subtitlePickerPage = -1
    internal var subtitles = emptyList<com.barkfluff.client.audio.TimedLine>()
    internal val mediaToken by lazy {
        com.barkfluff.client.utils.MediaSessionGate.capture(com.barkfluff.client.utils.FileCache.currentScopeId())
    }

    /** Поток нужен текущей странице или сохранениям, которые ждут полного файла. */
    private class HeldStream(val stream: GalleryVideoStream) { var waiting = 0 }

    // Процесс умер во время загрузки: не начинаем её заново без действия пользователя.
    private val _loadState = MutableStateFlow<MediaViewerLoadState>(
        savedStateHandle.get<String>(STATE_LOADING_KEY)?.let(MediaViewerLoadState::Failed)
            ?: MediaViewerLoadState.Idle,
    )
    val loadState: StateFlow<MediaViewerLoadState> = _loadState.asStateFlow()
    private var requestId = 0
    private var job: Job? = null
    private val streams = mutableMapOf<String, HeldStream>()
    private val saves = mutableMapOf<Pair<Int, String>, Job>()
    private val _saveResults = Channel<Int>(Channel.UNLIMITED)
    /** Строковые ресурсы с итогами сохранений. */
    val saveResults: Flow<Int> = _saveResults.receiveAsFlow()

    init {
        savedStateHandle[STATE_LOADING_KEY] = null
    }

    /** Страница стала текущей. Повторный вызов для того же файла сохраняет его состояние. */
    fun open(item: MediaGalleryItem) {
        if (_loadState.value.key != item.cacheKey) load(item)
    }

    fun load(item: MediaGalleryItem) {
        val key = item.cacheKey
        cancelRequest()
        source.cached(item)?.let {
            _loadState.value = MediaViewerLoadState.Ready(key, it)
            return
        }
        if (item.kind == MediaKind.VIDEO) {
            val stream = hold(item)?.stream
            stream?.retry()
            _loadState.value = if (stream != null) MediaViewerLoadState.Streaming(key, stream)
            else MediaViewerLoadState.Failed(key)
            return
        }
        val request = requestId
        savedStateHandle[STATE_LOADING_KEY] = key
        _loadState.value = MediaViewerLoadState.Loading(key)
        job = viewModelScope.launch {
            val file = try {
                source.load(item)
            } catch (_: CancellationException) {
                // Закрытая медиасессия тоже приходит отменой, но для страницы это ошибка загрузки.
                currentCoroutineContext().ensureActive()
                null
            } catch (_: Exception) {
                null
            }
            if (request != requestId) return@launch
            savedStateHandle[STATE_LOADING_KEY] = null
            _loadState.value = if (file != null) MediaViewerLoadState.Ready(key, file)
            else MediaViewerLoadState.Failed(key)
        }
    }

    /** Пользователь ушёл со страницы. */
    fun leave() {
        val key = _loadState.value.key
        cancelRequest()
        _loadState.value = MediaViewerLoadState.Idle
        key?.let(::closeIfUnused)
    }

    /** Загруженная часть видео остаётся у потока и пригодится при повторе. */
    fun onPlaybackFailed(item: MediaGalleryItem) {
        if (_loadState.value.key == item.cacheKey) _loadState.value = MediaViewerLoadState.Failed(item.cacheKey)
    }

    /** Офлайн-копия остаётся доступной и после удаления обычного кеша. */
    fun onCacheRemoved(item: MediaGalleryItem) {
        cancelRequest()
        streams.remove(item.cacheKey)?.stream?.close()
        _loadState.value = source.cached(item)?.let { MediaViewerLoadState.Ready(item.cacheKey, it) }
            ?: MediaViewerLoadState.Removed(item.cacheKey)
    }

    fun isCached(item: MediaGalleryItem): Boolean = source.cached(item) != null

    /** Полный файл видео. Загрузка продолжается и после ухода со страницы, пока её ждут. */
    suspend fun awaitFile(item: MediaGalleryItem): File? = withContext(Dispatchers.Main.immediate) {
        source.cached(item)?.let { return@withContext it }
        val held = hold(item) ?: return@withContext null
        held.waiting++
        try {
            held.stream.retry()
            held.stream.awaitFile()
        } finally {
            held.waiting--
            closeIfUnused(item.cacheKey)
        }
    }

    /**
     * Одно сохранение каждого вида на файл, итог приходит в [saveResults]. [block] не должен
     * захватывать Activity: сохранение переживает её пересоздание и листание.
     */
    fun launchSave(action: Int, item: MediaGalleryItem, block: suspend () -> Int): Boolean {
        val key = action to item.cacheKey
        if (saves[key]?.isActive == true) return false
        saves[key] = viewModelScope.launch { _saveResults.send(block()) }
        return true
    }

    override fun onCleared() {
        streams.values.forEach { it.stream.close() }
        streams.clear()
    }

    private fun hold(item: MediaGalleryItem): HeldStream? = streams[item.cacheKey]
        ?: source.openStream(item)?.let(::HeldStream)?.also { streams[item.cacheKey] = it }

    private fun closeIfUnused(key: String) {
        val held = streams[key] ?: return
        if (held.waiting > 0 || _loadState.value.key == key) return
        streams.remove(key)
        held.stream.close()
    }

    private fun cancelRequest() {
        requestId++
        job?.cancel()
        job = null
        savedStateHandle[STATE_LOADING_KEY] = null
    }

    private companion object {
        const val STATE_LOADING_KEY = "media_viewer_loading_key"
    }
}
