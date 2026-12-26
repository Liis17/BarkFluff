package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.utils.MarkdownSourceMap
import java.text.BreakIterator

/**
 * [start] и [end] задают полуинтервал UTF-16 в отрендеренном блоке, не в исходном Markdown.
 * [text] — выделенный видимый фрагмент. Блоки нумеруются в порядке обхода, включая ячейки таблиц.
 */
internal data class MessageTextSelection(
    val messageId: Long,
    val blockIndex: Int,
    val start: Int,
    val end: Int,
    val text: String,
)

internal fun initialTextRange(text: String, offset: Int?): IntRange {
    if (offset == null || offset !in text.indices || text[offset].isWhitespace()) return text.indices
    // У emoji (включая составные) границы графемы могут не совпадать с границами слова.
    if (!text[offset].isLetterOrDigit()) {
        return Regex("\\X").findAll(text).first { offset in it.range }.range
    }
    val words = BreakIterator.getWordInstance().apply { setText(text) }
    return words.preceding(offset + 1) until words.following(offset)
}

internal fun clampedTextRange(start: Int, end: Int, contentEnd: Int): IntRange =
    minOf(start, end).coerceIn(0, contentEnd) until maxOf(start, end).coerceIn(0, contentEnd)

/** Хранит последний непустой диапазон, даже если при уходе за экран Editor схлопнул выделение. */
internal class MessageTextSelectionState(
    val messageId: Long,
    val source: String,
    val blockIndex: Int,
    val block: String,
    offset: Int?,
) {
    var range = initialTextRange(block, offset)
        private set

    // Решение принимаем после завершения события: при detach схлопывание временно.
    fun survivesViewChange(attached: Boolean, hasSelection: Boolean) = !attached || hasSelection

    fun matchesMessage(currentText: String?) = source == currentText

    fun update(start: Int, end: Int) {
        val next = clampedTextRange(start, end, block.length)
        if (!next.isEmpty()) range = next
    }

    fun current() = MessageTextSelection(messageId, blockIndex, range.first, range.last + 1, block.substring(range))

    private val sourceMap by lazy(LazyThreadSafetyMode.NONE) { MarkdownSourceMap(source) }

    /** Выделенный фрагмент исходного текста или null, если его нельзя процитировать. */
    fun quote(): Shared.ReplyQuote? = sourceMap.quote(blockIndex, range.first, range.last + 1, block)
}
