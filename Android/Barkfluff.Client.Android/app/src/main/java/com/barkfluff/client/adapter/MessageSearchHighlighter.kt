package com.barkfluff.client.adapter

import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.children
import com.barkfluff.client.cache.foldMessageSearchCase

/** Совпадения [query] в [text] с той же свёрткой регистра, что и в локальном поиске. */
internal fun messageSearchRanges(text: String, query: String): List<IntRange> {
    val needle = query.trim().foldMessageSearchCase()
    if (needle.isEmpty()) return emptyList()
    val folded = text.foldMessageSearchCase()
    val ranges = mutableListOf<IntRange>()
    // Свёртка может менять длину строки, но не число кодовых точек: идём по ним параллельно.
    var foldedOffset = 0
    var textOffset = 0
    fun textOffsetAt(target: Int): Int {
        textOffset = text.offsetByCodePoints(textOffset, folded.codePointCount(foldedOffset, target))
        foldedOffset = target
        return textOffset
    }
    var match = folded.indexOf(needle)
    while (match >= 0) {
        val start = textOffsetAt(match)
        ranges += start until textOffsetAt(match + needle.length)
        match = folded.indexOf(needle, match + needle.length)
    }
    return ranges
}

/** Подсвечивает совпадения поверх готового текста пузыря, включая блоки и таблицы Markdown. */
internal object MessageSearchHighlighter {
    private class MatchSpan(private val background: Int, private val foreground: Int) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(paint: TextPaint) {
            paint.bgColor = background
            paint.color = foreground
        }
    }

    fun apply(container: ViewGroup, query: String, background: Int, foreground: Int) {
        container.children.forEach { child ->
            when (child) {
                is ViewGroup -> apply(child, query, background, foreground)
                is TextView -> apply(child, query, background, foreground)
            }
        }
    }

    private fun apply(view: TextView, query: String, background: Int, foreground: Int) {
        val text = view.text
        val ranges = messageSearchRanges(text.toString(), query)
        val previous = (text as? Spanned)?.getSpans(0, text.length, MatchSpan::class.java).orEmpty()
        if (ranges.isEmpty() && previous.isEmpty()) return
        val highlighted = SpannableStringBuilder(text)
        previous.forEach(highlighted::removeSpan)
        ranges.forEach {
            highlighted.setSpan(MatchSpan(background, foreground), it.first, it.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        view.text = highlighted
    }
}
