package com.barkfluff.client.chatlist

import android.graphics.Canvas
import android.graphics.Paint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.R
import com.barkfluff.client.domain.model.ChatSummary
import com.google.android.material.color.MaterialColors
import kotlin.math.abs

/**
 * Жесты списка чатов. Зона определяется по месту касания: у левого края строка тянется вправо
 * (удаление), у правого — влево (архив), в центре быстрый свайп по горизонтали листает папки.
 */
internal class ChatRowGestures(
    private val recyclerView: RecyclerView,
    private val chatAt: (position: Int) -> ChatSummary?,
    private val isChatListStateSupported: () -> Boolean,
    private val onSwipeAction: (ChatSummary, ChatSwipeAction) -> Unit,
    private val onFolderFling: (step: Int) -> Unit,
) {
    private var touchZone: ChatGestureZone = ChatGestureZone.FOLDER_PAGING
    private val archiveIcon = ContextCompat.getDrawable(recyclerView.context, R.drawable.icon_archive)
    private val deleteIcon = ContextCompat.getDrawable(recyclerView.context, R.drawable.icon_delete)
    private val iconSizePx = (24 * recyclerView.resources.displayMetrics.density).toInt()
    private val revealPaint = Paint()

    private val flingDetector = GestureDetector(
        recyclerView.context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (touchZone != ChatGestureZone.FOLDER_PAGING) return false
                if (abs(velocityX) < MIN_FOLDER_FLING_VELOCITY || abs(velocityX) < abs(velocityY) * 1.5f) return false
                onFolderFling(if (velocityX < 0f) 1 else -1)
                return true
            }
        },
    )

    private val touchListener = object : RecyclerView.OnItemTouchListener {
        override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                touchZone = chatGestureZoneForStart(e.x, rv.width.toFloat())
            }
            flingDetector.onTouchEvent(e)
            return false
        }

        override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) = Unit
        override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit
    }

    private val swipeHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, 0) {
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
        val color = MaterialColors.getColor(
            row,
            if (isDelete) com.google.android.material.R.attr.colorErrorContainer
            else com.google.android.material.R.attr.colorSecondaryContainer,
        )
        val left = if (isDelete) row.left.toFloat() else row.right + dX
        val right = if (isDelete) row.left + dX else row.right.toFloat()
        revealPaint.color = color
        canvas.drawRect(left, row.top.toFloat(), right, row.bottom.toFloat(), revealPaint)

        val icon = (if (isDelete) deleteIcon else archiveIcon) ?: return
        val centerX = (left + right) / 2f
        val centerY = (row.top + row.bottom) / 2f
        icon.setBounds(
            (centerX - iconSizePx / 2f).toInt(),
            (centerY - iconSizePx / 2f).toInt(),
            (centerX + iconSizePx / 2f).toInt(),
            (centerY + iconSizePx / 2f).toInt(),
        )
        icon.setTint(MaterialColors.getColor(row, com.google.android.material.R.attr.colorOnSurface))
        icon.draw(canvas)
    }

    private companion object {
        /** Минимальная скорость (px/s), с которой горизонтальный жест считается листанием папок. */
        const val MIN_FOLDER_FLING_VELOCITY = 800f
    }
}
