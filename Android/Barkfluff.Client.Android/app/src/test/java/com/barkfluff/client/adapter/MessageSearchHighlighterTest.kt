package com.barkfluff.client.adapter

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageSearchHighlighterTest {
    @Test
    fun `finds every match regardless of case`() {
        assertEquals(listOf(0..3, 5..8), messageSearchRanges("Мост мОСТ", " мост "))
    }

    @Test
    fun `matches do not overlap`() {
        assertEquals(listOf(0..1, 2..3), messageSearchRanges("aaaaa", "aa"))
    }

    @Test
    fun `blank query has no matches`() {
        assertEquals(emptyList<IntRange>(), messageSearchRanges("текст", "  "))
    }

    @Test
    fun `ranges stay correct after surrogate pairs`() {
        val text = "🐶🐶 Пёс 🐶 пёс"
        assertEquals(listOf("Пёс", "пёс"), messageSearchRanges(text, "ПЁС").map(text::substring))
    }
}
