package com.barkfluff.client.adapter

import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.MessageGesture
import com.barkfluff.client.R
import com.barkfluff.client.swipeChoice
import com.barkfluff.client.view.VoiceWaveformView
import kotlin.math.abs

/** Own the horizontal drag through UP so CANCEL can never dispatch an action. */
internal class ReplySwipeCallback(
    private val recycler: RecyclerView,
    private val actionsFor: (MessageItem) -> List<MessageGesture?>,
    private val execute: (MessageItem, MessageGesture) -> Unit,
) : RecyclerView.SimpleOnItemTouchListener() {
    private val density = recycler.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(recycler.context).scaledTouchSlop
    private val hint = TextView(recycler.context).apply {
        setBackgroundColor(context.getColor(R.color.profile_settings_on_surface))
        setTextColor(context.getColor(R.color.profile_settings_background))
        val pad = (12 * density).toInt()
        setPadding(pad, pad, pad, pad)
    }
    private var row: View? = null
    private var messageId = 0L
    private var downX = 0f
    private var downY = 0f
    private var anchorY: Float? = null
    private var actions = emptyList<MessageGesture?>()
    private var choice: MessageGesture? = null
    internal var isReplySwipeBlocked = false
        private set

    private fun message(view: View): MessageItem? =
        (recycler.adapter as? MessageAdapter)?.getMessageAt(recycler.getChildAdapterPosition(view))

    override fun onInterceptTouchEvent(rv: RecyclerView, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                isReplySwipeBlocked = blocksReply(rv, event)
                if (isReplySwipeBlocked || rv.scrollState != RecyclerView.SCROLL_STATE_IDLE) return false
                val view = rv.findChildViewUnder(event.x, event.y) ?: return false
                messageId = message(view)?.messageId ?: return false
                row = view
                downX = event.x
                downY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                val view = row ?: return false
                val dx = downX - event.x
                val dy = abs(event.y - downY)
                if (abs(dx) <= slop && dy <= slop) return false
                if (dx > dy && event.pointerCount == 1 && view.parent === rv) {
                    val item = message(view)
                    if (item?.messageId == messageId) actions = actionsFor(item)
                    if (actions.any { it != null }) {
                        rv.parent?.requestDisallowInterceptTouchEvent(true)
                        hint.text = null
                        rv.overlay.add(hint)
                        update(view, event)
                        return true
                    }
                }
                cancel()
            }
            else -> cancel()
        }
        return false
    }

    override fun onTouchEvent(rv: RecyclerView, event: MotionEvent) {
        val view = row ?: return
        val item = if (view.parent === rv) message(view) else null
        if (item == null || item.messageId != messageId || event.pointerCount != 1) {
            cancel()
            return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> update(view, event)
            MotionEvent.ACTION_UP -> {
                update(view, event)
                val selected = choice
                cancel()
                if (selected != null && selected in actionsFor(item)) execute(item, selected)
            }
            else -> cancel()
        }
    }

    private fun update(view: View, event: MotionEvent) {
        val left = (downX - event.x) / density
        view.translationX = -left.coerceIn(0f, 96f) * density
        if (left < 64f) anchorY = null else if (anchorY == null) anchorY = event.y
        val selected = swipeChoice(actions, left, (event.y - (anchorY ?: event.y)) / density)
        if (selected == choice && !hint.text.isNullOrEmpty()) return
        if (selected != null) {
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        choice = selected
        val label = recycler.context.getString(selected?.label ?: R.string.btn_cancel)
        hint.text = if (selected != null && actions.size > 1) recycler.context.getString(R.string.message_gestures_hint, label) else label
        hint.measure(View.MeasureSpec.makeMeasureSpec(recycler.width, View.MeasureSpec.AT_MOST), 0)
        val right = recycler.width - recycler.paddingRight
        val top = (downY - 64 * density - hint.measuredHeight).toInt().coerceAtLeast(recycler.paddingTop)
        hint.layout(right - hint.measuredWidth, top, right, top + hint.measuredHeight)
    }

    fun cancel() {
        if (actions.isNotEmpty()) {
            row?.translationX = 0f
            recycler.overlay.remove(hint)
        }
        row = null
        actions = emptyList()
        choice = null
        anchorY = null
    }

    private fun blocksReply(recyclerView: RecyclerView, event: MotionEvent): Boolean {
        val itemView = recyclerView.findChildViewUnder(event.x, event.y) ?: return false
        val recyclerLocation = IntArray(2)
        recyclerView.getLocationOnScreen(recyclerLocation)
        val touchX = (recyclerLocation[0] + event.x).toInt()
        val touchY = (recyclerLocation[1] + event.y).toInt()
        return findGestureTargetAt(itemView, touchX, touchY)
    }

    private fun findGestureTargetAt(view: View, touchX: Int, touchY: Int): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (view is VoiceWaveformView || view is HorizontalScrollView &&
            (view.canScrollHorizontally(-1) || view.canScrollHorizontally(1))
        ) {
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            if (touchX in location[0]..(location[0] + view.width) &&
                touchY in location[1]..(location[1] + view.height)
            ) {
                return true
            }
        }
        if (view !is ViewGroup) return false
        for (index in 0 until view.childCount) {
            if (findGestureTargetAt(view.getChildAt(index), touchX, touchY)) return true
        }
        return false
    }
}
