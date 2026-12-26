package com.barkfluff.client.chat

import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.core.view.descendants
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import barkfluff.shared.Shared
import com.barkfluff.client.R
import com.barkfluff.client.view.MessageTextView

/** Без [onQuote] в системной панели остаются только стандартные пункты. */
internal class MessageTextSelectionController(
    private val canQuote: () -> Boolean = { true },
    private val onQuote: ((messageId: Long, quote: Shared.ReplyQuote) -> Unit)? = null,
) : RecyclerView.SimpleOnItemTouchListener() {
    private var state: MessageTextSelectionState? = null
    private var activeView: MessageTextView? = null
    val isActive get() = state != null
    val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = clear()
    }

    /** Считать до закрытия системной панели. */
    fun current(): MessageTextSelection? = state?.current()

    private val quoteMenu = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            // Порядок 1 ставит пункт перед «Копировать».
            menu.add(Menu.NONE, R.id.quote_selected_text, 1, R.string.msg_action_quote)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.findItem(R.id.quote_selected_text)?.isVisible = canQuote() && state?.quote() != null
            return true
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId != R.id.quote_selected_text) return false
            // Закрытие панели сбрасывает выделение, поэтому диапазон читается раньше.
            val selected = state
            val quote = selected?.quote()
            mode.finish()
            clear()
            if (quote != null && canQuote()) onQuote?.invoke(selected.messageId, quote)
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) = Unit
    }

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
        // Строка может временно покинуть окно истории при прокрутке.
        val item = items.firstOrNull { it.messageId == selected.messageId } ?: return
        if (!selected.matchesMessage(item.text)) clear()
    }

    fun onMessagesRemoved(messageIds: Set<Long>?) {
        val selected = state ?: return
        if (messageIds == null || selected.messageId in messageIds) clear()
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
        view.startSelection(selected, quoteMenu.takeIf { onQuote != null }) { detached ->
            activeView = null
            if (!detached) clear()
        }
    }

    fun clear() {
        state = null
        backCallback.isEnabled = false
        activeView?.stopSelection(detached = true)
    }

    private fun blocks(row: View) = messageTextBlocks(row)

    private fun MessageTextView.contains(point: Point): Boolean {
        val origin = IntArray(2).also(::getLocationOnScreen)
        val bounds = Rect()
        return getLocalVisibleRect(bounds) && bounds.contains(point.x - origin[0], point.y - origin[1])
    }

    private fun MessageTextView.offsetAt(point: Point): Int? {
        if (!contains(point)) return null
        val origin = IntArray(2).also(::getLocationOnScreen)
        return characterAt((point.x - origin[0]).toFloat(), (point.y - origin[1]).toFloat())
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

/** Текстовые блоки пузыря в порядке обхода, включая ячейки таблиц. */
internal fun messageTextBlocks(row: View): Sequence<MessageTextView> =
    row.findViewById<ViewGroup>(R.id.messageMarkdownContainer)
        ?.descendants?.filterIsInstance<MessageTextView>() ?: emptySequence()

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
