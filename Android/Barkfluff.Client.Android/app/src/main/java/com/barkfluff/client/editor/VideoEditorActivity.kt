package com.barkfluff.client.editor

import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.DeferredCreateTeardown

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ActivityVideoEditorBinding
import com.barkfluff.client.databinding.PageVideoEditorBinding

/**
 * Редактор видео: ViewPager2 по списку URI видео + общий ExoPlayer на activity, привязываемый
 * к активной странице. Под видео — таймлайн обрезки и тогл сжатия 480p.
 *
 * Передаёт результат обратно в caller (ImagePickerBottomSheet) аналогично MediaEditorActivity.
 */
class VideoEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVideoEditorBinding
    private lateinit var adapter: PagerAdapter

    private val allUris = mutableListOf<Uri>()
    private val selectedUris = mutableListOf<Uri>()
    private var restoredPage = 0
    private var restoredPlaybackPositionMs = 0L
    private var restorePlaybackPosition = false
    private var restoredPlaybackUri: Uri? = null
    private var boundUri: Uri? = null
    private val failedUris = mutableSetOf<Uri>()

    private var player: ExoPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val playPositionTicker: Runnable = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && p.isPlaying) {
                binding.trimmer.setPlayPosition(p.currentPosition)
            }
            mainHandler.postDelayed(this, 250)
        }
    }

    companion object {
        const val EXTRA_ALL_URIS = "all_uris"
        const val EXTRA_START_URI = "start_uri"
        const val EXTRA_PRESELECTED_URIS = "preselected_uris"
        const val EXTRA_CAPTION = "caption"
        const val EXTRA_RESULT_URIS = "result_uris"
        const val EXTRA_RESULT_CAPTION = "result_caption"
        const val EXTRA_RESULT_SEND = "result_send"
        private const val STATE_ALL_URIS = "video_editor_all_uris"
        private const val STATE_SELECTED_URIS = "video_editor_selected_uris"
        private const val STATE_PAGE = "video_editor_page"
        private const val STATE_CAPTION = "video_editor_caption"
        private const val STATE_PLAY_POSITION = "video_editor_play_position"
        private const val STATE_SPECS = "video_editor_specs"

        fun newIntent(
            context: Context,
            allUris: List<Uri>,
            startUri: Uri,
            preselected: List<Uri>,
            caption: String
        ): Intent {
            return Intent(context, VideoEditorActivity::class.java).apply {
                putParcelableArrayListExtra(EXTRA_ALL_URIS, ArrayList(allUris))
                putExtra(EXTRA_START_URI, startUri)
                putParcelableArrayListExtra(EXTRA_PRESELECTED_URIS, ArrayList(preselected))
                putExtra(EXTRA_CAPTION, caption)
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
        binding = ActivityVideoEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)

        restorePlaybackPosition = savedInstanceState != null
        restoredPlaybackPositionMs = savedInstanceState?.getLong(STATE_PLAY_POSITION) ?: 0L
        restoredPage = savedInstanceState?.getInt(STATE_PAGE) ?: 0
        savedInstanceState?.getParcelableArrayList<Bundle>(STATE_SPECS)
            ?.mapNotNull(::videoSpecFromState)
            ?.let(VideoEditCache::restore)
        readIntent(savedInstanceState)
        applyInsets()
        setupPlayer()
        setupViewPager()
        setupTopBar()
        setupBottomBar()
        setupTrimmerControls()
        setupCompressSwitch()
        setupBackPress()
    }

    private fun readIntent(savedInstanceState: Bundle?) {
        val all: ArrayList<Uri>? = savedInstanceState?.getParcelableArrayList(STATE_ALL_URIS)
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(EXTRA_ALL_URIS, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(EXTRA_ALL_URIS)
        }
        val pre: ArrayList<Uri>? = savedInstanceState?.getParcelableArrayList(STATE_SELECTED_URIS)
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(EXTRA_PRESELECTED_URIS, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(EXTRA_PRESELECTED_URIS)
        }
        val start: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_START_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_START_URI)
        }

        if (all == null || all.isEmpty() || start == null) {
            finish()
            return
        }
        allUris.addAll(all)
        pre?.let { selectedUris.addAll(it) }
        if (savedInstanceState == null && !selectedUris.contains(start)) selectedUris.add(start)

        binding.captionEditText.setText(
            savedInstanceState?.getString(STATE_CAPTION) ?: intent.getStringExtra(EXTRA_CAPTION).orEmpty(),
        )
        if (savedInstanceState != null && allUris.isNotEmpty()) {
            restoredPage = restoredPage.coerceIn(0, allUris.lastIndex)
            restoredPlaybackUri = allUris.getOrNull(restoredPage)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!this::binding.isInitialized) {
            super.onSaveInstanceState(outState)
            return
        }
        outState.putParcelableArrayList(STATE_ALL_URIS, ArrayList(allUris))
        outState.putParcelableArrayList(STATE_SELECTED_URIS, ArrayList(selectedUris))
        outState.putInt(STATE_PAGE, binding.viewPager.currentItem)
        outState.putString(STATE_CAPTION, binding.captionEditText.text?.toString().orEmpty())
        outState.putLong(STATE_PLAY_POSITION, player?.currentPosition ?: 0L)
        outState.putParcelableArrayList(STATE_SPECS, ArrayList(VideoEditCache.snapshot().map(::videoSpecToState)))
        super.onSaveInstanceState(outState)
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            binding.topBar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                updateMargins(top = sysBars.top)
            }
            binding.bottomBar.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                updateMargins(bottom = maxOf(ime, sysBars.bottom))
            }
            insets
        }
    }

    private fun setupPlayer() {
        player = ExoPlayer.Builder(this).build()
    }

    private fun setupViewPager() {
        adapter = PagerAdapter(allUris)
        binding.viewPager.adapter = adapter
        binding.viewPager.offscreenPageLimit = 1

        val start: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_START_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_START_URI)
        }
        val idx = if (restorePlaybackPosition) restoredPage else start?.let { allUris.indexOf(it) } ?: 0
        binding.viewPager.setCurrentItem(idx.coerceAtLeast(0), false)

        binding.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (restoredPlaybackUri != allUris.getOrNull(position)) {
                    restorePlaybackPosition = false
                }
                bindPlayerToPage(position)
                updateTopBar()
            }
        })

        binding.viewPager.post { bindPlayerToPage(binding.viewPager.currentItem) }
        updateTopBar()
    }

    private fun bindPlayerToPage(position: Int) {
        val uri = allUris.getOrNull(position) ?: return
        val rv = binding.viewPager.getChildAt(0) as? RecyclerView ?: return
        val vh = rv.findViewHolderForAdapterPosition(position) as? PagerAdapter.PageVh
        val p = player ?: return
        vh?.binding?.playerView?.player = p

        if (boundUri == uri) {
            updateTopBar()
            return
        }
        boundUri = uri

        val spec = VideoEditCache.get(uri) ?: EditedVideoSpec(uri = uri)
        binding.compress480pSwitch.setOnCheckedChangeListener(null)
        binding.compress480pSwitch.isChecked = spec.compressTo480p
        binding.compress480pSwitch.setOnCheckedChangeListener { _, checked ->
            val cur = VideoEditCache.get(uri) ?: EditedVideoSpec(uri = uri)
            VideoEditCache.put(cur.copy(compressTo480p = checked))
        }

        val mediaItemBuilder = MediaItem.Builder().setUri(uri)
        if (spec.trimStartMs > 0 || spec.trimEndMs > 0) {
            val clip = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(spec.trimStartMs.coerceAtLeast(0))
            if (spec.trimEndMs > 0) clip.setEndPositionMs(spec.trimEndMs)
            mediaItemBuilder.setClippingConfiguration(clip.build())
        }
        p.setMediaItem(mediaItemBuilder.build())
        p.prepare()
        p.playWhenReady = !restorePlaybackPosition

        // Установим продолжительность в trimmer когда плеер прочитает метаданные
        p.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == androidx.media3.common.Player.STATE_READY) {
                    val duration = p.duration.coerceAtLeast(0L)
                    val restoredSpec = VideoEditCache.get(uri) ?: EditedVideoSpec(uri = uri)
                    binding.trimmer.setVideo(
                        uri,
                        duration,
                        startMs = restoredSpec.trimStartMs,
                        endMs = restoredSpec.trimEndMs,
                    )
                    if (restorePlaybackPosition && restoredPlaybackUri == uri) {
                        p.seekTo(restoredPlaybackPositionMs.coerceIn(0L, duration))
                        p.playWhenReady = false
                        restorePlaybackPosition = false
                    }
                    // НЕ записываем trimEndMs=duration в кеш — оставляем -1 чтобы Transformer
                    // не пытался клиппить до конца файла (frame-drift в последней секунде).
                    p.removeListener(this)
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                if (failedUris.add(uri)) {
                    Toast.makeText(this@VideoEditorActivity, R.string.media_load_failed, Toast.LENGTH_LONG).show()
                }
                p.removeListener(this)
            }
        })
    }

    private fun setupTopBar() {
        binding.closeButton.setOnClickListener { finishWithResult(send = false) }
        binding.checkboxTouchTarget.setOnClickListener { toggleCurrentSelection() }
    }

    private fun setupBottomBar() {
        binding.sendButton.setOnClickListener { finishWithResult(send = true) }
    }

    private fun setupTrimmerControls() {
        binding.trimmer.onRangeChanged = { startMs, endMs ->
            currentUri()?.let { uri ->
                val cur = VideoEditCache.get(uri) ?: EditedVideoSpec(uri = uri)
                val total = binding.trimmer.totalDurationMs()
                val isFullRange = startMs <= 0 && (total <= 0 || endMs >= total - 50)
                val newSpec = if (isFullRange) {
                    cur.copy(trimStartMs = 0L, trimEndMs = -1L)
                } else {
                    cur.copy(trimStartMs = startMs, trimEndMs = endMs)
                }
                VideoEditCache.put(newSpec)
            }
        }
        binding.trimmer.onSeekRequested = { timeMs ->
            player?.seekTo(timeMs)
        }
    }

    private fun setupCompressSwitch() {
        // обновляется при page change
    }

    private fun setupBackPress() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finishWithResult(send = false)
            }
        })
    }

    private fun toggleCurrentSelection() {
        val uri = currentUri() ?: return
        if (selectedUris.contains(uri)) {
            if (selectedUris.size <= 1) return
            selectedUris.remove(uri)
        } else {
            selectedUris.add(uri)
        }
        updateTopBar()
    }

    private fun updateTopBar() {
        val uri = currentUri()
        val pos = binding.viewPager.currentItem + 1
        binding.counterText.text = getString(R.string.media_counter, pos, allUris.size)

        val idx = uri?.let { selectedUris.indexOf(it) } ?: -1
        binding.checkboxTouchTarget.contentDescription = getString(
            if (idx >= 0) R.string.cd_media_deselect else R.string.cd_media_select,
            getString(R.string.media_video_label)
        )
        if (idx >= 0) {
            binding.selectionIndicator.setBackgroundResource(R.drawable.selection_indicator_selected_background)
            binding.checkIcon.visibility = View.GONE
            binding.selectionNumber.visibility = View.VISIBLE
            binding.selectionNumber.text = (idx + 1).toString()
        } else {
            binding.selectionIndicator.setBackgroundResource(R.drawable.selection_indicator_background)
            binding.checkIcon.visibility = View.GONE
            binding.selectionNumber.visibility = View.GONE
        }
    }

    private fun currentUri(): Uri? = allUris.getOrNull(binding.viewPager.currentItem)

    private fun videoSpecToState(spec: EditedVideoSpec): Bundle = Bundle().apply {
        putString("uri", spec.uri.toString())
        putLong("trim_start_ms", spec.trimStartMs)
        putLong("trim_end_ms", spec.trimEndMs)
        putBoolean("compress_to_480p", spec.compressTo480p)
    }

    private fun videoSpecFromState(state: Bundle): EditedVideoSpec? =
        state.getString("uri")?.let(Uri::parse)?.let { uri ->
            EditedVideoSpec(
                uri = uri,
                trimStartMs = state.getLong("trim_start_ms"),
                trimEndMs = state.getLong("trim_end_ms", -1L),
                compressTo480p = state.getBoolean("compress_to_480p", true),
            )
        }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        mainHandler.post(playPositionTicker)
    }

    override fun onPause() {
        super.onPause()
        if (AppLockGate.isDeferredCreate(this)) return
        mainHandler.removeCallbacks(playPositionTicker)
        player?.pause()
    }

    override fun onDestroy() {
        DeferredCreateTeardown.run(
            isDeferredCreate = { AppLockGate.isDeferredCreate(this) },
            superOnDestroy = { super.onDestroy() },
            cleanup = {
                mainHandler.removeCallbacks(playPositionTicker)
                player?.release()
                player = null
            },
        )
    }

    private fun finishWithResult(send: Boolean) {
        val data = Intent().apply {
            putParcelableArrayListExtra(EXTRA_RESULT_URIS, ArrayList(selectedUris))
            putExtra(EXTRA_RESULT_CAPTION, binding.captionEditText.text.toString())
            putExtra(EXTRA_RESULT_SEND, send)
        }
        setResult(RESULT_OK, data)
        finish()
    }

    private class PagerAdapter(private val uris: List<Uri>) :
        RecyclerView.Adapter<PagerAdapter.PageVh>() {

        class PageVh(val binding: PageVideoEditorBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVh {
            val b = PageVideoEditorBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return PageVh(b)
        }

        override fun getItemCount(): Int = uris.size
        override fun onBindViewHolder(holder: PageVh, position: Int) {
            // Player привязывается из активити через bindPlayerToPage — здесь nothing.
        }

        override fun onViewRecycled(holder: PageVh) {
            super.onViewRecycled(holder)
            holder.binding.playerView.player = null
        }
    }
}
