package com.barkfluff.client.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.LoginActivity
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceEarpieceRouteTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext.applicationContext
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private lateinit var scenario: ActivityScenario<LoginActivity>
    private lateinit var file: File
    private lateinit var player: ExoPlayer
    private lateinit var sink: DefaultAudioSink
    @Volatile private var audioStarts = 0

    @Before
    fun setUp() {
        file = File.createTempFile("earpiece-route", ".ogg", context.cacheDir)
        instrumentation.context.assets.open("voice_playback.ogg").use { input -> file.outputStream().use { input.copyTo(it) } }
        scenario = ActivityScenario.launch(LoginActivity::class.java)
        main {
            val renderers = object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): DefaultAudioSink {
                    sink = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams) as DefaultAudioSink
                    return sink
                }
            }
            player = ExoPlayer.Builder(context, renderers).setAudioAttributes(SPEAKER_AUDIO_ATTRIBUTES, true).build()
            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                    audioStarts++
                }
            })
            val metadata = MediaMetadata.Builder().setExtras(Bundle().apply { putBoolean("is_voice", true) }).build()
            player.setMediaItem(MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaMetadata(metadata).build())
            player.prepare()
            player.play()
        }
        await { player.isPlaying && player.duration > 0L }
    }

    @After
    fun tearDown() {
        if (::player.isInitialized) main { player.release() }
        if (::scenario.isInitialized) scenario.close()
        file.delete()
    }

    @Test
    fun routeChangeKeepsPositionAndSpeed() {
        main { player.setPlaybackSpeed(2f); player.seekTo(2_000L) }
        await { player.isPlaying && player.currentPosition > 2_500L }
        main {
            val before = player.currentPosition
            player.setEarpieceRoute(true)
            assertEquals(before - 500L, player.currentPosition)
        }
        await { player.isPlaying && player.currentPosition > 3_000L }
        main {
            assertEquals(2f, player.playbackParameters.speed, 0f)
            val before = player.currentPosition
            player.setEarpieceRoute(false)
            assertEquals(before - 1L, player.currentPosition)
            assertTrue(player.playWhenReady)
        }
        await { player.isPlaying && player.currentPosition > 3_500L }
        main { assertEquals(2f, player.playbackParameters.speed, 0f) }
    }

    @Test
    fun deniedFocusPausesAndRestoresPositionBeforeRewind() {
        assumeTrue(audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        main { player.seekTo(2_000L) }
        await { player.isPlaying && player.currentPosition > 2_300L }
        var original = 0L
        main {
            val controller = VoiceEarpieceController(context, player)
            try {
                original = player.currentPosition
                var requested = false
                controller.enter { requested = true; false }
                assertTrue(requested)
                assertFalse(player.playWhenReady)
                assertEquals(SPEAKER_AUDIO_ATTRIBUTES, player.audioAttributes)
            } finally {
                controller.release()
            }
        }
        await { player.playbackState == Player.STATE_READY }
        main {
            assertFalse(player.playWhenReady)
            assertEquals(original.toDouble(), player.currentPosition.toDouble(), 5.0)
        }
    }

    @Test
    fun pausedExitKeepsPositionAndDoesNotResume() {
        main { player.setEarpieceRoute(true); player.seekTo(2_000L) }
        await { player.isPlaying && player.currentPosition > 2_300L }
        var paused = 0L
        main { player.pause(); paused = player.currentPosition; player.setEarpieceRoute(false) }
        await { player.playbackState == Player.STATE_READY }
        main {
            assertFalse(player.playWhenReady)
            assertEquals(Player.STATE_READY, player.playbackState)
            assertEquals(paused.toDouble(), player.currentPosition.toDouble(), 5.0)
        }
    }

    @Test
    fun routeChangeNearEndDoesNotEndEarlyOrLoseTail() {
        main { player.seekTo(player.duration - 400L) }
        await { player.isPlaying && player.currentPosition > player.duration - 280L }
        var target = 0L
        main {
            target = player.currentPosition - 500L
            player.setEarpieceRoute(true)
            assertEquals(target, player.currentPosition)
        }
        await { player.isPlaying && player.currentPosition > target }
        await { player.currentPosition > player.duration - 280L }
        var paused = 0L
        main {
            assertEquals(Player.STATE_READY, player.playbackState)
            player.pause()
            paused = player.currentPosition
            player.setEarpieceRoute(false)
        }
        await { player.playbackState == Player.STATE_READY }
        var startsBeforeResume = 0
        main {
            assertEquals(Player.STATE_READY, player.playbackState)
            assertEquals(paused.toDouble(), player.currentPosition.toDouble(), 5.0)
            startsBeforeResume = audioStarts
            player.play()
        }
        await { player.playbackState == Player.STATE_ENDED }
        assertTrue("The tail must be rendered, not skipped silently", audioStarts > startsBeforeResume)
    }

    @Test
    fun endedPlayerStaysEnded() {
        main { player.seekTo(player.duration - 100L) }
        await { player.playbackState == Player.STATE_ENDED }
        main { player.pause(); player.setEarpieceRoute(true); player.setEarpieceRoute(false) }
        instrumentation.waitForIdleSync()
        main { assertEquals(Player.STATE_ENDED, player.playbackState) }
    }

    @Test
    fun playerHandlesAudioFocusAgainAfterReturn() {
        main { player.setEarpieceRoute(true); player.setEarpieceRoute(false) }
        await { player.isPlaying }
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setOnAudioFocusChangeListener { }.build()
        main { assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audioManager.requestAudioFocus(focus)) }
        try {
            await { player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS }
        } finally {
            audioManager.abandonAudioFocusRequest(focus)
        }
    }

    @Test
    fun earpieceRouteReachesBuiltInEarpiece() {
        assumeTrue(audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        // Media3 1.3.1 не открывает AudioTrack наружу. Проверяем маршрут именно нашего трека без системных разрешений.
        val field = DefaultAudioSink::class.java.getDeclaredField("audioTrack").apply { isAccessible = true }
        fun output(): Int? = (field.get(sink) as? android.media.AudioTrack)?.routedDevice?.type
        await { player.isPlaying && output() != null }
        var initial: Int? = null
        main {
            initial = output()
            assertNotEquals(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, initial)
            player.setEarpieceRoute(true)
        }
        await { player.isPlaying && output() == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
        main { player.setEarpieceRoute(false) }
        await { player.isPlaying && output() == initial }
    }

    private fun main(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun await(condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000L
        var ready = false
        while (!ready) {
            main { ready = condition() }
            if (!ready && android.os.SystemClock.elapsedRealtime() >= deadline) throw AssertionError("Timed out waiting for player state")
            if (!ready) Thread.sleep(10L)
        }
    }
}
