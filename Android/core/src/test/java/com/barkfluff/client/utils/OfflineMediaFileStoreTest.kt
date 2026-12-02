package com.barkfluff.client.utils

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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

class OfflineMediaFileStoreTest {
    @Test
    fun filesPersistAcrossStoreRecreationAndRemainScopedByEndpointAndUser() = runBlocking {
        val root = Files.createTempDirectory("offline-media-scope").toFile()
        val store = testStore(root)
        val firstSource = source(root, "first.bin", byteArrayOf(1, 2, 3))
        val secondSource = source(root, "second.bin", byteArrayOf(7, 8, 9))

        store.setLimit("endpoint-a|user-5", 64)
        store.setLimit("endpoint-b|user-5", 64)
        assertEquals(OfflineMediaSaveResult.SAVED, store.save("endpoint-a|user-5", "reused", "first.bin", "application/octet-stream", firstSource))
        assertEquals(OfflineMediaSaveResult.SAVED, store.save("endpoint-b|user-5", "reused", "second.bin", "application/octet-stream", secondSource))

        val reopened = testStore(root)
        assertArrayEquals(byteArrayOf(1, 2, 3), reopened.getFile("endpoint-a|user-5", "reused")!!.readBytes())
        assertArrayEquals(byteArrayOf(7, 8, 9), reopened.getFile("endpoint-b|user-5", "reused")!!.readBytes())
        assertTrue(reopened.delete("endpoint-a|user-5", "reused"))
        assertNull(reopened.getFile("endpoint-a|user-5", "reused"))
        assertNotNull(reopened.getFile("endpoint-b|user-5", "reused"))
    }

    @Test
    fun loweringLimitKeepsSavedFilesAndPausesNewSavesUntilCapacityReturns() = runBlocking {
        val root = Files.createTempDirectory("offline-media-limit").toFile()
        val store = testStore(root)
        store.setLimit("scope", 12)
        val eightBytes = source(root, "saved.bin", ByteArray(8) { it.toByte() })
        val twoBytes = source(root, "new.bin", byteArrayOf(2, 3))
        assertEquals(OfflineMediaSaveResult.SAVED, store.save("scope", "saved", "saved.bin", "application/octet-stream", eightBytes))

        store.setLimit("scope", 4)
        val lowered = store.snapshot("scope")
        assertEquals(8L, lowered.usedBytes)
        assertEquals(4L, lowered.limitBytes)
        assertFalse(lowered.acceptingSaves)
        assertNotNull(store.getFile("scope", "saved"))
        assertEquals(OfflineMediaSaveResult.LIMIT_EXCEEDED, store.save("scope", "new", "new.bin", "application/octet-stream", twoBytes))

        assertTrue(store.delete("scope", "saved"))
        store.setLimit("scope", 12)
        assertEquals(OfflineMediaSaveResult.SAVED, store.save("scope", "new", "new.bin", "application/octet-stream", twoBytes))
        assertEquals(2L, store.snapshot("scope").usedBytes)
    }

    @Test
    fun setLimitDoesNotPublishWhenSessionClosesBeforeAtomicRename() = runBlocking {
        val root = Files.createTempDirectory("offline-media-limit-session").toFile()
        val token = MediaSessionToken("scope", 7L)
        val store = OfflineMediaFileStore(
            root = root,
            defaultLimitBytes = 4096,
            maxLimitBytes = 8192,
            minLimitBytes = 0,
            isSessionCurrent = { true },
            publishForSession = { _, _ -> null },
        )

        val result = runCatching { store.setLimit("scope", 2048, token) }

        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(4096L, store.snapshot("scope").limitBytes)
        assertTrue(root.walkTopDown().none { it.name.startsWith(".limit-") && it.extension == "part" })
    }

