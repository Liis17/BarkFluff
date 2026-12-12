package com.barkfluff.client.stickers

import barkfluff.files.FilesApiOuterClass.GetStickerPackResponse
import barkfluff.files.FilesApiOuterClass.StickerInfo
import barkfluff.files.FilesApiOuterClass.StickerPackContent
import barkfluff.files.FilesApiOuterClass.StickerPackInfo
import com.barkfluff.client.adapter.StickerPanelItem
import com.barkfluff.client.domain.gateway.StickerGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StickerPanelControllerTest {

    @Test
    fun failedLoadShowsErrorAndOpenRetriesUntilServerAnswers() = runTest {
        var calls = 0
        val gateway = FakeStickerGateway(myPacksHandler = {
            calls++
            if (calls == 1) Result.failure(IllegalStateException("offline"))
            else Result.success(listOf(content("pack-a", "sticker-a")))
        })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(this, gateway, rendered = rendered)

        controller.open()
        runCurrent()
        assertEquals(listOf(StickerPanelItem.Loading), rendered.first())
        advanceUntilIdle()
        assertEquals(listOf(StickerPanelItem.Error), rendered.last())
        assertFalse(controller.loaded)

        controller.open()
        advanceUntilIdle()

        assertEquals(listOf(header("pack-a", "sticker-a"), stickerItem("sticker-a", "pack-a")), rendered.last())
        assertTrue(controller.loaded)
        assertEquals(2, gateway.myPacksCalls)
    }

    @Test
    fun openShowsCachedPacksThenReplacesThemWithServerAnswer() = runTest {
        val cached = listOf(section("old", "old-sticker"))
        var cache: List<StickerPackSection>? = cached
        val saved = mutableListOf<List<StickerPackSection>>()
        val gateway = FakeStickerGateway(myPacksHandler = {
            Result.success(listOf(content("fresh", "fresh-sticker")))
        })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(
            this, gateway,
            cached = { cache },
            saveCache = { cache = it; saved += it },
            rendered = rendered,
        )

        controller.open()
        runCurrent()
        assertEquals(listOf(header("old", "old-sticker"), stickerItem("old-sticker", "old")), rendered.first())
        advanceUntilIdle()

        assertEquals(listOf(header("fresh", "fresh-sticker"), stickerItem("fresh-sticker", "fresh")), rendered.last())
        assertEquals(1, saved.size)
        assertEquals("fresh", cache!!.single().packId)
    }

    @Test
    fun failedRefreshKeepsCachedPacksAndDoesNotOverwriteCache() = runTest {
        val cached = listOf(section("old", "old-sticker"))
        val saved = mutableListOf<List<StickerPackSection>>()
        val gateway = FakeStickerGateway(myPacksHandler = { Result.failure(IllegalStateException("offline")) })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(
            this, gateway,
            cached = { cached },
            saveCache = { saved += it },
            rendered = rendered,
        )

        controller.open()
        advanceUntilIdle()

        assertEquals(
            listOf(header("old", "old-sticker"), stickerItem("old-sticker", "old"), StickerPanelItem.Error),
            rendered.last(),
        )
        assertTrue(saved.isEmpty())
        assertFalse(controller.loaded)
    }

    @Test
    fun successfulEmptyListClearsCacheAndShowsEmptyState() = runTest {
        var clearCount = 0
        val gateway = FakeStickerGateway(myPacksHandler = { Result.success(emptyList()) })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(
            this, gateway,
            cached = { listOf(section("old", "old-sticker")) },
            clearCache = { clearCount++ },
            rendered = rendered,
        )

        controller.open()
        advanceUntilIdle()

        assertEquals(listOf(StickerPanelItem.Empty), rendered.last())
        assertEquals(1, clearCount)
        assertTrue(controller.loaded)
    }

    @Test
    fun duplicateOpenWhileRequestIsActiveDoesNotStartAnotherRequest() = runTest {
        val response = CompletableDeferred<Result<List<StickerPackContent>>>()
        val gateway = FakeStickerGateway(myPacksHandler = { response.await() })
        val controller = controller(this, gateway, rendered = mutableListOf())

        controller.open()
        controller.open()
        controller.retry()
        runCurrent()
        assertEquals(1, gateway.myPacksCalls)

        response.complete(Result.success(emptyList()))
        advanceUntilIdle()
        assertEquals(1, gateway.myPacksCalls)
    }

    @Test
    fun packsChangedDuringRequestRequestsOneMoreRefresh() = runTest {
        val response = CompletableDeferred<Result<List<StickerPackContent>>>()
        val gateway = FakeStickerGateway(myPacksHandler = { response.await() })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(this, gateway, rendered = rendered)

        controller.open()
        controller.onPacksChanged()
        runCurrent()
        assertEquals(1, gateway.myPacksCalls)

        response.complete(Result.success(emptyList()))
        advanceUntilIdle()
        assertEquals(2, gateway.myPacksCalls)
    }

    @Test
    fun reopenAfterLoadRefreshesThePanel() = runTest {
        var calls = 0
        val gateway = FakeStickerGateway(myPacksHandler = {
            calls++
            Result.success(listOf(content("pack-$calls", "sticker-$calls")))
        })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(this, gateway, rendered = rendered)

        controller.open()
        advanceUntilIdle()
        controller.open()
        advanceUntilIdle()

        assertEquals(2, gateway.myPacksCalls)
        assertEquals(listOf(header("pack-2", "sticker-2"), stickerItem("sticker-2", "pack-2")), rendered.last())
    }

    @Test
    fun recentStickersLeadTheFeedAndSkipStickersOfRemovedPacks() = runTest {
        val gateway = FakeStickerGateway(myPacksHandler = {
            Result.success(listOf(content("pack-a", "s1", "s2")))
        })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(
            this, gateway,
            recent = { listOf("s2", "removed") },
            rendered = rendered,
        )

        controller.open()
        advanceUntilIdle()

        assertEquals(
            listOf(
                StickerPanelItem.SectionHeader(
                    sectionId = StickerPanelLayout.RECENT_SECTION_ID,
                    title = RECENT_TITLE,
                    packId = null,
                    stickerCount = 1,
                    coverFileId = "file-s2",
                ),
                stickerItem("s2", "pack-a", sectionId = StickerPanelLayout.RECENT_SECTION_ID),
                header("pack-a", "s1", count = 2),
                stickerItem("s1", "pack-a"),
                stickerItem("s2", "pack-a"),
            ),
            rendered.last(),
        )
    }

    @Test
    fun searchByEmojiFiltersSectionsAndReportsNoMatches() = runTest {
        val gateway = FakeStickerGateway(myPacksHandler = {
            Result.success(
                listOf(
                    StickerPackContent.newBuilder()
                        .setPack(StickerPackInfo.newBuilder().setId("pack-a").setName("pack-a"))
                        .addStickers(stickerInfo("smile", "pack-a", emoji = "😀"))
                        .addStickers(stickerInfo("cat", "pack-a", emoji = "🐱"))
                        .build(),
                    StickerPackContent.newBuilder()
                        .setPack(StickerPackInfo.newBuilder().setId("pack-b").setName("pack-b"))
                        .addStickers(stickerInfo("dog", "pack-b", emoji = "🐶"))
                        .build(),
                )
            )
        })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(this, gateway, rendered = rendered)
        controller.open()
        advanceUntilIdle()

        controller.setQuery("🐱")
        assertEquals(
            listOf(
                StickerPanelItem.SectionHeader("pack-a", "pack-a", "pack-a", 1, "file-cat"),
                StickerPanelItem.Sticker(stickerInfo("cat", "pack-a", emoji = "🐱"), "pack-a"),
            ),
            rendered.last(),
        )

        controller.setQuery("🦄")
        assertEquals(listOf(StickerPanelItem.NoMatches), rendered.last())
        assertEquals(1, gateway.myPacksCalls)
    }

    @Test
    fun cancellationIsNotShownAsErrorOrCached() = runTest {
        val thrownRendered = mutableListOf<List<StickerPanelItem>>()
        val thrown = controller(
            this,
            FakeStickerGateway(myPacksHandler = { throw CancellationException("cancelled") }),
            rendered = thrownRendered,
        )
        thrown.open()
        advanceUntilIdle()
        assertEquals(listOf(StickerPanelItem.Loading), thrownRendered.last())

        val lateSaved = mutableListOf<List<StickerPackSection>>()
        val late = controller(
            this,
            FakeStickerGateway(myPacksHandler = {
                currentCoroutineContext().job.cancel()
                Result.success(listOf(content("late", "late-sticker")))
            }),
            saveCache = { lateSaved += it },
            rendered = mutableListOf(),
        )
        late.open()
        advanceUntilIdle()
        assertTrue(lateSaved.isEmpty())
        assertFalse(late.loaded)
    }

    @Test
    fun packsChangedWithoutActiveRequestRefreshesOnce() = runTest {
        val gateway = FakeStickerGateway(myPacksHandler = { Result.success(emptyList()) })
        val controller = controller(this, gateway, rendered = mutableListOf())

        controller.onPacksChanged()
        advanceUntilIdle()

        assertEquals(1, gateway.myPacksCalls)
    }

    @Test
    fun retryAfterErrorStartsOneNewRequest() = runTest {
        var calls = 0
        val gateway = FakeStickerGateway(myPacksHandler = {
            calls++
            if (calls == 1) Result.failure(IllegalStateException("offline")) else Result.success(emptyList())
        })
        val rendered = mutableListOf<List<StickerPanelItem>>()
        val controller = controller(this, gateway, rendered = rendered)

        controller.open()
        advanceUntilIdle()
        assertEquals(listOf(StickerPanelItem.Error), rendered.last())

        controller.retry()
        advanceUntilIdle()

        assertEquals(2, gateway.myPacksCalls)
        assertEquals(listOf(StickerPanelItem.Empty), rendered.last())
    }

    private fun controller(
        scope: CoroutineScope,
        gateway: FakeStickerGateway,
        cached: suspend () -> List<StickerPackSection>? = { null },
        saveCache: suspend (List<StickerPackSection>) -> Unit = {},
        clearCache: () -> Unit = {},
        recent: () -> List<String> = { emptyList() },
        rendered: MutableList<List<StickerPanelItem>>,
    ) = StickerPanelController(
        scope = scope,
        gateway = gateway,
        loadCache = cached,
        saveCache = saveCache,
        clearCache = clearCache,
        recentStickerIds = recent,
        recentTitle = RECENT_TITLE,
        render = { rendered += it.toList() },
    )

    private class FakeStickerGateway(
        private val myPacksHandler: suspend () -> Result<List<StickerPackContent>>,
    ) : StickerGateway {
        var myPacksCalls = 0

        override suspend fun myPacks(): Result<List<StickerPackContent>> {
            myPacksCalls++
            return myPacksHandler()
        }

        override suspend fun packById(packId: String): Result<GetStickerPackResponse> = unused()
        override suspend fun packByFile(fileId: String): Result<GetStickerPackResponse> = unused()
        override suspend fun packByShortName(shortName: String): Result<GetStickerPackResponse> = unused()
        override suspend fun addPack(packId: String): Result<Unit> = unused()
        override suspend fun removePack(packId: String): Result<Unit> = unused()

        private fun <T> unused(): Result<T> = error("not used in panel tests")
    }

    private fun content(packId: String, vararg stickerIds: String): StickerPackContent =
        StickerPackContent.newBuilder()
            .setPack(StickerPackInfo.newBuilder().setId(packId).setName(packId).setStickerCount(stickerIds.size))
            .addAllStickers(stickerIds.map { stickerInfo(it, packId) })
            .build()

    private fun section(packId: String, stickerId: String) = StickerPackSection(
        packId = packId,
        name = packId,
        coverStickerId = "",
        stickers = listOf(stickerInfo(stickerId, packId)),
    )

    private fun stickerInfo(id: String, packId: String, emoji: String = "") = StickerInfo.newBuilder()
        .setId(id)
        .setStickerPackId(packId)
        .setFileId("file-$id")
        .setEmoji(emoji)
        .build()

    /** Заголовок раздела; обложка без coverStickerId — файл первого видимого стикера. */
    private fun header(packId: String, firstStickerId: String, count: Int = 1) = StickerPanelItem.SectionHeader(
        sectionId = packId,
        title = packId,
        packId = packId,
        stickerCount = count,
        coverFileId = "file-$firstStickerId",
    )

    private fun stickerItem(id: String, packId: String, sectionId: String = packId) =
        StickerPanelItem.Sticker(stickerInfo(id, packId), sectionId)

    private companion object {
        const val RECENT_TITLE = "Recent"
    }
}
