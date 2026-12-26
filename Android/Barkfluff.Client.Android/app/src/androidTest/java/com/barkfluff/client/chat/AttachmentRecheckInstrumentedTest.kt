package com.barkfluff.client.chat

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.shared.Shared
import barkfluff.shared.Shared.MessageAttachmentType
import coil.ImageLoader
import coil.memory.MemoryCache
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.R
import com.barkfluff.client.adapter.AttachmentAutoDownloadViews
import com.barkfluff.client.adapter.CallbackAttachmentLoader
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.audio.AudioTrack
import com.barkfluff.client.data.AutoDownloadSettingsStore
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.media.AutoDownloadNetworkState
import com.barkfluff.client.utils.ImageLoadHelper
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentRecheckInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as BarkFluffApplication
    private val files = ConcurrentHashMap<String, File>()
    private val reads = CopyOnWriteArrayList<String>()
    private val manual = CompletableDeferred<File?>()
    private lateinit var adapter: MessageAdapter
    private lateinit var recycler: RecyclerView

    private fun attachment(id: String, type: MessageAttachmentType = MessageAttachmentType.DOCUMENT) =
        Shared.MessageAttachment.newBuilder().setFileId(id).setFileName(id).setType(type).build()

    private fun row(id: Long, vararg attachments: Shared.MessageAttachment) =
        MessageItem(id, 3L, text = "", timestamp = id, attachments = attachments.toList())

    private fun launch() = ActivityScenario.launch(MessageScrollHostActivity::class.java).onActivity { activity ->
        val loader = CallbackAttachmentLoader(
            urlProvider = { null },
            downloadProvider = { id, _ -> manual.await()?.also { files[id] = it } },
            cachedProvider = { id -> reads.add(id); files[id] },
        )
        adapter = MessageAdapter(
            playback = app.audioPlayback, currentUserId = 7L, isGroupChat = false,
            attachmentLoader = loader,
            autoDownloadViews = AttachmentAutoDownloadViews(
                loader, activity, AutoDownloadSettingsStore(GlobalParam(app)), AutoDownloadNetworkState(),
            ),
        )
        recycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            itemAnimator = null
            adapter = this@AttachmentRecheckInstrumentedTest.adapter
        }
        activity.hostContent.addView(recycler)
    }

    private fun withRecycler(test: (ActivityScenario<MessageScrollHostActivity>) -> Unit) {
        launch().use { scenario ->
            try {
                test(scenario)
            } finally {
                scenario.onActivity { recycler.adapter = null }
            }
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            instrumentation.waitForIdleSync()
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
        }
        fail("Timed out waiting for attachment state, reads=$reads")
    }

    private fun doc(position: Int, id: String): View =
        recycler.findViewHolderForAdapterPosition(position)!!.itemView.findViewWithTag(id)

    @Test fun recheckUpdatesForwardAndOriginalWithoutRebindingOrCancellingNeighbour() {
        val target = attachment("target")
        val nested = Shared.ForwardedMessageAttachment.newBuilder().addAttachments(target)
        val forward = Shared.MessageAttachment.newBuilder().setType(MessageAttachmentType.FORWARDED_MESSAGE)
            .setForwardedMessage(nested).build()
        val first = row(1, target, attachment("other"))
        val second = row(2, forward)
        withRecycler { scenario ->
            scenario.onActivity { adapter.submitList(listOf(first, second)) }
            await { reads.count { it == "target" } >= 4 && reads.count { it == "other" } >= 2 }
            lateinit var original: View
            lateinit var forwarded: View
            lateinit var other: View
            scenario.onActivity {
                original = doc(0, "target")
                forwarded = doc(1, "target")
                other = doc(0, "other")
                other.findViewById<View>(R.id.docDownloadButton).performClick()
                reads.clear()
                files["target"] = File("saved")
                adapter.recheckAttachments(setOf("target", "absent"))
            }
            fun opened(view: View) = view.findViewById<View>(R.id.docOpenButton).isShown
            await { opened(original) && opened(forwarded) }
            scenario.onActivity {
                assertEquals(listOf("target", "target"), reads.toList())
                assertSame(original, doc(0, "target"))
                assertSame(forwarded, doc(1, "target"))
                assertSame(other, doc(0, "other"))
                assertTrue(other.findViewById<View>(R.id.docDownloadProgress).isShown)
                manual.complete(File("other"))
            }
            await { opened(other) }
            // The ordinary-cache action hides Open locally, but the offline file is unchanged.
            scenario.onActivity {
                original.findViewById<View>(R.id.docOpenButton).visibility = View.GONE
                original.findViewById<View>(R.id.docDownloadButton).visibility = View.VISIBLE
            }
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            await { opened(original) && !original.findViewById<View>(R.id.docDownloadButton).isShown }
            scenario.onActivity { adapter.submitList(listOf(second, first)) }
            await { recycler.findViewHolderForAdapterPosition(1)?.itemView?.findViewWithTag<View>("other") != null }
            scenario.onActivity {
                files.remove("target")
                adapter.recheckAttachments(setOf("target"))
            }
            await { !opened(doc(0, "target")) && !opened(doc(1, "target")) && opened(doc(1, "other")) }
            scenario.onActivity { adapter.submitList(emptyList()) }
            await { recycler.childCount == 0 }
            scenario.onActivity { adapter.submitList(listOf(row(3, attachment("replacement")))) }
            await { reads.count { it == "replacement" } >= 2 }
            scenario.onActivity {
                reads.clear()
                files["replacement"] = File("replacement")
                adapter.recheckAttachments(setOf("target", "replacement"))
            }
            await { opened(doc(0, "replacement")) }
            assertEquals(listOf("replacement"), reads.toList())
        }
    }

    @Test fun resumePicksUpViewerBitmapWithoutRecreatingThumbnail() {
        val id = "photo"
        val key = MemoryCache.Key(id)
        val loader = ImageLoader.Builder(app).diskCache(null).build()
        val offline = File.createTempFile("offline-photo", ".png", app.cacheDir)
        try {
            val replacement = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            offline.outputStream().use { check(replacement.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            withRecycler { scenario ->
                lateinit var cell: View
                lateinit var thumbnail: ImageView
                var cacheLookups = 0
                var decodeRequests = 0
                scenario.onActivity { activity ->
                    cell = activity.layoutInflater.inflate(R.layout.item_attachment_media_cell, activity.hostContent, false)
                    activity.hostContent.addView(cell)
                    thumbnail = cell.findViewById(R.id.thumbnailImage)
                    adapter.bindMediaPreview(
                        cell, attachment(id, MessageAttachmentType.IMAGE), seeded = null,
                        loadLocal = { _, _ -> decodeRequests++ },
                        loadCached = {
                            cacheLookups++
                            val bitmap = ImageLoadHelper.peekMemory(loader, id)
                            if (bitmap != null) thumbnail.setImageBitmap(bitmap)
                            bitmap != null
                        },
                    )
                }
                await { cacheLookups > 0 && cell.findViewById<View>(R.id.mediaDownloadIcon).isShown }
                scenario.moveToState(Lifecycle.State.STARTED)
                val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
                requireNotNull(loader.memoryCache)[key] = MemoryCache.Value(bitmap)
                scenario.moveToState(Lifecycle.State.RESUMED)
                await { (thumbnail.drawable as? BitmapDrawable)?.bitmap === bitmap }
                scenario.onActivity {
                    assertFalse(cell.findViewById<View>(R.id.mediaDownloadIcon).isShown)
                    files[id] = offline
                    cell.stateDescription = "pending"
                    adapter.recheckAttachments(setOf(id))
                }
                // The renderer clears stateDescription on main before deciding whether to request a decode.
                await { cell.stateDescription == null }
                scenario.onActivity {
                    assertEquals(0, decodeRequests)
                    assertSame(thumbnail, cell.findViewById<ImageView>(R.id.thumbnailImage))
                    assertSame(bitmap, (thumbnail.drawable as BitmapDrawable).bitmap)
                }
            }
        } finally {
            loader.shutdown()
            offline.delete()
        }
    }

    @Test fun cachedAudioRetainsPausedPositionAfterInitialLookupAndRecheck() {
        val playback = app.audioPlayback
        val id = "paused"
        val file = File.createTempFile("attachment-audio", ".ogg", app.cacheDir)
        try {
            instrumentation.context.assets.open("voice_playback.ogg").use { input -> file.outputStream().use(input::copyTo) }
            files[id] = file
            withRecycler { scenario ->
                scenario.onActivity { playback.play(AudioTrack(id, isVoice = false), file) }
                await { playback.state.value.isPlaying && playback.state.value.durationMillis > 4000L }
                scenario.onActivity { playback.pause(); playback.seekTo(4000L) }
                await { !playback.state.value.isPlaying && playback.state.value.positionMillis >= 4000L }
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.onActivity { adapter.submitList(listOf(row(1, attachment(id, MessageAttachmentType.AUDIO)))) }
                await { recycler.findViewWithTag<View>(id) != null }
                lateinit var audio: View
                scenario.onActivity {
                    audio = recycler.findViewWithTag(id)
                    audio.stateDescription = "pending"
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                await { audio.stateDescription == null }
                scenario.onActivity {
                    audio.stateDescription = "pending"
                    adapter.recheckAttachments(setOf(id))
                }
                await { audio.stateDescription == null }
                scenario.onActivity {
                    assertSame(audio, recycler.findViewWithTag<View>(id))
                    val state = playback.state.value
                    fun time(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
                    val position = time(state.positionMillis)
                    val duration = time(state.durationMillis)
                    assertEquals(app.getString(R.string.audio_position, position, duration),
                        recycler.findViewById<TextView>(R.id.durationText).text.toString())
                    assertTrue(recycler.findViewById<SeekBar>(R.id.audioSeekBar).progress > 0)
                    adapter.removeCachedAudio(id, false, audio)
                    assertEquals(0, audio.findViewById<SeekBar>(R.id.audioSeekBar).progress)
                    assertEquals("0:00", audio.findViewById<TextView>(R.id.durationText).text.toString())
                }
            }
        } finally {
            instrumentation.runOnMainSync { playback.stop() }
            file.delete()
        }
    }
}
