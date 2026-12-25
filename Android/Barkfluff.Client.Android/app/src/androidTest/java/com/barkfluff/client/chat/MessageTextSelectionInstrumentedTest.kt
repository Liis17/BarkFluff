package com.barkfluff.client.chat

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.R
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.adapter.MessageRowEventSink
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageTextSelectionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: MessageAdapter
    private var clicks = 0

    @Test
    fun plainTextBesideLinkOpensRowMenu() = withMessages {
        tap(textView(), 2)
        idle()
        assertEquals(1, clicks)
    }

    private fun withMessages(test: () -> Unit) {
        ActivityScenario.launch(MessageScrollHostActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                adapter = MessageAdapter(
                    playback = (activity.application as BarkFluffApplication).audioPlayback,
                    currentUserId = 7L,
                    isGroupChat = false,
                    eventSink = object : MessageRowEventSink {
                        override fun onMessageActionRequested(bubble: View, item: MessageItem) {
                            clicks++
                        }
                    },
                )
                recycler = RecyclerView(activity).apply {
                    layoutManager = LinearLayoutManager(activity)
                    adapter = this@MessageTextSelectionInstrumentedTest.adapter
                }
                activity.hostContent.addView(recycler)
                adapter.submitList((1L..100L).map { id ->
                    MessageItem(
                        messageId = id, senderId = 3L, timestamp = id, attachments = emptyList(),
                        text = "Привет [сайт](https://example.org)",
                    )
                })
            }
            idle()
            test()
        }
    }

    private fun idle() = instrumentation.waitForIdleSync()

    private fun textView(position: Int = 0) = recycler.findViewHolderForAdapterPosition(position)!!
        .itemView.findViewById<TextView>(R.id.messageTextView)

    private fun tap(view: TextView, offset: Int) = instrumentation.runOnMainSync {
        val origin = IntArray(2).also(recycler::getLocationOnScreen)
        val location = IntArray(2).also(view::getLocationOnScreen)
        val x = location[0] - origin[0] + view.totalPaddingLeft + view.layout.getPrimaryHorizontal(offset)
        val y = location[1] - origin[1] + view.totalPaddingTop + view.layout.getLineBottom(0) / 2f
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now, action, x, y, 0)
            recycler.dispatchTouchEvent(event)
            event.recycle()
        }
    }
}
