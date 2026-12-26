package com.barkfluff.client.chat

import android.app.Dialog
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
import android.widget.TextView
import androidx.core.view.descendants
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
    private val controller = MessageTextSelectionController()
    private var clicks = 0
    private var firstRowAttachments = 0

    @Test
    fun plainTextBesideLinkOpensRowMenu() = withMessages {
        tap(0, 2)
        idle()
        assertEquals(1, clicks)
    }

    @Test
    fun selectionBlocksLinksAndRestoresTouchAndFocusFlags() = withMessages {
        lateinit var movement: android.text.method.MovementMethod
        var focus = 0
        var links = 0
        main {
            val view = textView()
            movement = checkNotNull(view.movementMethod)
            focus = view.focusable
            val text = view.text as Spannable
            val original = text.getSpans(0, text.length, URLSpan::class.java).single()
            text.setSpan(object : URLSpan(original.url) {
                override fun onClick(widget: View) { links++ }
            }, text.getSpanStart(original), text.getSpanEnd(original), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.removeSpan(original)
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
    fun tableCellIsOneBlockAndAnEditCancelsSelection() = withMessages(
        "| Один | Два |\n| --- | --- |\n| Три | Четыре |",
    ) {
        main {
            val row = recycler.findViewHolderForAdapterPosition(0)!!.itemView
            val cell = (row as android.view.ViewGroup).descendants.filterIsInstance<MessageTextView>()
                .first { it.text.toString() == "Четыре" }
            val target = checkNotNull(controller.target(row, adapter.currentList.first(), point(cell, 1)))
            controller.start(target, row)
        }
        await { controller.current()?.text == "Четыре" }
        main {
            assertEquals(3, controller.current()?.blockIndex)
            controller.onMessagesChanged(listOf(adapter.currentList.first().copy(text = "Другой текст")))
            assertFalse(controller.isActive)
        }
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

    private fun withMessages(first: String = "Привет [сайт](https://example.org)", test: () -> Unit) {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
            host = scenario
            scenario.onActivity { activity ->
                adapter = MessageAdapter(
                    playback = (activity.application as BarkFluffApplication).audioPlayback,
                    currentUserId = 7L,
                    isGroupChat = false,
                    eventSink = object : MessageRowEventSink {
                        override fun onMessageTextAttached(item: MessageItem, row: View) {
                            if (item.messageId == 1L) firstRowAttachments++
                            controller.onRowAttached(item, row)
                        }

                        override fun onMessageActionRequested(bubble: View, item: MessageItem) {
                            clicks++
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

    private fun point(view: TextView, offset: Int): Point {
        val location = IntArray(2).also(view::getLocationOnScreen)
        val x = location[0] + view.totalPaddingLeft + view.layout.getPrimaryHorizontal(offset)
        val y = location[1] + view.totalPaddingTop + view.layout.getLineBottom(0) / 2f
        return Point(x.toInt(), y.toInt())
    }

    private fun tap(position: Int, offset: Int) = main {
        val view = textView(position)
        val origin = IntArray(2).also(recycler::getLocationOnScreen)
        val point = point(view, offset)
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, point.x.toFloat(), point.y.toFloat(), 0)
            event.offsetLocation(-origin[0].toFloat(), -origin[1].toFloat())
            recycler.dispatchTouchEvent(event)
            event.recycle()
        }
    }
}
