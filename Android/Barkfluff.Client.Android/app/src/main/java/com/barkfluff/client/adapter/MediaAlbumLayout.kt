package com.barkfluff.client.adapter

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

internal data class MediaAspect(val width: Int, val height: Int) {
    val ratio: Float
        get() = if (width > 0 && height > 0) {
            (width.toDouble() / height).toFloat().takeIf(Float::isFinite)?.coerceIn(0.05f, 20f) ?: 1f
        } else {
            1f
        }
}

internal data class MediaCellRect(
    val index: Int,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height
}

internal data class MediaAlbumPlan(
    val width: Int,
    val height: Int,
    val cells: List<MediaCellRect>,
)

internal fun imageGalleryIndex(mediaItems: List<barkfluff.shared.Shared.MessageAttachment>, position: Int): Int =
    mediaItems.take(position.coerceAtLeast(0)).count {
        it.type == barkfluff.shared.Shared.MessageAttachmentType.IMAGE ||
            it.type == barkfluff.shared.Shared.MessageAttachmentType.GIF
    }

/** Pure placement rules for chat media. Rectangles are expressed in pixels and never overlap. */
internal object MediaAlbumLayout {
    fun create(
        aspects: List<MediaAspect>,
        maxWidth: Int,
        gap: Int,
        minTileSize: Int,
        minSingleHeight: Int,
        singleHeightExtra: Int,
    ): MediaAlbumPlan {
        val items = aspects.take(10)
        if (items.isEmpty() || maxWidth <= 0) return MediaAlbumPlan(0, 0, emptyList())

        val width = maxWidth.coerceAtLeast(1)
        val safeGap = gap.coerceAtLeast(0)
        val minTile = minTileSize.coerceAtLeast(1)
        val ratios = items.map(MediaAspect::ratio)
        if (items.size == 1) {
            return single(ratios.single(), width, minSingleHeight, singleHeightExtra)
        }
        if (width < 2) return stack(ratios, width)

        if (ratios.any { it > 2f }) {
            return dynamicRows(ratios, width, safeGap, minTile)
        }

        return when (items.size) {
            2 -> two(ratios, width, safeGap, minTile)
            3 -> three(ratios, width, safeGap, minTile)
            4 -> four(ratios, width, safeGap, minTile)
            else -> dynamicRows(ratios, width, safeGap, minTile)
        }
    }

