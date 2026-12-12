package com.barkfluff.client.utils

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScopedMediaFileCacheTest {
    @Test
    fun evictsLeastRecentlyOpenedEntryAndKeepsFreshWrite() {
        var now = 1_000_000L
        val root = Files.createTempDirectory("media-lru").toFile()
        val cache = ScopedMediaFileCache(root, maxBytes = { 8L }, nowMillis = { now })

        val first = cache.saveFile("first", byteArrayOf(1, 2, 3, 4), "scope")
        val second = cache.saveFile("second", byteArrayOf(5, 6, 7, 8), "scope")
        first.setLastModified(0L)
        second.setLastModified(0L)
        assertNotNull(cache.getFile("first", "scope"))

        now += 30_000L
        val newest = cache.saveFile("newest", byteArrayOf(9, 10, 11, 12), "scope")

        assertTrue(first.isFile)
        assertFalse(second.exists())
        assertTrue(newest.isFile)
        assertEquals(8L, cache.sizeBytes("scope"))

        val tinyCache = ScopedMediaFileCache(Files.createTempDirectory("media-fresh").toFile(), maxBytes = { 2L })
        val opened = tinyCache.saveFile("fresh", byteArrayOf(1, 2, 3), "scope")
        assertTrue(opened.isFile)
        assertTrue(opened.path.contains("opened_media"))
        assertEquals(0L, tinyCache.sizeBytes("scope"))
        assertNull(tinyCache.getFile("fresh", "scope"))
    }

    @Test
    fun oversizeOpenFileMustMatchItsFileIdAndScope() = runBlocking {
        val cache = ScopedMediaFileCache(
            Files.createTempDirectory("media-oversize-origin").toFile(),
            maxBytes = { 2L },
        )
        val file = cache.saveAuto(
            "oversized-id",
            ByteArrayInputStream(byteArrayOf(1, 2, 3)),
            "endpoint-a|user-1",
            maxDownloadBytes = 8L,
            contentLength = 3L,
            onProgress = {},
        )

        assertTrue(cache.isTransientFile("oversized-id", file, "endpoint-a|user-1"))
        assertFalse(cache.isTransientFile("reused-id", file, "endpoint-a|user-1"))
        assertFalse(cache.isTransientFile("oversized-id", file, "endpoint-b|user-1"))
    }

    @Test
    fun sameFileIdIsIsolatedByScopeAndReadableAfterReopen() {
        val root = Files.createTempDirectory("media-scope").toFile()
        val first = ScopedMediaFileCache(root)
        first.saveFile("reused-id", byteArrayOf(1), "endpoint-a|user-7")
        first.saveFile("reused-id", byteArrayOf(2), "endpoint-b|user-7")

        val reopened = ScopedMediaFileCache(root)
        assertArrayEquals(byteArrayOf(1), reopened.getFile("reused-id", "endpoint-a|user-7")!!.readBytes())
        assertArrayEquals(byteArrayOf(2), reopened.getFile("reused-id", "endpoint-b|user-7")!!.readBytes())
        assertTrue(reopened.deleteFile("reused-id", "endpoint-a|user-7"))
        assertNull(reopened.getFile("reused-id", "endpoint-a|user-7"))
        assertArrayEquals(byteArrayOf(2), reopened.getFile("reused-id", "endpoint-b|user-7")!!.readBytes())
    }

    @Test
    fun oldFlatFileWithReusedIdIsNeverReturnedToNewScope() {
        val root = Files.createTempDirectory("media-legacy").toFile()
        val oldFlat = File(root, "reused-id").apply { writeBytes(byteArrayOf(4, 5)) }
        val cache = ScopedMediaFileCache(root)

        assertNull(cache.getFile("reused-id", "endpoint-b|user-1"))
        assertTrue(oldFlat.isFile)
        cache.cleanupAfterRestart()
        assertFalse(oldFlat.exists())
        assertNull(cache.getFile("reused-id", "endpoint-b|user-1"))
    }

    @Test
    fun adoptionLinksAnImmutableStagedFileOnTheSameVolume() {
        val root = Files.createTempDirectory("media-adopt").toFile()
        val staged = File(root, "outbox").apply { mkdirs() }
        val source = File(staged, "attachment").apply { writeText("sent payload") }
        val cache = ScopedMediaFileCache(File(root, "media"))

        val adopted = checkNotNull(cache.adopt("sent", source, "scope"))

        assertTrue(Files.isSameFile(source.toPath(), adopted.toPath()))
        assertTrue(source.delete())
        assertEquals("sent payload", adopted.readText())
    }

    @Test
    fun startupCleanupKeepsAnActiveDownloadStagingFile() = runBlocking {
        val cache = ScopedMediaFileCache(Files.createTempDirectory("media-active-stage").toFile())
        val bytes = byteArrayOf(1, 2, 3)

        val file = cache.saveAuto(
            "active",
            ByteArrayInputStream(bytes),
            "scope",
            maxDownloadBytes = bytes.size.toLong(),
            contentLength = bytes.size.toLong(),
            onProgress = { if (it < 100) cache.cleanupAfterRestart() },
        )

        assertArrayEquals(bytes, file.readBytes())
    }

    @Test
    fun startupCleanupDeletesOnlyOwnedPartsAndFlatLegacyFiles() {
        val root = Files.createTempDirectory("media-startup-cleanup").toFile()
        val scopeDir = File(root, ScopedMediaFileCache.scopeHash("scope")).apply { mkdirs() }
        val part = File(scopeDir, ".media-abcd-1234.part").apply { writeText("partial") }
        val unrelated = File(scopeDir, "notes.part").apply { writeText("keep") }
        val legacy = File(root, "old-id").apply { writeText("legacy") }
        val outbox = File(root, "outbox").apply { mkdirs(); File(this, "payload").writeText("keep") }
        val cache = ScopedMediaFileCache(root)

        cache.cleanupAfterRestart()

        assertFalse(part.exists())
        assertTrue(unrelated.isFile)
        assertFalse(legacy.exists())
        assertTrue(File(outbox, "payload").isFile)
    }

    @Test
    fun overLimitFreshEntriesAreTrimmedAfterGraceWithoutAnotherDownload() {
        var now = 1_000_000L
        val scheduler = ManualScheduler()
        val cache = ScopedMediaFileCache(
            Files.createTempDirectory("media-eventual-trim").toFile(),
            maxBytes = { 5L },
            nowMillis = { now },
            scheduler = scheduler,
        )
        cache.saveFile("first", byteArrayOf(1, 2, 3), "scope")
        cache.saveFile("second", byteArrayOf(4, 5, 6), "scope")
        assertEquals(6L, cache.sizeBytes("scope"))

        now += ScopedMediaFileCache.ACTIVE_FILE_GRACE_MS + 1L
        scheduler.runNext()

        assertEquals(3L, cache.sizeBytes("scope"))
        assertTrue(cache.hasOrdinaryFile("first", "scope") xor cache.hasOrdinaryFile("second", "scope"))
    }

    private class ManualScheduler : CacheMaintenanceScheduler {
        private val tasks = ArrayDeque<() -> Unit>()

        override fun schedule(delayMillis: Long, task: () -> Unit) {
            tasks.addLast(task)
        }

        fun runNext() = tasks.removeFirst().invoke()
    }

    @Test
    fun interruptedDownloadAndDeleteDuringDownloadNeverPublishPartialMedia() = runBlocking {
        val root = Files.createTempDirectory("media-interrupt").toFile()
        val cache = ScopedMediaFileCache(root)
        val broken = object : ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) {
            private var failed = false
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (failed) throw IOException("interrupted stream")
                failed = true
                return super.read(buffer, offset, minOf(2, length))
            }
        }
        val interrupted = runCatching {
            cache.saveAuto("partial", broken, "scope", 100, -1, onProgress = {})
        }
        assertTrue(interrupted.isFailure)
        assertNull(cache.getFile("partial", "scope"))

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocked = object : InputStream() {
            private var phase = 0
            override fun read(): Int = -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = when (phase++) {
                0 -> { buffer[offset] = 9; 1 }
                1 -> { entered.countDown(); release.await(5, TimeUnit.SECONDS); -1 }
                else -> -1
            }
        }
        val saving = CoroutineScope(Dispatchers.IO).async {
            cache.saveAuto("removed", blocked, "scope", 100, -1, onProgress = {})
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        cache.deleteFile("removed", "scope")
        release.countDown()
        assertTrue(runCatching { saving.await() }.isFailure)
        assertNull(cache.getFile("removed", "scope"))
        val scopeDirectory = File(root, ScopedMediaFileCache.scopeHash("scope"))
        assertTrue(scopeDirectory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun clearAfterRequestStartsPreventsLaterDownloadFromRepopulatingCache() = runBlocking {
        val root = Files.createTempDirectory("media-clear-inflight").toFile()
        val cache = ScopedMediaFileCache(root)
        val token = cache.captureWriteToken("file", "scope")!!

        assertTrue(cache.clearScope("scope"))
        val write = runCatching {
            cache.saveAuto(
                "file", ByteArrayInputStream(byteArrayOf(1, 2)), "scope", 16, -1,
                onProgress = {}, writeToken = token,
            )
        }

        assertTrue(write.isFailure)
        assertNull(cache.getFile("file", "scope"))
        assertTrue(File(root, ScopedMediaFileCache.scopeHash("scope")).listFiles().orEmpty().isEmpty())
    }
}
