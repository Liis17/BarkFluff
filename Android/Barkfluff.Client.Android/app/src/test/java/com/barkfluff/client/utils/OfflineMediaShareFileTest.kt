package com.barkfluff.client.utils

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineMediaShareFileTest {
    @Test
    fun startupCleanupRemovesOnlyOwnedPartsAndExpiredScopedCopies() {
        val root = Files.createTempDirectory("offline-share-startup").toFile()
        val scopeA = File(root, MediaSessionGate.scopeKey("endpoint-a|user-1")).apply { mkdirs() }
        val scopeB = File(root, MediaSessionGate.scopeKey("endpoint-b|user-1")).apply { mkdirs() }
        val orphanPart = File(scopeA, ".share-abcd-1234.part").apply { writeText("partial") }
        val expired = File(scopeA, "share_old.pdf").apply {
            writeText("expired")
            setLastModified(System.currentTimeMillis() - 25L * 60L * 60L * 1000L)
        }
        val unrelated = File(scopeA, "notes.part").apply { writeText("keep") }
        val otherScopeCopy = File(scopeB, "share_current.pdf").apply { writeText("keep") }
        val revoked = mutableListOf<File>()

        OfflineMediaShareFile.cleanupRoot(root, revoke = revoked::add)

        assertFalse(orphanPart.exists())
        assertFalse(expired.exists())
        assertTrue(unrelated.isFile)
        assertTrue(otherScopeCopy.isFile)
        assertTrue(revoked.contains(expired))
    }

    @Test
    fun expiredShareCopyCleanupCanRevokeItsScopedUriGrant() {
        val root = Files.createTempDirectory("offline-share-ttl").toFile()
        val scope = File(root, MediaSessionGate.scopeKey("node|user-2")).apply { mkdirs() }
        val copied = File(scope, "share_expired.pdf").apply { writeText("copy") }
        val now = copied.lastModified() + 25L * 60L * 60L * 1000L
        val revoked = mutableListOf<File>()

        OfflineMediaShareFile.cleanupRoot(root, now, revoked::add)

        assertFalse(copied.exists())
        assertEquals(listOf(copied), revoked)
    }

    @Test
    fun scopedLogoutCleanupLeavesOtherShareDirectoryUntouched() {
        val root = Files.createTempDirectory("offline-share-scope-cleanup").toFile()
        val scopeA = "endpoint-a|user-1"
        val scopeB = "endpoint-b|user-1"
        val first = File(root, MediaSessionGate.scopeKey(scopeA)).apply { mkdirs() }
        val second = File(root, MediaSessionGate.scopeKey(scopeB)).apply { mkdirs() }
        File(first, "share_a.pdf").writeText("first")
        val preserved = File(second, "share_b.pdf").apply { writeText("second") }

        assertTrue(OfflineMediaShareFile.clearScope(root, scopeA))

        assertFalse(first.exists())
        assertTrue(preserved.isFile)
    }

    @Test
    fun legacyClipboardCleanupRemovesOnlyGeneratedMediaCopies() {
        val directory = Files.createTempDirectory("offline-share-legacy-clipboard").toFile()
        val oldCopy = File(directory, "img_1730400000000.jpg").apply { writeText("old") }
        val unrelated = File(directory, "keep.part").apply { writeText("keep") }

        OfflineMediaShareFile.cleanupLegacyClipboard(directory)

        assertFalse(oldCopy.exists())
        assertTrue(unrelated.isFile)
        assertTrue(directory.isDirectory)
    }

    @Test
    fun temporaryShareCopyEnforcesPerFileSizeLimit() {
        assertTrue(OfflineMediaShareFile.isCopySizeAllowed(512L * 1024L * 1024L))
        assertFalse(OfflineMediaShareFile.isCopySizeAllowed(512L * 1024L * 1024L + 1L))
        assertFalse(OfflineMediaShareFile.isCopySizeAllowed(-1L))
    }
}
