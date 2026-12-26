package com.barkfluff.client.audio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.barkfluff.client.ChatActivity
import com.barkfluff.client.R

@dagger.hilt.android.AndroidEntryPoint
class VoicePlaybackService : MediaSessionService() {
    @javax.inject.Inject lateinit var playback: AudioPlayback
    private var lyricJob: Job? = null
    private var session: MediaSession? = null
    private var earpiece: VoiceEarpieceController? = null

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(SPEAKER_AUDIO_ATTRIBUTES, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady && !playback.playbackAllowed) player.pause()
            }
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                // Transient focus loss must not unexpectedly restart spoken messages.
                if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) player.pause()
            }
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                val item = player.currentMediaItem ?: return
                if (item.mediaMetadata.extras?.getBoolean("is_voice") != false) return
                lyricJob?.cancel()
                lyricJob = CoroutineScope(Dispatchers.Main.immediate).launch {
                    val lines = kotlinx.coroutines.withContext(Dispatchers.Default) { embeddedLyrics(tracks) }
                    if (player.currentMediaItem == item) playback.lyrics.value = item.mediaId to lines
                }
            }
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                lyricJob?.cancel()
                playback.lyrics.value = null
                val extras = mediaItem?.mediaMetadata?.extras ?: return
                val intent = ChatActivity.voiceMessageIntent(this@VoicePlaybackService,
                    extras.getString("chat_id").orEmpty(), extras.getString("chat_title").orEmpty(), extras.getLong("message_id"),
                    extras.getBoolean("is_group_chat"), extras.getLong("other_user_id"))
                session?.setSessionActivity(PendingIntent.getActivity(this@VoicePlaybackService, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            }
        })
        earpiece = VoiceEarpieceController(this, player)
        session = MediaSession.Builder(this, player).build()
        setMediaNotificationProvider(androidx.media3.session.DefaultMediaNotificationProvider.Builder(this)
            .setChannelId("voice_playback")
            .setChannelName(R.string.voice_playback_channel)
            .build())
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        session.takeIf { controllerInfo.packageName == packageName || controllerInfo.isTrusted }

    override fun onDestroy() {
        lyricJob?.cancel()
        playback.lyrics.value = null
        earpiece?.release()
        earpiece = null
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}
