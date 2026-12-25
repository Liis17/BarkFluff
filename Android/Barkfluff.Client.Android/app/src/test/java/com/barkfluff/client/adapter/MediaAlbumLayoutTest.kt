package com.barkfluff.client.adapter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaAlbumLayoutTest {
    @Test
    fun `gallery index counts media positions instead of matching duplicate attachments`() {
        val image = barkfluff.shared.Shared.MessageAttachment.newBuilder()
            .setType(barkfluff.shared.Shared.MessageAttachmentType.IMAGE)
            .setFileId("same-file")
            .build()
        val attachments = listOf(
            barkfluff.shared.Shared.MessageAttachment.newBuilder()
                .setType(barkfluff.shared.Shared.MessageAttachmentType.VIDEO)
                .setFileId("video")
                .build(),
            image,
            image,
        )

        assertEquals(1, imageGalleryIndex(attachments, 2))
    }

    @Test
    fun `plans one through ten media in input order within odd width`() {
        for (count in 1..10) {
            val aspects = List(count) { index ->
                when (index % 4) {
                    0 -> MediaAspect(0, 0)
                    1 -> MediaAspect(4, 3)
                    2 -> MediaAspect(3, 5)
                    else -> MediaAspect(5, 2)
                }
            }
            val plan = layout(aspects, width = 317)

            assertEquals(count, plan.cells.size)
            assertEquals((0 until count).toList(), plan.cells.map { it.index })
            assertValid(plan, maxWidth = 317)
        }
    }

    @Test
    fun `two wide images stack and other pairs sit side by side`() {
        val stacked = layout(listOf(MediaAspect(16, 9), MediaAspect(3, 2)))
        val sideBySide = layout(listOf(MediaAspect(1, 1), MediaAspect(16, 9)))

        assertEquals(stacked.cells[0].left, stacked.cells[1].left)
        assertTrue(stacked.cells[0].top < stacked.cells[1].top)
        assertTrue(sideBySide.cells[0].left < sideBySide.cells[1].left)
        assertEquals(sideBySide.cells[0].top, sideBySide.cells[1].top)
        assertValid(stacked, 317)
        assertValid(sideBySide, 317)
    }

    @Test
    fun `two item aspect boundary at one point two stays side by side`() {
        val plan = layout(listOf(MediaAspect(6, 5), MediaAspect(2, 1)))

        assertTrue(plan.cells[0].left < plan.cells[1].left)
        assertEquals(plan.cells[0].top, plan.cells[1].top)
        assertValid(plan, 317)
    }

    @Test
    fun `three item first aspect boundary selects the requested shape`() {
        val narrowFirst = layout(listOf(MediaAspect(79, 100), MediaAspect(1, 1), MediaAspect(1, 1)))
        val boundary = layout(listOf(MediaAspect(4, 5), MediaAspect(1, 1), MediaAspect(1, 1)))

        assertEquals(0, narrowFirst.cells[0].left)
        assertTrue(narrowFirst.cells[0].height > narrowFirst.cells[1].height)
        assertEquals(0, boundary.cells[0].top)
        assertEquals(boundary.cells[0].width, 317)
        assertValid(narrowFirst, 317)
        assertValid(boundary, 317)
    }

    @Test
    fun `four item first aspect boundary selects the requested shape`() {
        val landscape = layout(listOf(MediaAspect(121, 100), MediaAspect(1, 1), MediaAspect(1, 1), MediaAspect(1, 1)))
        val boundary = layout(listOf(MediaAspect(6, 5), MediaAspect(1, 1), MediaAspect(1, 1), MediaAspect(1, 1)))

        assertEquals(0, landscape.cells[0].top)
        assertEquals(317, landscape.cells[0].width)
        assertEquals(0, boundary.cells[0].left)
        assertTrue(boundary.cells[1].left > boundary.cells[0].left)
        assertValid(landscape, 317)
        assertValid(boundary, 317)
    }

    @Test
    fun `single portrait container stays within width and height limits`() {
        val portrait = layout(listOf(MediaAspect(1, 2)))
        val landscape = layout(listOf(MediaAspect(3, 2)))
        val portraitCell = portrait.cells.single()

        assertTrue(portraitCell.width <= (317 * 0.7f).toInt() + 1)
        assertTrue(portraitCell.height in 120..417)
        assertTrue(landscapeCell(landscape).width <= 317)
    }

    @Test
    fun `single wide media keeps the minimum container height for fit center`() {
        val plan = layout(listOf(MediaAspect(4, 1)))

        assertEquals(317, plan.width)
        assertEquals(120, plan.height)
        assertValid(plan, 317)
    }

    @Test
    fun `media content width subtracts only the existing row insets`() {
        assertEquals(412, mediaContentWidthPx(rowWidth = 500, paddingLeft = 80, paddingRight = 8))
        assertEquals(1, mediaContentWidthPx(rowWidth = 50, paddingLeft = 80, paddingRight = 8))
    }

    @Test
    fun `three item top layout uses full first item height and exact lower row`() {
        val plan = layout(listOf(MediaAspect(1, 1), MediaAspect(1, 1), MediaAspect(1, 1)))
        val top = plan.cells.single { it.index == 0 }
        val lower = plan.cells.filter { it.index != 0 }

        assertEquals(plan.width, top.width)
        assertEquals(plan.width, top.height)
        assertEquals(top.bottom + 3, lower.first().top)
        assertEquals(lower[0].height, lower[1].height)
        assertEquals(lower[0].bottom, lower[1].bottom)
        assertEquals(lower[0].bottom, plan.height)
        assertValid(plan, 317)
    }

    @Test
    fun `four item top layout adds complete top and lower row heights`() {
        val plan = layout(listOf(MediaAspect(3, 2), MediaAspect(1, 1), MediaAspect(1, 1), MediaAspect(1, 1)))
        val top = plan.cells.single { it.index == 0 }
        val lower = plan.cells.filter { it.index != 0 }

        assertEquals(plan.width, top.width)
        assertEquals(top.bottom + 3, lower.first().top)
        assertTrue(lower.all { it.height == lower.first().height })
        assertEquals(lower.first().bottom, plan.height)
        assertValid(plan, 317)
    }

    @Test
    fun `two pixel width keeps three and four item layouts inside bounds`() {
        val three = layout(listOf(MediaAspect(1, 1), MediaAspect(1, 1), MediaAspect(1, 1)), width = 2)
        val four = layout(listOf(MediaAspect(1, 1), MediaAspect(1, 1), MediaAspect(1, 1), MediaAspect(1, 1)), width = 2)

        assertValid(three, 2)
        assertValid(four, 2)
    }

    @Test
    fun `panorama can occupy a row before remaining album media`() {
        val plan = layout(
            listOf(MediaAspect(3, 1), MediaAspect(1, 1), MediaAspect(1, 1), MediaAspect(1, 1)),
        )
        val panorama = plan.cells.single { it.index == 0 }
        val remaining = plan.cells.filter { it.index != 0 }

        assertEquals(0, panorama.top)
        assertTrue(remaining.all { it.top > panorama.top })
        assertEquals(1, remaining.map { it.top }.distinct().size)
        assertValid(plan, 317)
    }

    @Test
    fun `three narrow portrait side layout is height bounded`() {
        val plan = layout(List(3) { MediaAspect(1, 20) })

        assertSideLayout(plan)
        assertTrue(plan.cells.filter { it.index > 0 }.all { it.height >= 56 })
    }

    @Test
    fun `four narrow portrait side layout is height bounded`() {
        val plan = layout(List(4) { MediaAspect(1, 20) })

        assertSideLayout(plan)
        assertTrue(plan.cells.filter { it.index > 0 }.all { it.height >= 56 })
    }

    @Test
    fun `mixed side layouts preserve minimum right tile height when space allows`() {
        val three = layout(listOf(MediaAspect(1, 20), MediaAspect(2, 1), MediaAspect(2, 1)))
        val four = layout(listOf(MediaAspect(1, 20), MediaAspect(2, 1), MediaAspect(2, 1), MediaAspect(2, 1)))

        assertSideLayout(three)
        assertSideLayout(four)
        assertTrue(three.cells.filter { it.index > 0 }.all { it.height >= 56 })
        assertTrue(four.cells.filter { it.index > 0 }.all { it.height >= 56 })
    }

    @Test
    fun `zero and extreme dimensions use finite rectangles`() {
        val plan = layout(
            listOf(
                MediaAspect(0, 200),
                MediaAspect(20_000, 1),
                MediaAspect(1, 20_000),
                MediaAspect(0, 0),
                MediaAspect(1, 1),
            ),
            width = 201,
        )

        assertValid(plan, maxWidth = 201)
    }

    @Test
    fun `one pixel width stacks without empty or out of bounds cells`() {
        val plan = layout(List(10) { MediaAspect(1, 1) }, width = 1)

        assertEquals(10, plan.cells.size)
        assertValid(plan, maxWidth = 1)
    }

    @Test
    fun `more than ten items are capped without changing visible order`() {
        val plan = layout(List(12) { MediaAspect(1, 1) })

        assertEquals((0..9).toList(), plan.cells.map { it.index })
    }

    private fun layout(aspects: List<MediaAspect>, width: Int = 317) = MediaAlbumLayout.create(
        aspects = aspects,
        maxWidth = width,
        gap = 3,
        minTileSize = 56,
        minSingleHeight = 120,
        singleHeightExtra = 100,
    )

    private fun landscapeCell(plan: MediaAlbumPlan) = plan.cells.single()

    private fun assertValid(plan: MediaAlbumPlan, maxWidth: Int) {
        assertTrue(plan.width in 1..maxWidth)
        assertTrue(plan.height > 0)
        for (cell in plan.cells) {
            assertTrue(cell.left >= 0)
            assertTrue(cell.top >= 0)
            assertTrue(cell.width > 0)
            assertTrue(cell.height > 0)
            assertTrue(cell.right <= plan.width)
            assertTrue(cell.bottom <= plan.height)
        }
        for (firstIndex in plan.cells.indices) {
            for (secondIndex in firstIndex + 1 until plan.cells.size) {
                val first = plan.cells[firstIndex]
                val second = plan.cells[secondIndex]
                val intersects = first.left < second.right && second.left < first.right &&
                    first.top < second.bottom && second.top < first.bottom
                assertTrue("cells ${first.index} and ${second.index} intersect", !intersects)
            }
        }
    }

    private fun assertSideLayout(plan: MediaAlbumPlan) {
        assertTrue(plan.height <= plan.width * 3 / 2 + 1)
        assertEquals(plan.height, plan.cells.single { it.index == 0 }.height)
        assertEquals(plan.height, plan.cells.filter { it.index > 0 }.maxOf { it.bottom })
        assertValid(plan, 317)
    }
}
