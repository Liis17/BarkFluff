package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import com.barkfluff.client.utils.VideoStreamState
import com.barkfluff.client.viewer.GalleryFileSource
import com.barkfluff.client.viewer.GalleryVideoStream
import com.barkfluff.client.viewer.MediaGalleryItem
import com.barkfluff.client.viewer.MediaKind
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaViewerViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val source = FakeSource()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun `cached file is ready without loading`() = runTest(dispatcher) {
        source.cache["a"] = File("a")
        val viewModel = viewModel()

        viewModel.open(gif("a"))

        assertEquals(MediaViewerLoadState.Ready("a", File("a")), viewModel.loadState.value)
        assertEquals(emptyList<String>(), source.started)
    }

    @Test
    fun `leaving cancels the load and the next page loads its own file`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open(gif("a"))
        runCurrent()
        viewModel.leave()
        viewModel.open(gif("b"))
        runCurrent()

        assertEquals(listOf("a"), source.cancelled)
        assertEquals(MediaViewerLoadState.Loading("b"), viewModel.loadState.value)

        source.finish("b", File("b"))
        runCurrent()
        assertEquals(MediaViewerLoadState.Ready("b", File("b")), viewModel.loadState.value)
    }

    @Test
    fun `late result of a left page is ignored`() = runTest(dispatcher) {
        source.ignoresCancellation = true
        val viewModel = viewModel()
        viewModel.open(gif("a"))
        runCurrent()
        viewModel.leave()
        viewModel.open(gif("b"))
        runCurrent()
        source.finish("a", File("a"))
        runCurrent()

        assertEquals(MediaViewerLoadState.Loading("b"), viewModel.loadState.value)
    }

    @Test
    fun `returning to a page starts a fresh load`() = runTest(dispatcher) {
        val viewModel = viewModel()
        for (fileId in listOf("a", "b", "a")) {
            viewModel.leave()
            viewModel.open(gif(fileId))
            runCurrent()
        }
        source.finish("a", File("a"))
        runCurrent()

        assertEquals(listOf("a", "b", "a"), source.started)
        assertEquals(MediaViewerLoadState.Ready("a", File("a")), viewModel.loadState.value)
    }

    @Test
    fun `failure stays on the page until retry`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open(gif("a"))
        runCurrent()
        source.finish("a", null)
        runCurrent()
        viewModel.open(gif("a"))
        runCurrent()
        assertEquals(MediaViewerLoadState.Failed("a"), viewModel.loadState.value)
        assertEquals(listOf("a"), source.started)

        viewModel.load(gif("a"))
        runCurrent()
        source.finish("a", File("a"))
        runCurrent()
        assertEquals(MediaViewerLoadState.Ready("a", File("a")), viewModel.loadState.value)
    }

    @Test
    fun `closed media session is a failure and not an endless load`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open(gif("a"))
        runCurrent()
        source.pending.getValue("a").completeExceptionally(CancellationException("Media session is closed"))
        runCurrent()

        assertEquals(MediaViewerLoadState.Failed("a"), viewModel.loadState.value)
    }

    @Test
    fun `load interrupted by process death blocks only its own file`() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        MediaViewerViewModel(source, saved).open(gif("a"))
        val restored = MediaViewerViewModel(source, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))

        restored.open(gif("a"))
        assertEquals(MediaViewerLoadState.Failed("a"), restored.loadState.value)

        restored.leave()
        restored.open(gif("b"))
        assertEquals(MediaViewerLoadState.Loading("b"), restored.loadState.value)
    }

    @Test
    fun `removed file waits for the user or a new visit`() = runTest(dispatcher) {
        source.cache["a"] = File("a")
        val viewModel = viewModel()
        viewModel.open(gif("a"))
        source.cache.clear()
        viewModel.onCacheRemoved(gif("a"))
        viewModel.open(gif("a"))
        runCurrent()
        assertEquals(MediaViewerLoadState.Removed("a"), viewModel.loadState.value)
        assertEquals(emptyList<String>(), source.started)

        viewModel.leave()
        viewModel.open(gif("a"))
        assertEquals(MediaViewerLoadState.Loading("a"), viewModel.loadState.value)
    }

    @Test
    fun `offline copy stays available after cache removal`() = runTest(dispatcher) {
        source.cache["a"] = File("offline")
        val viewModel = viewModel()
        viewModel.open(gif("a"))
        viewModel.onCacheRemoved(gif("a"))

        assertEquals(MediaViewerLoadState.Ready("a", File("offline")), viewModel.loadState.value)
    }

    @Test
    fun `video streams while its page is open and closes on leave`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open(video("a"))
        viewModel.open(video("a"))
        val stream = source.streams.single()
        assertEquals(MediaViewerLoadState.Streaming("a", stream), viewModel.loadState.value)

        viewModel.leave()
        assertTrue(stream.closed)

        viewModel.open(video("b"))
        assertEquals(listOf("a", "b"), source.streams.map { it.key })
    }

    @Test
    fun `same file id from another node is a different video`() = runTest(dispatcher) {
        source.cache["a"] = File("local")
        val viewModel = viewModel()
        viewModel.open(video("a", origin = "node"))

        assertEquals(MediaViewerLoadState.Streaming("node/a", source.streams.single()), viewModel.loadState.value)
    }

    @Test
    fun `cached video can still be saved after player failure without retrying playback`() = runTest(dispatcher) {
        val item = video("a")
        source.cache["a"] = File("downloaded")
        val viewModel = viewModel()
        viewModel.open(item)
        viewModel.onPlaybackFailed(item)

        assertEquals(File("downloaded"), viewModel.awaitFile(item))
        assertEquals(MediaViewerLoadState.Failed("a"), viewModel.loadState.value)
        assertTrue(source.streams.isEmpty())
    }

    @Test
    fun `retry after playback failure continues the same stream`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open(video("a"))
        val stream = source.streams.single()
        stream.state.value = VideoStreamState.Failed("offline")
        viewModel.onPlaybackFailed(video("a"))
        assertEquals(MediaViewerLoadState.Failed("a"), viewModel.loadState.value)

        viewModel.load(video("a"))
        assertEquals(MediaViewerLoadState.Streaming("a", stream), viewModel.loadState.value)
        assertEquals(VideoStreamState.Streaming, stream.state.value)
        assertFalse(stream.closed)
    }

    @Test
    fun `pending save keeps its own video after leaving the page`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open(video("a"))
        val saved = async { viewModel.awaitFile(video("a")) }
        runCurrent()
        viewModel.leave()
        viewModel.open(video("b"))
        val (first, second) = source.streams
        assertFalse(first.closed)

        first.state.value = VideoStreamState.Ready(File("a"))
        runCurrent()
        assertEquals(File("a"), saved.await())
        assertTrue(first.closed)
        assertFalse(second.closed)
    }

    @Test
    fun `finished save does not close the video of the open page`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open(video("a"))
        val saved = async { viewModel.awaitFile(video("a")) }
        runCurrent()
        viewModel.leave()
        viewModel.open(video("a"))
        val stream = source.streams.single()
        stream.state.value = VideoStreamState.Ready(File("a"))
        runCurrent()

        assertEquals(File("a"), saved.await())
        assertFalse(stream.closed)
    }

    @Test
    fun `repeated save of one file is ignored but another file is saved`() = runTest(dispatcher) {
        val viewModel = viewModel()
        val gate = CompletableDeferred<Unit>()

        assertTrue(viewModel.launchSave(1, video("a")) { gate.await(); 10 })
        assertFalse(viewModel.launchSave(1, video("a")) { 11 })
        assertTrue(viewModel.launchSave(1, video("b")) { 20 })
        runCurrent()
        assertEquals(20, viewModel.saveResults.first())
        gate.complete(Unit)
        assertEquals(10, viewModel.saveResults.first())
    }

    private fun gif(fileId: String) = MediaGalleryItem(fileId, "", "", MediaKind.GIF, 1L, 1L)

    private fun video(fileId: String, origin: String = "") =
        MediaGalleryItem(fileId, "", "", MediaKind.VIDEO, 1L, 1L, origin)

    private fun viewModel() = MediaViewerViewModel(source, SavedStateHandle())

    private class FakeStream(val key: String) : GalleryVideoStream {
        override val state = MutableStateFlow<VideoStreamState>(VideoStreamState.Streaming)
        var closed = false

        override fun mediaSource() = error("Not used")
        override fun downloadedFraction(from: Float) = 0f
        override suspend fun awaitFile() =
            (state.first { it != VideoStreamState.Streaming } as? VideoStreamState.Ready)?.file
        override fun retry() {
            if (state.value is VideoStreamState.Failed) state.value = VideoStreamState.Streaming
        }
        override fun close() { closed = true }
    }

    private class FakeSource : GalleryFileSource {
        val cache = mutableMapOf<String, File>()
        val pending = mutableMapOf<String, CompletableDeferred<File?>>()
        val started = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        var ignoresCancellation = false

        fun finish(fileId: String, file: File?) { pending.getValue(fileId).complete(file) }

        val streams = mutableListOf<FakeStream>()

        override fun cached(item: MediaGalleryItem): File? = cache[item.cacheKey]

        override fun openStream(item: MediaGalleryItem) = FakeStream(item.cacheKey).also { streams += it }

        override suspend fun load(item: MediaGalleryItem): File? {
            val fileId = item.fileId
            started += fileId
            val result = CompletableDeferred<File?>().also { pending[fileId] = it }
            if (ignoresCancellation) return withContext(NonCancellable) { result.await() }
            return try {
                result.await()
            } catch (e: CancellationException) {
                cancelled += fileId
                throw e
            }
        }
    }
}
