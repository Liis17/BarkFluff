package com.barkfluff.client.chatlist

import android.view.MotionEvent
import androidx.recyclerview.widget.RecyclerView

/**
 * Вытягивание строки «Архив» жестом вниз у верхнего края списка. Строка следует за пальцем через
 * [onPull]; при отпускании [onRelease] получает итоговую высоту и решает, открыть строку или спрятать.
 * Пока [canPull] ложен, или список прокручен, или жест горизонтальный, список получает касания как обычно.
 */
internal class ArchivePullGesture(
    private val recyclerView: RecyclerView,
    private val touchSlopPx: Int,
    private val canPull: () -> Boolean,
    private val currentHeight: () -> Float,
    private val fullHeight: () -> Float,
    private val onPull: (heightPx: Float) -> Unit,
    private val onRelease: (heightPx: Float) -> Unit,
) : RecyclerView.OnItemTouchListener {
    private var downX = 0f
    private var downY = 0f
    private var startHeight = 0f
    private var pulling = false

    init {
        recyclerView.addOnItemTouchListener(this)
    }

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX
                downY = e.rawY
                startHeight = currentHeight()
                pulling = false
            }
            MotionEvent.ACTION_MOVE -> if (!pulling && canPull() && !rv.canScrollVertically(-1)) {
                pulling = startsArchivePull(e.rawX - downX, e.rawY - downY, touchSlopPx.toFloat(), startHeight)
                if (pulling) {
                    rv.parent?.requestDisallowInterceptTouchEvent(true)
                    onPull(archivePullHeight(startHeight, e.rawY - downY, fullHeight()))
                }
            }
        }
        return pulling
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        if (!pulling) return
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> onPull(archivePullHeight(startHeight, e.rawY - downY, fullHeight()))
            MotionEvent.ACTION_UP -> {
                pulling = false
                onRelease(archivePullHeight(startHeight, e.rawY - downY, fullHeight()))
            }
            MotionEvent.ACTION_CANCEL -> {
                pulling = false
                onRelease(startHeight)
            }
        }
    }

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit
}
