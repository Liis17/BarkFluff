package com.barkfluff.client.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.os.Bundle
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

class VoiceWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val minBarHeight = 2f * density
    private val preferredHeight = 48f * density
    private val preferredWidth = 190f * density
    private val barWidth = 3f * density
    private val barGap = 2f * density
    private val cornerRadius = barWidth / 2f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val threshold = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, 2f, resources.displayMetrics)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var startProgress = 0f
    private var canDrag = false
    private var scrubbing = false
    private var messageSeekable: (() -> Boolean)? = null
    private var music = false
    private var bars = FloatArray(0)
    private var barsWidth = 0
    private var revealAt: Long? = null
    private var loading = false
    private var loadingChange = 0L
    private var fromAlpha = 0f
    private var gradient: LinearGradient? = null
    private val transform = Matrix()
    private val visibleBounds = Rect()
    private var lifecycle: Lifecycle? = null

    private var amplitudes = NEUTRAL
    private var progress = 0f

    var onSeekRequested: ((Float) -> Unit)? = null
    /** Перетаскивание пальцем: true — началось, false — закончилось или отменено. */
    var onScrubChanged: ((Boolean) -> Unit)? = null

    var playedColor: Int = resolveThemeColor(androidx.appcompat.R.attr.colorPrimary, 0xFFFF6B35.toInt())
        set(value) {
            field = value
            invalidate()
        }

    var remainingColor: Int = resolveThemeColor(com.google.android.material.R.attr.colorOutlineVariant, 0xFFCDC6C4.toInt())
        set(value) {
            field = value
            invalidate()
        }

    init {
        isFocusable = true
    }

    fun setColors(played: Int, remaining: Int) {
        gradient = null
        playedColor = played
        remainingColor = remaining
    }

    fun setAmplitudes(values: FloatArray) {
        if (values.isEmpty() || amplitudes.contentEquals(values)) return
        amplitudes = values
        barsWidth = 0
        invalidate()
    }

    fun resetAmplitudes(forMusic: Boolean = false) {
        finishTouch()
        music = forMusic
        messageSeekable = null
        setOnClickListener(null)
        isClickable = false
        revealAt = null
        loading = false
        fromAlpha = 0f
        setAmplitudes(if (music) defaultAmplitudes() else NEUTRAL)
        setProgress(0f)
        invalidate()
    }

    fun bindMessage(canSeek: () -> Boolean, onTap: () -> Unit) {
        messageSeekable = canSeek
        setOnClickListener { onTap() }
    }

    fun setProgress(value: Float) {
        if (scrubbing && seekable()) return
        val next = value.coerceIn(0f, 1f)
        if (progress == next) return
        progress = next
        invalidate()
    }

    internal fun reveal(start: Long) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        revealAt = start
        invalidate()
    }

    fun setLoading(value: Boolean) {
        if (loading == value) return
        val now = SystemClock.uptimeMillis()
        fromAlpha = loadingAlpha(now)
        loadingChange = now
        loading = value
        invalidate()
    }

    private fun loadingAlpha(now: Long): Float {
        val target = if (loading) 1f else 0f
        return fromAlpha + (target - fromAlpha) * ((now - loadingChange) / 150f).coerceIn(0f, 1f)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!isVisible) revealAt = null else if (loading) invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lifecycle = findViewTreeLifecycleOwner()?.lifecycle
    }

    override fun onDetachedFromWindow() {
        lifecycle = null
        finishTouch()
        revealAt = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = preferredWidth.toInt() + paddingLeft + paddingRight
        val desiredHeight = preferredHeight.toInt() + paddingTop + paddingBottom
        setMeasuredDimension(
            resolveSize(desiredWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val contentWidth = width - paddingLeft - paddingRight
        val contentHeight = height - paddingTop - paddingBottom
        if (contentWidth <= 0 || contentHeight <= 0) return

        if (music) return drawMusic(canvas, contentWidth, contentHeight)
        if (barsWidth != contentWidth) {
            barsWidth = contentWidth
            bars = voiceBarHeights(contentWidth, density, amplitudes)
            gradient = null
        }

        val now = SystemClock.uptimeMillis()
        if (!loading && now - loadingChange >= 150L) fromAlpha = 0f
        val effects = (loading || fromAlpha > 0f || revealAt != null) &&
            isAttachedToWindow && isShown && windowVisibility == VISIBLE &&
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false &&
            ValueAnimator.areAnimatorsEnabled() && getLocalVisibleRect(visibleBounds)
        val elapsed = revealAt?.let { now - it } ?: VOICE_REVEAL_MS
        if (!effects || elapsed >= VOICE_REVEAL_MS) revealAt = null
        val alpha = if (effects) loadingAlpha(now) else 0f
        if (effects && (revealAt != null || loading || alpha > 0f)) postInvalidateOnAnimation()

        val edge = paddingLeft + contentWidth * progress
        val middle = paddingTop + contentHeight / 2f
        val first = paddingLeft + (contentWidth - (3 * bars.size - 1) * density) / 2f
        val shimmer = if (alpha > 0f) loadingShader(contentWidth, now) else null
        for (i in bars.indices) {
            val scale = if (revealAt == null) 1f else voiceBarScale(elapsed, i, bars.size)
            if (scale <= 0f) continue
            val half = bars[i] * scale / 2f
            val x = first + i * 3f * density
            val right = x + 2f * density
            val split = x < edge && right > edge
            if (x < edge) {
                if (split) {
                    canvas.save()
                    canvas.clipRect(0f, 0f, edge, height.toFloat())
                }
                paint.color = playedColor
                canvas.drawRoundRect(x, middle - half, right, middle + half, density, density, paint)
                if (split) canvas.restore()
            }
            if (right > edge) {
                if (split) {
                    canvas.save()
                    canvas.clipRect(edge, 0f, width.toFloat(), height.toFloat())
                }
                paint.color = remainingColor
                canvas.drawRoundRect(x, middle - half, right, middle + half, density, density, paint)
                if (shimmer != null) {
                    paint.shader = shimmer
                    paint.alpha = (alpha * 255).toInt()
                    canvas.drawRoundRect(x, middle - half, right, middle + half, density, density, paint)
                    paint.shader = null
                }
                if (split) canvas.restore()
            }
        }
    }

    private fun loadingShader(width: Int, now: Long): LinearGradient {
        val shader = gradient ?: LinearGradient(
            0f, 0f, width.toFloat(), 0f,
            intArrayOf(playedColor and 0xffffff, playedColor, playedColor and 0xffffff),
            null, Shader.TileMode.CLAMP
        ).also { gradient = it }
        transform.setTranslate(paddingLeft + width * (now % 1200L / 600f - 1f), 0f)
        shader.setLocalMatrix(transform)
        return shader
    }

    private fun drawMusic(canvas: Canvas, contentWidth: Int, contentHeight: Int) {
        val count = ((contentWidth + barGap) / (barWidth + barGap)).toInt().coerceAtLeast(1)
        val step = (contentWidth - barWidth * count) / max(1, count - 1).toFloat()
        val bottom = (paddingTop + contentHeight).toFloat()
        val playedEdge = paddingLeft + contentWidth * progress
        val source = amplitudes

        var x = paddingLeft.toFloat()
        for (index in 0 until count) {
            val from = index * source.size / count
            val to = max(from + 1, (index + 1) * source.size / count).coerceAtMost(source.size)
            var factor = 0f
            for (sample in from until to) factor = max(factor, source[sample])
            val barHeight = minBarHeight + (contentHeight - minBarHeight) * factor.coerceIn(0f, 1f)
            paint.color = if (x + barWidth / 2f <= playedEdge) playedColor else remainingColor
            canvas.drawRoundRect(x, bottom - barHeight, x + barWidth, bottom, cornerRadius, cornerRadius, paint)
            x += barWidth + step
        }
    }

    private fun seekable() = onSeekRequested != null && messageSeekable?.invoke() != false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            finishTouch()
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                canDrag = seekable()
                isPressed = true
                // Music and the local draft retain absolute tap-to-seek.
                if (messageSeekable == null) {
                    beginScrub()
                    seek(event.x - paddingLeft)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isPressed) return true
                if (!scrubbing) {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (dy > slop && dy >= dx) finishTouch()
                    else if (dx >= threshold && dx > dy) {
                        if (canDrag && seekable()) {
                            downX = event.x
                            startProgress = progress
                            beginScrub()
                        } else finishTouch()
                    }
                } else moveScrub(event.x)
            }
            MotionEvent.ACTION_UP -> {
                val tap = isPressed && !scrubbing && abs(event.x - downX) < threshold &&
                    abs(event.y - downY) <= slop && event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()
                if (scrubbing) moveScrub(event.x)
                finishTouch()
                if (tap || messageSeekable == null) performClick()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> finishTouch()
        }
        return true
    }

    private fun beginScrub() {
        scrubbing = true
        parent?.requestDisallowInterceptTouchEvent(true)
        onScrubChanged?.invoke(true)
    }

    private fun finishTouch() {
        isPressed = false
        if (!scrubbing) return
        scrubbing = false
        parent?.requestDisallowInterceptTouchEvent(false)
        onScrubChanged?.invoke(false)
    }

    private fun moveScrub(x: Float) {
        if (!seekable()) return finishTouch()
        if (messageSeekable == null) seek(x - paddingLeft)
        else seek(x - downX + startProgress * (width - paddingLeft - paddingRight))
    }

    private fun seek(offset: Float) {
        val contentWidth = width - paddingLeft - paddingRight
        if (contentWidth <= 0) return
        progress = (offset / contentWidth).coerceIn(0f, 1f)
        invalidate()
        onSeekRequested?.invoke(progress)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (messageSeekable != null && !seekable()) {
            info.className = android.widget.Button::class.java.name
            return
        }
        info.className = android.widget.SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0f, 1f, progress)
        if (isEnabled && seekable()) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (isEnabled && seekable()) {
            val value = when (action) {
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> progress + 0.1f
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> progress - 0.1f
                else -> null
            }
            if (value != null) {
                val next = value.coerceIn(0f, 1f)
                setProgress(next)
                onSeekRequested?.invoke(next)
                return true
            }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun resolveThemeColor(attr: Int, fallback: Int): Int {
        val value = TypedValue()
        return if (context.theme.resolveAttribute(attr, value, true)) value.data else fallback
    }

    private fun defaultAmplitudes(): FloatArray = FloatArray(DEFAULT_BAR_COUNT) { index ->
        val wave = abs(sin(index * 0.58f)).toFloat()
        val accent = abs(sin(index * 0.21f + 1.4f)).toFloat()
        (0.18f + wave * 0.58f + accent * 0.24f).coerceIn(0.12f, 1f)
    }

    companion object {
        private val NEUTRAL = floatArrayOf(0f)
        private const val DEFAULT_BAR_COUNT = 48
    }
}
