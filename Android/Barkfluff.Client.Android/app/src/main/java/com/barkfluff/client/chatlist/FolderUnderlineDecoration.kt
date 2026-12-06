package com.barkfluff.client.chatlist

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.adapter.FolderTabsAdapter
import com.google.android.material.color.MaterialColors
import kotlin.math.floor

/**
 * Полоса подчёркивания вкладок папок. Рисуется поверх вкладок и едет между ними по дробной позиции
 * [FolderTabsAdapter.indicatorPosition]: от вкладки к вкладке во время листания страниц.
 */
internal class FolderUnderlineDecoration(recyclerView: RecyclerView) : RecyclerView.ItemDecoration() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(recyclerView, androidx.appcompat.R.attr.colorPrimary)
    }
    private val bar = RectF()
    private val tmp = Rect()

    override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val adapter = parent.adapter as? FolderTabsAdapter ?: return
        if (!adapter.isUnderline) return
        val position = adapter.indicatorPosition
        val from = floor(position).toInt()
        val fraction = position - from
        val fromBar = indicatorBar(parent, from) ?: return
        val toBar = if (fraction > 0f) indicatorBar(parent, from + 1) else fromBar
        if (toBar == null) return
        bar.set(
            lerp(fromBar.left, toBar.left, fraction),
            lerp(fromBar.top, toBar.top, fraction),
            lerp(fromBar.right, toBar.right, fraction),
            lerp(fromBar.bottom, toBar.bottom, fraction),
        )
        c.drawRect(bar, paint)
    }

    /** Полоса вкладки в координатах списка; null, если вкладка сейчас не показана. */
    private fun indicatorBar(parent: RecyclerView, position: Int): RectF? {
        val holder = parent.findViewHolderForAdapterPosition(position) as? FolderTabsAdapter.VH ?: return null
        val indicator = holder.indicator
        tmp.set(0, 0, indicator.width, indicator.height)
        parent.offsetDescendantRectToMyCoords(indicator, tmp)
        return RectF(tmp)
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float = start + (end - start) * fraction
}
