package com.barkfluff.client.voice

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo
import barkfluff.shared.Shared
import barkfluff.shared.Shared.MessageAttachmentType
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.R
import com.barkfluff.client.adapter.AttachmentPreviewAdapter
import com.barkfluff.client.adapter.CallbackAttachmentLoader
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.MessageGesture
import com.barkfluff.client.adapter.ReplySwipeCallback
import com.barkfluff.client.adapter.ViewBoundOperationController
import com.barkfluff.client.cache.OutgoingAttachmentKind
import com.barkfluff.client.chat.MessageItem
import com.barkfluff.client.chat.MessageScrollHostActivity
import com.barkfluff.client.send.OutgoingAttachmentUi
import com.barkfluff.client.send.OutgoingAttachmentUploadState
import com.barkfluff.client.utils.AudioWaveformExtractor
import com.barkfluff.client.utils.VoiceWaveformCodec
import com.barkfluff.client.view.VoiceWaveformView
import com.google.protobuf.ByteString
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceWaveformUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as BarkFluffApplication
    private val full = ByteString.copyFrom(ByteArray(63) { if (it == 62) 15 else -1 })
    private val voice = Shared.MessageAttachment.newBuilder().setType(MessageAttachmentType.VOICE)
        .setFileId("test-voice").setVoiceWaveform(full).build()

    private fun View.image() = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }

    private fun Bitmap.inkHeight(): Int = (0 until height).count { y ->
        (0 until width).any { x -> Color.alpha(getPixel(x, y)) > 127 }
    }

    private fun View.awaitImage(condition: (Bitmap) -> Boolean): Bitmap {
        val deadline = SystemClock.uptimeMillis() + 5000L
        do {
            val frame = CountDownLatch(1)
            lateinit var bitmap: Bitmap
            postOnAnimation {
                bitmap = image()
                frame.countDown()
            }
            assertTrue("No frame drawn", frame.await(5, TimeUnit.SECONDS))
            if (condition(bitmap)) return bitmap
        } while (SystemClock.uptimeMillis() < deadline)
        throw AssertionError("Expected waveform frame did not appear")
    }

    private fun View.touch(action: Int, x: Float, y: Float = height / 2f) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        try { dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun selectedDragKeepsOffsetAndPartialBarWhilePlayerUpdates() {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val view = VoiceWaveformView(activity)
                val d = view.resources.displayMetrics.density
                view.layout(0, 0, (299 * d).toInt(), (48 * d).toInt())
                val phases = mutableListOf<Boolean>()
                val seeks = mutableListOf<Float>()
                var taps = 0
                var selected = false
                view.bindMessage({ selected }, { taps++ })
                view.onScrubChanged = { phases.add(it) }
                view.onSeekRequested = { seeks.add(it) }
                view.setAmplitudes(floatArrayOf(1f))
                view.setColors(Color.RED, Color.BLUE)
                val x = view.width * 0.8f
                view.touch(MotionEvent.ACTION_DOWN, x)
                view.touch(MotionEvent.ACTION_UP, x)
                view.touch(MotionEvent.ACTION_DOWN, x)
                view.touch(MotionEvent.ACTION_MOVE, x / 2)
                view.touch(MotionEvent.ACTION_UP, x / 2)
                assertFalse(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                assertTrue(seeks.isEmpty() && phases.isEmpty())
                assertEquals(1, taps)
                selected = true
                view.setProgress(0.25f)
                view.touch(MotionEvent.ACTION_DOWN, x)
                view.touch(MotionEvent.ACTION_MOVE, x / 2)
                assertEquals(listOf(true), phases)
                assertTrue(seeks.isEmpty())
                view.touch(MotionEvent.ACTION_MOVE, x / 2 + view.width / 10f)
                view.setProgress(0.99f)
                assertEquals(0.35f, seeks.single(), 0.001f)
                assertEquals(0.35f, requireNotNull(view.createAccessibilityNodeInfo().rangeInfo).current, 0.001f)
                view.touch(MotionEvent.ACTION_CANCEL, x)
                assertEquals(listOf(true, false), phases)
                assertEquals(1, taps)
                assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                assertEquals(0.45f, seeks.last(), 0.001f)

                // One bar at the center is bisected by the playhead.
                val width = kotlin.math.ceil(151 * d).toInt() * 2
                view.layout(0, 0, width, (48 * d).toInt())
                val center = width / 2f
                view.setProgress(center / view.width)
                val image = view.image()
                val y = view.height / 2
                assertEquals(255, Color.red(image.getPixel(center.toInt() - 1, y)))
                assertEquals(255, Color.blue(image.getPixel(center.toInt(), y)))
                assertEquals(16 * d, image.inkHeight().toFloat(), 2f)
                assertEquals(Color.TRANSPARENT, image.getPixel(center.toInt(), 0))
            }
        }
    }

    @Test fun sentLoadingChangesAlphaWhenBothColorsHaveTheSameRgb() {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
            lateinit var wave: VoiceWaveformView
            val layout = CountDownLatch(1)
            scenario.onActivity { activity ->
                wave = VoiceWaveformView(activity).apply {
                    setColors(Color.RED, Color.argb(180, 255, 0, 0))
                    setAmplitudes(floatArrayOf(1f))
                    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layout.countDown() }
                }
                activity.hostContent.addView(wave, 480, 160)
            }
            assertTrue(layout.await(5, TimeUnit.SECONDS))
            val before = wave.awaitImage { true }
            scenario.onActivity { wave.setLoading(true) }
            if (ValueAnimator.areAnimatorsEnabled()) {
                val moving = wave.awaitImage { !before.sameAs(it) }
                assertFalse(before.extractAlpha().sameAs(moving.extractAlpha()))
            } else {
                assertTrue(before.sameAs(wave.awaitImage { true }))
            }
            scenario.onActivity { wave.setLoading(false) }
            assertTrue(before.sameAs(wave.awaitImage { before.sameAs(it) }))
        }
    }

    @Test fun profileHolderRestoresMusicSeekAndDropsOldVoice() {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val adapter = AttachmentPreviewAdapter(app.audioPlayback, "test", "Test",
                    getFileUrl = { error("network") }, onAttachmentClick = { error("open") })
                fun info(a: Shared.MessageAttachment) = ChatAttachmentInfo.newBuilder().setAttachment(a).build()
                val entries = listOf(info(voice), info(voice.toBuilder().setType(MessageAttachmentType.AUDIO).build()),
                    info(voice.toBuilder().clearVoiceWaveform().setFileId("legacy-profile").build()))
                adapter.submitList(entries)
                val holder = adapter.onCreateViewHolder(activity.hostContent, adapter.getItemViewType(0))
                val wave = holder.itemView.findViewById<VoiceWaveformView>(R.id.audioWaveform)
                wave.layout(0, 0, 480, 160)
                adapter.onBindViewHolder(holder, 0)
                assertTrue(wave.isClickable)
                assertEquals(16f * wave.resources.displayMetrics.density, wave.image().inkHeight().toFloat(), 2f)
                adapter.onBindViewHolder(holder, 1)
                assertFalse(wave.isClickable)
                assertTrue(wave.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                adapter.onBindViewHolder(holder, 2)
                assertTrue(wave.isClickable)
                assertFalse(wave.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                assertEquals(2f * wave.resources.displayMetrics.density, wave.image().inkHeight().toFloat(), 2f)
                adapter.onViewRecycled(holder)
            }
        }
    }

    @Test fun localFallbackDeduplicatesFailuresAndDiscardsLateResults() {
        val calls = AtomicInteger()
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val file = File.createTempFile("voice-fallback", ".ogg", app.cacheDir)
        var scope = "node|user"
        val waves = VoiceWaveforms({ scope }) {
            calls.incrementAndGet()
            if (it.length() == 1L) ByteString.EMPTY else {
                ready.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                full
            }
        }
        val owner = Job()
        val operations = ViewBoundOperationController(kotlinx.coroutines.CoroutineScope(owner + Dispatchers.Main.immediate))
        fun awaitJobs() = runBlocking { kotlinx.coroutines.withTimeout(5000L) { owner.children.toList().forEach { it.join() } } }
        try {
            file.writeBytes(byteArrayOf(1))
            ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
                lateinit var first: VoiceWaveformView
                lateinit var second: VoiceWaveformView
                scenario.onActivity {
                    first = VoiceWaveformView(it)
                    second = VoiceWaveformView(it)
                    first.layout(0, 0, 440, 140)
                    second.layout(0, 0, 440, 140)
                    assertNull(waves.bind(first, full, "valid", operations))
                    first.resetAmplitudes()
                    for (view in listOf(first, second)) {
                        waves.bind(view, full.substring(1), "file", operations)!!.invoke(file)
                    }
                }
                awaitJobs()
                assertEquals(1, calls.get())
                file.appendBytes(byteArrayOf(2))
                scenario.onActivity {
                    for (view in listOf(first, second)) waves.bind(view, ByteString.EMPTY, "file", operations)!!.invoke(file)
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                scenario.onActivity {
                    operations.cancel(first)
                    first.resetAmplitudes()
                }
                release.countDown()
                awaitJobs()
                assertEquals(2, calls.get())
                scenario.onActivity {
                    assertTrue(first.image().inkHeight() < second.image().inkHeight())
                    assertNull(waves.bind(first, ByteString.EMPTY, "file", operations))
                    assertTrue(first.image().sameAs(second.image()))
                    scope = "node|other"
                    assertNotNull(waves.bind(first, ByteString.EMPTY, "file", operations))
                }
            }
        } finally {
            release.countDown()
            owner.cancel()
            file.delete()
        }
    }

    @Test fun tapPlaysAfterDownloadUnlessCancelledReboundOrSuperseded() {
        val file = File.createTempFile("voice-tap", ".ogg", app.cacheDir)
        val pending = mutableListOf<CompletableDeferred<File>>()
        val played = mutableListOf<Long>()
        try {
            instrumentation.context.assets.open("voice_playback.ogg").use { input -> file.outputStream().use(input::copyTo) }
            ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
                lateinit var recycler: RecyclerView
                lateinit var messages: MessageAdapter
                val layout = CountDownLatch(1)
                scenario.onActivity { activity ->
                    messages = MessageAdapter(app.audioPlayback, currentUserId = 7, isGroupChat = false, queueVoices = true,
                        attachmentLoader = CallbackAttachmentLoader({ error("url") }, { _, _ ->
                            val result = CompletableDeferred<File>()
                            pending.add(result)
                            // Even a loader which delivers after cancellation may not start the player.
                            withContext(NonCancellable) { result.await() }
                        }),
                        playAudio = { track, downloaded, queue ->
                            assertSame(file, downloaded)
                            assertEquals(listOf(1L, 2L), queue.map { it.rowId })
                            played.add(track.rowId)
                        })
                    recycler = RecyclerView(activity).apply {
                        layoutManager = LinearLayoutManager(activity)
                        itemAnimator = null
                        adapter = messages
                        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layout.countDown() }
                    }
                    val row = MessageItem(1L, 3L, text = "", timestamp = 1L, attachments = listOf(voice))
                    messages.submitList(listOf(row, row.copy(messageId = 2L)))
                    activity.hostContent.addView(recycler)
                }
                try {
                    assertTrue(layout.await(5, TimeUnit.SECONDS))
                    scenario.onActivity {
                        fun holder(index: Int) = recycler.findViewHolderForAdapterPosition(index)!!
                        fun tap(index: Int) {
                            val wave = holder(index).itemView.findViewById<VoiceWaveformView>(R.id.voiceWaveform)
                            wave.touch(MotionEvent.ACTION_DOWN, wave.width / 2f)
                            wave.touch(MotionEvent.ACTION_UP, wave.width / 2f)
                        }
                        tap(0)
                        assertEquals(1, pending.size)
                        holder(0).itemView.findViewById<View>(R.id.downloadProgressBar).performClick()
                        pending[0].complete(file)
                        tap(0)
                        messages.onBindViewHolder(holder(0), 0)
                        pending[1].complete(file)
                        // A full bind replaces the wave; performClick avoids depending on the next layout.
                        holder(0).itemView.findViewById<VoiceWaveformView>(R.id.voiceWaveform).performClick()
                        tap(1)
                        assertEquals(4, pending.size)
                        pending[2].complete(file)
                        assertTrue(played.isEmpty())
                        pending[3].complete(file)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { assertEquals(listOf(2L), played) }
                } finally {
                    scenario.onActivity { recycler.adapter = null }
                }
            }
        } finally {
            pending.forEach { it.cancel() }
            file.delete()
        }
    }

    @Test fun realRowsBlockReplyOnlyOverWaveAndNeverDownloadUntilTap() {
        val downloads = AtomicInteger()
        val pending = CompletableDeferred<File?>()
        var cached: File? = null
        val file = File.createTempFile("voice-ui", ".ogg", app.cacheDir)
        try {
            instrumentation.context.assets.open("voice_playback.ogg").use { input -> file.outputStream().use(input::copyTo) }
            OggOpusTimeline.normalize(file)
            val samples = AudioWaveformExtractor.extractVoice(file)
            assertFalse(samples.isEmpty)
            val ready = voice.toBuilder().setVoiceWaveform(samples).build()
            // Deliberately different envelopes for the same file ID. The fixture itself is a steady tone.
            val forwardedSamples = VoiceWaveformCodec.encode(IntArray(100) { i ->
                500 + (10 - kotlin.math.abs(i % 20 - 10)) * (300 + (i / 20) * 180)
            })
            val outgoingSamples = VoiceWaveformCodec.encode(IntArray(100) { i ->
                700 + (if (i in 8..25 || i in 55..85) 5600 else 1000) + i % 7 * 420
            })
            val forwardedVoice = ready.toBuilder().setVoiceWaveform(forwardedSamples).build()
            val forward = Shared.MessageAttachment.newBuilder().setType(MessageAttachmentType.FORWARDED_MESSAGE)
                .setForwardedMessage(Shared.ForwardedMessageAttachment.newBuilder().addAttachments(forwardedVoice)).build()
            val row = MessageItem(1L, 3L, text = "", timestamp = 1L, attachments = listOf(ready))
            val outgoing = OutgoingAttachmentUi(0, OutgoingAttachmentKind.VOICE, "voice.ogg", "audio/ogg", null,
                file.path, file.length(), OutgoingAttachmentUploadState.WAITING, 0, fileId = ready.fileId, voiceWaveform = outgoingSamples)
            val rows = listOf(row, row.copy(messageId = 2, attachments = listOf(forward)),
                row.copy(messageId = -3, senderId = 7, localId = "new", attachments = emptyList(), outgoingAttachments = listOf(outgoing)),
                row.copy(messageId = 4, attachments = listOf(voice.toBuilder().setFileId("legacy-ui").clearVoiceWaveform().build())))
            ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
                lateinit var recycler: RecyclerView
                lateinit var messages: MessageAdapter
                lateinit var reply: ReplySwipeCallback
                val performed = mutableListOf<MessageGesture>()
                val layout = CountDownLatch(1)
                scenario.onActivity { activity ->
                    messages = MessageAdapter(app.audioPlayback, currentUserId = 7, isGroupChat = false, queueVoices = true,
                        attachmentLoader = CallbackAttachmentLoader({ error("url") }, { _, _ ->
                            downloads.incrementAndGet()
                            pending.await().also { cached = it }
                        }, cachedProvider = { cached }, deleteProvider = {
                            check(cached?.delete() == true)
                            cached = null
                        }, autoDownloadProvider = { _, _, _ -> error("auto") }),
                        playAudio = { _, _, _ -> error("Download button must not start playback") })
                    recycler = RecyclerView(activity).apply {
                        val bars = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
                        val top = ViewCompat.getRootWindowInsets(activity.window.decorView)?.getInsets(bars)?.top
                        setPadding(0, top ?: (48 * resources.displayMetrics.density).toInt(), 0, 0)
                        layoutManager = LinearLayoutManager(activity)
                        itemAnimator = null
                        adapter = messages
                        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layout.countDown() }
                    }
                    reply = ReplySwipeCallback(recycler, {
                        listOf(MessageGesture.REPLY, MessageGesture.FORWARD)
                    }) { _, action -> performed.add(action) }
                    recycler.addOnItemTouchListener(reply)
                    messages.submitList(rows)
                    activity.hostContent.addView(recycler)
                }
                try {
                    assertTrue(layout.await(5, TimeUnit.SECONDS))
                    lateinit var wave: VoiceWaveformView
                    lateinit var before: Bitmap
                    scenario.onActivity {
                        fun view(index: Int) = recycler.findViewHolderForAdapterPosition(index)!!.itemView
                        wave = view(0).findViewById(R.id.voiceWaveform)
                        before = wave.image()
                        assertTrue(before.inkHeight() > 2 * wave.resources.displayMetrics.density)
                        listOf(samples, forwardedSamples, outgoingSamples).forEachIndexed { i, bytes ->
                            val actual = view(i).findViewById<VoiceWaveformView>(R.id.voiceWaveform)
                            assertTrue(actual.isShown)
                            val expected = VoiceWaveformView(it).apply {
                                layout(0, 0, actual.width, actual.height)
                                setColors(actual.playedColor, actual.remainingColor)
                                setAmplitudes(requireNotNull(VoiceWaveformCodec.unpack(bytes)))
                            }
                            assertTrue("Wrong envelope in row $i", expected.image().sameAs(actual.image()))
                        }
                        assertEquals(0, downloads.get())
                        val rect = android.graphics.Rect()
                        wave.getDrawingRect(rect)
                        recycler.offsetDescendantRectToMyCoords(wave, rect)
                        val x = rect.exactCenterX()
                        val y = rect.exactCenterY()
                        recycler.touch(MotionEvent.ACTION_DOWN, x, y)
                        recycler.touch(MotionEvent.ACTION_MOVE, x, y - wave.height)
                        assertEquals(RecyclerView.SCROLL_STATE_DRAGGING, recycler.scrollState)
                        recycler.touch(MotionEvent.ACTION_CANCEL, x, y - wave.height)
                        recycler.touch(MotionEvent.ACTION_DOWN, x, y)
                        assertTrue(reply.isReplySwipeBlocked)
                        recycler.touch(MotionEvent.ACTION_MOVE, x - wave.width * 0.45f, y)
                        recycler.touch(MotionEvent.ACTION_UP, x - wave.width * 0.45f, y)
                        assertEquals(0, downloads.get())
                        recycler.touch(MotionEvent.ACTION_DOWN, rect.left - 10f, y)
                        assertFalse(reply.isReplySwipeBlocked)
                        val dp = recycler.resources.displayMetrics.density
                        val start = rect.left - 10f
                        val end = start - 72f * dp
                        recycler.touch(MotionEvent.ACTION_MOVE, end, y)
                        assertTrue(performed.isEmpty())
                        recycler.touch(MotionEvent.ACTION_CANCEL, end, y)
                        assertTrue(performed.isEmpty())
                        assertEquals(0f, view(0).translationX, 0f)
                        recycler.touch(MotionEvent.ACTION_DOWN, start, y)
                        recycler.touch(MotionEvent.ACTION_MOVE, end, y)
                        recycler.touch(MotionEvent.ACTION_MOVE, end, y + 48f * dp)
                        assertTrue(performed.isEmpty())
                        recycler.touch(MotionEvent.ACTION_UP, end, y + 48f * dp)
                        assertEquals(listOf(MessageGesture.FORWARD), performed)
                        assertEquals(0f, view(0).translationX, 0f)
                        view(0).findViewById<View>(R.id.downloadButton).performClick()
                        assertEquals(1, downloads.get())
                        assertFalse(wave.isEnabled)
                        messages.revealVoice(recycler, "new")
                        view(1).findViewById<VoiceWaveformView>(R.id.voiceWaveform).setProgress(0.45f)
                    }
                    // Optional silent viewing window for QA on a dedicated test APK.
                    if (InstrumentationRegistry.getArguments().getString("voice_showcase") == "true") {
                        CountDownLatch(1).await(20, TimeUnit.SECONDS)
                    }
                    if (ValueAnimator.areAnimatorsEnabled()) {
                        val moving = wave.awaitImage { !before.sameAs(it) }
                        assertEquals(before.inkHeight(), moving.inkHeight())
                        assertTrue("Loading changed edge coverage", before.extractAlpha().sameAs(moving.extractAlpha()))
                    }
                    assertTrue(pending.complete(file))
                    instrumentation.waitForIdleSync()
                    lateinit var audio: View
                    scenario.onActivity {
                        audio = recycler.findViewHolderForAdapterPosition(0)!!.itemView.findViewWithTag("test-voice")
                        assertSame(file, cached)
                        assertTrue(wave.isEnabled)
                        assertTrue(audio.findViewById<View>(R.id.playPauseButton).isEnabled)
                        assertEquals(View.GONE, audio.findViewById<View>(R.id.downloadButton).visibility)
                        assertEquals(before.inkHeight(), wave.image().inkHeight())
                    }
                    val loaded = wave.awaitImage { before.sameAs(it) }
                    assertTrue("Waveform changed after loading", before.sameAs(loaded))
                    scenario.onActivity {
                        messages.removeCachedAudio("test-voice", true, audio)
                        assertNull(cached)
                        assertEquals(View.VISIBLE, audio.findViewById<View>(R.id.downloadButton).visibility)
                    }
                    assertFalse(file.exists())
                    instrumentation.waitForIdleSync()
                    scenario.onActivity {
                        assertEquals(before.inkHeight(), wave.image().inkHeight())
                        assertTrue("Waveform changed after eviction", before.sameAs(wave.image()))
                        assertEquals(1, downloads.get())
                    }
                } finally {
                    scenario.onActivity { recycler.adapter = null }
                }
            }
        } finally {
            pending.cancel()
            file.delete()
        }
    }
}
