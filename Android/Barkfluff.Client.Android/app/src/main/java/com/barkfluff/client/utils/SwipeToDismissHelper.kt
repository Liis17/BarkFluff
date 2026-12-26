package com.barkfluff.client.utils

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Rect
import android.view.MotionEvent
import androidx.core.animation.doOnEnd
import com.barkfluff.client.databinding.ActivityMediaViewerBinding
import kotlin.math.abs

/**
 * Перемещается только страница медиа. Фон полупрозрачного окна и панели
 * остаются на месте и плавно исчезают, открывая чат.
 *
 * Перехватывает жест через [onDispatchTouchEvent], вызываемый из
 * `Activity.dispatchTouchEvent()`, а не через обычный `View.OnTouchListener`:
 * дочерние view (ViewPager2/PhotoView) сами забирают touch-поток себе на ACTION_DOWN
 * и OnTouchListener корневого layout'а до них просто не доходит.
 */
class SwipeToDismissHelper(
    private val activity: Activity,
    private val binding: ActivityMediaViewerBinding,
    private val onSwipeUp: () -> Boolean,
    private val onDismissed: () -> Unit
) {

    private var startX = 0f
    private var startY = 0f
    private var isDragging = false
    private val target = binding.viewPager
    private val backdrop = binding.rootLayout.background.mutate()
    private val screenHeight get() = target.height.coerceAtLeast(1).toFloat()
    private var animating = false
    private var ignoreGesture = true

    private fun setBackdropAlpha(alpha: Float) {
        backdrop.alpha = (255 * alpha).toInt()
        binding.topBar.alpha = alpha
        binding.actionsToolbarCard.alpha = alpha
        binding.controlsCard.alpha = alpha
    }

    fun openFromCell(cell: FloatArray) {
        val width = target.width
        val height = target.height
        if (width == 0 || height == 0 || !ValueAnimator.areAnimatorsEnabled()) return
        val location = IntArray(2)
        target.getLocationOnScreen(location)
        val start = mediaOpeningTransform(cell, location[0], location[1], width, height) ?: return
        val clip = Rect()
        animating = true
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240L
            addUpdateListener {
                val fraction = it.animatedFraction
                val remaining = 1f - fraction
                target.translationX = start.dx * remaining
                target.translationY = start.dy * remaining
                target.scaleX = 1f + (start.scale - 1f) * remaining
                target.scaleY = target.scaleX
                val x = (start.insetX * remaining).toInt()
                val y = (start.insetY * remaining).toInt()
                clip.set(x, y, width - x, height - y)
                target.clipBounds = clip
                setBackdropAlpha(fraction)
            }
            doOnEnd {
                target.clipBounds = null
                animating = false
            }
            start()
        }
    }

    /**
     * Вызывать из `Activity.dispatchTouchEvent()` до `super.dispatchTouchEvent(ev)`.
     * Возвращает true, если событие уже обработано жестом закрытия — в этом случае
     * дальше в `super.dispatchTouchEvent()` его передавать не нужно.
     */
    fun onDispatchTouchEvent(ev: MotionEvent, menuOpen: Boolean): Boolean {
        // A long press can open the menu mid-gesture. Only a fresh DOWN can start a swipe.
        if (menuOpen) {
            ignoreGesture = true
            return false
        }
        if (animating) {
            ignoreGesture = true
            return true
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) ignoreGesture = false
        if (ev.pointerCount > 1 && !isDragging) ignoreGesture = true
        if (ignoreGesture) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = ev.rawX
                startY = ev.rawY
                isDragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val deltaY = ev.rawY - startY
                val deltaX = ev.rawX - startX

                if (!isDragging && abs(deltaY) > DRAG_LOCK_THRESHOLD && abs(deltaY) > abs(deltaX)) {
                    isDragging = true
                    // Отменяем жест у дочерних view (ViewPager2/PhotoView), чтобы они
                    // не продолжали параллельно обрабатывать те же MOVE-события.
                    cancelChildTouch(ev)
                }

                if (isDragging) {
                    translate(deltaY)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    val deltaY = ev.rawY - startY
                    if (ev.actionMasked == MotionEvent.ACTION_UP && abs(deltaY) > screenHeight * RELEASE_THRESHOLD_FRACTION) {
                        if (deltaY < 0 && onSwipeUp()) translate(0f)
                        else dismiss(if (deltaY > 0) 1f else -1f)
                    } else {
                        settle(0f)
                    }
                    isDragging = false
                    return true
                }
            }
        }
        return false
    }

    private fun cancelChildTouch(source: MotionEvent) {
        val cancelEvent = MotionEvent.obtain(source).apply { action = MotionEvent.ACTION_CANCEL }
        binding.rootLayout.dispatchTouchEvent(cancelEvent)
        cancelEvent.recycle()
    }

    private fun translate(offset: Float) {
        target.translationY = offset
        setBackdropAlpha(mediaBackdropAlpha(offset, screenHeight))
    }

    fun dismiss(sign: Float = 1f) = settle(sign * screenHeight)

    private fun settle(end: Float) {
        if (animating) return
        animating = true
        ValueAnimator.ofFloat(target.translationY, end).apply {
            duration = if (end == 0f) SNAP_BACK_DURATION_MS else DISMISS_DURATION_MS
            addUpdateListener { translate(it.animatedValue as Float) }
            doOnEnd {
                animating = false
                if (end != 0f) {
                    onDismissed()
                    activity.overridePendingTransition(0, 0)
                }
            }
            start()
        }
    }

    companion object {
        private const val DRAG_LOCK_THRESHOLD = 20f
        private const val RELEASE_THRESHOLD_FRACTION = 0.25f
        private const val DISMISS_DURATION_MS = 250L
        private const val SNAP_BACK_DURATION_MS = 200L
    }
}

internal data class MediaOpeningTransform(
    val dx: Float,
    val dy: Float,
    val scale: Float,
    val insetX: Float,
    val insetY: Float,
)

// Положение ячейки на экране, размеры ячейки и размеры картинки до обрезки.
internal fun mediaOpeningTransform(
    cell: FloatArray, left: Int, top: Int, width: Int, height: Int,
): MediaOpeningTransform? {
    if (cell.size != 6 || cell[2] <= 0 || cell[3] <= 0 || width <= 0 || height <= 0) return null
    val (x, y, cellWidth, cellHeight) = cell
    val scale = maxOf(cell[4] / width, cell[5] / height).takeIf { it > 0f }
        ?: maxOf(cellWidth / width, cellHeight / height)
    return MediaOpeningTransform(
        dx = x + cellWidth / 2 - left - width / 2f,
        dy = y + cellHeight / 2 - top - height / 2f,
        scale = scale,
        insetX = ((width - cellWidth / scale) / 2).coerceAtLeast(0f),
        insetY = ((height - cellHeight / scale) / 2).coerceAtLeast(0f),
    )
}

internal fun mediaBackdropAlpha(offset: Float, height: Float): Float =
    (1f - abs(offset) / (height * 0.5f)).coerceIn(0f, 1f)
