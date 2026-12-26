package com.barkfluff.client.audio

import android.content.ComponentName
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.ChatActivity
import com.barkfluff.client.ChatViewModel
import com.barkfluff.client.LoginActivity
import com.barkfluff.client.R
import com.barkfluff.client.voice.VoicePlaybackSpeed
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioPlaybackTest {
    @Test
    fun lockedScreenPlaybackKeepsMediaNotificationAndSystemControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as BarkFluffApplication
        val playback = app.audioPlayback
        val power = app.getSystemService(android.os.PowerManager::class.java)
        val notifications = app.getSystemService(android.app.NotificationManager::class.java)
        val file = File.createTempFile("playback-lock", ".ogg", app.cacheDir)
        instrumentation.context.assets.open("voice_playback.ogg").use { input -> file.outputStream().use { input.copyTo(it) } }
        val scenario = ActivityScenario.launch(LoginActivity::class.java)
        fun shell(command: String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
        }
        try {
            instrumentation.runOnMainSync { playback.play(AudioTrack("locked-voice", senderName = "Sender"), file) }
            await { playback.state.value.isPlaying && notifications.activeNotifications.any { it.notification.category == android.app.Notification.CATEGORY_TRANSPORT } }
            val notification = notifications.activeNotifications.first { it.notification.category == android.app.Notification.CATEGORY_TRANSPORT }.notification
            assertEquals("Sender", notification.extras.getString(android.app.Notification.EXTRA_TITLE))
            @Suppress("DEPRECATION")
            val token = requireNotNull(notification.extras.getParcelable<android.media.session.MediaSession.Token>(android.app.Notification.EXTRA_MEDIA_SESSION))
            val system = android.media.session.MediaController(app, token)
            scenario.moveToState(Lifecycle.State.CREATED)
            shell("input keyevent KEYCODE_SLEEP")
            await { !power.isInteractive }
            val lockedPosition = playback.state.value.positionMillis
            await { playback.state.value.positionMillis > lockedPosition + 500L }
            system.transportControls.pause()
            await { !playback.state.value.isPlaying }
            system.transportControls.seekTo(4_000L)
            await { playback.state.value.positionMillis >= 4_000L }
            system.transportControls.play()
            await { playback.state.value.isPlaying }
            assertFalse(power.isInteractive)
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            instrumentation.runOnMainSync { playback.stop() }
            scenario.close()
            file.delete()
        }
    }

    @Test
    fun miniPlayerOpensAnchoredGroupMessageWithoutStoppingPlayback() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as BarkFluffApplication
        val playback = app.audioPlayback
        val file = File.createTempFile("playback-source", ".ogg", app.cacheDir)
        instrumentation.context.assets.open("voice_playback.ogg").use { input -> file.outputStream().use { input.copyTo(it) } }
        val scenario = ActivityScenario.launch(LoginActivity::class.java)
        val monitor = instrumentation.addMonitor(ChatActivity::class.java.name, null, false)
        var source: ChatActivity? = null
        try {
            instrumentation.runOnMainSync {
                playback.play(AudioTrack("group-voice", "voice-source-group", "Group", "Sender", 77L, isGroupChat = true), file)
            }
            await { playback.state.value.isPlaying && playback.state.value.track?.isGroupChat == true }
            scenario.onActivity { it.findViewById<View>(R.id.miniSource).performLongClick() }
            source = monitor.waitForActivityWithTimeout(10_000L) as? ChatActivity
            assertNotNull("The mini-player must open its source", source)
            instrumentation.runOnMainSync {
                val state = ViewModelProvider(requireNotNull(source))[ChatViewModel::class.java].state.value
                assertTrue(state.isGroupChat)
                // This offline test has no message 77; navigation may already report it
                // missing. Verify the actual launched source intent, before that fallback.
                assertEquals(77L, requireNotNull(source).intent.getLongExtra(ChatActivity.EXTRA_TARGET_MESSAGE_ID, 0L))
            }
            assertTrue(playback.state.value.isPlaying)
        } finally {
            instrumentation.runOnMainSync { source?.finish(); playback.stop() }
            instrumentation.removeMonitor(monitor)
            scenario.close()
            file.delete()
        }
    }

    @Test
    fun sessionControlsSpeedPausedPositionAndBackgroundShareOnePlayer() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as BarkFluffApplication
        val playback = app.audioPlayback
        val preferences = app.getSharedPreferences("voice_playback", 0)
        val previousSpeed = VoicePlaybackSpeed.read(app)
        val file = File.createTempFile("playback-test", ".ogg", app.cacheDir)
        instrumentation.context.assets.open("voice_playback.ogg").use { source -> file.outputStream().use(source::copyTo) }
        var controller: MediaController? = null
        val scenario = ActivityScenario.launch(LoginActivity::class.java)
        try {
            scenario.onActivity { it.setShowWhenLocked(true) }
            instrumentation.runOnMainSync {
                preferences.edit().putFloat("speed", 1f).commit()
                playback.play(AudioTrack("test-voice", senderName = "Sender"), file)
            }
            await { playback.state.value.isPlaying && playback.state.value.durationMillis > 0L }
            val future = arrayOfNulls<com.google.common.util.concurrent.ListenableFuture<MediaController>>(1)
            instrumentation.runOnMainSync {
                future[0] = MediaController.Builder(app, SessionToken(app, ComponentName(app, VoicePlaybackService::class.java))).buildAsync()
            }
            controller = future[0]!!.get(10L, TimeUnit.SECONDS)
            val system = controller
            instrumentation.runOnMainSync { system.pause(); system.seekTo(4_000L) }
            await { !playback.state.value.isPlaying && playback.state.value.positionMillis >= 4_000L }
            val paused = playback.state.value.positionMillis
            Thread.sleep(400L)
            assertEquals(paused, playback.state.value.positionMillis)

            instrumentation.runOnMainSync { playback.cycleSpeed() }
            await { playback.state.value.speed == 1.5f }
            awaitMain { system.playbackParameters.speed == 1.5f }
            instrumentation.runOnMainSync {
                assertEquals(1.5f, system.playbackParameters.speed, 0f)
                assertEquals(1f, system.playbackParameters.pitch, 0f)
            }
            // The preview uses the same stored choice; its changes must reach the session too.
            instrumentation.runOnMainSync { VoicePlaybackSpeed.cycle(app) }
            await { playback.state.value.speed == 2f }
            awaitMain { system.playbackParameters.speed == 2f }
            instrumentation.runOnMainSync { assertEquals(2f, system.playbackParameters.speed, 0f); system.play() }
            await {
                if (!playback.state.value.isPlaying) return@await false
                var laidOut = false
                scenario.onActivity { activity ->
                    val button = activity.findViewById<View>(R.id.miniPlay)
                    laidOut = button.isLaidOut && !button.isLayoutRequested
                }
                laidOut
            }
            scenario.onActivity { activity ->
                val button = activity.findViewById<View>(R.id.miniPlay)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.miniSender).visibility)
                assertTrue(button.height >= (48 * activity.resources.displayMetrics.density).toInt())
                val column = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
                assertTrue(column.getChildAt(1).top >= column.getChildAt(0).bottom)
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            val backgroundPosition = playback.state.value.positionMillis
            await { playback.state.value.positionMillis > backgroundPosition + 300L }
            assertTrue(playback.state.value.isPlaying)
            scenario.moveToState(Lifecycle.State.RESUMED)

            val audioManager = app.getSystemService(AudioManager::class.java)
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build())
                .setOnAudioFocusChangeListener { }
                .build()
            instrumentation.runOnMainSync { assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audioManager.requestAudioFocus(focus)) }
            await { !playback.state.value.isPlaying }
            instrumentation.runOnMainSync { audioManager.abandonAudioFocusRequest(focus) }
            Thread.sleep(400L)
            assertFalse(playback.state.value.isPlaying)
            instrumentation.runOnMainSync { playback.resume() }
            await { playback.state.value.isPlaying }
            instrumentation.runOnMainSync { playback.setRecordingActive(true); system.play() }
            await { !playback.state.value.isPlaying }
            instrumentation.runOnMainSync { playback.setRecordingActive(false) }
            assertFalse(playback.state.value.isPlaying)
        } finally {
            instrumentation.runOnMainSync { playback.setRecordingActive(false); playback.stop(); controller?.release(); preferences.edit().putFloat("speed", previousSpeed).commit() }
            scenario.close()
            file.delete()
        }
    }

    @Test
    fun queuePlaysNextVoicesWithTheScreenLocked() = withQueue { playback, app, voices, file, instrumentation ->
        val power = app.getSystemService(android.os.PowerManager::class.java)
        fun shell(command: String) {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
        }
        try {
            instrumentation.runOnMainSync { playback.play(voices[0], file, voices) }
            await { playback.state.value.isPlaying && playback.state.value.durationMillis > 0L }
            shell("input keyevent KEYCODE_SLEEP")
            await { !power.isInteractive }
            instrumentation.runOnMainSync { playback.seekTo(playback.state.value.durationMillis - 300L) }
            await { playback.state.value.track?.rowId == 2L && playback.state.value.isPlaying }
            instrumentation.runOnMainSync { playback.seekTo(playback.state.value.durationMillis - 300L) }
            await { playback.state.value.track?.rowId == 3L && playback.state.value.isPlaying }
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
        }
    }

    @Test
    fun pausedQueueDoesNotAdvanceUntilScrubToTheEndResumesIt() = withQueue { playback, _, voices, file, instrumentation ->
        instrumentation.runOnMainSync { playback.play(voices[0], file, voices) }
        await { playback.state.value.isPlaying && playback.state.value.durationMillis > 0L }
        instrumentation.runOnMainSync { playback.pause(); playback.seekTo(playback.state.value.durationMillis) }
        Thread.sleep(700L)
        assertEquals(1L, playback.state.value.track?.rowId)
        assertFalse(playback.state.value.isPlaying)

        instrumentation.runOnMainSync { playback.resume() }
        await { playback.state.value.track?.rowId == 2L && playback.state.value.isPlaying }
        instrumentation.runOnMainSync {
            playback.beginScrub()
            playback.seekTo(playback.state.value.durationMillis)
            playback.endScrub()
        }
        await { playback.state.value.track?.rowId == 3L && playback.state.value.isPlaying }
    }

    @Test
    fun resumeSingleKeepsPositionAndDropsChatQueue() = withQueue { playback, app, voices, file, instrumentation ->
        lateinit var future: com.google.common.util.concurrent.ListenableFuture<MediaController>
        instrumentation.runOnMainSync {
            playback.play(voices[0], file, voices)
            future = MediaController.Builder(app, SessionToken(app, ComponentName(app, VoicePlaybackService::class.java))).buildAsync()
        }
        val system = future.get(10L, TimeUnit.SECONDS)
        try {
            awaitMain { system.isPlaying && system.mediaItemCount == voices.size && playback.state.value.durationMillis > 0L }
            instrumentation.runOnMainSync { playback.pause(); playback.seekTo(4_000L) }
            awaitMain { !system.isPlaying && system.currentPosition >= 4_000L }

            instrumentation.runOnMainSync { playback.resumeSingle() }
            awaitMain { system.isPlaying && system.mediaItemCount == 1 }
            instrumentation.runOnMainSync {
                assertEquals(voices[0].fileId, system.currentMediaItem?.mediaId)
                assertTrue(system.currentPosition >= 4_000L)
                playback.updateQueue(voices[0].chatId) { error("Single playback must ignore chat updates") }
            }
        } finally {
            instrumentation.runOnMainSync { system.release() }
        }
    }

    @Test
    fun deletedVoiceLeavesTheQueueAndDeletedCurrentStopsPlayback() = withQueue { playback, _, voices, file, instrumentation ->
        fun remove(id: Long) = instrumentation.runOnMainSync { playback.onMessagesRemoved("queue-chat", setOf(id)) }
        instrumentation.runOnMainSync { playback.play(voices[0], file, voices) }
        await { playback.state.value.isPlaying && playback.state.value.durationMillis > 0L }
        remove(2L)
        instrumentation.runOnMainSync { playback.seekTo(playback.state.value.durationMillis - 300L) }
        await { playback.state.value.track?.rowId == 3L && playback.state.value.isPlaying }
        remove(3L)
        await { playback.state.value.track == null }
    }

    @Test
    fun lateFileContinuesAfterTheEndAndUnavailableOneIsSkipped() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        withQueue(beforeLoad = { gate.await() }, unavailable = setOf("queue-2")) { playback, _, voices, file, instrumentation ->
            instrumentation.runOnMainSync { playback.play(voices[0], file, voices) }
            await { playback.state.value.isPlaying && playback.state.value.durationMillis > 0L }
            instrumentation.runOnMainSync { playback.seekTo(playback.state.value.durationMillis - 300L) }
            // Сразу после перемотки isPlaying тоже false, поэтому ждём именно конец трека.
            await { playback.state.value.let { !it.isPlaying && it.positionMillis >= it.durationMillis } }
            assertEquals(1L, playback.state.value.track?.rowId)
            gate.complete(Unit)
            await { playback.state.value.track?.rowId == 3L && playback.state.value.isPlaying }
        }
    }

    @Test
    fun brokenQueuedFileIsSkipped() = withQueue(broken = setOf("queue-2")) { playback, _, voices, file, instrumentation ->
        instrumentation.runOnMainSync { playback.play(voices[0], file, voices) }
        await { playback.state.value.isPlaying && playback.state.value.durationMillis > 0L }
        instrumentation.runOnMainSync { playback.seekTo(playback.state.value.durationMillis - 300L) }
        await { playback.state.value.track?.rowId == 3L && playback.state.value.isPlaying }
    }

    /** Очередь из трёх голосовых с одним и тем же звуком; загрузка подменена, сеть и вход не нужны. */
    private fun withQueue(
        beforeLoad: suspend () -> Unit = {},
        unavailable: Set<String> = emptySet(),
        broken: Set<String> = emptySet(),
        block: (AudioPlayback, BarkFluffApplication, List<AudioTrack>, File, android.app.Instrumentation) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as BarkFluffApplication
        val playback = app.audioPlayback
        val file = File.createTempFile("playback-queue", ".ogg", app.cacheDir)
        instrumentation.context.assets.open("voice_playback.ogg").use { input -> file.outputStream().use { input.copyTo(it) } }
        val brokenFile = File.createTempFile("playback-broken", ".ogg", app.cacheDir).apply { writeText("not audio") }
        val voices = (1L..3L).map { AudioTrack("queue-$it", "queue-chat", messageId = it, rowId = it) }
        val previousLoader = playback.queueLoader
        val scenario = ActivityScenario.launch(LoginActivity::class.java)
        try {
            playback.queueLoader = {
                com.barkfluff.client.adapter.CallbackAttachmentLoader(
                    urlProvider = { null },
                    downloadProvider = { id, _ -> beforeLoad(); if (id in broken) brokenFile else file.takeIf { id !in unavailable } },
                )
            }
            block(playback, app, voices, file, instrumentation)
        } finally {
            instrumentation.runOnMainSync { playback.stop() }
            playback.queueLoader = previousLoader
            scenario.close()
            file.delete()
            brokenFile.delete()
        }
    }

    private fun awaitMain(condition: () -> Boolean) {
        await {
            var ready = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync { ready = condition() }
            ready
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000L
        while (!condition()) {
            if (android.os.SystemClock.elapsedRealtime() >= deadline) throw AssertionError("Timed out waiting for playback state")
            Thread.sleep(50L)
        }
    }
}
