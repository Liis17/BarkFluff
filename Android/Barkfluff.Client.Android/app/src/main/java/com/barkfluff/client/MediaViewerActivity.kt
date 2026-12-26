package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import com.barkfluff.client.audio.PlaybackPreferences
import com.barkfluff.client.audio.TimedLine
import com.barkfluff.client.audio.atPosition
import com.barkfluff.client.audio.videoSeekTarget
import com.barkfluff.client.audio.pauseVideoOnLeave
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.viewer.readSubtitles
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.doOnPreDraw
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.barkfluff.client.databinding.ActivityMediaViewerBinding
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.dialog.ForwardChatPickerBottomSheet
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.FileSaveUtils
import com.barkfluff.client.utils.ImageLoadHelper
import com.barkfluff.client.utils.OfflineMediaActions
import com.barkfluff.client.utils.OfflineMediaSaveOutcome
import com.barkfluff.client.utils.OfflineMediaShareFile
import com.barkfluff.client.utils.SwipeToDismissHelper
import com.barkfluff.client.view.M3ContextMenu
import com.barkfluff.client.viewer.GalleryVideoStream
import com.barkfluff.client.viewer.MediaGallery
import com.barkfluff.client.viewer.MediaGalleryItem
import com.barkfluff.client.viewer.MediaKind
import com.barkfluff.client.viewer.MediaPagerAdapter
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Единый просмотрщик фото, GIF и видео с листанием, масштабированием фото и закрытием свайпом.
 * Один ExoPlayer живёт только на текущей странице и освобождается при уходе с неё.
 * Не полноэкранный — статус-бар остаётся видимым.
 */
@AndroidEntryPoint
class MediaViewerActivity : AppCompatActivity() {

    /** Состояние видео до пересоздания Activity, действует только для своей страницы. */
    private class PlaybackRestore(val page: Int, val position: Long, val play: Boolean)

    private lateinit var binding: ActivityMediaViewerBinding
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private val viewModel: MediaViewerViewModel by viewModels()
    private var player: ExoPlayer? = null
    private val preferences by lazy { PlaybackPreferences(this) }
    private var subtitles: List<TimedLine>
        get() = viewModel.subtitles
        set(value) { viewModel.subtitles = value }
    private var subtitleJob: Job? = null
    private var caption: android.widget.TextView? = null
    private var pickerPage: Int
        get() = viewModel.subtitlePickerPage
        set(value) { viewModel.subtitlePickerPage = value }
    private var enteringPip = false
    private var copying = false
    private val subtitlePicker = AppLockGate.registerActivityResult(this, ActivityResultContracts.OpenDocument()) { uri ->
        val page = pickerPage
        pickerPage = NO_PAGE
        if (uri != null && uri.scheme == "content" && page != NO_PAGE && page == settledPage) loadSubtitles(uri)
    }
    private var progressUpdateJob: Job? = null

    private var items: List<MediaGalleryItem> = emptyList()
    /** Страница, на которой пейджер остановился, или NO_PAGE во время листания. */
    private var settledPage = NO_PAGE
    private var restore: PlaybackRestore? = null
    private var playingBeforePause = false
    private var isSeeking = false
    private var controlsVisible = true

    private lateinit var swipeHelper: SwipeToDismissHelper
    private var moreMenuOpen = false

    private val currentItem: MediaGalleryItem get() = items[binding.viewPager.currentItem]
    private val currentStream: GalleryVideoStream?
        get() = (viewModel.loadState.value as? MediaViewerLoadState.Streaming)?.stream

