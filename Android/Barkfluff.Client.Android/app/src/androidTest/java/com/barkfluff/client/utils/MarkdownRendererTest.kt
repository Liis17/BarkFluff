package com.barkfluff.client.utils

import android.text.style.URLSpan
import android.text.Spanned
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.R
import com.barkfluff.client.chat.messageTextBlocks
import com.barkfluff.client.view.MessageTextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MarkdownRendererTest {

    @Test
    fun sourceMapBlocksMatchTheRenderedViews() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (source in listOf(
            "Привет, **мир** и [сайт](https://example.org)",
            "# Заголовок\n- один\n- *два*\n> цитата\n1. три",
            "до\n| Один | **Два** |\n| --- | --- |\n| Три | Четыре |\nпосле",
            "<h1 align=\"center\">Имя</h1>\n\nтекст `код` ~~нет~~",
            "```\nval x = 1\n```\nхвост",
        )) {
            val container = LinearLayout(context).apply { id = R.id.messageMarkdownContainer }
            MarkdownRenderer.renderMessageInto(container, MessageTextView(context), source)
            assertEquals(source, messageTextBlocks(container).map { it.content() }.toList(), MarkdownSourceMap(source).blockTexts)
        }
    }

    @Test
    fun bareEmailIsRenderedAsOneMailtoLink() {
        val textView = TextView(InstrumentationRegistry.getInstrumentation().targetContext)

        MarkdownRenderer.applyTo(textView, "support@barkfluff.com")

        val rendered = textView.text as Spanned
        val spans = rendered.getSpans(0, rendered.length, URLSpan::class.java)
        assertEquals(1, spans.size)
        assertEquals("support@barkfluff.com", rendered.subSequence(
            rendered.getSpanStart(spans.single()),
            rendered.getSpanEnd(spans.single())
        ).toString())
        assertEquals("mailto:support@barkfluff.com", spans.single().getURL())
    }
}
