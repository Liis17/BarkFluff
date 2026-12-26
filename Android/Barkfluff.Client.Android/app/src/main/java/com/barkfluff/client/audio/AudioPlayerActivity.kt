package com.barkfluff.client.audio

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.barkfluff.client.ChatActivity
import com.barkfluff.client.R
import com.barkfluff.client.databinding.MediaPlaybackAudioBinding
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.voice.VoicePlaybackSpeed
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@AndroidEntryPoint
class AudioPlayerActivity : AppCompatActivity() {
    @Inject lateinit var playback: AudioPlayback
    private lateinit var ui: MediaPlaybackAudioBinding
    private var seeking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        super.onCreate(AppLockGate.restoreDeferredSavedState(this, savedInstanceState))
        ui = MediaPlaybackAudioBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.back.setOnClickListener { finish() }
        ui.settings.setOnClickListener { PlaybackPreferences(this).show(this) }
        ui.source.setOnClickListener {
            val track = playback.state.value.track ?: return@setOnClickListener
            startActivity(ChatActivity.voiceMessageIntent(this, track.chatId, track.chatTitle,
                track.messageId, track.isGroupChat, track.otherUserId))
            finish()
        }
        ui.play.setOnClickListener {
            if (playback.state.value.isPlaying) playback.pause() else playback.resume()
        }
        ui.voiceSpeed.setOnClickListener { playback.cycleSpeed() }
        ui.rewind.setOnClickListener { playback.seekTo(playback.state.value.positionMillis - 10000) }
        ui.forward.setOnClickListener { playback.seekTo(playback.state.value.positionMillis + 10000) }
        ui.timeline.setOnSeekBarChangeListener(object : SeekListener() {
            override fun onStartTrackingTouch(bar: SeekBar) { seeking = true }
            override fun onStopTrackingTouch(bar: SeekBar) { seeking = false }
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) playback.seekTo(playback.state.value.durationMillis * progress / bar.max)
            }
        })
        val (speed, pitch) = playback.musicParameters()
        ui.speed.progress = (speed * 20).toInt()
        ui.pitch.progress = (pitch * 20).toInt()
        val adjust = object : SeekListener() {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                playback.adjustMusic(ui.speed.progress / 20f, ui.pitch.progress / 20f)
                updateLabels()
            }
        }
        ui.speed.setOnSeekBarChangeListener(adjust)
        ui.pitch.setOnSeekBarChangeListener(adjust)
        ui.reset.setOnClickListener { ui.speed.progress = 20; ui.pitch.progress = 20 }
        updateLabels()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    playback.state.map { it.track }.distinctUntilChanged().collectLatest { track ->
                        if (track == null) finish() else showTrack(track)
                    }
                }
                playback.state.combine(playback.lyrics) { state, lyrics ->
                    state to lyrics?.takeIf { it.first == state.track?.fileId }?.second?.atPosition(state.positionMillis)
                }.collect { (state, line) ->
                    ui.lyric.isVisible = !line.isNullOrBlank()
                    if (ui.lyric.text != line) ui.lyric.text = line
                    ui.play.setImageResource(if (state.isPlaying) R.drawable.icon_pause else R.drawable.icon_play)
                    ui.play.contentDescription = getString(if (state.isPlaying) R.string.cd_pause else R.string.cd_play)
                    ui.voiceSpeed.text = VoicePlaybackSpeed.label(this@AudioPlayerActivity, state.speed)
                    ui.time.text = if (state.hasError) getString(R.string.voice_player_error)
                        else getString(R.string.audio_position, time(state.positionMillis), time(state.durationMillis))
                    if (!seeking) ui.timeline.progress =
                        (state.positionMillis * ui.timeline.max / state.durationMillis.coerceAtLeast(1)).toInt()
                }
            }
        }
    }

    private fun updateLabels() {
        ui.speedLabel.text = getString(R.string.media_speed, VoicePlaybackSpeed.label(this, ui.speed.progress / 20f))
        ui.pitchLabel.text = getString(R.string.media_pitch, VoicePlaybackSpeed.label(this, ui.pitch.progress / 20f))
    }

    private fun time(ms: Long) = getString(R.string.voice_record_timer_format, ms / 60000, ms / 1000 % 60)

    private suspend fun showTrack(track: AudioTrack) {
        ui.music.isVisible = !track.isVoice
        ui.voiceSpeed.isVisible = track.isVoice
        ui.source.isVisible = track.chatId.isNotBlank() && track.messageId > 0
        ui.title.text = track.senderName.ifBlank { getString(if (track.isVoice) R.string.voice_playback_title else R.string.attachment_file) }
        ui.artist.text = track.chatTitle
        ui.cover.setImageResource(R.drawable.media_playback_cover)
        ui.root.setBackgroundColor(Color.rgb(27, 32, 44))
        if (track.isVoice) return
        val file = playback.selectedFile(track) ?: return
        val info = withContext(Dispatchers.IO) { readTrack(file) } ?: return
        info.title?.takeIf { it.isNotBlank() }?.let { ui.title.text = it }
        info.artist?.takeIf { it.isNotBlank() }?.let { ui.artist.text = it }
        info.cover?.let {
            ui.cover.setImageBitmap(it)
            val sample = Bitmap.createScaledBitmap(it, 1, 1, true).getPixel(0, 0)
            ui.root.setBackgroundColor(ColorUtils.blendARGB(sample or Color.BLACK, Color.BLACK, 0.62f))
        }
    }

    private abstract class SeekListener : SeekBar.OnSeekBarChangeListener {
        override fun onStartTrackingTouch(bar: SeekBar) = Unit
        override fun onStopTrackingTouch(bar: SeekBar) = Unit
    }
}

private data class TrackInfo(val title: String?, val artist: String?, val cover: Bitmap?)

private fun readTrack(file: File): TrackInfo? = runCatching {
    MediaMetadataRetriever().use { reader ->
        reader.setDataSource(file.absolutePath)
        val cover = reader.embeddedPicture?.takeIf { it.size <= 8 * 1024 * 1024 }?.let { data ->
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            options.inJustDecodeBounds = false
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1024) {
                options.inSampleSize *= 2
            }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
        }
        TrackInfo(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST), cover)
    }
}.getOrNull()