    @Test
    fun cacheOnlyCleanupDoesNotTouchPinnedFilesAndScopeClearRemovesOnlyItsFiles() = runBlocking {
        val root = Files.createTempDirectory("offline-media-cleanup").toFile()
        val store = testStore(File(root, "offline"))
        val cache = ScopedMediaFileCache(File(root, "cache"))
        val pinnedSource = source(root, "pinned.bin", byteArrayOf(5, 6))
        store.setLimit("scope-a", 64)
        store.setLimit("scope-b", 64)
        store.save("scope-a", "same-id", "pinned.bin", "application/octet-stream", pinnedSource)
        store.save("scope-b", "same-id", "pinned.bin", "application/octet-stream", pinnedSource)
        cache.saveFile("same-id", byteArrayOf(1), "scope-a")

        assertTrue(cache.clearScope("scope-a"))
        assertNotNull(store.getFile("scope-a", "same-id"))
        assertTrue(store.clearScope("scope-a"))
        assertNull(store.getFile("scope-a", "same-id"))
        assertNotNull(store.getFile("scope-b", "same-id"))
    }

    @Test
    fun deletingCorruptOrdinaryEntryDoesNotRemovePinnedCopyWithSameId() = runBlocking {
        val root = Files.createTempDirectory("offline-media-independent-delete").toFile()
        val store = testStore(File(root, "offline"))
        val cache = ScopedMediaFileCache(File(root, "cache"))
        val pinnedSource = source(root, "pinned.bin", byteArrayOf(5, 6, 7))
        store.setLimit("scope", 64)
        store.save("scope", "same-id", "pinned.bin", "application/octet-stream", pinnedSource)
        cache.saveFile("same-id", byteArrayOf(0), "scope")

        assertTrue(cache.deleteFile("same-id", "scope"))

        assertNull(cache.getFile("same-id", "scope"))
        assertArrayEquals(byteArrayOf(5, 6, 7), store.getFile("scope", "same-id")!!.readBytes())
    }

    @Test
    fun removeDuringSaveInvalidatesStagedEntryBeforeAtomicPublish() = runBlocking {
        val root = Files.createTempDirectory("offline-media-race").toFile()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = OfflineMediaFileStore(
            root,
            defaultLimitBytes = 4096,
            maxLimitBytes = 8192,
            minLimitBytes = 0,
            onCopyProgress = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            },
        )
        store.setLimit("scope", 4096)
        val input = source(root, "race.bin", ByteArray(1024) { 42 })

        val saving = CoroutineScope(Dispatchers.IO).async {
            store.save("scope", "race", "race.bin", "application/octet-stream", input)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val removing = CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.UNDISPATCHED) {
            store.delete("scope", "race")
        }
        release.countDown()

        assertEquals(OfflineMediaSaveResult.CANCELLED, saving.await())
        assertTrue(removing.await())
        assertNull(store.getFile("scope", "race"))
        assertTrue(store.snapshot("scope").files.isEmpty())
        assertTrue(root.walkTopDown().none { it.name.startsWith(".pending-") })
    }

    @Test
    fun clearAfterOfflineSaveRequestStartsPreventsLatePublish() = runBlocking {
        val root = Files.createTempDirectory("offline-media-clear-inflight").toFile()
        val store = testStore(root)
        store.setLimit("scope", 64)
        val input = source(root, "late.bin", byteArrayOf(4, 5))
        val token = store.captureSaveToken("scope", "late")!!

        assertTrue(store.clearScope("scope"))
        assertEquals(
            OfflineMediaSaveResult.CANCELLED,
            store.save("scope", "late", "late.bin", "application/octet-stream", input, token),
        )

        assertNull(store.getFile("scope", "late"))
        assertTrue(store.snapshot("scope").files.isEmpty())
    }

    private fun testStore(root: File) = OfflineMediaFileStore(
        root = root,
        defaultLimitBytes = 32,
        maxLimitBytes = 128,
        minLimitBytes = 0,
    )

    private fun source(root: File, name: String, bytes: ByteArray): File =
        File(root, name).apply { parentFile?.mkdirs(); writeBytes(bytes) }
}
