package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import com.barkfluff.client.viewer.GalleryFileSource
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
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

        viewModel.open("a")

        assertEquals(MediaViewerLoadState.Ready("a", File("a")), viewModel.loadState.value)
        assertEquals(emptyList<String>(), source.started)
    }

    @Test
    fun `leaving cancels the load and the next page loads its own file`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open("a")
        runCurrent()
        viewModel.leave()
        viewModel.open("b")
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
        viewModel.open("a")
        runCurrent()
        viewModel.leave()
        viewModel.open("b")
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
            viewModel.open(fileId)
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
        viewModel.open("a")
        runCurrent()
        source.finish("a", null)
        runCurrent()
        viewModel.open("a")
        runCurrent()
        assertEquals(MediaViewerLoadState.Failed("a"), viewModel.loadState.value)
        assertEquals(listOf("a"), source.started)

        viewModel.load("a")
        runCurrent()
        source.finish("a", File("a"))
        runCurrent()
        assertEquals(MediaViewerLoadState.Ready("a", File("a")), viewModel.loadState.value)
    }

    @Test
    fun `closed media session is a failure and not an endless load`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open("a")
        runCurrent()
        source.pending.getValue("a").completeExceptionally(CancellationException("Media session is closed"))
        runCurrent()

        assertEquals(MediaViewerLoadState.Failed("a"), viewModel.loadState.value)
    }

    @Test
    fun `load interrupted by process death blocks only its own file`() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        MediaViewerViewModel(source, saved).open("a")
        val restored = MediaViewerViewModel(source, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))

        restored.open("a")
        assertEquals(MediaViewerLoadState.Failed("a"), restored.loadState.value)

        restored.leave()
        restored.open("b")
        assertEquals(MediaViewerLoadState.Loading("b"), restored.loadState.value)
    }

    @Test
    fun `removed file waits for the user or a new visit`() = runTest(dispatcher) {
        source.cache["a"] = File("a")
        val viewModel = viewModel()
        viewModel.open("a")
        source.cache.clear()
        viewModel.onCacheRemoved("a")
        viewModel.open("a")
        runCurrent()
        assertEquals(MediaViewerLoadState.Removed("a"), viewModel.loadState.value)
        assertEquals(emptyList<String>(), source.started)

        viewModel.leave()
        viewModel.open("a")
        assertEquals(MediaViewerLoadState.Loading("a"), viewModel.loadState.value)
    }

    @Test
    fun `offline copy stays available after cache removal`() = runTest(dispatcher) {
        source.cache["a"] = File("offline")
        val viewModel = viewModel()
        viewModel.open("a")
        viewModel.onCacheRemoved("a")

        assertEquals(MediaViewerLoadState.Ready("a", File("offline")), viewModel.loadState.value)
    }

    private fun viewModel() = MediaViewerViewModel(source, SavedStateHandle())

    private class FakeSource : GalleryFileSource {
        val cache = mutableMapOf<String, File>()
        val pending = mutableMapOf<String, CompletableDeferred<File?>>()
        val started = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        var ignoresCancellation = false

        fun finish(fileId: String, file: File?) { pending.getValue(fileId).complete(file) }

        override fun cached(fileId: String): File? = cache[fileId]

        override suspend fun load(fileId: String): File? {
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
