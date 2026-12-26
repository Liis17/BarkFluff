package com.barkfluff.client.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageTextSelectionTest {
    @Test
    fun wordUnderTouchIncludesEdges() {
        val text = "Привет, мир"
        for (offset in listOf(0, 3, 5)) assertEquals(0..5, initialTextRange(text, offset))
        assertEquals(8..10, initialTextRange(text, text.lastIndex))
        assertEquals(6..6, initialTextRange(text, 6))
    }

    @Test
    fun emojiIsOneGrapheme() {
        val emoji = "👩🏽‍💻"
        val text = "🙂" + emoji + "🙂"
        for (offset in emoji.indices) assertEquals(emoji, text.substring(initialTextRange(text, offset + 2)))
    }

    @Test
    fun whitespaceAndOutsideSelectWholeBlock() {
        val text = "да нет"
        for (offset in listOf(null, -1, 2, text.length)) assertEquals(text.indices, initialTextRange(text, offset))
        assertTrue(initialTextRange("", 0).isEmpty())
    }

    @Test
    fun reversedAndSpacerRangesStayWithinVisibleContent() {
        assertEquals(1..4, clampedTextRange(7, 1, 5))
        assertEquals(0..4, clampedTextRange(-1, 7, 5))
        assertTrue(clampedTextRange(5, 7, 5).isEmpty())
        assertTrue(clampedTextRange(0, 2, 0).isEmpty())
    }

    @Test
    fun onlyAnAttachedCollapsedSelectionEndsTheSession() {
        val state = MessageTextSelectionState(1, "текст", 0, "текст", 1)
        assertTrue(state.survivesViewChange(attached = false, hasSelection = false))
        assertTrue(state.survivesViewChange(attached = false, hasSelection = true))
        assertTrue(state.survivesViewChange(attached = true, hasSelection = true))
        assertFalse(state.survivesViewChange(attached = true, hasSelection = false))
    }

    @Test
    fun deletionOrSourceEditInvalidatesEvenTheSameRenderedText() {
        val state = MessageTextSelectionState(1, "**текст**", 0, "текст", 1)
        assertTrue(state.matchesMessage("**текст**"))
        assertFalse(state.matchesMessage("текст"))
        assertFalse(state.matchesMessage(null))
    }

    @Test
    fun collapseBeforeDetachPreservesLastNonEmptyRange() {
        val state = MessageTextSelectionState(42, "**да** нет", 1, "да нет", 0)
        assertEquals(MessageTextSelection(42, 1, 0, 2, "да"), state.current())
        state.update(3, 8)
        state.update(6, 6)
        state.update(-1, -1)
        assertEquals(MessageTextSelection(42, 1, 3, 6, "нет"), state.current())
    }

    @Test
    fun quoteReturnsTheSourceFragmentOfTheSelection() {
        val state = MessageTextSelectionState(1, "до **жирный** после", 0, "до жирный после", 4)
        assertEquals("жирный", state.quote()?.text)
        assertEquals(5, state.quote()?.offset)
        state.update(0, 5)
        assertEquals("до **жирный**", state.quote()?.text)
        assertEquals(0, state.quote()?.offset)
    }

    @Test
    fun quoteIsUnavailableWhenTheRenderedBlockDiffersFromTheSource() {
        assertEquals(null, MessageTextSelectionState(1, "один", 0, "другой", 0).quote())
    }
}
