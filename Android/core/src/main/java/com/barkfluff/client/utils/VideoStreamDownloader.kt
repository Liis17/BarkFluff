package com.barkfluff.client.utils

import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

sealed interface VideoStreamState {
    data object Streaming : VideoStreamState
    data class Ready(val file: File) : VideoStreamState
    data class Failed(val reason: String) : VideoStreamState
}

/** Owner of the sparse staging file. [publish] consumes the file even when it throws. */
interface VideoStreamStorage {
    fun create(): File
    fun publish(file: File): File
    fun discard(file: File)
}

/**
 * Downloads one video over a single HTTP connection into a sparse file, starting where the player
 * reads and then filling the remaining gaps. All request and retry decisions are made here;
 * [Reader] only waits for bytes that are already on disk.
 */
class VideoStreamDownloader(
    private val storage: VideoStreamStorage,
    private val downloadUrl: suspend () -> String?,
    private val openConnection: (String) -> HttpURLConnection,
    private val isSessionCurrent: () -> Boolean,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val _state = MutableStateFlow<VideoStreamState>(VideoStreamState.Streaming)
    val state: StateFlow<VideoStreamState> = _state.asStateFlow()

    // Guarded by lock. Network, disk writes and publication always run outside it.
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val ranges = LoadedRanges()
    private var staging: File? = null
    private var total = UNKNOWN
    private var rangeSupported = false
    private var wanted = 0L
    private var position = 0L
    private var request: Job? = null
    private var closed = false

    // Touched only by the download coroutine and its current request, which never overlap.
    private var url: String? = null
    private var urlRefreshed = false
    private var failures = 0
    private var peakLoaded = 0L

    init {
        scope.launch { run() }
    }

    fun reader() = Reader()

    /** End of the gapless loaded part that contains [from]; both are fractions of the file. */
    fun downloadedFraction(from: Float): Float = lock.withLock {
        when {
            _state.value is VideoStreamState.Ready -> 1f
            total <= 0L -> 0f
            else -> ranges.endAt((from.coerceIn(0f, 1f) * total).toLong()).toFloat() / total
        }
    }

    /** Continues a failed download; does nothing in any other state. */
    fun retry() {
        lock.withLock {
            if (closed || _state.value !is VideoStreamState.Failed) return
            _state.value = VideoStreamState.Streaming
        }
        scope.launch { run() }
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            if (_state.value !is VideoStreamState.Ready) _state.value = VideoStreamState.Failed("Closed")
            changed.signalAll()
        }
        scope.cancel()
        CoroutineScope(dispatcher).launch {
            scope.coroutineContext.job.join()
            discardStaging()
        }
    }

    private suspend fun run() {
        failures = 0
        urlRefreshed = false
        val file = try {
            stagingFile()
        } catch (_: Exception) {
            return fail("Cache is unavailable")
        }
        val failure = try {
            RandomAccessFile(file, "rw").use { fill(it) }
        } catch (_: IOException) {
            WRITE_FAILED
        }
        if (failure != null) {
            if (!failure.keepLoaded) discardStaging()
            return fail(failure.reason)
        }
        // Readers holding no descriptor wait until the renamed file is known.
        lock.withLock { staging = null }
        // A cleared cache or a closed session is reported here as CancellationException.
        val published = try {
            storage.publish(file)
        } catch (_: Exception) {
            return fail("Publication failed")
        }
        lock.withLock {
            _state.value = VideoStreamState.Ready(published)
            changed.signalAll()
        }
    }

    private fun stagingFile(): File {
        lock.withLock { staging }?.takeIf(File::isFile)?.let { return it }
        discardStaging()
        val created = storage.create()
        peakLoaded = 0L
        lock.withLock {
            ranges.clear()
            total = UNKNOWN
            rangeSupported = false
            staging = created
        }
        return created
    }

    private fun discardStaging() {
        lock.withLock { staging.also { staging = null } }?.let { runCatching { storage.discard(it) } }
    }

    private fun fail(reason: String) = lock.withLock {
        _state.value = VideoStreamState.Failed(reason)
        changed.signalAll()
    }

    /** Requests gaps one by one; returns null once the whole file is on disk. */
    private suspend fun fill(output: RandomAccessFile): Outcome.Failure? = supervisorScope {
        while (true) {
            if (!isSessionCurrent()) return@supervisorScope SESSION_CLOSED
            val attempt = lock.withLock {
                nextGap()?.let { start ->
                    position = start
                    async(start = CoroutineStart.LAZY) { transfer(output, start) }.also { request = it }
                }
            } ?: break
            val outcome = try {
                attempt.await()
            } catch (_: CancellationException) {
                // Either the whole download was cancelled or a reader moved to another position.
                ensureActive()
                continue
            }
            when (outcome) {
                Outcome.Done -> Unit
                is Outcome.Failure -> return@supervisorScope outcome
                Outcome.UrlExpired -> {
                    if (urlRefreshed) return@supervisorScope Outcome.Failure("HTTP 404", keepLoaded = true)
                    urlRefreshed = true
                    url = null
                }
                is Outcome.Retry -> {
                    val backoff = RETRY_DELAYS_MS.getOrNull(failures++)
                        ?: return@supervisorScope Outcome.Failure("Connection lost", keepLoaded = true)
                    pause(outcome.delayMs ?: backoff)
                }
            }
        }
        output.setLength(lock.withLock { total })
        output.fd.sync()
        null
    }

    private fun nextGap(): Long? {
        if (total < 0L) return ranges.endAt(0L)
        return ranges.endAt(wanted).takeIf { it < total } ?: ranges.endAt(0L).takeIf { it < total }
    }

    private suspend fun transfer(output: RandomAccessFile, start: Long): Outcome {
        val self = currentCoroutineContext().job
        return try {
            val link = url ?: downloadUrl().also {
                currentCoroutineContext().ensureActive()
                url = it
            } ?: return Outcome.Retry()
            if (!isSessionCurrent()) return SESSION_CLOSED
            coroutineScope {
                val connection = openConnection(link)
                connection.connectTimeout = 30_000
                connection.readTimeout = 60_000
                connection.setRequestProperty("Range", "bytes=$start-")
                // Disconnecting before connect() would be lost, so the watcher starts after it.
                connection.connect()
                val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        runCatching { connection.disconnect() }
                    }
                }
                try {
                    receive(connection, output, start, self)
                } finally {
                    cancellation.cancel()
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            Outcome.Retry()
        }
    }

    private suspend fun receive(
        connection: HttpURLConnection,
        output: RandomAccessFile,
        start: Long,
        self: Job,
    ): Outcome {
        val code = connection.responseCode
        currentCoroutineContext().ensureActive()
        var at = start
        val limit = when (code) {
            HttpURLConnection.HTTP_PARTIAL -> acceptPartial(connection.getHeaderField("Content-Range"), start)
            HttpURLConnection.HTTP_OK -> {
                at = 0L
                acceptFull(connection.contentLengthLong, self)
            }
            HttpURLConnection.HTTP_NOT_FOUND -> return Outcome.UrlExpired
            HttpURLConnection.HTTP_UNAVAILABLE -> return Outcome.Retry(
                connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                    ?.coerceIn(0L, MAX_RETRY_AFTER_SECONDS)?.times(1_000L),
            )
            in 500..599 -> return Outcome.Retry()
            else -> return Outcome.Failure("HTTP $code", keepLoaded = false)
        } ?: return Outcome.Failure("Response does not match the file", keepLoaded = false)
        urlRefreshed = false

        var grew = false
        val buffer = ByteArray(BUFFER_BYTES)
        val input = connection.inputStream
        while (at < limit) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - at).toInt())
            currentCoroutineContext().ensureActive()
            if (count < 0) break
            if (!isSessionCurrent()) return SESSION_CLOSED
            try {
                output.seek(at)
                output.write(buffer, 0, count)
            } catch (_: IOException) {
                return WRITE_FAILED
            }
            lock.withLock {
                ranges.add(at, at + count)
                at += count
                if (request === self) position = at
                if (ranges.size > peakLoaded) {
                    peakLoaded = ranges.size
                    failures = 0
                    grew = true
                }
                changed.signalAll()
            }
        }
        if (limit == Long.MAX_VALUE) {
            // A full response without a length ends the file wherever the body ends.
            return lock.withLock {
                if (total >= 0L && total != at) return@withLock Outcome.Failure("Size changed", keepLoaded = false)
                total = at
                Outcome.Done
            }
        }
        return if (at >= limit || grew) Outcome.Done else Outcome.Retry()
    }

    /** Returns where this response has to stop, or null when it belongs to another file or place. */
    private fun acceptPartial(contentRange: String?, start: Long): Long? {
        val match = contentRange?.trim()?.let(CONTENT_RANGE::matchEntire) ?: return null
        val first = match.groupValues[1].toLongOrNull()
        val size = match.groupValues[2].toLongOrNull() ?: return null
        return lock.withLock {
            if (first != start || start >= size || (total >= 0L && total != size)) return null
            total = size
            rangeSupported = true
            changed.signalAll()
            minOf(ranges.nextStart(start), size)
        }
    }

    /** The node ignores Range: everything is written again from zero and played once complete. */
    private fun acceptFull(length: Long, self: Job): Long? = lock.withLock {
        if (length >= 0L && total >= 0L && total != length) return null
        ranges.clear()
        rangeSupported = false
        if (request === self) position = 0L
        if (length >= 0L) total = length
        if (length >= 0L) length else Long.MAX_VALUE
    }

    /** Blocking view of the file for one player data source. */
    inner class Reader : Closeable {
        private var input: RandomAccessFile? = null
        private var inputFile: File? = null
        private var offset = 0L
        private var size = 0L
        @Volatile private var readerClosed = false

        /** Waits for the file size and returns the bytes left after [position], negative when past the end. */
        fun open(position: Long): Long {
            readerClosed = false
            size = await { if (rangeSupported || _state.value is VideoStreamState.Ready) total else null }
            offset = position
            return size - position
        }

        /** Returns the number of bytes read or -1 at the end of the file. */
        fun read(buffer: ByteArray, bufferOffset: Int, length: Int): Int {
            if (length == 0) return 0
            if (offset >= size) return -1
            while (true) {
                val (file, end) = await(offset) {
                    val ready = _state.value as? VideoStreamState.Ready
                    val available = staging
                    val loadedEnd = ranges.endAt(offset)
                    when {
                        ready != null -> ready.file to size
                        rangeSupported && available != null && loadedEnd > offset -> available to loadedEnd
                        else -> null
                    }
                }
                val source = try {
                    openInput(file)
                } catch (error: FileNotFoundException) {
                    // Publication may rename the staging file before it is opened here.
                    if (lock.withLock { staging == file || (_state.value as? VideoStreamState.Ready)?.file == file }) throw error
                    continue
                }
                source.seek(offset)
                val count = source.read(buffer, bufferOffset, minOf(length.toLong(), end - offset).toInt())
                if (count <= 0) throw IOException("Video file is truncated")
                offset += count
                return count
            }
        }

        override fun close() {
            readerClosed = true
            lock.withLock { changed.signalAll() }
            input?.close()
            input = null
            inputFile = null
        }

        private fun openInput(file: File): RandomAccessFile {
            input?.takeIf { inputFile == file }?.let { return it }
            input?.close()
            input = null
            return RandomAccessFile(file, "r").also {
                input = it
                inputFile = file
            }
        }

        /** [result] runs under the lock; [position] is the byte the player is blocked on, if any. */
        private inline fun <T : Any> await(position: Long? = null, result: () -> T?): T {
            while (true) {
                if (!isSessionCurrent()) throw IOException("Media session is closed")
                val stale = lock.withLock {
                    if (closed || readerClosed) throw InterruptedIOException("Video stream is closed")
                    if (position != null) wanted = position
                    result()?.let { return it }
                    (_state.value as? VideoStreamState.Failed)?.let { throw IOException(it.reason) }
                    val abandoned = position?.let(::moveRequest)
                    if (abandoned == null) {
                        try {
                            // Bounded because the session gate has no listener to wake this thread.
                            changed.await(SESSION_POLL_MS, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            throw InterruptedIOException("Video read interrupted")
                        }
                    }
                    abandoned
                }
                stale?.cancel()
            }
        }
    }

    /** Points the downloader at [target] and returns the request to cancel, if it is too far away. */
    private fun moveRequest(target: Long): Job? {
        if (!rangeSupported || target in position..position + WAIT_AHEAD_BYTES) return null
        position = target
        return request.also { request = null }
    }

    private sealed interface Outcome {
        data object Done : Outcome
        data object UrlExpired : Outcome
        data class Retry(val delayMs: Long? = null) : Outcome
        data class Failure(val reason: String, val keepLoaded: Boolean) : Outcome
    }

    private companion object {
        const val UNKNOWN = -1L
        const val BUFFER_BYTES = 64 * 1024
        const val WAIT_AHEAD_BYTES = 512L * 1024L
        const val SESSION_POLL_MS = 500L
        const val MAX_RETRY_AFTER_SECONDS = 60L
        val RETRY_DELAYS_MS = listOf(1_000L, 2_000L, 4_000L)
        val CONTENT_RANGE = Regex("bytes (\\d+)-\\d+/(\\d+)")
        val SESSION_CLOSED = Outcome.Failure("Media session is closed", keepLoaded = false)
        val WRITE_FAILED = Outcome.Failure("Could not write the video file", keepLoaded = true)
    }
}

/** Disjoint loaded intervals, start to exclusive end. */
private class LoadedRanges {
    private val items = TreeMap<Long, Long>()
    var size = 0L
        private set

    fun add(from: Long, to: Long) {
        var start = from
        var end = to
        while (true) {
            val overlap = items.floorEntry(end)?.takeIf { it.value >= start } ?: break
            start = minOf(start, overlap.key)
            end = maxOf(end, overlap.value)
            items.remove(overlap.key)
            size -= overlap.value - overlap.key
        }
        items[start] = end
        size += end - start
    }

    fun clear() {
        items.clear()
        size = 0L
    }

    /** End of the interval containing [position], or [position] itself when it is not loaded. */
    fun endAt(position: Long): Long = items.floorEntry(position)?.value?.takeIf { it > position } ?: position

    fun nextStart(position: Long): Long = items.higherKey(position) ?: Long.MAX_VALUE
}
