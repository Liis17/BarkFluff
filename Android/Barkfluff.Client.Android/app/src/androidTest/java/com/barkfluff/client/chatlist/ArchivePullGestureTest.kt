package com.barkfluff.client.chatlist

import android.content.Context
import android.view.MotionEvent
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchivePullGestureTest {
    @Test
    fun registeredGestureFollowsScreenCoordinatesAndReleases() = onMain {
        val list = TouchList(it)
        var height = 0f
        var released = -1f
        ArchivePullGesture(list, 8, { true }, { height }, { 56f }, { height = it }, { released = it })
        assertEquals(1, list.listeners.size)
        val listener = list.listeners.single()
        event(MotionEvent.ACTION_DOWN, 100f, 100f) { listener.onInterceptTouchEvent(list, it) }
        event(MotionEvent.ACTION_MOVE, 100f, 140f) {
            assertTrue(listener.onInterceptTouchEvent(list, it))
        }
        assertEquals(40f, height, 0.01f)
        // Раскрывающаяся шапка переместила RecyclerView, экранная позиция пальца прежняя.
        event(MotionEvent.ACTION_MOVE, 100f, 145f) {
            it.offsetLocation(0f, -40f)
            listener.onTouchEvent(list, it)
        }
        assertEquals(45f, height, 0.01f)
        event(MotionEvent.ACTION_UP, 100f, 145f) { listener.onTouchEvent(list, it) }
        assertEquals(45f, released, 0.01f)
    }

    @Test
    fun horizontalAndScrolledGesturesStayWithListAndCancelRestoresStart() = onMain { context ->
        val list = TouchList(context)
        var released = -1f
        ArchivePullGesture(list, 8, { true }, { 0f }, { 56f }, {}, { released = it })
        val listener = list.listeners.single()
        event(MotionEvent.ACTION_DOWN, 100f, 100f) { listener.onInterceptTouchEvent(list, it) }
        event(MotionEvent.ACTION_MOVE, 150f, 110f) {
            assertFalse(listener.onInterceptTouchEvent(list, it))
        }
        list.scrolled = true
        event(MotionEvent.ACTION_MOVE, 100f, 140f) {
            assertFalse(listener.onInterceptTouchEvent(list, it))
        }
        list.scrolled = false
        event(MotionEvent.ACTION_MOVE, 100f, 140f) {
            assertTrue(listener.onInterceptTouchEvent(list, it))
        }
        event(MotionEvent.ACTION_CANCEL, 100f, 140f) { listener.onTouchEvent(list, it) }
        assertEquals(0f, released, 0.01f)
    }

    private fun onMain(block: (Context) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync { block(instrumentation.targetContext) }
    }

    private fun event(action: Int, x: Float, y: Float, block: (MotionEvent) -> Unit) {
        val event = MotionEvent.obtain(0, 16, action, x, y, 0)
        try { block(event) } finally { event.recycle() }
    }

    private class TouchList(context: Context) : RecyclerView(context) {
        val listeners = mutableListOf<OnItemTouchListener>()
        var scrolled = false
        override fun addOnItemTouchListener(listener: OnItemTouchListener) {
            super.addOnItemTouchListener(listener)
            listeners.add(listener)
        }
        override fun canScrollVertically(direction: Int): Boolean = scrolled && direction < 0
    }
}
