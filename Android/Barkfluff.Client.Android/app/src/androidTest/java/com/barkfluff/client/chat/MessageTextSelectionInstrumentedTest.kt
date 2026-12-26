package com.barkfluff.client.chat

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.os.SystemClock
import android.text.Selection
import android.text.Spannable
import android.text.Spanned
import android.text.style.URLSpan
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.view.descendants
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import barkfluff.shared.Shared
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.R
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.adapter.MessageRowEventSink
import com.barkfluff.client.view.MessageTextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageTextSelectionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: MessageAdapter
    private lateinit var host: ActivityScenario<MessageScrollHostActivity>
    private var controller = MessageTextSelectionController()
    private var clicks = 0
    private var links = 0
    private var touchPoint: Point? = null
    private var menuTarget: MessageTextSelectionState? = null
    private var firstRowAttachments = 0

    @Test
    fun plainTextBesideLinkOpensRowMenu() = withMessages {
        tap(0, 2)
        idle()
        assertEquals(1, clicks)
    }

    @Test
    fun adjacentTextAndLinkUseTheTouchedCharacterOnBothEdges() = withMessages(
        "до[сайт](https://example.org)текст",
    ) {
        main { trackLink(textView()) }
        for ((offset, fraction) in listOf(1 to .8f, 6 to .2f)) {
            main { gesture(point(textView(), offset, fraction)) }
            idle()
        }
        assertEquals(2, clicks)
        assertEquals(0, links)
        for ((offset, fraction) in listOf(2 to .2f, 5 to .8f)) {
            main { gesture(point(textView(), offset, fraction)) }
            idle()
        }
        assertEquals(2, links)
        assertEquals(2, clicks)
    }

    @Test
    fun otherAdaptersKeepLinkMovementTouchFlags() = withMessages(inlineTextSelection = false) {
        main {
            assertTrue(textView().isClickable)
            assertTrue(textView().isLongClickable)
            trackLink(textView())
        }
        tap(0, 2)
        tap(0, 9)
        idle()
        assertEquals(0, clicks)
        assertEquals(1, links)
    }

    @Test
    fun selectionBlocksLinksAndRestoresTouchAndFocusFlags() = withMessages {
        lateinit var movement: android.text.method.MovementMethod
        var focus = 0
        main {
            val view = textView()
            movement = checkNotNull(view.movementMethod)
            focus = view.focusable
            trackLink(view)
        }
        select(2)
        assertEquals("Привет", controller.current()?.text)
        tap(0, 9)
        await { !controller.isActive }
        main {
            val view = textView()
            assertFalse(view.isTextSelectable)
            assertFalse(view.isClickable)
            assertFalse(view.isLongClickable)
            assertFalse(view.isFocusableInTouchMode)
            assertEquals(focus, view.focusable)
            assertSame(movement, view.movementMethod)
            assertEquals(0, links)
        }
        tap(0, 9)
        assertEquals(1, links)
        tap(0, 2)
        idle()
        assertEquals(1, clicks)
    }

    @Test
    fun outsideTapConsumesRowClickAndBackRestoresNormalMode() = withMessages {
        select(1)
        tap(1, 2)
        idle()
        assertFalse(controller.isActive)
        assertEquals(0, clicks)
        select(1)
        main { (recycler.context as MessageScrollHostActivity).onBackPressedDispatcher.onBackPressed() }
        assertFalse(controller.isActive)
        assertFalse(textView().isTextSelectable)
    }

    @Test
    fun selectionStartsSystemActionModeWithCopy() = withMessages {
        var activeMode: ActionMode? = null
        main {
            textView().customSelectionActionModeCallback = object : ActionMode.Callback {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                    activeMode = mode
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
                override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = false
                override fun onDestroyActionMode(mode: ActionMode) { activeMode = null }
            }
        }
        select(2)
        await { activeMode?.menu?.findItem(android.R.id.copy)?.isVisible == true }
    }

    @Test
    fun quoteItemReturnsTheSourceFragmentAndClosesSelection() {
        var allowed = true
        val quotes = mutableListOf<Pair<Long, Shared.ReplyQuote>>()
        controller = MessageTextSelectionController({ allowed }) { id, quote -> quotes += id to quote }
        withMessages("до **жирный** после") {
            select(4)
            main {
                val view = textView()
                val callback = checkNotNull(view.customSelectionActionModeCallback)
                val mode = MenuOnlyActionMode(PopupMenu(view.context, view).menu)
                assertTrue(callback.onCreateActionMode(mode, mode.menu))
                val item = mode.menu.findItem(R.id.quote_selected_text)
                callback.onPrepareActionMode(mode, mode.menu)
                assertTrue(item.isVisible)
                allowed = false
                callback.onPrepareActionMode(mode, mode.menu)
                assertFalse(item.isVisible)
                allowed = true
                assertTrue(callback.onActionItemClicked(mode, item))
                assertFalse(controller.isActive)
                assertEquals(null, view.customSelectionActionModeCallback)
            }
            assertEquals(1L, quotes.single().first)
            assertEquals("жирный", quotes.single().second.text)
            assertEquals(5, quotes.single().second.offset)
        }
    }

    @Test
    fun highlightDisappearsWithTheTextAndWithTheRow() = withMessages("Привет, мир") {
        fun highlighted(view: View): Boolean {
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return Color.MAGENTA in pixels
        }
        main {
            val view = textView()
            assertFalse(highlighted(view))
            view.highlight(0 until 6, Color.MAGENTA)
            assertTrue(highlighted(view))
            view.text = "Другой текст"
            view.measure(
                View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(view.height, View.MeasureSpec.EXACTLY),
            )
            assertFalse(highlighted(view))
            view.highlight(0 until 6, Color.MAGENTA)
            assertTrue(highlighted(view))
            (recycler.parent as ViewGroup).removeView(recycler)
            assertFalse(highlighted(view))
        }
    }

    /** Панель без окна: проверяются только пункты и обработка нажатия. */
    private class MenuOnlyActionMode(private val items: Menu) : ActionMode() {
        override fun getMenu() = items
        override fun setTitle(title: CharSequence?) = Unit
        override fun setTitle(resId: Int) = Unit
        override fun setSubtitle(subtitle: CharSequence?) = Unit
        override fun setSubtitle(resId: Int) = Unit
        override fun setCustomView(view: View?) = Unit
        override fun invalidate() = Unit
        override fun finish() = Unit
        override fun getTitle(): CharSequence? = null
        override fun getSubtitle(): CharSequence? = null
        override fun getCustomView(): View? = null
        override fun getMenuInflater(): android.view.MenuInflater = error("Не используется")
    }

    @Test
    fun bulletMarkersSurviveOnlyInHtmlForWholeListAndFragment() = withMessages(
        "Intro\n- **Alpha**\n- *Beta*\nEnd",
    ) {
        select(null)
        main {
            val view = textView()
            val item = view.selectionClip().getItemAt(0)
            assertEquals("Intro\nAlpha\nBeta\nEnd", item.text.toString())
            val html = checkNotNull(item.htmlText)
            assertEquals(html, 2, Regex("<li ").findAll(html).count())
            assertTrue(html, html.indexOf("Intro") < html.indexOf("<ul"))
            assertTrue(html, html.indexOf("</ul>") < html.indexOf("End"))
            assertTrue(html, html.contains("<b>Alpha</b>") && html.contains("<i>Beta</i>"))

            Selection.setSelection(view.text as Spannable, 8, 14)
            val fragment = view.selectionClip().getItemAt(0)
            assertEquals("pha\nBe", fragment.text.toString())
            val partial = checkNotNull(fragment.htmlText)
            assertTrue(partial, partial.startsWith("<ul") && partial.trimEnd().endsWith("</ul>"))
            assertEquals(partial, 2, Regex("<li ").findAll(partial).count())
            assertTrue(partial, partial.contains("<b>pha</b>") && partial.contains("<i>Be</i>"))
        }
    }

    @Test
    fun selectAllClampsTimeAndCopiesOnlySemanticStyles() = withMessages(
        "**Жирный** *курсив* ~~нет~~\n`код` [сайт](https://example.org)",
    ) {
        main { adapter.searchQuery = "код" }
        idle()
        select(null)
        main {
            val view = textView()
            val plain = "Жирный курсив нет\nкод сайт"
            assertTrue(view.length() > plain.length)
            Selection.setSelection(view.text as Spannable, 0, view.length())
            assertEquals(plain.length, view.selectionEnd)
            // Проверяем тот же ClipData, не меняя системный буфер обмена устройства.
            val item = view.selectionClip().getItemAt(0)
            assertEquals(plain, item.text.toString())
            val html = checkNotNull(item.htmlText)
            for (tag in listOf("<b>", "<i>", "line-through", "<tt>", "href=\"https://example.org\"", "<br>")) {
                assertTrue(html, html.contains(tag))
            }
            assertFalse(html.contains("color"))
            assertFalse(html.contains("font-size"))
            assertFalse(html.contains("65532"))
            Selection.setSelection(view.text as Spannable, 0, 6)
            assertEquals("Жирный", view.selectionClip().getItemAt(0).text.toString())
        }
    }

    @Test
    fun restoresRangeAfterSearchPayloadFullBindAndWindowFocusLoss() = withMessages {
        select(2)
        main {
            Selection.setSelection(textView().text as Spannable, 1, 5)
            adapter.searchQuery = "Прив"
        }
        awaitRange(1, 5)
        main { adapter.notifyItemChanged(0) }
        awaitRange(1, 5)
        lateinit var dialog: Dialog
        main { dialog = Dialog(recycler.context).apply { show() } }
        await { !recycler.hasWindowFocus() }
        main { dialog.dismiss() }
        await { recycler.hasWindowFocus() }
        awaitRange(1, 5)
        assertEquals("риве", controller.current()?.text)
    }

    @Test
    fun cachedHolderRestoresWithoutRebindingAndRecycledHolderIsInert() = withMessages {
        main { recycler.setItemViewCacheSize(100) }
        // Анимация contentColumn при bind временно делает строку непригодной для кеширования.
        await { !recycler.getChildAt(0).hasTransientState() }
        val original = textView()
        select(1)
        main {
            Selection.setSelection(original.text as Spannable, 2, 5)
            // Потеря фокуса и detach происходят в одном событии. Плавный уход строки
            // через край оставляет её в кеше, в отличие от полной перекладки по позиции.
            original.clearFocus()
            if (original.hasSelection()) Selection.setSelection(original.text as Spannable, original.selectionEnd)
            recycler.scrollBy(0, original.height * 4)
        }
        await { !original.isAttachedToWindow }
        assertFalse(original.isTextSelectable)
        assertEquals("иве", controller.current()?.text)
        val beforeReturn = firstRowAttachments
        main { recycler.scrollBy(0, -recycler.height) }
        awaitRange(2, 5)
        assertSame(original, textView())
        assertEquals("Строка должна вернуться без bind", beforeReturn + 1, firstRowAttachments)
        main {
            recycler.setItemViewCacheSize(0)
            recycler.scrollToPosition(90)
        }
        await { recycler.findViewHolderForAdapterPosition(0) == null }
        main {
            for (i in 0 until recycler.childCount) {
                assertFalse(recycler.getChildAt(i).findViewById<MessageTextView>(R.id.messageTextView).isTextSelectable)
            }
            recycler.scrollToPosition(0)
        }
        awaitRange(2, 5)
    }

    @Test
    fun rangeSurvivesWindowEvictionUntilEditOrConfirmedDeletion() = withMessages {
        val first = adapter.currentList.first()
        val otherWindow = (2L..201L).map { first.copy(messageId = it, text = "Сообщение $it") }
        fun showWindow(items: List<MessageItem>) {
            main {
                controller.onMessagesChanged(items)
                adapter.submitList(items)
            }
            await { adapter.currentList.first().messageId == items.first().messageId && !recycler.hasPendingAdapterUpdates() }
        }
        select(1)
        main { Selection.setSelection(textView().text as Spannable, 1, 4) }
        showWindow(otherWindow)
        main { controller.onMessagesRemoved(setOf(2L)) }
        assertEquals("рив", controller.current()?.text)
        showWindow(listOf(first))
        awaitRange(1, 4)
        showWindow(otherWindow)
        showWindow(listOf(first.copy(text = "Изменено")))
        assertFalse(controller.isActive)
        select(1)
        showWindow(otherWindow)
        main { controller.onMessagesRemoved(setOf(first.messageId)) }
        assertFalse(controller.isActive)
        showWindow(listOf(first))
        assertFalse(textView().isTextSelectable)
        select(1)
        main { controller.onMessagesRemoved(null) }
        assertFalse(controller.isActive)
    }

    @Test
    fun tableCellIsOneBlockAndAnEditCancelsSelection() = withMessages(
        "| Один | Два |\n| --- | --- |\n| Три | Четыре слова |",
    ) {
        main {
            val row = recycler.findViewHolderForAdapterPosition(0)!!.itemView
            val cell = (row as android.view.ViewGroup).descendants.filterIsInstance<MessageTextView>()
                .first { it.text.toString() == "Четыре слова" }
            gesture(point(cell, 1))
        }
        await { clicks == 1 }
        main {
            controller.start(checkNotNull(menuTarget), recycler.findViewHolderForAdapterPosition(0)!!.itemView)
        }
        await { controller.current()?.text == "Четыре" }
        main {
            assertEquals(3, controller.current()?.blockIndex)
            controller.onMessagesChanged(listOf(adapter.currentList.first().copy(text = "Другой текст")))
            assertFalse(controller.isActive)
        }
    }

    @Test
    fun tableLinkAndHorizontalScrollDoNotOpenRowMenu() = withMessages(
        "| Один | Два |\n| --- | --- |\n| [сайт](https://example.org) текст | ${"широко".repeat(20)} |",
    ) {
        lateinit var scroll: HorizontalScrollView
        lateinit var cell: MessageTextView
        main {
            scroll = recycler.descendants.filterIsInstance<HorizontalScrollView>().first()
            cell = scroll.descendants.filterIsInstance<MessageTextView>().first { it.text.startsWith("сайт") }
            trackLink(cell)
            gesture(point(cell, 1))
        }
        idle()
        assertEquals(1, links)
        main { gesture(point(cell, 9), drag = cell.width / 2) }
        idle()
        assertTrue(scroll.scrollX > 0)
        assertEquals(0, clicks)
        assertEquals(1, links)
    }

    @Test
    fun selectingLongBlockKeepsViewport() = withMessages(List(150) { "строка" }.joinToString("\n")) {
        main { recycler.scrollBy(0, recycler.height) }
        val top = recycler.getChildAt(0).top
        assertTrue(top < 0)
        select(null)
        idle()
        assertEquals(top, recycler.getChildAt(0).top)
    }

    private fun select(offset: Int?) {
        main {
            val row = recycler.findViewHolderForAdapterPosition(0)!!.itemView
            val target = checkNotNull(controller.target(row, adapter.currentList.first(), offset?.let { point(textView(), it) }))
            controller.start(target, row)
        }
        await { textView().hasSelection() && !textView().startingSelection }
    }

    private fun awaitRange(start: Int, end: Int) {
        idle()
        await {
            val view = recycler.findViewHolderForAdapterPosition(0)?.itemView
                ?.findViewById<MessageTextView>(R.id.messageTextView)
            view?.selectionStart == start && view.selectionEnd == end
        }
    }

    private fun main(block: () -> Unit) { host.onActivity { block() } }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 5000
        do {
            idle()
            var ready = false
            main { ready = condition() }
            if (ready) return
            SystemClock.sleep(16)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("Условие не выполнено, выделение ${controller.current()}")
    }

    private fun withMessages(
        first: String = "Привет [сайт](https://example.org)",
        inlineTextSelection: Boolean = true,
        test: () -> Unit,
    ) {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
            host = scenario
            scenario.onActivity { activity ->
                adapter = MessageAdapter(
                    playback = (activity.application as BarkFluffApplication).audioPlayback,
                    currentUserId = 7L,
                    isGroupChat = false,
                    inlineTextSelection = inlineTextSelection,
                    eventSink = object : MessageRowEventSink {
                        override fun onMessageTextAttached(item: MessageItem, row: View) {
                            if (item.messageId == 1L) firstRowAttachments++
                            controller.onRowAttached(item, row)
                        }

                        override fun onMessageActionRequested(bubble: View, item: MessageItem) {
                            clicks++
                            menuTarget = controller.target(bubble, item, touchPoint)
                        }
                    },
                )
                recycler = RecyclerView(activity).apply {
                    layoutManager = MessageLayoutManager(activity)
                    itemAnimator = null
                    addOnItemTouchListener(controller)
                    adapter = this@MessageTextSelectionInstrumentedTest.adapter
                }
                activity.onBackPressedDispatcher.addCallback(activity, controller.backCallback)
                activity.hostContent.addView(recycler)
                adapter.submitList((1L..100L).map { id ->
                    MessageItem(
                        messageId = id, senderId = 3L, timestamp = id, attachments = emptyList(),
                        text = if (id == 1L) first else "Сообщение $id",
                    )
                })
            }
            await { recycler.hasWindowFocus() && recycler.findViewHolderForAdapterPosition(0)?.itemView?.isLaidOut == true }
            test()
        }
    }

    private fun idle() = instrumentation.waitForIdleSync()

    private fun textView(position: Int = 0) = recycler.findViewHolderForAdapterPosition(position)!!
        .itemView.findViewById<MessageTextView>(R.id.messageTextView)

    private fun trackLink(view: TextView) {
        val text = view.text as Spannable
        val original = text.getSpans(0, text.length, URLSpan::class.java).single()
        text.setSpan(object : URLSpan(original.url) {
            override fun onClick(widget: View) { links++ }
        }, text.getSpanStart(original), text.getSpanEnd(original), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.removeSpan(original)
    }

    private fun point(view: TextView, offset: Int, fraction: Float = .5f): Point {
        val location = IntArray(2).also(view::getLocationOnScreen)
        val left = view.layout.getPrimaryHorizontal(offset)
        val x = location[0] + view.totalPaddingLeft + left + (view.layout.getPrimaryHorizontal(offset + 1) - left) * fraction
        val y = location[1] + view.totalPaddingTop + view.layout.getLineBottom(0) / 2f
        return Point(x.toInt(), y.toInt())
    }

    private fun tap(position: Int, offset: Int) = main { gesture(point(textView(position), offset)) }

    private fun gesture(point: Point, drag: Int = 0) {
        touchPoint = point
        val origin = IntArray(2).also(recycler::getLocationOnScreen)
        val now = SystemClock.uptimeMillis()
        fun dispatch(action: Int, dx: Int, elapsed: Long) {
            val event = MotionEvent.obtain(now, now + elapsed, action, (point.x - dx).toFloat(), point.y.toFloat(), 0)
            event.offsetLocation(-origin[0].toFloat(), -origin[1].toFloat())
            recycler.dispatchTouchEvent(event)
            event.recycle()
        }
        dispatch(MotionEvent.ACTION_DOWN, 0, 0)
        if (drag > 0) {
            dispatch(MotionEvent.ACTION_MOVE, drag / 2, 30)
            dispatch(MotionEvent.ACTION_MOVE, drag, 60)
        }
        dispatch(MotionEvent.ACTION_UP, drag, 90)
    }
}