    companion object {
        private const val EXTRA_CELL = "media_viewer_cell"
        private const val NO_PAGE = -1
        private const val ACTION_REMOVE_CACHE = 1
        private const val ACTION_SAVE_OFFLINE = 2
        private const val ACTION_REMOVE_OFFLINE = 3
        private const val ACTION_GO_TO_MESSAGE = 4
        private const val ACTION_SAVE_TO_DOWNLOADS = 5
        private const val ACTION_FRAME = 6
        private const val ACTION_SUBTITLES = 7
        private const val ACTION_SETTINGS = 8
        private const val ACTION_PIP = 9
        private const val RESULT_MESSAGE_ID = "media_viewer_message_id"
        private const val STATE_PAGE = "media_viewer_page"
        private const val STATE_POSITION = "media_viewer_position"
        private const val STATE_PLAY = "media_viewer_play"
        private const val STATE_CONTROLS_VISIBLE = "media_viewer_controls_visible"

        fun createIntent(context: Context, gallery: MediaGallery): Intent =
            Intent(context, MediaViewerActivity::class.java).also(gallery::writeTo)

        fun openFromCell(
            context: Context,
            launcher: ActivityResultLauncher<Intent>,
            gallery: MediaGallery,
            thumbnail: ImageView,
        ) {
            val location = IntArray(2)
            thumbnail.getLocationOnScreen(location)
            // Размер изображения до обрезки нужен для плавного перехода от centerCrop к fitCenter.
            val image = RectF()
            thumbnail.drawable?.let {
                image.set(it.bounds)
                thumbnail.imageMatrix.mapRect(image)
            }
            val cell = floatArrayOf(
                location[0].toFloat(), location[1].toFloat(), thumbnail.width.toFloat(), thumbnail.height.toFloat(),
                image.width(), image.height(),
            )
            launcher.launch(
                createIntent(context, gallery).putExtra(EXTRA_CELL, cell),
                ActivityOptionsCompat.makeCustomAnimation(context, 0, 0),
            )
        }

        /** Сообщение, к которому пользователь попросил перейти. Переход выполняет вызвавший экран. */
        fun messageIdFrom(result: ActivityResult): Long? =
            result.data?.takeIf { result.resultCode == Activity.RESULT_OK }
                ?.getLongExtra(RESULT_MESSAGE_ID, 0L)?.takeIf { it > 0L }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        // После разблокировки сохранённая страница есть только в восстановленном состоянии.
        val state = AppLockGate.restoreDeferredSavedState(this, savedInstanceState)
        super.onCreate(state)
        binding = ActivityMediaViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val gallery = MediaGallery.readFrom(intent)
        items = gallery.items
        if (items.isEmpty()) { finish(); return }

        var startPage = gallery.startIndex
        if (state?.containsKey(STATE_PAGE) == true) {
            startPage = state.getInt(STATE_PAGE).coerceIn(0, items.lastIndex)
            restore = PlaybackRestore(startPage, state.getLong(STATE_POSITION), state.getBoolean(STATE_PLAY))
            controlsVisible = state.getBoolean(STATE_CONTROLS_VISIBLE, true)
        }

        val token = viewModel.mediaToken
        if (token == null || !MediaSessionGate.isCurrent(token)) {
            closeRevokedViewer()
            return
        }
        // PiP can remain visible below RESUMED. Observe until destruction, also across onStop.
        lifecycleScope.launch(Dispatchers.Main) {
            MediaSessionGate.awaitInvalidation(token)
            closeRevokedViewer()
        }
        swipeHelper = SwipeToDismissHelper(this, binding, ::enterPip) { finish() }
        binding.topBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        setupButtons()
        setupViewPager(startPage)
        if (state == null) intent.getFloatArrayExtra(EXTRA_CELL)?.let { cell ->
            binding.viewPager.doOnPreDraw {
                val item = currentItem
                val page = holderAt(startPage)?.itemView
                val image = page?.findViewById<ImageView>(
                    if (item.kind == MediaKind.VIDEO) R.id.previewImage else R.id.photoView
                )
                if (image != null && image.drawable == null) {
                    val bitmap = ImageLoadHelper.peekMemory(this, item.cacheKey)
                        ?: item.previewId?.let { ImageLoadHelper.peekMemory(this, it) }
                    if (bitmap != null) image.setImageBitmap(bitmap)
                }
                swipeHelper.openFromCell(cell)
            }
        }
        lifecycleScope.launch {
            // PiP после пересоздания окна видим, но остаётся в STARTED.
            repeatOnLifecycle(if (isInPictureInPictureMode) Lifecycle.State.STARTED else Lifecycle.State.RESUMED) {
                viewModel.loadState.collect { renderCurrentPage() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.saveResults.collect {
                    Toast.makeText(this@MediaViewerActivity, it, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!AppLockGate.isDeferredCreate(this) && items.isNotEmpty()) {
            val current = player
            outState.putInt(STATE_PAGE, binding.viewPager.currentItem)
            outState.putLong(STATE_POSITION, current?.currentPosition ?: restore?.position ?: 0L)
            outState.putBoolean(
                STATE_PLAY,
                if (current != null) isChangingConfigurations && (playingBeforePause || current.playWhenReady) else restore?.play ?: true,
            )
            outState.putBoolean(STATE_CONTROLS_VISIBLE, controlsVisible)
        }
        super.onSaveInstanceState(outState)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (this::swipeHelper.isInitialized && swipeHelper.onDispatchTouchEvent(ev, moreMenuOpen)) return true
        return super.dispatchTouchEvent(ev)
    }

    // ── Страницы ──────────────────────────────────────────────────────────────

    private fun setupViewPager(startPage: Int) {
        val gateway = fileMediaGateway
        binding.viewPager.adapter = MediaPagerAdapter(
            items = items,
            downloadUrl = { fileId -> gateway.downloadUrl(fileId).getOrNull() },
            // Во время первого layout RecyclerView ещё не находит holder по позиции.
            onPageAttached = { page, holder -> if (page == settledPage) renderCurrentPage(holder) },
            onVideoTap = ::toggleControls,
            onVideoDoubleTap = { forward ->
                val seconds = preferences.seekSeconds
                player?.takeIf { seconds > 0 && it.duration > 0 }?.let {
                    it.seekTo(videoSeekTarget(it.currentPosition, it.duration, seconds, forward))
                    updatePlaybackProgress()
                    showControls()
                }
            },
            onLoadRequested = { page ->
                if (page == settledPage) {
                    viewModel.load(items[page])
                    renderCurrentPage()
                }
            },
        )
        // Соседние страницы создаются заранее, чтобы их превью были готовы к листанию.
        binding.viewPager.offscreenPageLimit = 1
        binding.viewPager.setCurrentItem(startPage, false)
        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (position != settledPage) leavePage()
                updatePanels()
                if (binding.viewPager.scrollState == ViewPager2.SCROLL_STATE_IDLE) settle(position)
            }

            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_IDLE) settle(binding.viewPager.currentItem)
            }
        })
        settle(startPage)
        updatePanels()
    }

    /** Файл загружается только после остановки пейджера, быстрое листание не создаёт загрузок. */
    private fun settle(page: Int) {
        if (page == settledPage) return
        settledPage = page
        val item = items[page]
        if (item.kind != MediaKind.IMAGE) viewModel.open(item)
        renderCurrentPage()
    }

    private fun leavePage() {
        if (settledPage == NO_PAGE) return
        (holderAt(settledPage) as? MediaPagerAdapter.ImageHolder)?.leavePage()
        clearSubtitles()
        pickerPage = NO_PAGE
        releasePlayer()
        settledPage = NO_PAGE
        restore = null
        viewModel.leave()
    }

    private fun holderAt(page: Int): MediaPagerAdapter.PageHolder? =
        (binding.viewPager.getChildAt(0) as RecyclerView)
            .findViewHolderForAdapterPosition(page) as? MediaPagerAdapter.PageHolder

    /** Идемпотентно: вызывается и при смене состояния загрузки, и при появлении страницы. */
    private fun renderCurrentPage(holder: MediaPagerAdapter.PageHolder? = holderAt(settledPage)) {
        val item = items.getOrNull(settledPage) ?: return
        if (holder == null) return
        if (item.kind == MediaKind.IMAGE) {
            (holder as? MediaPagerAdapter.ImageHolder)?.showPhoto()
            return
        }
        val state = viewModel.loadState.value
        if (state.key != item.cacheKey) return
        when (state) {
            MediaViewerLoadState.Idle -> Unit
            is MediaViewerLoadState.Loading -> holder.showLoading()
            is MediaViewerLoadState.Failed -> holder.showError()
            is MediaViewerLoadState.Removed -> holder.showPlay()
            is MediaViewerLoadState.Ready -> when (holder) {
                is MediaPagerAdapter.VideoHolder -> showVideo(holder) { exo, position ->
                    exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(state.file)), position)
                }
                is MediaPagerAdapter.ImageHolder -> holder.showGif(item, state.file)
            }
            is MediaViewerLoadState.Streaming -> if (holder is MediaPagerAdapter.VideoHolder) {
                showVideo(holder) { exo, position -> exo.setMediaSource(state.stream.mediaSource(), position) }
            }
        }
    }

    /** Счётчик, набор кнопок и меню для выбранной страницы. */
    private fun updatePanels() {
        val item = currentItem
        val isVideo = item.kind == MediaKind.VIDEO
        binding.counterTextView.text =
            if (items.size > 1) getString(R.string.media_counter, binding.viewPager.currentItem + 1, items.size) else ""
        binding.actionsToolbarCard.visibility = if (isVideo) View.GONE else View.VISIBLE
        binding.forwardButton.isEnabled = item.sourceMessageId > 0L
        binding.moreButton.visibility = if (isVideo || item.messageId > 0L) View.VISIBLE else View.INVISIBLE
        updateControlsCard()
    }

    private fun updateControlsCard() {
        val visible = player != null && controlsVisible && !isInPictureInPictureMode && !enteringPip
        binding.controlsCard.animate().cancel()
        binding.controlsCard.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        binding.controlsCard.alpha = 1f
        binding.controlsCard.translationY = 0f
    }

    // ── Видео ─────────────────────────────────────────────────────────────────

    private fun showVideo(holder: MediaPagerAdapter.VideoHolder, setSource: (ExoPlayer, Long) -> Unit) {
        if (isFinishing || !MediaSessionGate.isCurrent(viewModel.mediaToken)) return
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val exo = player ?: createPlayer(setSource).also { player = it }
        if (holder.playerView.player !== exo) {
            holder.showPreview(true)
            holder.playerView.player = exo
        }
        updateBuffering(holder, exo)
        updatePlayPauseIcon()
        updateControlsCard()
    }

    /** У файла на диске ожидания незаметны, индикатор нужен только во время загрузки. */
    private fun updateBuffering(holder: MediaPagerAdapter.PageHolder, exo: ExoPlayer) {
        if (exo.playbackState == Player.STATE_BUFFERING && currentStream != null) holder.showLoading()
        else holder.showContent()
    }

    private fun createPlayer(setSource: (ExoPlayer, Long) -> Unit): ExoPlayer {
        val page = settledPage
        val saved = restore?.takeIf { it.page == page }
        restore = null
        return ExoPlayer.Builder(this)
            .setAudioAttributes(androidx.media3.common.AudioAttributes.Builder()
                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build().also { exo ->
                exo.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        (holderAt(page) as? MediaPagerAdapter.VideoHolder)?.showPreview(false)
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        holderAt(page)?.let { updateBuffering(it, exo) }
                        updatePlayPauseIcon()
                        if (state == Player.STATE_READY) {
                            updatePlaybackProgress()
                            startProgressUpdates()
                        }
                        if (state == Player.STATE_ENDED) {
                            binding.playPauseButton.setIconResource(R.drawable.icon_play)
                            binding.videoSeekBar.progress = 0
                            binding.timeText.text = getString(R.string.media_time_position, formatTime(0), formatTime(exo.duration))
                            exo.seekTo(0)
                            exo.playWhenReady = false
                        }
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = updatePlayPauseIcon()

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        updatePlayPauseIcon()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        // Повтор продолжит с этого места.
                        val position = exo.currentPosition
                        releasePlayer()
                        restore = PlaybackRestore(page, position, play = true)
                        viewModel.onPlaybackFailed(items[page])
                        renderCurrentPage()
                    }
                })
                // Позиция задаётся до подготовки, чтобы загрузка началась с неё.
                setSource(exo, saved?.position?.coerceAtLeast(0L) ?: 0L)
                exo.playWhenReady = saved?.play ?: true
                exo.prepare()
            }
    }

    private fun closeRevokedViewer() {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        binding.root.visibility = View.INVISIBLE
        player?.pause()
        leavePage()
        finish()
    }

    private fun releasePlayer() {
        val current = player ?: return
        player = null
        (caption?.parent as? android.view.ViewGroup)?.removeView(caption)
        caption = null
        progressUpdateJob?.cancel()
        isSeeking = false
        (holderAt(settledPage) as? MediaPagerAdapter.VideoHolder)?.let {
            it.playerView.player = null
            it.showPreview(true)
        }
        current.release()
        binding.videoSeekBar.progress = 0
        binding.videoSeekBar.secondaryProgress = 0
        binding.timeText.text = getString(R.string.media_time_position, formatTime(0), formatTime(0))
        updateControlsCard()
    }

    private fun updatePlayPauseIcon() {
        // Во время ожидания данных кнопка предлагает паузу, хотя воспроизведение ещё не идёт.
        val isPlaying = !Util.shouldShowPlayButton(player)
        binding.playPauseButton.setIconResource(
            if (isPlaying) R.drawable.icon_pause else R.drawable.icon_play
        )
        binding.playPauseButton.contentDescription = getString(
            if (isPlaying) R.string.cd_pause else R.string.cd_play
        )
    }

    private fun startProgressUpdates() {
        progressUpdateJob?.cancel()
        progressUpdateJob = lifecycleScope.launch {
            while (true) {
                delay(250)
                if (player == null) break
                if (!isSeeking) updatePlaybackProgress()
            }
        }
    }

    private fun updatePlaybackProgress() {
        val currentPlayer = player ?: return
        if (subtitles.isNotEmpty()) updateCaption(currentPlayer.currentPosition)
        val duration = currentPlayer.duration.takeIf { it > 0 } ?: return
        val position = currentPlayer.currentPosition
        binding.videoSeekBar.progress = (position * 1000L / duration).toInt()
        currentStream?.let {
            binding.videoSeekBar.secondaryProgress = (it.downloadedFraction(position.toFloat() / duration) * 1000).toInt()
        }
        binding.timeText.text = getString(R.string.media_time_position, formatTime(position), formatTime(duration))
    }

    // ── Действия ──────────────────────────────────────────────────────────────

    private fun setupButtons() {
        binding.backButton.setOnClickListener { swipeHelper.dismiss() }
        binding.saveButton.setOnClickListener { saveCurrentImage() }
        binding.copyButton.setOnClickListener { copyCurrentImageToClipboard() }
        binding.forwardButton.setOnClickListener { forwardCurrentImage() }

        binding.playPauseButton.setOnClickListener {
            Util.handlePlayPauseButtonAction(player)
        }

        binding.downloadButton.setOnClickListener { saveToDownloads(currentItem) }

        binding.videoSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val duration = player?.duration?.takeIf { it > 0 } ?: return
                    binding.timeText.text = getString(
                        R.string.media_time_position,
                        formatTime(progress.toLong() * duration / 1000L),
                        formatTime(duration)
                    )
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                val duration = player?.duration?.takeIf { it > 0 }
                if (duration != null) {
                    player?.seekTo(sb.progress.toLong() * duration / 1000L)
                }
                isSeeking = false
            }
        })

        M3ContextMenu.bindOverflow(binding.moreButton, ::showMoreMenu)
    }

    private fun toggleControls() {
        if (player == null) return
        if (controlsVisible) hideControls() else showControls()
    }

    private fun hideControls() {
        if (!controlsVisible) return
        controlsVisible = false
        binding.controlsCard.animate()
            .alpha(0f)
            .translationY(24f * resources.displayMetrics.density)
            .setDuration(150)
            .withEndAction {
                if (!controlsVisible) binding.controlsCard.visibility = View.INVISIBLE
            }
            .start()
    }

    private fun showControls() {
        if (controlsVisible) return
        controlsVisible = true
        binding.controlsCard.apply {
            visibility = View.VISIBLE
            alpha = 0f
            translationY = 24f * resources.displayMetrics.density
            animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(150)
                .start()
        }
    }

    private fun showMoreMenu(anchor: View): M3ContextMenu? {
        val item = currentItem
        val items = buildList {
            if (item.messageId > 0L) add(M3ContextMenu.Item(
                id = ACTION_GO_TO_MESSAGE,
                title = getString(R.string.pinned_go_to_message),
                icon = R.drawable.icon_messages,
            ))
            if (item.kind == MediaKind.VIDEO) {
                if (player != null) {
                    if (canExport()) add(M3ContextMenu.Item(ACTION_FRAME, getString(R.string.media_frame), R.drawable.icon_copy_plain))
                    add(M3ContextMenu.Item(ACTION_SUBTITLES, getString(
                        if (subtitles.isEmpty()) R.string.media_subtitles else R.string.media_subtitles_off
                    ), R.drawable.icon_messages))
                    if (canPip()) add(M3ContextMenu.Item(ACTION_PIP, getString(R.string.media_pip), R.drawable.icon_play))
                }
                add(M3ContextMenu.Item(ACTION_SETTINGS, getString(R.string.media_playback_settings), R.drawable.icon_tune))
                val failure = viewModel.loadState.value as? MediaViewerLoadState.Failed
                if (failure?.key == item.cacheKey) add(M3ContextMenu.Item(
                    id = ACTION_SAVE_TO_DOWNLOADS,
                    title = getString(R.string.msg_action_save_to_downloads),
                    icon = R.drawable.icon_download,
                ))
                val offlineSaved = FileCache.isOfflineSaved(item.cacheKey)
                add(M3ContextMenu.Item(
                    id = if (offlineSaved) ACTION_REMOVE_OFFLINE else ACTION_SAVE_OFFLINE,
                    title = getString(if (offlineSaved) R.string.offline_media_remove else R.string.offline_media_save),
                    icon = if (offlineSaved) R.drawable.icon_delete else R.drawable.icon_save,
                    danger = offlineSaved,
                ))
                if (FileCache.hasOrdinaryFile(item.cacheKey)) add(M3ContextMenu.Item(
                    id = ACTION_REMOVE_CACHE,
                    title = getString(R.string.file_remove_from_cache),
                    icon = R.drawable.icon_delete,
                    danger = true,
                ))
            }
        }
        return M3ContextMenu.show(
            anchor = anchor,
            items = items,
            alignEnd = true,
            onDismiss = { moreMenuOpen = false },
            onItemSelected = { selected ->
                when (selected.id) {
                    ACTION_SETTINGS -> { preferences.show(this); true }
                    ACTION_FRAME -> { copyFrame(); true }
                    ACTION_PIP -> enterPip()
                    ACTION_SUBTITLES -> {
                        if (subtitles.isNotEmpty()) clearSubtitles() else {
                            pickerPage = settledPage
                            try {
                                subtitlePicker.launch(arrayOf("text/*", "application/x-subrip", "application/octet-stream"))
                            } catch (_: android.content.ActivityNotFoundException) {
                                pickerPage = NO_PAGE
                                Toast.makeText(this, R.string.media_subtitles_error, Toast.LENGTH_SHORT).show()
                            }
                        }
                        true
                    }
                    ACTION_GO_TO_MESSAGE -> { goToMessage(item); true }
                    ACTION_REMOVE_CACHE -> { deleteFromCache(item); true }
                    ACTION_SAVE_TO_DOWNLOADS -> { saveToDownloads(item); true }
                    ACTION_SAVE_OFFLINE -> saveOffline(item)
                    ACTION_REMOVE_OFFLINE -> removeOffline(item)
                    else -> false
                }
            },
        ).also { moreMenuOpen = it != null }
    }

    private fun goToMessage(item: MediaGalleryItem) {
        setResult(Activity.RESULT_OK, Intent().putExtra(RESULT_MESSAGE_ID, item.messageId))
        finish()
    }

    private fun saveOffline(item: MediaGalleryItem): Boolean {
        val scope = CacheScope.from(GlobalParam(this))?.id
        val context = applicationContext
        val gateway = fileMediaGateway
        val model = viewModel
        val name = videoFileName(item)
        launchSave(ACTION_SAVE_OFFLINE, item) {
            val outcome = OfflineMediaActions.save(
                context, gateway, scope, item.fileId, name,
                originServer = item.originServer,
                download = { model.awaitFile(item) },
            )
            when (outcome) {
                OfflineMediaSaveOutcome.SAVED, OfflineMediaSaveOutcome.ALREADY_SAVED -> R.string.offline_media_saved
                OfflineMediaSaveOutcome.LIMIT_EXCEEDED -> R.string.offline_media_limit_reached
                OfflineMediaSaveOutcome.NOT_AVAILABLE, OfflineMediaSaveOutcome.SCOPE_CHANGED -> R.string.offline_media_save_failed
            }
        }
        return true
    }

    /** Повторное нажатие не запускает второе сохранение. [block] не должен захватывать Activity. */
    private fun launchSave(action: Int, item: MediaGalleryItem, block: suspend () -> Int) {
        val waitsForFile = !viewModel.isCached(item)
        if (viewModel.launchSave(action, item, block) && waitsForFile) {
            Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeOffline(item: MediaGalleryItem): Boolean {
        val scope = CacheScope.from(GlobalParam(this))?.id
        lifecycleScope.launch {
            val removed = OfflineMediaActions.remove(scope, item.cacheKey)
            Toast.makeText(
                this@MediaViewerActivity,
                if (removed) R.string.offline_media_removed else R.string.offline_media_save_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
        return true
    }

    private fun deleteFromCache(item: MediaGalleryItem) {
        val isCurrent = items.getOrNull(settledPage) == item
        if (isCurrent) releasePlayer()
        FileCache.deleteFile(item.cacheKey)
        Toast.makeText(this, R.string.file_removed_from_cache, Toast.LENGTH_SHORT).show()
        if (isCurrent) {
            viewModel.onCacheRemoved(item)
            renderCurrentPage()
        }
    }

    private fun saveToDownloads(item: MediaGalleryItem) {
        val displayName = item.fileName.ifBlank {
            getString(R.string.media_default_video_filename, System.currentTimeMillis())
        }
        val context = applicationContext
        val model = viewModel
        launchSave(ACTION_SAVE_TO_DOWNLOADS, item) {
            val file = model.awaitFile(item)
            val saved = file != null && withContext(Dispatchers.IO) {
                FileSaveUtils.saveToDownloads(context, file, displayName)
            }
            if (saved) R.string.file_saved_to_downloads else R.string.file_save_failed
        }
    }

    private fun copyCurrentImageToClipboard() {
        val item = currentItem
        val fileId = item.fileId
        val scopeId = FileCache.currentScopeId() ?: return
        val sessionToken = OfflineMediaShareFile.captureSession(scopeId) ?: return
        lifecycleScope.launch {
            val source = getImageFile(fileId, scopeId)
            if (source == null) {
                Toast.makeText(this@MediaViewerActivity, R.string.message_image_download_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }

            try {
                val fileName = imageFileName(item)
                val ext = fileName.substringAfterLast('.', "").lowercase().ifBlank { "jpg" }
                val shareFile = OfflineMediaShareFile.providerFile(
                    this@MediaViewerActivity, source, fileId, fileName, scopeId, sessionToken, forceCopy = true,
                )
                val mime = FileSaveUtils.getMimeType("image.$ext").takeIf { it.startsWith("image/") }
                    ?: "image/jpeg"
                OfflineMediaShareFile.withCurrent(this@MediaViewerActivity, shareFile) { uri ->
                    val clipData = ClipData(
                        ClipDescription("BarkFluff image", arrayOf(mime)),
                        ClipData.Item(uri)
                    )
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(clipData)
                    Toast.makeText(this@MediaViewerActivity, R.string.message_image_copied, Toast.LENGTH_SHORT).show()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Toast.makeText(this@MediaViewerActivity, R.string.message_copy_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveCurrentImage() {
        val item = currentItem
        lifecycleScope.launch {
            val source = getImageFile(item.fileId)
            if (source == null) {
                Toast.makeText(this@MediaViewerActivity, R.string.message_image_download_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }

            val ok = withContext(Dispatchers.IO) {
                FileSaveUtils.saveImageToGallery(this@MediaViewerActivity, source, imageFileName(item))
            }
            Toast.makeText(
                this@MediaViewerActivity,
                if (ok) R.string.image_saved_to_gallery else R.string.save_failed,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun forwardCurrentImage() {
        val messageId = currentItem.sourceMessageId
        if (messageId <= 0L) return

        ForwardChatPickerBottomSheet.newInstance(messageId)
            .show(supportFragmentManager, "forward_image")
    }

    private suspend fun getImageFile(fileId: String, scopeId: String? = FileCache.currentScopeId()): File? {
        return FileCache.getFile(fileId, scopeId) ?: fileMediaGateway.download(fileId)
    }

    private fun imageFileName(item: MediaGalleryItem): String =
        item.fileName.ifBlank { "image_${item.fileId.take(8)}.jpg" }

    private fun videoFileName(item: MediaGalleryItem): String =
        item.fileName.ifBlank { "video" }

    private fun formatTime(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSec = ms / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        return "%d:%02d".format(min, sec)
    }

    private fun canExport() = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0 &&
        !AppLockGate.isContentLocked(this) && !AppLockGate.shouldHideMessageText(this) &&
        viewModel.mediaToken?.let(MediaSessionGate::isCurrent) == true

    private fun canPip() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
        AppLockGate.settings(this)?.second?.enabled != true && canExport()

    private fun enterPip(): Boolean {
        val exo = player ?: return false
        if (!canPip()) return false
        val size = exo.videoSize
        val params = PictureInPictureParams.Builder()
        if (size.height > 0 && size.width.toFloat() / size.height in 0.42f..2.38f) {
            params.setAspectRatio(android.util.Rational(size.width, size.height))
        }
        enteringPip = true
        binding.topBar.visibility = View.GONE
        updateControlsCard()
        if (!runCatching { enterPictureInPictureMode(params.build()) }.getOrDefault(false)) {
            enteringPip = false
            binding.topBar.visibility = View.VISIBLE
            updateControlsCard()
            Toast.makeText(this, R.string.media_pip_error, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        enteringPip = false
        if (!this::binding.isInitialized) return
        binding.topBar.visibility = if (inPip) View.GONE else View.VISIBLE
        updateControlsCard()
    }

    private fun copyFrame() {
        val token = viewModel.mediaToken ?: return
        val exo = player ?: return
        if (copying || !canExport()) return
        val holder = holderAt(settledPage) as? MediaPagerAdapter.VideoHolder ?: return
        val texture = holder.playerView.videoSurfaceView as? TextureView ?: return
        copying = true
        lifecycleScope.launch {
            try {
                check(exo.playbackState == Player.STATE_READY && texture.isAvailable)
                val scale = minOf(1f, 1920f / maxOf(texture.width, texture.height))
                val frame = checkNotNull(texture.getBitmap((texture.width * scale).toInt(), (texture.height * scale).toInt()))
                val copy = OfflineMediaShareFile.videoFrame(this@MediaViewerActivity, frame, token)
                if (player !== exo || !canExport() || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                OfflineMediaShareFile.withCurrent(this@MediaViewerActivity, copy) { uri ->
                    val clip = ClipData(ClipDescription("BarkFluff", arrayOf("image/png")), ClipData.Item(uri))
                    clip.description.extras = android.os.PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                    Toast.makeText(this@MediaViewerActivity, R.string.message_image_copied, Toast.LENGTH_SHORT).show()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(this@MediaViewerActivity, R.string.message_copy_failed, Toast.LENGTH_SHORT).show()
            } finally {
                copying = false
            }
        }
    }

    private fun loadSubtitles(uri: Uri) {
        clearSubtitles()
        subtitleJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { contentResolver.openInputStream(uri)?.use(::readSubtitles) }.getOrNull()
            }
            if (result.isNullOrEmpty()) {
                Toast.makeText(this@MediaViewerActivity, R.string.media_subtitles_error, Toast.LENGTH_SHORT).show()
            } else {
                subtitles = result
                player?.let { updateCaption(it.currentPosition) }
            }
        }
    }

    private fun clearSubtitles() {
        subtitleJob?.cancel()
        subtitles = emptyList()
        caption?.visibility = View.GONE
    }

    private fun updateCaption(position: Long) {
        val holder = holderAt(settledPage) as? MediaPagerAdapter.VideoHolder ?: return
        val overlay = holder.playerView.overlayFrameLayout ?: return
        val label = caption ?: android.widget.TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            gravity = android.view.Gravity.CENTER
            textSize = 18f
            maxLines = 4
            overlay.addView(this, android.widget.FrameLayout.LayoutParams(-2, -2,
                android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = (overlay.height * 0.16f).toInt()
            })
            caption = this
        }
        val line = subtitles.atPosition(position)
        if (label.text != line) label.text = line
        label.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
    }

    override fun onPause() {
        super.onPause()
        if (AppLockGate.isDeferredCreate(this)) return
        playingBeforePause = player?.playWhenReady == true
        if (pauseVideoOnLeave(preferences.pauseVideo, AppLockGate.settings(this)?.second?.enabled == true,
                enteringPip || isInPictureInPictureMode)) player?.pause()
    }

    override fun onStop() {
        if (isInPictureInPictureMode || isFinishing || preferences.pauseVideo) player?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        if (this::binding.isInitialized) releasePlayer()
        super.onDestroy()
    }
}
