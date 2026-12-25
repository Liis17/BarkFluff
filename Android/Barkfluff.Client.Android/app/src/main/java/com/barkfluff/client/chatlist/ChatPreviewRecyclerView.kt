package com.barkfluff.client.chatlist

import android.content.Context
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.RecyclerViewAccessibilityDelegate
import com.barkfluff.client.R

/**
 * Список предпросмотра: прокручивается, но не отдаёт строкам касания, фокус и действия TalkBack, иначе
 * строка могла бы включить аудио или скачать файл. Тап в любом месте вызывает [onTap].
 */
internal class ChatPreviewRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : RecyclerView(context, attrs) {

    var onTap: () -> Unit = {}

    /** Текст строки для TalkBack: содержимое строки от него скрыто. */
    var rowDescription: (position: Int) -> CharSequence? = { null }

    private var touchStopsScroll = false
    private val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!touchStopsScroll) onTap()
            return true
        }
    })

    private val listDelegate = object : RecyclerViewAccessibilityDelegate(this) {
        private val rowDelegate = object : ItemDelegate(this) {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.contentDescription = rowDescription(getChildAdapterPosition(host))
                info.addAction(
                    AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_CLICK,
                        context.getString(R.string.chat_preview_open),
                    )
                )
            }

            override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean {
                if (action != AccessibilityNodeInfoCompat.ACTION_CLICK) {
                    return super.performAccessibilityAction(host, action, args)
                }
                onTap()
                return true
            }
        }

        override fun getItemDelegate() = rowDelegate
    }

    init {
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        setAccessibilityDelegateCompat(listDelegate)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Состояние читается до super: касание само останавливает прокрутку.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) touchStopsScroll = scrollState != SCROLL_STATE_IDLE
        val handled = super.dispatchTouchEvent(event)
        tapDetector.onTouchEvent(event)
        return handled
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        super.onInterceptTouchEvent(event)
        return true
    }

    override fun onChildAttachedToWindow(child: View) {
        child.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        (child as? ViewGroup)?.children?.forEach {
            it.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        ViewCompat.setAccessibilityDelegate(child, listDelegate.itemDelegate)
    }
}
