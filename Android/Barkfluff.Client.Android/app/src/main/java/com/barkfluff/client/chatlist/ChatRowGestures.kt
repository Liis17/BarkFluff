package com.barkfluff.client.chatlist

import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.domain.model.ChatSummary
import com.google.android.material.color.MaterialColors

/**
 * Жесты строк чатов. Зона определяется по месту касания: у левого края строка тянется вправо
 * (удаление), у правого — влево (архив). Касание в центре не трогаем: листание папок берёт ViewPager2.
 */
internal class ChatRowGestures(
    private val recyclerView: RecyclerView,
    private val chatAt: (position: Int) -> ChatSummary?,
    private val isChatListStateSupported: () -> Boolean,
    private val onSwipeAction: (ChatSummary, ChatSwipeAction) -> Unit,
) {
    private var touchZone: ChatGestureZone = ChatGestureZone.FOLDER_PAGING
    private val archiveIcon = ContextCompat.getDrawable(recyclerView.context, R.drawable.icon_archive)
    private val deleteIcon = ContextCompat.getDrawable(recyclerView.context, R.drawable.icon_delete)
    private val iconSizePx = (24 * recyclerView.resources.displayMetrics.density).toInt()
    private val revealPaint = Paint()
    // Цвета темы не меняются во время жеста: вычисляем один раз, а не на каждом кадре onChildDraw.
    private val deleteColor by lazy {
        MaterialColors.getColor(recyclerView, com.google.android.material.R.attr.colorErrorContainer)
    }
    private val archiveColor by lazy {
        MaterialColors.getColor(recyclerView, com.google.android.material.R.attr.colorSecondaryContainer)
    }
    private val deleteIconTint by lazy {
        MaterialColors.getColor(recyclerView, com.google.android.material.R.attr.colorOnErrorContainer)
    }
    private val archiveIconTint by lazy {
        MaterialColors.getColor(recyclerView, com.google.android.material.R.attr.colorOnSecondaryContainer)
    }

    private val touchListener = object : RecyclerView.OnItemTouchListener {
        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                touchZone = chatGestureZoneForStart(e.x, rv.width.toFloat())
                // Касание у края принадлежит строке: родитель (внутренний RecyclerView ViewPager2) не должен
                // перехватывать жест и листать страницы.
                if (touchZone != ChatGestureZone.FOLDER_PAGING) rv.parent?.requestDisallowInterceptTouchEvent(true)
            }
            return false
        }

        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) = Unit
        override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit
    }

    private val swipeHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, 0) {
        /** Свайп выполняет действие, только когда строка сдвинута на [CHAT_SWIPE_COMMIT_FRACTION] ширины. */
        override fun getSwipeThreshold(viewHolder: RecyclerView.ViewHolder): Float = CHAT_SWIPE_COMMIT_FRACTION

        override fun getSwipeDirs(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
            val chat = chatAt(viewHolder.bindingAdapterPosition) ?: return 0
            return when (chatSwipeActionFor(touchZone, chat, isChatListStateSupported())) {
                ChatSwipeAction.DELETE -> ItemTouchHelper.RIGHT
                ChatSwipeAction.ARCHIVE, ChatSwipeAction.UNARCHIVE -> ItemTouchHelper.LEFT
                null -> 0
            }
        }

        override fun onMove(
            rv: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean = false

        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            val position = viewHolder.bindingAdapterPosition
            val chat = chatAt(position)
            // Строка не удаляется из адаптера: возвращаем её на место, действие решают диалоги.
            recyclerView.adapter?.notifyItemChanged(position)
            if (chat == null) return
            val action = if (direction == ItemTouchHelper.RIGHT) {
                ChatSwipeAction.DELETE
            } else {
                chatSwipeActionFor(ChatGestureZone.CHAT_ARCHIVE, chat, isChatListStateSupported()) ?: return
            }
            onSwipeAction(chat, action)
        }

        override fun onChildDraw(
            c: Canvas,
            rv: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            dX: Float,
            dY: Float,
            actionState: Int,
            isCurrentlyActive: Boolean,
        ) {
            if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE && dX != 0f) {
                drawRevealedBackground(c, viewHolder.itemView, dX)
            }
            super.onChildDraw(c, rv, viewHolder, dX, dY, actionState, isCurrentlyActive)
        }
    })

    init {
        recyclerView.addOnItemTouchListener(touchListener)
        swipeHelper.attachToRecyclerView(recyclerView)
    }

    /** Подложка и значок видны только в той части строки, которую открыл свайп. */
    private fun drawRevealedBackground(canvas: Canvas, row: View, dX: Float) {
        val isDelete = dX > 0f
        val left = if (isDelete) row.left.toFloat() else row.right + dX
        val right = if (isDelete) row.left + dX else row.right.toFloat()
        val icon = (if (isDelete) deleteIcon else archiveIcon) ?: return
        val save = canvas.save()
        canvas.clipRect(left, row.top.toFloat(), right, row.bottom.toFloat())
        revealPaint.color = if (isDelete) deleteColor else archiveColor
        val radius = 20f * row.resources.displayMetrics.density
        canvas.drawRoundRect(
            row.left.toFloat(), row.top.toFloat(), row.right.toFloat(), row.bottom.toFloat(),
            radius, radius, revealPaint,
        )

        val inset = 32f * row.resources.displayMetrics.density
        val centerX = if (isDelete) minOf(left + inset, (left + right) / 2f)
            else maxOf(right - inset, (left + right) / 2f)
        val centerY = (row.top + row.bottom) / 2f
        icon.setBounds(
            (centerX - iconSizePx / 2f).toInt(),
            (centerY - iconSizePx / 2f).toInt(),
            (centerX + iconSizePx / 2f).toInt(),
            (centerY + iconSizePx / 2f).toInt(),
        )
        icon.setTint(if (isDelete) deleteIconTint else archiveIconTint)
        icon.draw(canvas)
        canvas.restoreToCount(save)
    }

}
