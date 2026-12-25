package com.barkfluff.client.utils

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class VideoStreamDownloaderTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(30)

    private val content = Random(1).nextBytes(3 * MB)
    private val opened = mutableListOf<Closeable>()
    @Volatile private var sessionOpen = true

    @After
    fun closeStreams() = opened.asReversed().forEach(Closeable::close)

    @Test
    fun `plays loaded bytes before the download is complete`() {
        val node = Node { partial(it, Body(content, it, allowed = 1_000)) }
        val stream = stream(node)
        val reader = stream.openReader()

        assertEquals(content.size.toLong(), reader.open(0L))
        assertArrayEquals(content.copyOf(1_000), reader.readExactly(1_000))
        assertEquals(VideoStreamState.Streaming, stream.state.value)
        assertEquals(1_000f / content.size, stream.downloadedFraction(0f), 0.0001f)

        node.body(0).allowAll()
        assertArrayEquals(content, stream.awaitReady().readBytes())
        assertEquals(listOf(0L), node.starts)
        assertEquals(1f, stream.downloadedFraction(0f), 0f)
    }

    @Test
    fun `index at the end costs one extra range and the gap is filled afterwards`() {
        val tail = content.size - 1_000L
        val node = Node { start -> partial(start, Body(content, start, allowed = if (start == 0L) 1_000 else ALL)) }
        val stream = stream(node)
        stream.openReader().use {
            it.open(0L)
            it.readExactly(1_000)
        }
        stream.openReader().use {
            assertEquals(1_000L, it.open(tail))
            assertArrayEquals(content.copyOfRange(tail.toInt(), content.size), it.readExactly(1_000))
            assertEquals(-1, it.read(ByteArray(1), 0, 1))
        }

        assertArrayEquals(content, stream.awaitReady().readBytes())
        assertEquals(listOf(0L, tail, 1_000L), node.starts)
        assertTrue(node.body(0).closed)
        // The last request stops where the already loaded tail begins.
        assertEquals(tail, node.body(2).position)
    }

    @Test
    fun `short distance ahead waits for the current request`() {
        val node = Node { partial(it, Body(content, it, allowed = 1_000)) }
        val stream = stream(node)
        val reader = stream.openReader()
        val position = 400L * 1024L
        assertEquals(content.size - position, reader.open(position))
        val read = inThread { reader.readExactly(10) }
        read.awaitBlocked()

        node.body(0).allowAll()
        assertArrayEquals(content.copyOfRange(position.toInt(), position.toInt() + 10), read.get())
        stream.awaitReady()
        assertEquals(listOf(0L), node.starts)
    }

    @Test
    fun `seeking forward and back requests both places and still completes the file`() {
        val forward = 2L * MB
        val back = 1L * MB
        val node = Node { start ->
            partial(start, Body(content, start, allowed = if (start == 0L || start == forward) 5_000 else ALL))
        }
        val stream = stream(node)
        val reader = stream.openReader()
        for (position in listOf(0L, forward, back)) {
            reader.open(position)
            assertArrayEquals(
                content.copyOfRange(position.toInt(), position.toInt() + 5_000),
                reader.readExactly(5_000),
            )
        }

        assertArrayEquals(content, stream.awaitReady().readBytes())
        assertEquals(listOf(0L, forward, back), node.starts.take(3))
        assertEquals(setOf(0L, forward, back, forward + 5_000L, 5_000L), node.starts.toSet())
    }

    @Test
    fun `node without ranges is downloaded whole and only then played`() {
        val node = Node { full(Body(content, 0L, allowed = 1_000)) }
        val stream = stream(node)
        val reader = stream.openReader()
        val opening = inThread { reader.open(0L) }
        node.body(0).awaitDrained()
        opening.awaitBlocked()
        assertFalse(opening.result.isDone)

        node.body(0).allowAll()
        assertEquals(content.size.toLong(), opening.get())
        assertArrayEquals(content.copyOf(100), reader.readExactly(100))
        assertEquals(listOf(0L), node.starts)
    }

    @Test
    fun `full response without a length ends the file at the end of the body`() {
        val node = Node { full(Body(content, 0L), length = -1L) }
        assertArrayEquals(content, stream(node).awaitReady().readBytes())
    }

    @Test
    fun `full response to a range request rewrites the file from zero`() {
        val node = Node { start ->
            if (start == 0L) partial(start, Body(content, start, allowed = 1_000)) else full(Body(content, 0L))
        }
        val stream = stream(node)
        val reader = stream.openReader()
        reader.open(2L * MB)

        assertArrayEquals(content.copyOfRange(2 * MB, 2 * MB + 10), reader.readExactly(10))
        assertArrayEquals(content, stream.awaitReady().readBytes())
        assertEquals(listOf(0L, 2L * MB), node.starts)
    }

    @Test
    fun `response for another place or size is rejected`() {
        val size = content.size
        for (header in listOf("bytes 1-9/$size", "bytes 0-9/*", "bytes */$size", null)) {
            val node = Node { Response(206, Body(content, 0L), mapOf("Content-Range" to header)) }
            val storage = TestStorage()
            stream(node, storage).awaitFailed()
            storage.awaitDiscarded()
            assertEquals(listOf(0L), node.starts)
        }
    }

    @Test
    fun `changed size and 416 after a seek fail without another request`() {
        val second = listOf(
            { start: Long -> Response(206, Body(content, start), mapOf("Content-Range" to "bytes $start-${start + 1}/${content.size + 1}")) },
            { _: Long -> Response(416, Body(content, 0L)) },
            { _: Long -> full(Body(content, 0L), length = content.size + 1L) },
        )
        for (response in second) {
            val node = Node { start ->
                if (start == 0L) partial(start, Body(content, start, allowed = 10)) else response(start)
            }
            val stream = stream(node)
            val reader = stream.openReader()
            reader.open(2L * MB)
            assertThrowsIo { reader.readExactly(1) }
            stream.awaitFailed()
            assertEquals(listOf(0L, 2L * MB), node.starts)
        }
    }

    @Test
    fun `expired link is refreshed once`() {
        val node = Node { start -> if (node.starts.size == 1) Response(404) else partial(start, Body(content, start)) }
        assertArrayEquals(content, stream(node).awaitReady().readBytes())
        assertEquals(listOf("http://node/1", "http://node/2"), node.urls)

        val missing = Node { Response(404) }
        stream(missing).awaitFailed()
        assertEquals(listOf("http://node/1", "http://node/2"), missing.urls)
    }

    @Test
    fun `unavailable node is retried after the requested delay three times`() {
        val node = Node { Response(503, headers = mapOf("Retry-After" to "7")) }
        val pauses = CopyOnWriteArrayList<Long>()
        stream(node, pauses = pauses).awaitFailed()
        assertEquals(listOf(7_000L, 7_000L, 7_000L), pauses)
        assertEquals(4, node.starts.size)
    }

    @Test
    fun `broken connection resumes from the last byte and progress resets the backoff`() {
        val node = Node { start ->
            when (node.starts.size) {
                1 -> partial(start, Body(content, start, allowed = 1_000, breaks = true))
                2, 3 -> throw IOException("no route")
                4 -> partial(start, Body(content, start, allowed = 1_000, breaks = true))
                else -> partial(start, Body(content, start))
            }
        }
        val pauses = CopyOnWriteArrayList<Long>()
        assertArrayEquals(content, stream(node, pauses = pauses).awaitReady().readBytes())
        assertEquals(listOf(0L, 1_000L, 1_000L, 1_000L, 2_000L), node.starts)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 1_000L), pauses)
    }

    @Test
    fun `lost connection fails, keeps loaded bytes and continues on manual retry`() {
        val online = CountDownLatch(1)
        val node = Node { start ->
            when {
                start == 0L -> partial(start, Body(content, start, allowed = 1_000, breaks = true))
                online.count > 0 -> throw IOException("offline")
                else -> partial(start, Body(content, start))
            }
        }
        val pauses = CopyOnWriteArrayList<Long>()
        val stream = stream(node, pauses = pauses)
        stream.awaitFailed()
        assertEquals(listOf(1_000L, 2_000L, 4_000L), pauses)
        val reader = stream.openReader()
        reader.open(0L)
        assertArrayEquals(content.copyOf(1_000), reader.readExactly(1_000))
        assertThrowsIo { reader.readExactly(1) }

        online.countDown()
        stream.retry()
        assertArrayEquals(content, stream.awaitReady().readBytes())
        assertEquals(1, node.starts.count { it == 0L })
    }

    @Test
    fun `node without ranges that always breaks does not restart forever`() {
        val node = Node { full(Body(content, 0L, allowed = 1_000, breaks = true)) }
        stream(node).awaitFailed()
        assertEquals(4, node.starts.size)
    }

    @Test
    fun `closing wakes the reader, cancels the request and deletes the partial file`() {
        val node = Node { partial(it, Body(content, it, allowed = 10)) }
        val storage = TestStorage()
        val stream = stream(node, storage)
        val reader = stream.openReader()
        reader.open(100L)
        val read = inThread { reader.readExactly(1) }
        read.awaitBlocked()

        stream.close()
        assertTrue(read.error() is InterruptedIOException)
        storage.awaitDiscarded()
        assertTrue(node.body(0).closed)
        assertEquals(listOf(0L), node.starts)
    }

    @Test
    fun `closing or interrupting one reader does not stop the download`() {
        val node = Node { partial(it, Body(content, it, allowed = 10)) }
        val stream = stream(node)
        val closedReader = stream.openReader().apply { open(100L) }
        val first = inThread { closedReader.readExactly(1) }
        first.awaitBlocked()
        closedReader.close()
        assertTrue(first.error() is InterruptedIOException)

        val interruptedReader = stream.openReader().apply { open(100L) }
        val second = inThread { interruptedReader.readExactly(1) }
        second.awaitBlocked()
        second.thread.interrupt()
        assertTrue(second.error() is InterruptedIOException)

        node.body(0).allowAll()
        stream.awaitReady()
        assertEquals(listOf(0L), node.starts)
    }

    @Test
    fun `closed session wakes the reader and discards the file`() {
        val node = Node { partial(it, Body(content, it, allowed = 10)) }
        val storage = TestStorage()
        val stream = stream(node, storage)
        val reader = stream.openReader()
        reader.open(100L)
        val read = inThread { reader.readExactly(1) }
        read.awaitBlocked()

        sessionOpen = false
        assertTrue(read.error() is IOException)
        node.body(0).allowAll()
        stream.awaitFailed()
        storage.awaitDiscarded()

        stream.retry()
        stream.awaitFailed()
        assertEquals(listOf(0L), node.starts)
    }

    @Test
    fun `failed publication is reported and a retry downloads again`() {
        val node = Node { partial(it, Body(content, it)) }
        val storage = TestStorage(publishFailures = 1)
        val stream = stream(node, storage)
        stream.awaitFailed()
        assertThrowsIo { stream.openReader().apply { open(0L) }.readExactly(1) }

        stream.retry()
        assertArrayEquals(content, stream.awaitReady().readBytes())
        assertEquals(listOf(0L, 0L), node.starts)
    }

    @Test
    fun `disk error is not retried`() {
        val node = Node { partial(it, Body(content, it)) }
        val pauses = CopyOnWriteArrayList<Long>()
        val directory = object : VideoStreamStorage {
            override fun create() = object : File(tempDirectory().path) {
                override fun isFile() = true
            }
            override fun publish(file: File) = file
            override fun discard(file: File) = Unit
        }
        stream(node, directory, pauses).awaitFailed()
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun `complete file is published to the scoped cache and read from there`() {
        val cache = ScopedMediaFileCache(tempDirectory())
        val node = Node { partial(it, Body(content, it)) }
        val stream = stream(node, cache.storage())

        val ready = stream.awaitReady()
        assertEquals(cache.getFile("node-b/video", "scope"), ready)
        assertFalse(cache.hasOrdinaryFile("video", "scope"))
        assertEquals(listOf(ready), ready.parentFile!!.listFiles()!!.toList())
        val reader = stream.openReader()
        assertEquals(content.size - 5L, reader.open(5L))
        assertArrayEquals(content.copyOfRange(5, 105), reader.readExactly(100))
    }

    @Test
    fun `cache cleared during the download prevents publication`() {
        val cache = ScopedMediaFileCache(tempDirectory())
        val node = Node { partial(it, Body(content, it, allowed = 10)) }
        val stream = stream(node, cache.storage())
        node.body(0).awaitDrained()

        cache.clearScope("scope")
        node.body(0).allowAll()
        stream.awaitFailed()
        assertFalse(cache.hasOrdinaryFile("node-b/video", "scope"))
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun ScopedMediaFileCache.storage() = object : VideoStreamStorage {
        private val token = captureWriteToken("node-b/video", "scope")!!
        override fun create() = createStaging(token)
        override fun publish(file: File) = publishStaging(file, token)
        override fun discard(file: File) = discardStaging(file)
    }

    private fun stream(
        node: Node,
        storage: VideoStreamStorage = TestStorage(),
        pauses: MutableList<Long> = CopyOnWriteArrayList(),
    ): VideoStreamDownloader {
        var links = 0
        return VideoStreamDownloader(
            storage = storage,
            downloadUrl = { "http://node/${++links}" },
            openConnection = node::open,
            isSessionCurrent = { sessionOpen },
            pause = { pauses.add(it) },
        ).also(opened::add)
    }

    private fun VideoStreamDownloader.openReader() = reader().also(opened::add)

    private fun VideoStreamDownloader.Reader.readExactly(count: Int): ByteArray {
        val result = ByteArray(count)
        var done = 0
        while (done < count) {
            val read = read(result, done, count - done)
            if (read < 0) throw AssertionError("Unexpected end of file at $done")
            done += read
        }
        return result
    }

    private fun VideoStreamDownloader.awaitReady(): File = runBlocking {
        (state.first { it != VideoStreamState.Streaming } as VideoStreamState.Ready).file
    }

    private fun VideoStreamDownloader.awaitFailed() = runBlocking {
        state.first { it != VideoStreamState.Streaming } as VideoStreamState.Failed
    }

    private fun assertThrowsIo(action: () -> Unit) {
        try {
            action()
        } catch (_: IOException) {
            return
        }
        fail("IOException expected")
    }

    private class Task<T>(val thread: Thread, val result: CompletableFuture<T>) {
        fun get(): T = result.get()
        fun error(): Throwable = try {
            result.get()
            throw AssertionError("Failure expected")
        } catch (error: ExecutionException) {
            error.cause!!
        }
        fun awaitBlocked() {
            while (thread.state != Thread.State.TIMED_WAITING) Thread.yield()
        }
    }

    private fun <T> inThread(action: () -> T): Task<T> {
        val result = CompletableFuture<T>()
        val thread = thread(isDaemon = true) {
            try {
                result.complete(action())
            } catch (error: Throwable) {
                result.completeExceptionally(error)
            }
        }
        return Task(thread, result)
    }

    private fun partial(start: Long, body: Body) = Response(
        206, body, mapOf("Content-Range" to "bytes $start-${content.size - 1}/${content.size}"),
    )

    private fun full(body: Body, length: Long = content.size.toLong()) = Response(200, body, length = length)

    private class TestStorage(private var publishFailures: Int = 0) : VideoStreamStorage {
        private val directory = tempDirectory()
        private val discarded = CountDownLatch(1)
        override fun create(): File = File.createTempFile("video", ".part", directory)
        override fun publish(file: File): File {
            if (publishFailures-- > 0) {
                file.delete()
                throw CancellationException("Media cache entry was removed during download")
            }
            return file.copyTo(File(directory, "published"))
        }
        override fun discard(file: File) {
            assertTrue("The writer must be closed before deletion", file.delete())
            discarded.countDown()
        }
        fun awaitDiscarded() = discarded.await()
    }

    private class Response(
        val code: Int,
        val body: Body = Body(ByteArray(0), 0L),
        val headers: Map<String, String?> = emptyMap(),
        val length: Long = -1L,
    )

    private class Node(private val respond: Node.(Long) -> Response) {
        val node get() = this
        val starts = CopyOnWriteArrayList<Long>()
        val urls = CopyOnWriteArrayList<String>()
        private val bodies = CopyOnWriteArrayList<Body>()
        private val arrivals = LinkedBlockingQueue<Unit>()

        fun open(url: String): HttpURLConnection = object : HttpURLConnection(URL(url)) {
            private lateinit var response: Response
            private var range = ""
            override fun setRequestProperty(key: String, value: String) {
                if (key == "Range") range = value
            }
            override fun connect() {
                val start = range.removePrefix("bytes=").removeSuffix("-").toLong()
                starts.add(start)
                urls.add(url.toString())
                response = respond(start)
                bodies.add(response.body)
                arrivals.add(Unit)
            }
            override fun getResponseCode() = response.code
            override fun getHeaderField(name: String) = response.headers[name]
            override fun getContentLengthLong() = response.length
            override fun getInputStream(): InputStream = response.body
            override fun disconnect() {
                if (::response.isInitialized) response.body.close()
            }
            override fun usingProxy() = false
        }

        fun body(index: Int): Body {
            while (bodies.size <= index) arrivals.poll(1, TimeUnit.SECONDS)
            return bodies[index]
        }
    }

    /** Body that delivers [allowed] bytes and then blocks, or breaks the connection. */
    private class Body(
        private val content: ByteArray,
        start: Long,
        private var allowed: Int = ALL,
        private val breaks: Boolean = false,
    ) : InputStream() {
        private val lock = Object()
        private var drained = false
        @Volatile var position = start
            private set
        @Volatile var closed = false
            private set

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
            while (!closed && allowed == 0 && position < content.size) {
                if (breaks) throw IOException("connection reset")
                drained = true
                lock.notifyAll()
                lock.wait()
            }
            if (closed) throw IOException("closed")
            if (position >= content.size) return -1
            val count = minOf(length, allowed, content.size - position.toInt())
            content.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            position += count
            allowed -= count
            count
        }

        fun allowAll() = synchronized(lock) {
            allowed = ALL
            lock.notifyAll()
        }

        fun awaitDrained() = synchronized(lock) {
            while (!drained) lock.wait()
        }

        override fun close() = synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
    }

    private companion object {
        const val MB = 1024 * 1024
        const val ALL = Int.MAX_VALUE
        fun tempDirectory(): File = Files.createTempDirectory("video-stream").toFile()
    }
}
