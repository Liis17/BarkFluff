package com.barkfluff.client.chat

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.R
import com.barkfluff.client.databinding.ActivityMediaViewerBinding
import com.barkfluff.client.utils.SwipeToDismissHelper
import com.barkfluff.client.view.M3ContextMenu
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContextMenuInstrumentedTest {
    @Test fun openMenuOwnsRemainderOfMediaSwipeUntilANewDown() {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { host ->
            host.onActivity { activity ->
                val binding = ActivityMediaViewerBinding.inflate(activity.layoutInflater)
                val swipe = SwipeToDismissHelper(activity, binding, { error("Unexpected PiP") }) {
                    error("Unexpected dismissal")
                }
                fun dispatch(action: Int, y: Float, open: Boolean) {
                    val event = MotionEvent.obtain(0, 1, action, 0f, y, 0)
                    try { assertFalse(swipe.onDispatchTouchEvent(event, open)) } finally { event.recycle() }
                }
                dispatch(MotionEvent.ACTION_DOWN, 0f, false)
                dispatch(MotionEvent.ACTION_MOVE, 80f, true)
                dispatch(MotionEvent.ACTION_MOVE, 160f, false)
                dispatch(MotionEvent.ACTION_UP, 160f, false)
                assertEquals(0f, binding.viewPager.translationY, 0f)
            }
        }
    }

    @Test fun slideFromOverflowOnlyDispatchesSafeCommands() {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { host ->
            val selected = mutableListOf<Int>()
            lateinit var button: View
            host.onActivity { activity ->
                button = View(activity)
                activity.hostContent.addView(button, 96, 96)
                M3ContextMenu.bindOverflow(button) {
                    M3ContextMenu.show(
                        anchor = it,
                        items = listOf(
                            M3ContextMenu.Item(1, "Copy", R.drawable.icon_copy_plain),
                            M3ContextMenu.Item(2, "Remove", R.drawable.icon_delete, danger = true),
                        ),
                        onItemSelected = { item -> selected.add(item.id) },
                    )
                }
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            host.onActivity {
                send(button, MotionEvent.ACTION_DOWN, button)
                assertTrue(button.performLongClick())
            }
            instrumentation.waitForIdleSync()
            host.onActivity { activity ->
                val root = activity.window.decorView as ViewGroup
                val labels = root.descendants.filterIsInstance<TextView>()
                val remove = labels.first { it.text == "Remove" }.parent as View
                val copy = labels.first { it.text == "Copy" }.parent as View
                send(button, MotionEvent.ACTION_MOVE, remove)
                assertFalse(remove.isPressed)
                send(button, MotionEvent.ACTION_MOVE, copy)
                assertTrue(copy.isPressed)
                send(button, MotionEvent.ACTION_UP, copy)
                assertEquals(listOf(1), selected)
            }
        }
    }

    private fun send(button: View, action: Int, target: View) {
        val point = IntArray(2).also(target::getLocationOnScreen)
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action,
            point[0] + target.width / 2f, point[1] + target.height / 2f, 0)
        button.getLocationOnScreen(point)
        event.offsetLocation(-point[0].toFloat(), -point[1].toFloat())
        try { button.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun longMenuScrollsAndDoubleClickDispatchesOnceDuringDismissal() {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { host ->
            var clicks = 0
            var dismissals = 0
            lateinit var handle: M3ContextMenu
            host.onActivity { activity ->
                handle = checkNotNull(M3ContextMenu.show(
                    anchor = activity.hostContent,
                    items = (1..50).map { M3ContextMenu.Item(it, "Action $it", R.drawable.icon_copy_plain) },
                    barItems = listOf(M3ContextMenu.Item(0, "Reply", R.drawable.icon_reply)),
                    onItemSelected = { clicks++ },
                    onDismiss = { dismissals++ },
                ))
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            host.onActivity { activity ->
                val root = activity.window.decorView as ViewGroup
                val first = root.descendants.filterIsInstance<TextView>().first { it.text == "Action 1" }
                val list = root.descendants.filterIsInstance<ScrollView>().first { first in it.descendants }
                assertTrue(list.height > 0 && list.canScrollVertically(1))
                val reply = root.descendants.filterIsInstance<TextView>().first { it.text == "Reply" }
                val layer = root.getChildAt(root.childCount - 1)
                val shortHeight = (activity.resources.displayMetrics.density * 58).toInt()
                layer.measure(
                    View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(shortHeight, View.MeasureSpec.EXACTLY),
                )
                layer.layout(0, 0, root.width, shortHeight)
                assertTrue(list.height > 0)
                assertTrue(reply.isShown)
                val row = first.parent as ViewGroup
                row.performClick()
                row.performClick()
                handle.dismiss(animate = false)
                assertEquals(1, clicks)
                assertEquals(1, dismissals)
                assertFalse(handle.isShowing)
                assertFalse(row.isAttachedToWindow)
            }
        }
    }

    @Test fun backClosesMenuWithoutDispatchingAction() {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { host ->
            host.onActivity { activity ->
                val menu = checkNotNull(M3ContextMenu.show(
                    anchor = activity.hostContent,
                    items = listOf(M3ContextMenu.Item(1, "Copy", R.drawable.icon_copy_plain)),
                    onItemSelected = { error("Back dispatched an action") },
                ))
                activity.onBackPressedDispatcher.onBackPressed()
                assertFalse(menu.isShowing)
                assertFalse(activity.isFinishing)
            }
        }
    }
}
