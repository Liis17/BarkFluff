package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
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
import com.barkfluff.client.databinding.ActivityMediaViewerBinding
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.MediaSessionToken
import com.barkfluff.client.utils.AttachmentOpenFile
import com.barkfluff.client.utils.FileSaveUtils
import com.barkfluff.client.utils.OfflineMediaActions
import com.barkfluff.client.utils.OfflineMediaSaveOutcome
import com.barkfluff.client.utils.SwipeToDismissHelper
import com.barkfluff.client.utils.VideoStreamState
import com.barkfluff.client.view.M3ContextMenu
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Активити для просмотра видеофайлов с ExoPlayer.
 * Не полноэкранный — статус-бар остаётся видимым.
 * Поддерживает свайп вверх/вниз для закрытия с анимацией.
 */
@AndroidEntryPoint
class MediaViewerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMediaViewerBinding
    @javax.inject.Inject lateinit var fileMediaGateway: FileMediaGateway
    private val viewModel: MediaViewerViewModel by viewModels()
    private var player: ExoPlayer? = null
    private var progressUpdateJob: Job? = null

    private var fileId: String = ""
    private var originServer: String = ""
    private var cacheKey: String = ""
    private var fileName: String = ""
    private var sessionToken: MediaSessionToken? = null
    private var isSeeking = false
    private var controlsVisible = true
    private var restorePlaybackState = false
    private var restoredPlaybackPosition = 0L
    private var restoredWasPlaying = false
    private var restoredControlsVisible = true
    private var controlsRestorePending = false

    private lateinit var swipeHelper: SwipeToDismissHelper

    companion object {
        const val RESULT_CACHE_DELETED = 100
        const val EXTRA_FILE_ID = "file_id"
        private const val ACTION_REMOVE_CACHE = 1
        private const val ACTION_SAVE_OFFLINE = 2
        private const val ACTION_REMOVE_OFFLINE = 3
        private const val ACTION_SAVE_TO_DOWNLOADS = 4
        private const val EXTRA_ORIGIN_SERVER = "origin_server"
        private const val EXTRA_FILE_NAME = "file_name"
        private const val EXTRA_CACHED_PATH = "cached_path"
        private const val EXTRA_CACHED_SCOPE = "cached_scope"
        private const val EXTRA_SESSION_GENERATION = "session_generation"
        private const val STATE_POSITION = "media_viewer_position"
        private const val STATE_WAS_PLAYING = "media_viewer_was_playing"
        private const val STATE_CONTROLS_VISIBLE = "media_viewer_controls_visible"

        fun createIntent(
            context: Context,
            fileId: String,
            fileName: String,
            openFile: AttachmentOpenFile? = null,
            originServer: String = "",
        ): Intent = Intent(context, MediaViewerActivity::class.java).apply {
            putExtra(EXTRA_FILE_ID, fileId)
            putExtra(EXTRA_FILE_NAME, fileName)
            putExtra(EXTRA_ORIGIN_SERVER, originServer)
            openFile?.let {
                putExtra(EXTRA_CACHED_PATH, it.file.absolutePath)
                putExtra(EXTRA_CACHED_SCOPE, it.sessionToken.scopeId)
                putExtra(EXTRA_SESSION_GENERATION, it.sessionToken.generation)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        restorePlaybackState = savedInstanceState != null
        restoredPlaybackPosition = savedInstanceState?.getLong(STATE_POSITION) ?: 0L
        restoredWasPlaying = savedInstanceState?.getBoolean(STATE_WAS_PLAYING) == true &&
            !viewModel.wasRestoredAfterProcessDeath
        restoredControlsVisible = savedInstanceState?.getBoolean(STATE_CONTROLS_VISIBLE, true) ?: true
        controlsRestorePending = savedInstanceState != null
        binding = ActivityMediaViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        fileId = intent.getStringExtra(EXTRA_FILE_ID) ?: ""
        fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: "video"
        originServer = intent.getStringExtra(EXTRA_ORIGIN_SERVER) ?: ""
        cacheKey = FileCache.cacheKey(fileId, originServer)

        if (fileId.isEmpty()) { finish(); return }

        swipeHelper = SwipeToDismissHelper(this, binding.rootLayout) { finish() }

        setupButtons()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.saveResults.collect {
                    Toast.makeText(this@MediaViewerActivity, it, Toast.LENGTH_SHORT).show()
                }
            }
        }

        val intentPath = intent.getStringExtra(EXTRA_CACHED_PATH)
        val intentScope = intent.getStringExtra(EXTRA_CACHED_SCOPE)
        val intentGeneration = intent.takeIf { it.hasExtra(EXTRA_SESSION_GENERATION) }
            ?.getLongExtra(EXTRA_SESSION_GENERATION, -1L)
        val currentScope = FileCache.currentScopeId()
        sessionToken = currentScope?.let(MediaSessionGate::capture)
        val suppliedFile = if (intentPath != null && intentScope != null && intentScope == currentScope && intentGeneration != null) {
            val token = sessionToken
            val candidate = File(intentPath)
            candidate.takeIf {
                token != null && token.generation == intentGeneration &&
                    FileCache.isValidOpenFile(cacheKey, candidate, intentScope, token)
            }
        } else null
        // The path is accepted only when it is the exact saved, LRU, or key-matched oversize
        // cache entry for the current endpoint/user and the session that created the intent.
        val existingCache = suppliedFile ?: FileCache.getFile(cacheKey, currentScope)
            ?: FileCache.getTransientFile(cacheKey, currentScope)

        if (existingCache != null) {
            initPlayer { it.setMediaItem(MediaItem.fromUri(Uri.fromFile(existingCache))) }
        } else {
            val token = sessionToken ?: return finish()
            val source = viewModel.openStream(fileId, originServer, token).mediaSource()
            initPlayer { it.setMediaSource(source) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // Until the first buffering ends the player has not reached the restored position yet.
        outState.putLong(
            STATE_POSITION,
            player?.currentPosition?.takeUnless { restorePlaybackState } ?: restoredPlaybackPosition,
        )
        outState.putBoolean(STATE_WAS_PLAYING, player?.isPlaying == true)
        outState.putBoolean(STATE_CONTROLS_VISIBLE, controlsVisible)
        super.onSaveInstanceState(outState)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (swipeHelper.onDispatchTouchEvent(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    private fun initPlayer(setSource: (ExoPlayer) -> Unit) {
        applyRestoredControls()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(androidx.media3.common.AudioAttributes.Builder()
                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build().also { exo ->
            binding.playerView.player = exo
            exo.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    binding.loadingProgress.visibility =
                        if (state == Player.STATE_BUFFERING && viewModel.stream != null) View.VISIBLE else View.GONE
                    if (state == Player.STATE_READY) {
                        updatePlayPauseIcon()
                        updatePlaybackProgress()
                        startProgressUpdates()
                        if (restorePlaybackState) {
                            exo.seekTo(restoredPlaybackPosition.coerceAtLeast(0L))
                            exo.playWhenReady = restoredWasPlaying
                            restorePlaybackState = false
                        }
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
                    updatePlayPauseIcon()
                    showControls()
                    Toast.makeText(this@MediaViewerActivity, R.string.media_load_failed, Toast.LENGTH_SHORT).show()
                }
            })
            setSource(exo)
            exo.prepare()
            exo.playWhenReady = !restorePlaybackState
        }
        updatePlayPauseIcon()
    }

    private fun applyRestoredControls() {
        if (!controlsRestorePending) return
        controlsRestorePending = false
        controlsVisible = restoredControlsVisible
        binding.controlsCard.visibility = if (controlsVisible) View.VISIBLE else View.INVISIBLE
        binding.controlsCard.alpha = if (controlsVisible) 1f else 0f
        binding.controlsCard.translationY = if (controlsVisible) 0f else 24f * resources.displayMetrics.density
    }

    private fun updatePlayPauseIcon() {
        // While buffering the button must offer a pause, although nothing is playing yet.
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
        val duration = currentPlayer.duration.takeIf { it > 0 } ?: return
        val position = currentPlayer.currentPosition
        binding.videoSeekBar.progress = (position * 1000L / duration).toInt()
        viewModel.stream?.let {
            binding.videoSeekBar.secondaryProgress = (it.downloadedFraction(position.toFloat() / duration) * 1000).toInt()
        }
        binding.timeText.text = getString(R.string.media_time_position, formatTime(position), formatTime(duration))
    }

    private fun setupButtons() {
        binding.backButton.setOnClickListener { swipeHelper.dismiss() }
        binding.playerView.setOnClickListener { toggleControls() }

        binding.playPauseButton.setOnClickListener {
            viewModel.stream?.takeIf { player?.playerError != null }?.retry()
            Util.handlePlayPauseButtonAction(player)
        }

        binding.downloadButton.setOnClickListener { saveToDownloads() }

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

        binding.moreButton.setOnClickListener { showMoreMenu(it) }
    }

    private fun toggleControls() {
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

    private fun showMoreMenu(anchor: View) {
        val offlineSaved = FileCache.isOfflineSaved(cacheKey)
        val ordinaryCached = FileCache.hasOrdinaryFile(cacheKey)
        val items = buildList {
            add(M3ContextMenu.Item(
                id = if (offlineSaved) ACTION_REMOVE_OFFLINE else ACTION_SAVE_OFFLINE,
                title = getString(if (offlineSaved) R.string.offline_media_remove else R.string.offline_media_save),
                icon = if (offlineSaved) R.drawable.icon_delete else R.drawable.icon_save,
                danger = offlineSaved,
            ))
            if (ordinaryCached) add(M3ContextMenu.Item(
                id = ACTION_REMOVE_CACHE,
                title = getString(R.string.file_remove_from_cache),
                icon = R.drawable.icon_delete,
                danger = true,
            ))
        }
        M3ContextMenu.show(
            anchor = anchor,
            items = items,
            alignEnd = true,
            onItemSelected = { item ->
                when (item.id) {
                    ACTION_REMOVE_CACHE -> { deleteFromCacheAndClose(); true }
                    ACTION_SAVE_OFFLINE -> saveOffline()
                    ACTION_REMOVE_OFFLINE -> removeOffline()
                    else -> false
                }
            },
        )
    }

    private fun saveOffline(): Boolean {
        val scope = CacheScope.from(GlobalParam(this))?.id
        val context = applicationContext
        val gateway = fileMediaGateway
        val model = viewModel
        val (id, origin, name) = Triple(fileId, originServer, fileName)
        launchSave(ACTION_SAVE_OFFLINE) {
            val outcome = OfflineMediaActions.save(
                context, gateway, scope, id, name,
                originServer = origin,
                download = { if (model.stream != null) model.awaitFile() else gateway.download(id, origin) },
            )
            when (outcome) {
                OfflineMediaSaveOutcome.SAVED, OfflineMediaSaveOutcome.ALREADY_SAVED -> R.string.offline_media_saved
                OfflineMediaSaveOutcome.LIMIT_EXCEEDED -> R.string.offline_media_limit_reached
                OfflineMediaSaveOutcome.NOT_AVAILABLE, OfflineMediaSaveOutcome.SCOPE_CHANGED -> R.string.offline_media_save_failed
            }
        }
        return true
    }

    /** A repeated tap joins the running save; [block] must not capture this activity. */
    private fun launchSave(action: Int, block: suspend () -> Int) {
        val waitsForFile = viewModel.stream?.let { it.state.value !is VideoStreamState.Ready } == true
        if (viewModel.launchSave(action, block) && waitsForFile) {
            Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeOffline(): Boolean {
        val scope = CacheScope.from(GlobalParam(this))?.id
        lifecycleScope.launch {
            val removed = OfflineMediaActions.remove(scope, cacheKey)
            Toast.makeText(
                this@MediaViewerActivity,
                if (removed) R.string.offline_media_removed else R.string.offline_media_save_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
        return true
    }

    private fun deleteFromCacheAndClose() {
        player?.stop()
        player?.release()
        player = null
        FileCache.deleteFile(cacheKey)
        Toast.makeText(this, R.string.file_removed_from_cache, Toast.LENGTH_SHORT).show()
        setResult(RESULT_CACHE_DELETED)
        finish()
    }

    private fun saveToDownloads() {
        val displayName = fileName.ifBlank {
            getString(R.string.media_default_video_filename, System.currentTimeMillis())
        }
        val context = applicationContext
        val key = cacheKey
        val model = viewModel
        launchSave(ACTION_SAVE_TO_DOWNLOADS) {
            val saved = withContext(Dispatchers.IO) {
                val file = FileCache.getFile(key) ?: FileCache.getTransientFile(key) ?: model.awaitFile()
                file != null && FileSaveUtils.saveToDownloads(context, file, displayName)
            }
            if (saved) R.string.file_saved_to_downloads else R.string.file_save_failed
        }
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSec = ms / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        return "%d:%02d".format(min, sec)
    }

    override fun onDestroy() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        progressUpdateJob?.cancel()
        player?.release()
        player = null
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        if (AppLockGate.isDeferredCreate(this)) return
        player?.pause()
    }

}
