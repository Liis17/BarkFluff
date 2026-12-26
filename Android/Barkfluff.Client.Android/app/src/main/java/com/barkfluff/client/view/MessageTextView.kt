package com.barkfluff.client.view

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.Html
import android.text.Selection
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BulletSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.util.AttributeSet
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.doOnLayout
import androidx.core.view.doOnPreDraw
import com.barkfluff.client.adapter.MessageAdapter.InlineTimeSpacerSpan
import com.barkfluff.client.chat.MessageTextSelectionState
import com.google.android.material.textview.MaterialTextView

/** Обычный блок Markdown. Штатный Editor получает жесты только после выбора пункта меню. */
class MessageTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : MaterialTextView(context, attrs) {
    /** Устанавливается только в обычном чате. */
    internal var messageBubble: View? = null
    private var session: MessageTextSelectionState? = null
    private var restore: ((Boolean) -> Unit)? = null
    internal var startingSelection = false
        private set
    private val checkSelection = Runnable {
        val state = session ?: return@Runnable
        if (!startingSelection && !state.survivesViewChange(isAttachedToWindow, hasSelection())) stopSelection()
    }

    internal fun characterAt(localX: Float, localY: Float): Int? {
        val layout = layout ?: return null
        if (text.isEmpty()) return null
        val x = localX - totalPaddingLeft + scrollX
        val y = localY - totalPaddingTop + scrollY
        if (y < 0 || y >= layout.height) return null
        val line = layout.getLineForVertical(y.toInt())
        if (x < layout.getLineLeft(line) || x >= layout.getLineRight(line)) return null
        // Layout возвращает ближайшую границу. Правая половина буквы тоже относится к этой букве.
        val offset = layout.getOffsetForHorizontal(line, x)
        if (offset == layout.getLineStart(line)) return offset
        val boundary = layout.getPrimaryHorizontal(offset)
        val trailing = if (layout.isRtlCharAt(offset - 1)) x > boundary else x < boundary
        return if (trailing || offset == layout.getLineEnd(line)) offset - 1 else offset
    }

    internal fun content(): String {
        val value = text as? Spanned ?: return text.toString()
        val spacer = value.getSpans(0, value.length, InlineTimeSpacerSpan::class.java).firstOrNull()
        return if (spacer == null) value.toString() else value.substring(0, value.getSpanStart(spacer) - 1)
    }

    internal fun startSelection(state: MessageTextSelectionState, onStop: (detached: Boolean) -> Unit) {
        stopSelection()
        val movement = movementMethod
        val clickable = isClickable
        val longClickable = isLongClickable
        val focus = focusable
        val touchFocus = isFocusableInTouchMode
        restore = { detached ->
            clearFocus()
            // При временном detach Editor может сохранить выделение и transient state строки.
            if (hasSelection()) Selection.setSelection(text as Spannable, selectionEnd)
            setTextIsSelectable(false)
            movementMethod = movement
            isClickable = clickable
            isLongClickable = longClickable
            isFocusableInTouchMode = touchFocus
            focusable = focus
            onStop(detached)
        }
        startingSelection = true
        setTextIsSelectable(true)
        session = state
        val token = restore
        doOnLayout {
            if (restore !== token) return@doOnLayout
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, state.range.first)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, state.range.last + 1)
            }
            performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
            doOnPreDraw {
                // TextView может зарегистрировать свой onPreDraw после нашего.
                post {
                    if (restore === token) {
                        startingSelection = false
                        checkSelection.run()
                    }
                }
            }
        }
    }

    override fun bringPointIntoView(offset: Int): Boolean = !startingSelection && super.bringPointIntoView(offset)

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        val state = session ?: return
        val limit = state.block.length
        if (selStart > limit || selEnd > limit) {
            Selection.setSelection(text as Spannable, selStart.coerceIn(0, limit), selEnd.coerceIn(0, limit))
            return
        }
        if (hasSelection()) {
            state.update(selStart, selEnd)
        } else if (!startingSelection) {
            // unFocus может схлопнуть диапазон раньше detach. Дожидаемся конца текущего события.
            removeCallbacks(checkSelection)
            post(checkSelection)
        }
    }

    internal fun selectionClip(): ClipData {
        val selection = checkNotNull(session).current()
        val styled = SpannableStringBuilder(text, selection.start, selection.end)
        var option = Html.TO_HTML_PARAGRAPH_LINES_CONSECUTIVE
        for (span in styled.getSpans(0, styled.length, Any::class.java)) {
            when (span) {
                is StyleSpan, is StrikethroughSpan, is TypefaceSpan -> Unit
                is BulletSpan -> {
                    // В рендерере маркер заканчивается перед переносом, а Html требует весь абзац.
                    val end = styled.getSpanEnd(span)
                    val paragraphEnd = if (styled.getOrNull(end) == '\n') end + 1 else end
                    styled.setSpan(span, styled.getSpanStart(span), paragraphEnd, Spanned.SPAN_PARAGRAPH)
                    option = Html.TO_HTML_PARAGRAPH_LINES_INDIVIDUAL
                }
                is URLSpan -> {
                    // Html.toHtml записывает URL в атрибут href без экранирования.
                    styled.setSpan(URLSpan(TextUtils.htmlEncode(span.url)), styled.getSpanStart(span),
                        styled.getSpanEnd(span), styled.getSpanFlags(span))
                    styled.removeSpan(span)
                }
                else -> styled.removeSpan(span)
            }
        }
        return ClipData.newHtmlText("text", selection.text, Html.toHtml(styled, option))
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id != android.R.id.copy || session == null) return super.onTextContextMenuItem(id)
        if (hasSelection()) {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(selectionClip())
            Selection.setSelection(text as Spannable, selectionEnd)
        }
        return true
    }

    internal fun stopSelection(detached: Boolean = false) {
        val reset = restore ?: return
        restore = null
        session = null
        startingSelection = false
        removeCallbacks(checkSelection)
        reset(detached)
    }

    override fun onDetachedFromWindow() {
        stopSelection(detached = true)
        super.onDetachedFromWindow()
    }
}
