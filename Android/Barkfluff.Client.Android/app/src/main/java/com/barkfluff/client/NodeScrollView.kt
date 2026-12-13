package com.barkfluff.client

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import androidx.core.widget.NestedScrollView

class NodeScrollView(context: Context, attrs: AttributeSet) : NestedScrollView(context, attrs) {
    var onPull: ((Float, Boolean) -> Unit)? = null
    private var startY: Float? = null
    private val threshold = 96 * resources.displayMetrics.density

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startY = event.y.takeIf { !canScrollVertically(-1) }
            MotionEvent.ACTION_MOVE -> startY?.let {
                if (event.y < it || canScrollVertically(-1)) startY = null
                onPull?.invoke(((event.y - it) / threshold).coerceIn(0f, 1f), false)
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                val refresh = event.actionMasked == MotionEvent.ACTION_UP &&
                    startY?.let { event.y - it >= threshold } == true
                startY = null
                onPull?.invoke(0f, refresh)
            }
        }
        return super.dispatchTouchEvent(event)
    }
}
