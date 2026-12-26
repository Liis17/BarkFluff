package com.barkfluff.client.chat

import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.core.view.descendants
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.view.MessageTextView

internal class MessageTextSelectionController : RecyclerView.SimpleOnItemTouchListener() {
    private var state: MessageTextSelectionState? = null
    private var activeView: MessageTextView? = null
    val isActive get() = state != null
    val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = clear()
    }

    /** Считать до закрытия системной панели. */
    fun current(): MessageTextSelection? = state?.current()

    // Меню может закрыться после перепривязки строки, поэтому сохраняем блок и смещение сразу.
    fun target(bubble: View, item: MessageItem, point: Point?): MessageTextSelectionState? {
        val blocks = blocks(bubble).toList()
        val index = blocks.indexOfFirst { point != null && it.contains(point) }.coerceAtLeast(0)
        val view = blocks.getOrNull(index) ?: return null
        val text = view.content().ifEmpty { return null }
        val offset = point?.let { view.offsetAt(it) }
        return MessageTextSelectionState(item.messageId, item.text, index, text, offset)
    }

    fun start(target: MessageTextSelectionState, row: View) {
        clear()
        state = target
        backCallback.isEnabled = true
        attach(row, target)
    }

    fun onRowAttached(item: MessageItem, row: View) {
        val selected = state ?: return
        if (item.messageId != selected.messageId || !row.isAttachedToWindow) return
        if (!selected.matchesMessage(item.text)) clear() else attach(row, selected)
    }

    fun onMessagesChanged(items: List<MessageItem>) {
        val selected = state ?: return
        val source = items.firstOrNull { it.messageId == selected.messageId }?.text
        if (!selected.matchesMessage(source)) clear()
    }

    private fun attach(row: View, selected: MessageTextSelectionState) {
        val view = blocks(row).elementAtOrNull(selected.blockIndex)
        if (view == null || !view.isAttachedToWindow || view.content() != selected.block) {
            clear()
            return
        }
        if (view === activeView && view.hasSelection()) return
        activeView?.stopSelection(detached = true)
        activeView = view
        view.startSelection(selected) { detached ->
            activeView = null
            if (!detached) clear()
        }
    }

    fun clear() {
        state = null
        backCallback.isEnabled = false
        activeView?.stopSelection(detached = true)
    }

    private fun blocks(row: View) = row.findViewById<ViewGroup>(R.id.messageMarkdownContainer)
        ?.descendants?.filterIsInstance<MessageTextView>() ?: emptySequence()

    private fun MessageTextView.contains(point: Point): Boolean {
        val origin = IntArray(2).also(::getLocationOnScreen)
        val bounds = Rect()
        return getLocalVisibleRect(bounds) && bounds.contains(point.x - origin[0], point.y - origin[1])
    }

    private fun MessageTextView.offsetAt(point: Point): Int? {
        val layout = layout ?: return null
        if (text.isEmpty()) return null
        if (!contains(point)) return null
        val origin = IntArray(2).also(::getLocationOnScreen)
        val x = (point.x - origin[0] - totalPaddingLeft + scrollX).toFloat()
        val y = point.y - origin[1] - totalPaddingTop + scrollY
        if (y !in 0 until layout.height) return null
        val line = layout.getLineForVertical(y)
        if (x < layout.getLineLeft(line) || x >= layout.getLineRight(line)) return null
        // Layout возвращает ближайшую границу. Правая половина буквы тоже относится к этой букве.
        val offset = layout.getOffsetForHorizontal(line, x)
        val trailing = if (layout.isRtlCharAt((offset - 1).coerceAtLeast(0))) {
            x > layout.getPrimaryHorizontal(offset)
        } else x < layout.getPrimaryHorizontal(offset)
        return if (trailing && offset > layout.getLineStart(line)) offset - 1 else offset
    }

    private var downX = 0f
    private var downY = 0f
    private var tap = false

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        val selected = state ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                tap = true
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (!tap) return false
                val slop = ViewConfiguration.get(rv.context).scaledTouchSlop
                if (kotlin.math.hypot(e.x - downX, e.y - downY) > slop) tap = false
                if (tap && e.actionMasked == MotionEvent.ACTION_UP) {
                    tap = false
                    val point = Point(e.rawX.toInt(), e.rawY.toInt())
                    val offset = activeView?.offsetAt(point)
                    if (offset == null || offset !in selected.range) {
                        clear()
                        return true
                    }
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> tap = false
        }
        return false
    }
}

/** Фокус Editor не должен прокручивать длинный пузырь к его началу. */
internal class MessageLayoutManager(context: Context) : LinearLayoutManager(context) {
    // View.onFocusChanged также напрямую запрашивает показ прямоугольника через родителей.
    override fun requestChildRectangleOnScreen(
        parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean,
    ): Boolean {
        if ((child.findFocus() as? MessageTextView)?.startingSelection == true) return false
        return super.requestChildRectangleOnScreen(parent, child, rect, immediate, focusedChildVisible)
    }

    override fun onRequestChildFocus(
        parent: RecyclerView, state: RecyclerView.State, child: View, focused: View?,
    ): Boolean = focused is MessageTextView || super.onRequestChildFocus(parent, state, child, focused)
}
