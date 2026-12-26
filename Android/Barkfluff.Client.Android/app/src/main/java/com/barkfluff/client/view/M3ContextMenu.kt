package com.barkfluff.client.view

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.DrawableRes
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import com.barkfluff.client.R
import com.google.android.material.color.MaterialColors
import kotlin.math.roundToInt

/** A single window-local layer for both action buttons and message context menus. */
class M3ContextMenu private constructor(
    private val overlay: MenuOverlay,
    private val onDismiss: (() -> Unit)?,
) {
    data class Item(
        val id: Int,
        val title: CharSequence,
        @DrawableRes val icon: Int,
        val danger: Boolean = false,
        val dividerBefore: Boolean = false,
        val checked: Boolean? = null,
    )

    var isShowing: Boolean = true
        private set

    private val back = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = dismiss()
    }
    private var opening: ValueAnimator? = null
    private var finished = false

    private fun attach(root: ViewGroup) {
        overlay.setOnClickListener { dismiss() }
        overlay.setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_ESCAPE) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) dismiss()
            true
        }
        overlay.onDetached = { finishDismiss(remove = false) }
        root.addView(overlay, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        overlay.findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher?.addCallback(back)
        overlay.requestFocus()
        overlay.doOnPreDraw {
            if (!isShowing || !ValueAnimator.areAnimatorsEnabled()) return@doOnPreDraw
            overlay.reveal(0f)
            opening = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 150L + 16L * overlay.visibleRows.coerceAtMost(9)
                interpolator = PathInterpolator(0.16f, 1f, 0.3f, 1f)
                addUpdateListener { overlay.reveal(it.animatedFraction) }
                start()
            }
        }
    }

    fun dismiss(animate: Boolean = true) {
        if (finished || (!isShowing && animate)) return
        isShowing = false
        opening?.cancel()
        if (!animate || !overlay.isLaidOut || !ValueAnimator.areAnimatorsEnabled()) {
            finishDismiss()
            return
        }
        val duration = 120L
        overlay.menu.animate().translationY(overlay.closeOffset).setDuration(duration).start()
        overlay.animate().alpha(0f).setDuration(duration).withEndAction { finishDismiss() }.start()
    }

    private fun finishDismiss(remove: Boolean = true) {
        if (finished) return
        finished = true
        isShowing = false
        back.remove()
        opening?.cancel()
        overlay.animate().cancel()
        overlay.menu.animate().cancel()
        if (remove) (overlay.parent as? ViewGroup)?.removeView(overlay)
        onDismiss?.invoke()
    }

    companion object {
        private const val ROW_TEXT_SP = 16f
        private const val ROW_ICON_DP = 24

        /** Keep normal taps and accessibility clicks, and let a held finger slide to a command. */
        fun bindOverflow(button: View, open: (View) -> M3ContextMenu?) {
            val slop = ViewConfiguration.get(button.context).scaledTouchSlop
            val bounds = Rect()
            val location = IntArray(2)
            var held: M3ContextMenu? = null
            var pressed: View? = null
            var tracking = false
            var downX = 0f
            var downY = 0f
            button.setOnClickListener { open(it) }
            button.setOnLongClickListener {
                val handle = open(it) ?: return@setOnLongClickListener false
                if (tracking) {
                    held = handle
                    it.parent.requestDisallowInterceptTouchEvent(true)
                }
                true
            }
            button.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        tracking = true
                    }
                    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                        val menu = held
                        if (menu != null && menu.isShowing) {
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            val row = if (dx * dx + dy * dy > slop * slop) {
                                menu.overlay.rowAt(event.rawX.toInt(), event.rawY.toInt(), bounds, location)
                            } else null
                            if (event.actionMasked == MotionEvent.ACTION_UP) {
                                if (row != null && row == pressed) row.performClick()
                            } else if (row != pressed) {
                                pressed?.isPressed = false
                                pressed = row
                                row?.isPressed = true
                            }
                        }
                    }
                }
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL ||
                    event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
                    pressed?.isPressed = false
                    pressed = null
                    held = null
                    tracking = false
                }
                // The button owns the gesture and suppresses its regular click after a long press.
                false
            }
        }

        fun show(
            anchor: View,
            items: List<Item>,
            alignEnd: Boolean = false,
            onItemSelected: (Item) -> Unit,
            onDismiss: (() -> Unit)? = null,
            highlightView: View? = null,
            barItems: List<Item> = emptyList(),
            touchPoint: Point? = null,
            viewport: View? = null,
        ): M3ContextMenu? {
            if (items.isEmpty() || !anchor.isAttachedToWindow) return null
            val root = anchor.rootView as? ViewGroup ?: return null
            if (root.width <= 0 || root.height <= 0) return null

            val context = anchor.context
            val density = context.resources.displayMetrics.density
            fun dp(value: Int) = (value * density).roundToInt()
            val overlay = MenuOverlay(anchor, highlightView, alignEnd, touchPoint, viewport)
            val handle = M3ContextMenu(overlay, onDismiss)
            fun select(item: Item) {
                if (!handle.isShowing) return
                handle.dismiss()
                onItemSelected(item)
            }

            val barWidth = barItems.size * dp(48) + dp(8)
            if (barItems.isNotEmpty()) {
                val buttons = LinearLayout(context).apply {
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    barItems.forEach { item ->
                        addView(buildBarButton(context, item, ::dp) { select(item) },
                            LinearLayout.LayoutParams(0, dp(48), 1f))
                    }
                }
                overlay.addBar(buttons)
            }

            val rows = overlay.rows
            val listItems = barItems + items
            listItems.forEachIndexed { index, item ->
                val row = buildRow(context, item, ::dp) { select(item) }
                row.tag = item
                row.minimumHeight = dp(48)
                rows.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0 && item.dividerBefore) topMargin = dp(6)
                })
            }
            rows.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            overlay.desiredWidth = maxOf(rows.measuredWidth, barWidth, dp(200))
                .coerceAtMost(dp(280))
            val scroll = ScrollView(context).apply {
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                addView(rows, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                ))
            }
            overlay.addPanel(scroll)
            handle.attach(root)
            return handle
        }

        private fun buildRow(
            context: Context,
            item: Item,
            dp: (Int) -> Int,
            onClick: () -> Unit,
        ): View {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPaddingRelative(dp(16), dp(4), dp(16), dp(4))
                item.checked?.let { isSelected = it }
                isClickable = true
                isFocusable = true
                val value = TypedValue()
                if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)) {
                    setBackgroundResource(value.resourceId)
                }
                setOnClickListener { onClick() }
            }
            val color = MaterialColors.getColor(
                row,
                if (item.danger) androidx.appcompat.R.attr.colorError
                else com.google.android.material.R.attr.colorOnSurfaceVariant,
            )
            row.addView(ImageView(context).apply {
                setImageResource(item.icon)
                imageTintList = ColorStateList.valueOf(color)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                contentDescription = null
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(ROW_ICON_DP), dp(ROW_ICON_DP)).apply { marginEnd = dp(16) })

            row.addView(TextView(context).apply {
                text = item.title
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, ROW_TEXT_SP)
                setTextColor(if (item.danger) MaterialColors.getColor(row, androidx.appcompat.R.attr.colorError)
                else MaterialColors.getColor(row, com.google.android.material.R.attr.colorOnSurface))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            if (item.checked == true) {
                row.addView(ImageView(context).apply {
                    setImageResource(R.drawable.icon_check)
                    imageTintList = ColorStateList.valueOf(
                        MaterialColors.getColor(row, androidx.appcompat.R.attr.colorPrimary)
                    )
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(8) })
            } else if (item.checked == false) {
                row.addView(View(context), LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginStart = dp(8) })
            }
            return row
        }

        /** Иконка панели: подпись доступна через contentDescription и всплывающую подсказку по удержанию. */
        private fun buildBarButton(
            context: Context,
            item: Item,
            dp: (Int) -> Int,
            onClick: () -> Unit,
        ): View = ImageView(context).apply {
            setImageResource(item.icon)
            imageTintList = ColorStateList.valueOf(MaterialColors.getColor(
                this,
                if (item.danger) androidx.appcompat.R.attr.colorError
                else com.google.android.material.R.attr.colorOnSurfaceVariant,
            ))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = item.title
            TooltipCompat.setTooltipText(this, item.title)
            isClickable = true
            isFocusable = true
            val value = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)) {
                setBackgroundResource(value.resourceId)
            }
            setOnClickListener { onClick() }
        }
    }
}