    private fun single(ratio: Float, maxWidth: Int, minHeight: Int, heightExtra: Int): MediaAlbumPlan {
        val widthLimit = if (ratio < 1f) {
            minOf(maxWidth, (maxWidth * 0.7f).roundToInt().coerceAtLeast(1))
        } else {
            maxWidth
        }
        val maxHeight = (maxWidth.toLong() + heightExtra.coerceAtLeast(0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            .coerceAtLeast(1)
        val naturalHeight = widthLimit / ratio
        val targetHeight = naturalHeight.coerceAtMost(maxHeight.toFloat())
        val minHeightThatFits = minHeight.coerceAtLeast(1).coerceAtMost(maxHeight)
        val fittedHeight = if (targetHeight < minHeightThatFits && minHeightThatFits * ratio <= widthLimit) {
            minHeightThatFits.toFloat()
        } else {
            targetHeight
        }
        val fittedWidth = (fittedHeight * ratio).toInt().coerceIn(1, widthLimit)
        val height = (fittedWidth / ratio).roundToInt().coerceAtLeast(1)
        return MediaAlbumPlan(fittedWidth, height, listOf(MediaCellRect(0, 0, 0, fittedWidth, height)))
    }

    private fun two(ratios: List<Float>, width: Int, gap: Int, minTile: Int): MediaAlbumPlan {
        if (ratios.all { it > 1.2f }) {
            val heights = ratios.map { (width / it).roundToInt().coerceAtLeast(1) }
            return rows(width, gapFor(width, 2, gap), listOf(listOf(0), listOf(1)), heights)
        }
        val rowGap = gapFor(width, 2, gap)
        val widths = columnWidths(width, rowGap, 2)
        val height = rowHeight(widths.map { it.second }, ratios, minTile)
        return rowRects(width, 0, rowGap, widths, height, listOf(0, 1))
            .let { MediaAlbumPlan(width, height, it) }
    }

    private fun three(ratios: List<Float>, width: Int, gap: Int, minTile: Int): MediaAlbumPlan {
        val rowGap = gapFor(width, 2, gap)
        return if (ratios[0] < 0.8f) {
            val (leftWidth, rightWidth) = splitWidths(width, rowGap)
            val leftHeight = leftWidth / ratios[0]
            val rightNatural = listOf(rightWidth / ratios[1], rightWidth / ratios[2])
            val rightHeight = rightNatural.sum() + rowGap
            val totalHeight = balancedHeight(leftHeight, rightHeight, width, minTile)
            val rightAvailableHeight = (totalHeight - rowGap).coerceAtLeast(2)
            val rightHeights = splitHeights(rightAvailableHeight, rightNatural)
            listOf(
                MediaCellRect(0, 0, 0, leftWidth, totalHeight),
                MediaCellRect(1, leftWidth + rowGap, 0, rightWidth, rightHeights[0]),
                MediaCellRect(2, leftWidth + rowGap, rightHeights[0] + rowGap, rightWidth, rightHeights[1]),
            ).let { MediaAlbumPlan(width, totalHeight, it) }
        } else {
            val bottomWidths = columnWidths(width, rowGap, 2)
            val topHeight = (width / ratios[0]).coerceIn(minTile.toFloat(), width.toFloat()).roundToInt()
            val bottomHeight = rowHeight(bottomWidths.map { it.second }, ratios.drop(1), minTile)
            val totalHeight = balancedHeight(topHeight.toFloat(), bottomHeight.toFloat(), width, minTile)
            val heights = splitHeights((totalHeight - rowGap).coerceAtLeast(2), listOf(topHeight.toFloat(), bottomHeight.toFloat()))
            val top = MediaCellRect(0, 0, 0, width, heights[0])
            val bottom = rowRects(width, heights[0] + rowGap, 0, bottomWidths, heights[1], listOf(1, 2))
            MediaAlbumPlan(width, totalHeight, listOf(top) + bottom)
        }
    }

    private fun four(ratios: List<Float>, width: Int, gap: Int, minTile: Int): MediaAlbumPlan {
        val rowGap = gapFor(width, 3, gap)
        return if (ratios[0] > 1.2f) {
            val bottomWidths = columnWidths(width, rowGap, 3)
            val topHeight = (width / ratios[0]).coerceIn(minTile.toFloat(), width.toFloat()).roundToInt()
            val bottomHeight = rowHeight(bottomWidths.map { it.second }, ratios.drop(1), minTile)
            val totalHeight = balancedHeight(topHeight.toFloat(), bottomHeight.toFloat(), width, minTile)
            val heights = splitHeights((totalHeight - rowGap).coerceAtLeast(2), listOf(topHeight.toFloat(), bottomHeight.toFloat()))
            val top = MediaCellRect(0, 0, 0, width, heights[0])
            val bottom = rowRects(width, heights[0] + rowGap, rowGap, bottomWidths, heights[1], listOf(1, 2, 3))
            MediaAlbumPlan(width, totalHeight, listOf(top) + bottom)
        } else {
            val (leftWidth, rightWidth) = splitWidths(width, rowGap)
            val leftHeight = leftWidth / ratios[0]
            val rightNatural = ratios.drop(1).map { rightWidth / it }
            val rightHeight = rightNatural.sum() + rowGap * 2
            val totalHeight = balancedHeight(leftHeight, rightHeight, width, minTile)
            val rightHeights = splitHeights((totalHeight - rowGap * 2).coerceAtLeast(3), rightNatural)
            val rightX = leftWidth + rowGap
            val rects = buildList {
                add(MediaCellRect(0, 0, 0, leftWidth, totalHeight))
                var top = 0
                for (index in 0..2) {
                    val cellHeight = rightHeights[index]
                    add(MediaCellRect(index + 1, rightX, top, width - rightX, cellHeight))
                    top += cellHeight + rowGap
                }
            }
            MediaAlbumPlan(width, totalHeight, rects)
        }
    }

    private fun dynamicRows(ratios: List<Float>, width: Int, gap: Int, minTile: Int): MediaAlbumPlan {
        val maxColumns = minOf(4, ((width + gap) / (minTile + gap)).coerceAtLeast(1))
        data class Choice(val cost: Double, val counts: List<Int>)
        val memo = arrayOfNulls<Choice>(ratios.size + 1)
        memo[ratios.size] = Choice(0.0, emptyList())

        fun solve(start: Int): Choice {
            memo[start]?.let { return it }
            val remaining = ratios.size - start
            var best: Choice? = null
            val counts = if (maxColumns == 1) listOf(1) else (2..minOf(maxColumns, remaining)).toList() +
                if (remaining == 1) listOf(1) else emptyList()
            for (count in counts.distinct().sortedDescending()) {
                if (start + count < ratios.size && count == 1 && ratios[start] <= 2f) continue
                val next = solve(start + count)
                if (next.cost.isInfinite()) continue
                val rowRatios = ratios.subList(start, start + count)
                val rowGap = gapFor(width, count, gap)
                val widths = columnWidths(width, rowGap, count).map { it.second }
                val height = rowHeight(widths, rowRatios, minTile)
                val target = widths.first().toDouble() / height
                val cropCost = rowRatios.sumOf { ratio -> ln(target / ratio).let { it * it } }
                val soloPenalty = if (count == 1 && remaining > 1 && rowRatios[0] <= 2f) 2.0 else 0.0
                val candidate = Choice(next.cost + cropCost + 0.12 + soloPenalty, listOf(count) + next.counts)
                if (best == null || candidate.cost < best.cost - 1e-9) best = candidate
            }
            return (best ?: Choice(Double.POSITIVE_INFINITY, emptyList())).also { memo[start] = it }
        }

        val counts = solve(0).counts.ifEmpty { List(ratios.size) { 1 } }
        val cells = mutableListOf<MediaCellRect>()
        var top = 0
        var index = 0
        for (count in counts) {
            val rowGap = gapFor(width, count, gap)
            val widths = columnWidths(width, rowGap, count)
            val rowRatios = ratios.subList(index, index + count)
            val height = rowHeight(widths.map { it.second }, rowRatios, minTile, allowShortSingle = count == 1)
            cells += rowRects(width, top, rowGap, widths, height, (index until index + count).toList())
            top += height + if (index + count < ratios.size) gap else 0
            index += count
        }
        return MediaAlbumPlan(width, top, cells)
    }

    private fun stack(ratios: List<Float>, width: Int): MediaAlbumPlan {
        var top = 0
        val cells = ratios.mapIndexed { index, ratio ->
            val height = (width / ratio).roundToInt().coerceAtLeast(1)
            MediaCellRect(index, 0, top, width, height).also { top += height }
        }
        return MediaAlbumPlan(width, top, cells)
    }

    private fun rows(width: Int, gap: Int, indices: List<List<Int>>, heights: List<Int>): MediaAlbumPlan {
        var top = 0
        val cells = mutableListOf<MediaCellRect>()
        for (rowIndex in indices.indices) {
            val rowIndices = indices[rowIndex]
            val rowGap = gapFor(width, rowIndices.size, gap)
            val widths = columnWidths(width, rowGap, rowIndices.size)
            val rowHeight = heights[rowIndex].coerceAtLeast(1)
            cells += rowRects(width, top, rowGap, widths, rowHeight, rowIndices)
            top += rowHeight + if (rowIndex < indices.lastIndex) gap else 0
        }
        return MediaAlbumPlan(width, top, cells)
    }

    private fun rowRects(
        width: Int,
        top: Int,
        gap: Int,
        columns: List<Pair<Int, Int>>,
        height: Int,
        indices: List<Int>,
    ): List<MediaCellRect> = columns.mapIndexed { column, (left, cellWidth) ->
        MediaCellRect(indices[column], left, top, cellWidth, height.coerceAtLeast(1))
    }

    private fun columnWidths(width: Int, gap: Int, count: Int): List<Pair<Int, Int>> {
        val safeGap = gapFor(width, count, gap)
        val available = (width - safeGap * (count - 1)).coerceAtLeast(count)
        val base = available / count
        val extra = available % count
        var left = 0
        return List(count) { index ->
            val cellWidth = base + if (index < extra) 1 else 0
            (left to cellWidth).also { left += cellWidth + safeGap }
        }
    }

    private fun gapFor(width: Int, count: Int, requested: Int): Int =
        if (count <= 1) 0 else minOf(requested, ((width - count) / (count - 1)).coerceAtLeast(0))

    private fun splitWidths(width: Int, gap: Int): Pair<Int, Int> {
        val left = (width - gap).coerceAtLeast(2) / 2
        return left to (width - gap - left).coerceAtLeast(1)
    }

    private fun rowHeight(widths: List<Int>, ratios: List<Float>, minTile: Int, allowShortSingle: Boolean = false): Int {
        val tileWidth = widths.minOrNull()?.coerceAtLeast(1) ?: 1
        val geometricRatio = exp(ratios.map { ln(it.toDouble()) }.average()).toFloat()
        val natural = tileWidth / geometricRatio
        val minimum = if (allowShortSingle) 1 else minOf(minTile, tileWidth)
        return natural.roundToInt().coerceIn(minimum, maxOf(minimum, tileWidth * 2))
    }

    private fun balancedHeight(first: Float, second: Float, maxWidth: Int, minTile: Int): Int {
        val height = exp((ln(first.coerceAtLeast(1f).toDouble()) + ln(second.coerceAtLeast(1f).toDouble())) / 2.0)
        return height.roundToInt().coerceIn(minTile.coerceAtMost(maxWidth).coerceAtLeast(1), maxWidth.coerceAtLeast(1) * 2)
    }

    private fun splitHeights(total: Int, desired: List<Float>): List<Int> {
        if (desired.isEmpty()) return emptyList()
        val available = total.coerceAtLeast(desired.size)
        val sum = desired.sum().coerceAtLeast(1f)
        val base = desired.map { (available * it / sum).roundToInt().coerceAtLeast(1) }.toMutableList()
        var difference = available - base.sum()
        while (difference != 0) {
            val index = if (difference > 0) base.indices.maxBy { desired[it] } else base.indices.maxBy { base[it] }
            if (difference > 0) {
                base[index]++
                difference--
            } else if (base[index] > 1) {
                base[index]--
                difference++
            } else {
                break
            }
        }
        return base
    }
}
