package com.barkfluff.client.utils

import barkfluff.shared.Shared
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownSourceMapTest {

    @Test fun `plain text keeps its offset`() = assertQuote("Привет, мир", "мир", "мир", 8)

    @Test fun `fragment inside one style is quoted without markup`() {
        assertQuote("a **жирный текст** b", "жирный", "жирный", 4)
        assertQuote("a **жирный** b", "жирный", "жирный", 4)
        assertQuote("~~нет да~~", "да", "да", 6)
        assertQuote("a *один два* b", "два", "два", 8)
        assertQuote("a __one two__ b", "two", "two", 8)
        assertQuote("a _one two_ b", "two", "two", 7)
    }

    @Test fun `crossing a style takes the whole element`() {
        assertQuote("до **жирный текст** после", "текст по", "**жирный текст** по", 3)
        assertQuote("до **жирный** после", "о жирный п", "о **жирный** п", 1)
        assertQuote("**один** и *два три*", "дин и два", "**один** и *два три*", 0)
        assertQuote("x <strong>one two</strong> y", "two y", "<strong>one two</strong> y", 2)
        assertQuote("x <sub>one two</sub> y", "x one", "x <sub>one two</sub>", 0)
    }

    @Test fun `nested style expands only to the crossed element`() {
        val source = "~~a **bold text** c~~ d"
        assertQuote(source, "bold", "bold", 6)
        assertQuote(source, "text c", "**bold text** c", 4)
        assertQuote(source, "c d", source, 0)
    }

    @Test fun `overlapping styles expand until the borders are stable`() {
        assertEquals("x a b c y", rendered("x ~~a **b~~ c** y").single())
        assertQuote("x ~~a **b~~ c** y", "a b", "~~a **b~~ c**", 2)
    }

    @Test fun `links are quoted by label or as a whole`() {
        val source = "Читай [наш сайт](https://example.org/a_b) сегодня"
        assertQuote(source, "сайт", "сайт", 11)
        assertQuote(source, "сайт сегодня", "[наш сайт](https://example.org/a_b) сегодня", 6)
        val html = "см. <a href=\"https://example.org\">наш сайт</a> тут"
        assertQuote(html, "сайт", "сайт", html.indexOf("сайт"))
        assertQuote(html, "сайт тут", html.substring(4), 4)
    }

    @Test fun `bare url stays one plain fragment`() =
        assertQuote("иди https://example.org/x?y=1 сюда", "https://example.org/x?y=1", "https://example.org/x?y=1", 4)

    @Test fun `lists hide only bullet markers`() {
        val source = "Список\n- **Альфа** раз\n  * Бета\n12.   Гамма дельта"
        assertEquals("Список\nАльфа раз\nБета\n12. Гамма дельта", rendered(source).single())
        assertQuote(source, "Бета", "Бета", source.indexOf("Бета"))
        assertQuote(source, "раз\nБе", "раз\n  * Бе", source.indexOf("раз"))
        assertQuote(source, "12. Гамма", "12.   Гамма", source.indexOf("12."))
    }

    @Test fun `heading quote and rule keep positions`() {
        val source = "##   Тема дня\n> цитата *тут*\n---\nконец"
        assertEquals("Тема дня\nцитата тут\n────────\nконец", rendered(source).single())
        assertQuote(source, "Тема", "Тема", 5)
        assertQuote(source, "цитата", "цитата", source.indexOf("цитата"))
        assertQuote(source, "────\nконец", "конец", source.indexOf("конец"))
        assertNull(select(source, "────"))
    }

    @Test fun `leading blank lines disappear like in the bubble`() {
        assertEquals("текст\n\nниже", rendered("\n\nтекст\n\nниже").single())
        assertQuote("\n\nтекст\n\nниже", "ниже", "ниже", 9)
    }

    @Test fun `inline code keeps markup characters`() {
        assertEquals("вызов a*b*c тут", rendered("вызов `a*b*c` тут").single())
        assertQuote("вызов `a*b*c` тут", "b*c", "b*c", 9)
        assertQuote("вызов `a*b*c` тут", "c тут", "`a*b*c` тут", 6)
    }

    @Test fun `fenced code is one element`() {
        val source = "до\n```kotlin\nval a = **1**\n\n| x | y |\n```\nпосле"
        assertEquals("до\nval a = **1**\n\n| x | y |\nпосле", rendered(source).single())
        assertQuote(source, "**1**\n\n| x", "**1**\n\n| x", source.indexOf("**1**"))
        assertQuote(source, "y |\nпосле", source.substring(3), 3)
        assertQuote("```\nодин\nдва", "два", "два", 9)
    }

    @Test fun `table cells are separate blocks`() {
        val source = "Перед\n| Имя | Код |\n| :-- | --: |\n| a \\| b | `x|y` |\n| **Иван** Петров |\n\nПосле"
        assertEquals(
            listOf("Перед", "Имя", "Код", "a | b", "x|y", "Иван Петров", "", "После"),
            rendered(source),
        )
        assertQuote(source, "| b", "| b", source.indexOf("\\|") + 1)
        assertQuote(source, "a | b", "a \\| b", source.indexOf("a \\|"))
        assertQuote(source, "ван Пет", "**Иван** Пет", source.indexOf("**Иван"))
        assertQuote(source, "После", "После", source.indexOf("После"))
    }

    @Test fun `backslashes and html entities are literal`() {
        assertEquals("""\курсив\ &lt;b&gt; &amp;""", rendered("""\*курсив\* &lt;b&gt; &amp;""").single())
        assertQuote("""\*курсив\* &lt;b&gt;""", "&lt;b", "&lt;b", 11)
        assertQuote("<p>\nтекст &amp; ещё\n</p>", "&amp; ещё", "&amp; ещё", 10)
    }

    @Test fun `html blocks follow the bubble order`() {
        val source = "<h2 align=\"center\">Большой заголовок</h2>\n" +
            "<p align=\"right\">\nвнутри\n</p>\n" +
            "<img src=\"https://example.org/a.png\" alt=\"скрыт\">\n<img src=\"file:///a\" alt=\"подпись\">\nхвост"
        assertEquals(listOf("Большой заголовок", "внутри", "подпись", "хвост"), rendered(source))
        assertQuote(source, "заголовок", "заголовок", source.indexOf("заголовок"))
        assertQuote(source, "хвост", "хвост", source.indexOf("хвост"))
        assertNull(select(source, "подпись"))
        assertEquals(listOf("<p>"), rendered("<p>"))
    }

    @Test fun `windows line breaks keep positions`() {
        val source = "<p>\r\nодин\r\nдва\r\n</p>\r\nтри"
        assertEquals(listOf("один\nдва", "три"), rendered(source))
        assertQuote(source, "н\nдв", "н\r\nдв", source.indexOf("н\r"))
        assertQuote(source, "три", "три", source.indexOf("три"))
    }

    @Test fun `emoji are never split`() {
        val family = "👨‍👩‍👧"
        assertQuote("a $family **b**", family, family, 2)
        val source = "😀 текст"
        val map = MarkdownSourceMap(source)
        assertEquals("😀", map.quote(0, 0, 1, source)!!.text)
        assertEquals("😀", map.quote(0, 1, 2, source)!!.text)
        val long = "я".repeat(MarkdownSourceMap.MAX_QUOTE_LENGTH - 3) + family + "конец"
        assertEquals("я".repeat(MarkdownSourceMap.MAX_QUOTE_LENGTH - 3), MarkdownSourceMap(long).quote(0, 0, long.length, long)!!.text)
    }

    @Test fun `long quote is cut to the server limit`() {
        val source = "слово ".repeat(400)
        val quote = MarkdownSourceMap(source).quote(0, 0, source.length, source)!!
        assertTrue(quote.text.length in 1000..MarkdownSourceMap.MAX_QUOTE_LENGTH)
        assertTrue(source.startsWith(quote.text))
    }

    @Test fun `repeated text keeps the selected occurrence`() {
        val source = "да, **да**, да"
        val map = MarkdownSourceMap(source)
        val block = "да, да, да"
        listOf(0 to 0, 4 to 6, 8 to 12).forEach { (start, offset) ->
            val quote = map.quote(0, start, start + 2, block)!!
            assertEquals(offset, quote.offset)
            assertEquals(MarkdownSourceMap.RenderedRange(0, start, start + 2), map.locate(quote))
        }
    }

    @Test fun `spaces around the selection are dropped`() {
        assertQuote("a  слово  b", "  слово  ", "слово", 3)
        assertNull(select("a   b", "   "))
    }

    @Test fun `text that differs from the bubble cannot be quoted`() {
        assertNull(MarkdownSourceMap("**a**").quote(0, 0, 1, "b"))
        assertNull(MarkdownSourceMap("a").quote(1, 0, 1, "a"))
    }

    @Test fun `quote is found after the original was edited`() {
        val quote = quote("два", 5)
        val edited = "ноль один **два** три"
        assertEquals(MarkdownSourceMap.RenderedRange(0, 10, 13), MarkdownSourceMap(edited).locate(quote))
        assertNull(MarkdownSourceMap("ничего нет").locate(quote))
    }

    @Test fun `quote with markup highlights its visible text`() {
        val table = "| A | B |\n|---|---|\n| c | **d** e |"
        val quote = select(table, "d e")!!
        assertEquals("**d** e", quote.text)
        assertEquals(MarkdownSourceMap.RenderedRange(3, 0, 3), MarkdownSourceMap(table).locate(quote))
    }

    private fun rendered(source: String): List<String> = MarkdownSourceMap(source).blockTexts

    private fun select(source: String, fragment: String): Shared.ReplyQuote? {
        val map = MarkdownSourceMap(source)
        val block = map.blockTexts.indexOfFirst { fragment in it }
        assertTrue("$fragment нет в ${map.blockTexts}", block >= 0)
        val text = map.blockTexts[block]
        val start = text.indexOf(fragment)
        return map.quote(block, start, start + fragment.length, text)
    }

    private fun assertQuote(source: String, fragment: String, expected: String, offset: Int) {
        val quote = select(source, fragment)
        assertNotNull(quote)
        assertEquals(quote(expected, offset), quote)
        assertEquals(expected, source.substring(offset, offset + expected.length))
    }

    private fun quote(text: String, offset: Int): Shared.ReplyQuote =
        Shared.ReplyQuote.newBuilder().setText(text).setOffset(offset).build()
}