private class MenuOverlay(
    private val anchor: View,
    private val highlight: View?,
    private val alignEnd: Boolean,
    touchPoint: Point?,
    private val viewport: View?,
) : FrameLayout(anchor.context), View.OnAttachStateChangeListener {
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private val location = IntArray(2)
    private val hole = Path()
    private val surface = MaterialColors.getColor(anchor, com.google.android.material.R.attr.colorSurfaceContainerHigh)
    private val touchOffset = touchPoint?.let {
        anchor.getLocationOnScreen(location)
        Point(it.x - location[0], it.y - location[1])
    }
    private var fromBottom = false
    private var progress = 1f
    private lateinit var safe: MenuBounds
    private var firstRow = 0
    private var bar: LinearLayout? = null
    val closeOffset get() = dp(if (fromBottom) 5 else -5).toFloat()
    var desiredWidth = 0
    var onDetached: (() -> Unit)? = null
    val menu = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        isClickable = true
    }
    val rows = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(4), 0, dp(4))
    }
    val visibleRows: Int
        get() {
            val viewport = menu.getChildAt(menu.childCount - 1).height
            return (firstRow until rows.childCount).count { rows.getChildAt(it).top < viewport }
        }

    init {
        setWillNotDraw(false)
        accessibilityPaneTitle = context.getString(R.string.cd_more_menu)
        isFocusableInTouchMode = true
        addView(menu)
        setOnApplyWindowInsetsListener { _, insets ->
            requestLayout()
            insets
        }
    }

    fun addBar(buttons: LinearLayout) {
        bar = buttons
        addPanel(buttons)
    }

    fun addPanel(panel: View) {
        panel.setBackgroundColor(surface)
        panel.elevation = dp(6).toFloat()
        panel.clipToOutline = true
        panel.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val edge = ((1f - progress) * view.height).roundToInt()
                val top = if (fromBottom) edge else 0
                val bottom = if (fromBottom) view.height else view.height - edge
                outline.setRoundRect(0, top, view.width, bottom, dp(12).toFloat())
            }
        }
        menu.addView(panel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { if (panel == bar) bottomMargin = dp(6) })
    }

    fun rowAt(x: Int, y: Int, bounds: Rect, location: IntArray): View? {
        for (i in 0 until rows.childCount) {
            val row = rows.getChildAt(i)
            if ((row.tag as M3ContextMenu.Item).danger || !row.getLocalVisibleRect(bounds)) continue
            row.getLocationOnScreen(location)
            if (bounds.contains(x - location[0], y - location[1])) return row
        }
        return null
    }

    private fun safeBounds(w: Int, h: Int): MenuBounds {
        val insets = ViewCompat.getRootWindowInsets(anchor)?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()
        )
        val margin = dp(6)
        val left = ((insets?.left ?: 0) + margin).coerceAtMost(w - 1)
        val top = ((insets?.top ?: 0) + margin).coerceAtMost(h - 1)
        val window = MenuBounds(
            left, top,
            (w - (insets?.right ?: 0) - margin).coerceAtLeast(left + 1),
            (h - (insets?.bottom ?: 0) - margin).coerceAtLeast(top + 1),
        )
        // The chat list draws edge to edge. Its padding tracks the header, input and sticker panels.
        val list = viewport ?: return window
        anchor.rootView.getLocationOnScreen(location)
        val originY = location[1]
        list.getLocationOnScreen(location)
        val y = location[1] - originY
        val start = maxOf(window.top, y + list.paddingTop + margin)
        val end = minOf(window.bottom, y + list.height - list.paddingBottom - margin)
        return if (end - start >= dp(120)) window.copy(top = start, bottom = end) else window
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        safe = safeBounds(w, h)
        val width = minOf(desiredWidth, safe.right - safe.left)
        val availableHeight = safe.bottom - safe.top
        // Keep every action reachable if the IME or a split-screen resize shrinks an open menu.
        bar?.let { buttons ->
            val fits = availableHeight >= dp(120) && width >= buttons.childCount * dp(48) + dp(8)
            buttons.visibility = if (fits) VISIBLE else GONE
            firstRow = if (fits) buttons.childCount else 0
            for (i in 0 until buttons.childCount) {
                rows.getChildAt(i).visibility = if (fits) GONE else VISIBLE
            }
        }
        menu.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(availableHeight, MeasureSpec.AT_MOST),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        getLocationOnScreen(location)
        val originX = location[0]
        val originY = location[1]
        anchor.getLocationOnScreen(location)
        val ax = location[0] - originX
        val ay = location[1] - originY
        val w = menu.measuredWidth
        val h = menu.measuredHeight
        val placement = placeMenu(
            safe, MenuBounds(ax, ay, ax + anchor.width, ay + anchor.height), w, h,
            alignEnd xor (layoutDirection == LAYOUT_DIRECTION_RTL), density,
            touchOffset?.let { ax + it.x to ay + it.y },
        )
        fromBottom = placement.fromBottom
        menu.layout(placement.x, placement.y, placement.x + w, placement.y + h)
        menu.pivotX = ((touchOffset?.x ?: (anchor.width / 2)) + ax - placement.x).coerceIn(0, w).toFloat()
        menu.pivotY = if (fromBottom) h.toFloat() else 0f

        hole.rewind()
        if (highlight != null) {
            val rect = Rect()
            if (highlight.getLocalVisibleRect(rect)) {
                highlight.getLocationOnScreen(location)
                rect.offset(location[0] - originX, location[1] - originY)
                if (!rect.intersect(0, safe.top, width, safe.bottom)) rect.setEmpty()
                val radius = dp(12).toFloat()
                hole.addRoundRect(rect.left.toFloat(), rect.top.toFloat(), rect.right.toFloat(),
                    rect.bottom.toFloat(), radius, radius, Path.Direction.CW)
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val save = canvas.save()
        if (!hole.isEmpty) canvas.clipOutPath(hole)
        canvas.drawColor(if (highlight != null) 0x50000000 else 0x20000000)
        canvas.restoreToCount(save)
    }

    /** One clock for the rounded reveal and the directional cascade. No layout passes per frame. */
    fun reveal(fraction: Float) {
        progress = fraction
        alpha = (fraction * 2f).coerceAtMost(1f)
        menu.scaleX = 0.94f + 0.06f * fraction
        for (i in 0 until menu.childCount) menu.getChildAt(i).invalidateOutline()
        val visible = visibleRows
        for (i in 0 until rows.childCount - firstRow) {
            val index = if (fromBottom) visible - 1 - i else i
            val step = if (i >= visible || fraction == 1f) 1f else
                (fraction * (1f + (visible - 1) * 0.1f) - index * 0.1f).coerceIn(0f, 1f)
            val row = rows.getChildAt(firstRow + i)
            row.alpha = step
            row.translationY = (1f - step) * dp(if (fromBottom) 6 else -6)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        anchor.addOnAttachStateChangeListener(this)
    }

    override fun onDetachedFromWindow() {
        anchor.removeOnAttachStateChangeListener(this)
        super.onDetachedFromWindow()
        onDetached?.invoke()
    }

    override fun onViewAttachedToWindow(v: View) = Unit
    override fun onViewDetachedFromWindow(v: View) {
        post { (parent as? ViewGroup)?.removeView(this) }
    }
}
