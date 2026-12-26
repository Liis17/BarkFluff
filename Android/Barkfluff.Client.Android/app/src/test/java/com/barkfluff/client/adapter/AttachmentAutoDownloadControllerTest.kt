package com.barkfluff.client.adapter

import barkfluff.shared.Shared
import com.barkfluff.client.domain.media.AutoDownloadNetwork
import com.barkfluff.client.domain.media.AutoDownloadMode
import com.barkfluff.client.domain.media.AutoDownloadSettings
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentAutoDownloadControllerTest {
    private fun attachment(id: String = "photo") = Shared.MessageAttachment.newBuilder().setFileId(id)
        .setType(Shared.MessageAttachmentType.IMAGE).setAttachmentSize(100L).build()

    private class Downloads {
        data class Request(val id: String, val limit: Long, val result: CompletableDeferred<File?> = CompletableDeferred())
        val requests = mutableListOf<Request>()
        val cache = mutableMapOf<String, File>()
        val cancelled = mutableListOf<String>()
        var running = 0
        var maximumRunning = 0
        val loader = CallbackAttachmentLoader(
            urlProvider = { null }, downloadProvider = { _, _ -> null }, cachedProvider = cache::get,
            autoDownloadProvider = { id, limit, _ ->
                val request = Request(id, limit)
                requests.add(request)
                running++
                maximumRunning = maxOf(maximumRunning, running)
                try {
                    request.result.await().also { if (it != null) cache[id] = it }
                } catch (e: CancellationException) {
                    cancelled.add(id)
                    throw e
                } finally { running-- }
            },
        )
        fun complete(id: String, success: Boolean = true) {
            requests.last { it.id == id }.result.complete(if (success) File(id) else null)
        }
    }

    @Test
    fun `federated video ignores the local file with the same id`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.WIFI)
        controller.setActive(true)
        val video = attachment().toBuilder().setType(Shared.MessageAttachmentType.VIDEO).build()
        val federated = mutableListOf<AttachmentDownloadState>()
        val federatedTile = controller.bind(video.toBuilder().setOriginServer("node-b").build(), federated::add)
        federatedTile.setVisible(true)
        runCurrent()
        assertTrue(downloads.requests.isEmpty())

        val localTile = controller.bind(video) {}
        localTile.setVisible(true)
        runCurrent()
        downloads.complete("photo")
        runCurrent()
        controller.refresh()
        runCurrent()
        assertEquals(listOf<AttachmentDownloadState>(AttachmentDownloadState.Waiting), federated)
        federatedTile.close()
        localTile.close()
    }

    @Test
    fun `late cache result cannot update a recycled tile`() = runTest {
        val pending = CompletableDeferred<File?>()
        val controller = AttachmentAutoDownloadController(Downloads().loader, this) { pending.await() }
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        val tile = controller.bind(attachment(), states::add)
        tile.setVisible(true)
        runCurrent()
        tile.close()
        pending.complete(File("photo"))
        runCurrent()
        assertTrue(states.isEmpty())
    }

    @Test
    fun `external save stops the transfer and removal allows another attempt`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.WIFI)
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        controller.bind(attachment(), states::add).setVisible(true)
        runCurrent()
        downloads.cache["photo"] = File("saved")
        controller.refresh()
        runCurrent()
        assertEquals(listOf("photo"), downloads.cancelled)
        assertEquals(AttachmentDownloadState.Cached(File("saved")), states.last())
        downloads.cache.clear()
        controller.refresh()
        runCurrent()
        downloads.complete("photo")
        runCurrent()
        downloads.cache.clear()
        controller.refresh()
        runCurrent()
        assertEquals(3, downloads.requests.size)
        assertTrue(states.last() is AttachmentDownloadState.Downloading)
        controller.setActive(false)
    }

    @Test
    fun `removal after cancellation restores waiting and only leaving the screen permits retry`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.WIFI)
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        val binding = controller.bind(attachment(), states::add)
        binding.setVisible(true)
        runCurrent()
        binding.cancelDownload()
        runCurrent()
        downloads.cache["photo"] = File("saved")
        controller.refresh()
        runCurrent()
        assertTrue(states.last() is AttachmentDownloadState.Cached)
        downloads.cache.clear()
        controller.setActive(false)
        controller.setActive(true)
        runCurrent()
        assertEquals(AttachmentDownloadState.Waiting, states.last())
        assertEquals(1, downloads.requests.size)
        binding.setVisible(false)
        binding.setVisible(true)
        runCurrent()
        assertEquals(2, downloads.requests.size)
        controller.setActive(false)
    }

    @Test
    fun `targeted recheck reads only matching visible bindings including duplicates`() = runTest {
        val reads = mutableListOf<String>()
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this) {
            reads.add(it.fileId)
            downloads.cache[it.fileId]
        }
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        val hidden = controller.bind(attachment(), states::add)
        controller.bind(attachment(), states::add).apply { setVisible(true); close() }
        repeat(2) { controller.bind(attachment(), states::add).setVisible(true) }
        controller.bind(attachment("other")) {}.setVisible(true)
        runCurrent()
        assertEquals(3, reads.size)
        reads.clear()
        states.clear()
        downloads.cache["photo"] = File("saved")
        controller.recheck(setOf("photo", "missing"))
        runCurrent()
        assertEquals(listOf("photo", "photo"), reads)
        assertEquals(List(2) { AttachmentDownloadState.Cached(File("saved")) }, states)
        hidden.setVisible(true)
        runCurrent()
        assertEquals(3, states.size)
        downloads.cache.clear()
        controller.recheck(setOf("photo"))
        runCurrent()
        assertEquals(List(3) { AttachmentDownloadState.Waiting }, states.takeLast(3))
    }

    @Test
    fun `late lookup and cancelled auto result cannot replace an offline file`() = runTest {
        val stale = CompletableDeferred<File?>()
        var reads = 0
        val loader = CallbackAttachmentLoader(
            urlProvider = { null }, downloadProvider = { _, _ -> null },
            autoDownloadProvider = { _, _, _ ->
                try { kotlinx.coroutines.awaitCancellation() } catch (_: CancellationException) { File("late") }
            },
        )
        val controller = AttachmentAutoDownloadController(loader, this) {
            when (++reads) {
                1 -> null
                2 -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { stale.await() }
                else -> File("saved")
            }
        }
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.WIFI)
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        controller.bind(attachment(), states::add).setVisible(true)
        runCurrent()
        controller.recheck(setOf("photo"))
        runCurrent()
        controller.recheck(setOf("photo"))
        runCurrent()
        stale.complete(null)
        runCurrent()
        assertEquals(listOf(File("saved")), states.filterIsInstance<AttachmentDownloadState.Cached>().map { it.file })
        assertTrue(states.last() is AttachmentDownloadState.Cached)
    }

    @Test
    fun `manual oversize document remains openable only while its temporary copy is valid`() = runTest {
        val temporary = File("oversize")
        var available: File? = null
        val loader = object : AttachmentLoader by EmptyAttachmentLoader {
            override suspend fun download(fileId: String, onProgress: (Int) -> Unit): File =
                temporary.also { available = it }

            override fun documentFile(fileId: String) = available?.takeIf { fileId == "large" }
        }
        val controller = AttachmentAutoDownloadController(loader, this)
        controller.setActive(true)
        val document = attachment("large").toBuilder().setType(Shared.MessageAttachmentType.DOCUMENT).build()
        val documents = mutableListOf<AttachmentDownloadState>()
        val images = mutableListOf<AttachmentDownloadState>()
        val binding = controller.bind(document, documents::add)
        binding.setVisible(true)
        controller.bind(attachment("large"), images::add).setVisible(true)
        runCurrent()
        binding.setManualDownloading(true)
        assertEquals(temporary, loader.download("large"))
        assertEquals(null, loader.cached("large"))
        binding.setManualDownloading(false)
        runCurrent()
        assertEquals(AttachmentDownloadState.Cached(temporary), documents.last())
        assertEquals(AttachmentDownloadState.Waiting, images.last())
        available = null
        controller.recheck(setOf("large"))
        runCurrent()
        assertEquals(AttachmentDownloadState.Waiting, documents.last())
    }

    @Test
    fun `gallery layout only checks visible files and never rescans siblings`() = runTest {
        val reads = mutableListOf<String>()
        val loader = CallbackAttachmentLoader(
            urlProvider = { null }, downloadProvider = { _, _ -> null },
            cachedProvider = { reads.add(it); File(it) },
        )
        val controller = AttachmentAutoDownloadController(loader, this)
        controller.setActive(true)
        val gallery = List(100) { controller.bind(attachment("image$it")) {} }
        gallery.take(12).forEach { it.setVisible(true) }
        runCurrent()
        assertEquals(12, reads.size)
        gallery.drop(12).forEach { it.close() }
        runCurrent()
        assertEquals(12, reads.size)
    }

    @Test
    fun `user cancellation stops shared transfer without an immediate retry`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.OTHER)
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        val first = controller.bind(attachment()) { states.add(it) }
        first.setVisible(true)
        controller.bind(attachment()) {}.setVisible(true)
        runCurrent()
        first.cancelDownload()
        runCurrent()
        controller.refresh()
        runCurrent()
        assertEquals(listOf("photo"), downloads.cancelled)
        assertEquals(1, downloads.requests.size)
        assertEquals(AttachmentDownloadState.Waiting, states.last())
    }

    @Test
    fun `only a visible attachment can start and duplicate bindings share the result`() = runTest {
        val result = CompletableDeferred<File?>()
        var requests = 0
        var cached: File? = null
        val loader = CallbackAttachmentLoader(
            urlProvider = { null }, downloadProvider = { _, _ -> null },
            cachedProvider = { cached },
            autoDownloadProvider = { _, _, _ -> requests++; result.await().also { cached = it } },
        )
        val controller = AttachmentAutoDownloadController(loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.OTHER)
        controller.setActive(true)
        val attachment = Shared.MessageAttachment.newBuilder().setFileId("photo")
            .setType(Shared.MessageAttachmentType.IMAGE).setAttachmentSize(100L).build()
        val states = mutableListOf<AttachmentDownloadState>()
        val first = controller.bind(attachment, states::add)
        runCurrent()
        assertEquals(0, requests)
        first.setVisible(true)
        val second = controller.bind(attachment, states::add)
        second.setVisible(true)
        runCurrent()
        assertEquals(1, requests)
        result.complete(File("photo"))
        runCurrent()
        assertTrue(states.last() is AttachmentDownloadState.Cached)
        first.close()
        second.close()
    }

    @Test
    fun `settings and network changes preserve the running request and its original limit`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.OTHER)
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        controller.bind(attachment(), states::add).setVisible(true)
        runCurrent()
        controller.update(AutoDownloadSettings(mapOf(Shared.MessageAttachmentType.IMAGE to AutoDownloadMode.MANUAL), 512), AutoDownloadNetwork.UNAVAILABLE)
        controller.bind(attachment("second")) {}.setVisible(true)
        runCurrent()
        assertEquals(1, downloads.requests.size)
        assertEquals(2L * 1024 * 1024, downloads.requests.single().limit)
        assertTrue(downloads.cancelled.isEmpty())
        downloads.complete("photo")
        runCurrent()
        assertTrue(states.last() is AttachmentDownloadState.Cached)
        controller.setActive(false)
    }

    @Test
    fun `two transfer slots recheck queued items after policy changes`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.OTHER)
        controller.setActive(true)
        for (id in listOf("one", "two", "three")) controller.bind(attachment(id)) {}.setVisible(true)
        runCurrent()
        assertEquals(2, downloads.requests.size)
        controller.update(AutoDownloadSettings(mapOf(Shared.MessageAttachmentType.IMAGE to AutoDownloadMode.MANUAL)), AutoDownloadNetwork.OTHER)
        downloads.complete("one")
        runCurrent()
        assertEquals(2, downloads.requests.size)
        controller.update(AutoDownloadSettings(maxSizeMb = 1), AutoDownloadNetwork.OTHER)
        runCurrent()
        assertEquals(3, downloads.requests.size)
        assertEquals(1024L * 1024, downloads.requests.last().limit)
        assertEquals(2, downloads.maximumRunning)
        controller.setActive(false)
        runCurrent()
    }

    @Test
    fun `cache is available while offline and manual`() = runTest {
        val downloads = Downloads().apply { cache["photo"] = File("photo") }
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(mapOf(Shared.MessageAttachmentType.IMAGE to AutoDownloadMode.MANUAL)), AutoDownloadNetwork.UNAVAILABLE)
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        controller.bind(attachment(), states::add).setVisible(true)
        runCurrent()
        assertEquals(AttachmentDownloadState.Cached(File("photo")), states.last())
        assertTrue(downloads.requests.isEmpty())
    }

    @Test
    fun `failure does not loop and a recycled binding can retry`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.OTHER)
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        val binding = controller.bind(attachment(), states::add).apply { setVisible(true) }
        runCurrent()
        downloads.complete("photo", false)
        runCurrent()
        controller.refresh()
        runCurrent()
        assertEquals(1, downloads.requests.size)
        assertEquals(AttachmentDownloadState.Failed, states.last())
        binding.close()
        controller.bind(attachment(), states::add).setVisible(true)
        runCurrent()
        assertEquals(2, downloads.requests.size)
        controller.setActive(false)
        runCurrent()
    }

    @Test
    fun `lifecycle cancellation releases the claim so resume can start again`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.OTHER)
        controller.setActive(true)
        controller.bind(attachment()) {}.setVisible(true)
        runCurrent()
        controller.setActive(false)
        runCurrent()
        assertEquals(listOf("photo"), downloads.cancelled)
        controller.setActive(true)
        runCurrent()
        assertEquals(2, downloads.requests.size)
        controller.setActive(false)
        runCurrent()
    }

    @Test
    fun `recycling before coroutine starts also releases the claim`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.OTHER)
        controller.setActive(true)
        controller.bind(attachment()) {}.apply { setVisible(true); close() }
        runCurrent()
        assertTrue(downloads.requests.isEmpty())
        controller.bind(attachment()) {}.setVisible(true)
        runCurrent()
        assertEquals(1, downloads.requests.size)
        controller.setActive(false)
        runCurrent()
    }

    @Test
    fun `manual download prevents an automatic duplicate even after policy updates`() = runTest {
        val downloads = Downloads()
        val controller = AttachmentAutoDownloadController(downloads.loader, this)
        controller.update(AutoDownloadSettings(mapOf(Shared.MessageAttachmentType.IMAGE to AutoDownloadMode.MANUAL)), AutoDownloadNetwork.OTHER)
        controller.setActive(true)
        val states = mutableListOf<AttachmentDownloadState>()
        val binding = controller.bind(attachment(), states::add).apply { setVisible(true); setManualDownloading(true) }
        controller.update(AutoDownloadSettings(), AutoDownloadNetwork.OTHER)
        controller.bind(attachment()) {}.setVisible(true)
        runCurrent()
        assertTrue(downloads.requests.isEmpty())
        downloads.cache["photo"] = File("photo")
        controller.recheck(setOf("photo"))
        runCurrent()
        assertTrue(states.isEmpty())
        binding.setManualDownloading(false)
        runCurrent()
        assertEquals(AttachmentDownloadState.Cached(File("photo")), states.last())
        assertTrue(downloads.requests.isEmpty())
    }

    @Test
    fun `forbidden queued items immediately restore manual action while started transfers keep running`() = runTest {
        val denied = listOf(
            AutoDownloadSettings(mapOf(Shared.MessageAttachmentType.IMAGE to AutoDownloadMode.MANUAL)) to AutoDownloadNetwork.WIFI,
            AutoDownloadSettings(maxSizeMb = 1) to AutoDownloadNetwork.WIFI,
            AutoDownloadSettings() to AutoDownloadNetwork.UNAVAILABLE,
        )
        for ((settings, network) in denied) {
            val downloads = Downloads()
            val controller = AttachmentAutoDownloadController(downloads.loader, this)
            controller.update(AutoDownloadSettings(), AutoDownloadNetwork.WIFI)
            controller.setActive(true)
            val runningStates = mutableListOf<AttachmentDownloadState>()
            val queuedStates = mutableListOf<AttachmentDownloadState>()
            controller.bind(attachment("one"), runningStates::add).setVisible(true)
            controller.bind(attachment("two")) {}.setVisible(true)
            val queued = attachment("three").toBuilder().setAttachmentSize(3L * 1024 * 1024 / 2).build()
            controller.bind(queued, queuedStates::add).setVisible(true)
            runCurrent()
            assertEquals(2, downloads.requests.size)
            controller.update(settings, network)
            runCurrent()
            assertEquals(AttachmentDownloadState.Waiting, queuedStates.last())
            assertTrue(runningStates.last() is AttachmentDownloadState.Downloading)
            assertTrue(downloads.cancelled.isEmpty())
            assertEquals(2, downloads.running)
            controller.setActive(false)
            runCurrent()
        }
    }
}
