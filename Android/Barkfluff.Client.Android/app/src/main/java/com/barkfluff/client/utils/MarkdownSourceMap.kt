package com.barkfluff.client.utils

import barkfluff.shared.Shared
import kotlin.math.abs

/** Общие правила разбора для [MarkdownRenderer] и [MarkdownSourceMap]. Android API здесь не нужны. */
internal object MarkdownSyntax {
    val HEADING = Regex("^(#{1,6})\\s+")
    val ORDERED = Regex("^\\s*(\\d+)\\.\\s+(.*)")
    val UNORDERED = Regex("^\\s*[-*+]\\s+(.*)")
    val CODE_INLINE = Regex("`([^`\\n]+)`")
    val BOLD_STARS = Regex("\\*\\*([^*]+?)\\*\\*")
    val BOLD_UNDERS = Regex("(?<!\\w)__([^_]+?)__(?!\\w)")
    val STRIKE = Regex("~~([^~]+?)~~")
    val ITALIC_STAR = Regex("\\*([^*]+?)\\*")
    val ITALIC_UNDER = Regex("(?<!\\w)_([^_]+?)_(?!\\w)")
    val LINK = Regex("\\[([^\\]]+)\\]\\(([^)\\s]+)\\)")
    val TABLE_DELIMITER_CELL = Regex("^:?-+:?$")
    val HTML_PARAGRAPH_OPEN = Regex(
        """^\s*<p(?:\s+align\s*=\s*(?:\"(left|center|right)\"|'(left|center|right)'|(left|center|right)))?\s*>\s*$""",
        RegexOption.IGNORE_CASE
    )
    val HTML_PARAGRAPH_CLOSE = Regex("^\\s*</p>\\s*$", RegexOption.IGNORE_CASE)
    val HTML_HEADING = Regex(
        """^\s*<h([1-6])(?:\s+align\s*=\s*(?:\"(left|center|right)\"|'(left|center|right)'|(left|center|right)))?\s*>(.*?)</h([1-6])>\s*$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    val HTML_IMAGE = Regex("""^\s*<img\s+([^>]+?)/?>\s*$""", RegexOption.IGNORE_CASE)
    val HTML_IMAGE_LINK = Regex(
        """^\s*<a\s+([^>]+)>\s*(<img\s+[^>]+/?>)\s*</a>\s*$""",
        RegexOption.IGNORE_CASE
    )
    val HTML_ATTRIBUTE = Regex("""([a-z][a-z0-9-]*)\s*=\s*(?:\"([^\"]*)\"|'([^']*)'|([^\s\"'=<>`]+))""", RegexOption.IGNORE_CASE)
    val HTML_STRONG = Regex("""<strong>(.*?)</strong>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    val HTML_SUB = Regex("""<sub>(.*?)</sub>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    val HTML_LINK = Regex("""<a\s+([^>]*)>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun htmlAttributes(raw: String): Map<String, String> = buildMap {
        HTML_ATTRIBUTE.findAll(raw).forEach { match ->
            put(match.groupValues[1].lowercase(), match.groupValues.drop(2).firstOrNull { it.isNotEmpty() }.orEmpty())
        }
    }

    fun isSafeHtmlImageUrl(url: String): Boolean =
        Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(url.trim())

    fun isHr(line: String): Boolean {
        val t = line.trim()
        return t.length >= 3 && (t.all { it == '-' } || t.all { it == '*' } || t.all { it == '_' })
    }

    fun headingLevel(line: String): Int {
        val m = HEADING.find(line) ?: return 0
        return m.groupValues[1].length
    }
}

/**
 * Сопоставляет видимый текст блоков сообщения с исходным markdown и обратно. Повторяет шаги
 * [MarkdownRenderer] в том же порядке, поэтому менять разбор нужно в обоих местах; расхождение
 * обнаруживает сверка с отрисованным текстом. Считается только при цитировании и подсветке.
 */
internal class MarkdownSourceMap(private val source: String) {
    /** Место в отрисованном блоке; [end] не входит. */
    data class RenderedRange(val blockIndex: Int, val start: Int, val end: Int)

    /** Стиль, ссылка или код: границы в исходном тексте с разметкой и без неё. */
    private class Element(val start: Int, val end: Int, val contentStart: Int, val contentEnd: Int)

    private class Block(val text: String, val positions: IntArray, val elements: List<Element>)

    /** Текст, у каждого символа которого известна позиция в исходнике (или [SYNTHETIC]). */
    private class Piece(val text: String, val positions: IntArray) {
        fun sub(start: Int, end: Int = text.length) = Piece(text.substring(start, end), positions.copyOfRange(start, end))
        fun sub(range: IntRange) = sub(range.first, range.last + 1)
        fun trimStart() = sub(text.length - text.trimStart().length)
        fun trimEnd() = sub(0, text.trimEnd().length)
        fun trim() = trimStart().trimEnd()
    }

    /** Строка и позиция переноса перед ней. */
    private class Line(val piece: Piece, val breakPosition: Int)

    private class Output {
        val text = StringBuilder()
        val positions = ArrayList<Int>()
        fun append(piece: Piece) {
            text.append(piece.text)
            piece.positions.forEach(positions::add)
        }
        fun append(char: Char, position: Int) {
            text.append(char)
            positions.add(position)
        }
        fun delete(start: Int, end: Int) {
            text.delete(start, end)
            positions.subList(start, end).clear()
        }
        fun clear() = delete(0, text.length)
        fun toPiece() = Piece(text.toString(), positions.toIntArray())
    }

    private val blocks: List<Block> = visibleBlocks(Piece(source, IntArray(source.length) { it })).map(::render)

    /**
     * Цитата для видимого фрагмента блока. [renderedBlock] — показанный текст блока; null, если он
     * разошёлся с разбором или во фрагменте нет текста из исходника.
     */
    fun quote(blockIndex: Int, start: Int, end: Int, renderedBlock: String): Shared.ReplyQuote? {
        val block = blocks.getOrNull(blockIndex)?.takeIf { it.text == renderedBlock } ?: return null
        val quotable = { index: Int -> block.positions[index] != SYNTHETIC && !block.text[index].isWhitespace() }
        var first = (start until end).firstOrNull(quotable) ?: return null
        var last = (start until end).last(quotable)
        if (first > 0 && block.text[first].isLowSurrogate() && block.text[first - 1].isHighSurrogate()) first--
        if (last < block.text.lastIndex && block.text[last].isHighSurrogate() && block.text[last + 1].isLowSurrogate()) last++

        var from = block.positions[first]
        var to = block.positions[last] + 1
        do {
            // Диапазон пересекает границу стиля: обрезанная разметка потеряла бы смысл.
            val crossed = block.elements.firstOrNull {
                from < it.end && to > it.start &&
                    !(from >= it.contentStart && to <= it.contentEnd) && !(from <= it.start && to >= it.end)
            }
            if (crossed != null) {
                from = minOf(from, crossed.start)
                to = maxOf(to, crossed.end)
            }
        } while (crossed != null)

        val text = clip(source.substring(from, to))
        return if (text.isBlank()) null else Shared.ReplyQuote.newBuilder().setText(text).setOffset(from).build()
    }

    /** Место цитаты в текущем тексте: из повторов выбирается ближайший к исходной позиции. */
    fun locate(quote: Shared.ReplyQuote): RenderedRange? {
        if (quote.text.isBlank()) return null
        val from = generateSequence(source.indexOf(quote.text)) { source.indexOf(quote.text, it + 1) }
            .takeWhile { it >= 0 }
            .minByOrNull { abs(it - quote.offset) } ?: return null
        val range = from until from + quote.text.length
        blocks.forEachIndexed { index, block ->
            val quoted = block.text.indices.filter { block.positions[it] in range && !block.text[it].isWhitespace() }
            if (quoted.isNotEmpty()) return RenderedRange(index, quoted.first(), quoted.last() + 1)
        }
        return null
    }

    /** Видимый текст блоков в порядке обхода View. */
    val blockTexts: List<String> get() = blocks.map { it.text }

    /** Блоки, для которых рендерер создаёт текстовые View, в порядке обхода. */
    private fun visibleBlocks(source: Piece): List<Piece> {
        val lines = split(source, NEW_LINE)
        val result = mutableListOf<Piece>()
        var isEmpty = true
        var textStart = 0
        var index = 0
        var inCodeBlock = false

        fun flushText(end: Int) {
            if (end <= textStart) return
            val (count, texts) = splitHtml(join(lines.subList(textStart, end)))
            if (count > 0) isEmpty = false
            result += texts
        }

        while (index < lines.size) {
            if (lines[index].piece.text.trimStart().startsWith(FENCE)) {
                inCodeBlock = !inCodeBlock
                index++
                continue
            }
            val table = if (inCodeBlock) null else parseTable(lines, index)
            if (table == null) {
                index++
                continue
            }
            flushText(index)
            isEmpty = false
            result += table.first
            index = table.second
            textStart = index
        }
        flushText(lines.size)
        return if (isEmpty) listOf(source) else result
    }

    /** Число всех блоков, включая картинки, и текстовые блоки. */
    private fun splitHtml(source: Piece): Pair<Int, List<Piece>> {
        val result = mutableListOf<Piece>()
        val text = Output()
        var count = 0
        var inCodeBlock = false

        fun add(piece: Piece) {
            count++
            if (piece.text.isNotEmpty()) result += piece
        }
        fun flushText() {
            if (text.text.isEmpty()) return
            val piece = text.toPiece()
            add(piece.sub(0, piece.text.trimEnd('\n').length))
            text.clear()
        }
        fun append(line: Line) {
            if (text.text.isNotEmpty()) text.append('\n', line.breakPosition)
            text.append(line.piece)
        }

        for (line in split(source, ANY_LINE_BREAK)) {
            val value = line.piece.text
            val isFence = value.trimStart().startsWith(FENCE)
            if (isFence) inCodeBlock = !inCodeBlock
            if (isFence || inCodeBlock) {
                append(line)
                continue
            }
            if (MarkdownSyntax.HTML_PARAGRAPH_OPEN.matches(value) || MarkdownSyntax.HTML_PARAGRAPH_CLOSE.matches(value)) {
                flushText()
                continue
            }
            val heading = MarkdownSyntax.HTML_HEADING.matchEntire(value)
            if (heading != null && heading.groupValues[1] == heading.groupValues[6]) {
                flushText()
                val content = Output()
                content.append(synthetic("#".repeat(heading.groupValues[1].toInt()) + " "))
                content.append(line.piece.sub(heading.groups[5]!!.range))
                add(content.toPiece())
                continue
            }
            val image = htmlImage(value)
            if (image != null) {
                flushText()
                count++
                // Небезопасный адрес рендерер заменяет подписью, а картинка текстовой View не создаёт.
                if (!MarkdownSyntax.isSafeHtmlImageUrl(image.getValue("src"))) {
                    result += synthetic(image["alt"].orEmpty().ifBlank { "Изображение" })
                }
                continue
            }
            append(line)
        }
        flushText()
        return count to result
    }

    private fun htmlImage(line: String): Map<String, String>? {
        val imageLine = MarkdownSyntax.HTML_IMAGE_LINK.matchEntire(line)?.groupValues?.get(2) ?: line
        val image = MarkdownSyntax.HTML_IMAGE.matchEntire(imageLine) ?: return null
        return MarkdownSyntax.htmlAttributes(image.groupValues[1]).takeIf { "src" in it }
    }

    /** Ячейки построчно, начиная с заголовка, и номер строки после таблицы. */
    private fun parseTable(lines: List<Line>, start: Int): Pair<List<Piece>, Int>? {
        if (start + 1 >= lines.size || '|' !in lines[start].piece.text) return null
        val header = splitTableRow(lines[start].piece)
        val delimiter = splitTableRow(lines[start + 1].piece)
        if (header.isEmpty() || header.size != delimiter.size ||
            delimiter.any { !MarkdownSyntax.TABLE_DELIMITER_CELL.matches(it.text.trim()) }) return null

        val cells = header.toMutableList()
        var end = start + 2
        while (end < lines.size && '|' in lines[end].piece.text) {
            val row = splitTableRow(lines[end].piece)
            repeat(header.size) { cells += row.getOrElse(it) { synthetic("") } }
            end++
        }
        return cells to end
    }

    private fun splitTableRow(line: Piece): List<Piece> {
        val cells = mutableListOf<Piece>()
        val current = Output()
        var inCode = false
        var index = 0
        while (index < line.text.length) {
            val char = line.text[index]
            when {
                char == '\\' && line.text.getOrNull(index + 1) == '|' -> {
                    current.append('|', line.positions[index + 1])
                    index++
                }
                char == '|' && !inCode -> {
                    cells += current.toPiece().trim()
                    current.clear()
                }
                else -> {
                    if (char == '`') inCode = !inCode
                    current.append(char, line.positions[index])
                }
            }
            index++
        }
        cells += current.toPiece().trim()

        if (line.text.trimStart().startsWith("|") && cells.firstOrNull()?.text.isNullOrEmpty()) cells.removeAt(0)
        if (line.text.trimEnd().endsWith("|") && cells.lastOrNull()?.text.isNullOrEmpty()) cells.removeAt(cells.lastIndex)
        return cells
    }

    private fun render(source: Piece): Block {
        val out = Output()
        val elements = mutableListOf<Element>()
        val lines = split(source, NEW_LINE)
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            val value = line.piece.text
            if (out.text.isNotEmpty()) out.append('\n', line.breakPosition)
            index++

            if (value.trimStart().startsWith(FENCE)) {
                val codeStart = index
                while (index < lines.size && !lines[index].piece.text.trimStart().startsWith(FENCE)) index++
                val code = Output()
                for (codeLine in lines.subList(codeStart, index)) {
                    if (code.text.isNotEmpty()) code.append('\n', codeLine.breakPosition)
                    code.append(codeLine.piece)
                }
                val closing = lines.getOrNull(index)
                if (code.text.isNotEmpty()) {
                    val contentEnd = closing?.breakPosition ?: (source.positions.last() + 1)
                    elements += Element(
                        line.piece.positions.first(), closing?.let { it.piece.positions.last() + 1 } ?: contentEnd,
                        lines[codeStart].breakPosition + 1, contentEnd,
                    )
                }
                out.append(code.toPiece())
                index++
                continue
            }
            if (MarkdownSyntax.isHr(value)) {
                out.append(synthetic("────────"))
                continue
            }
            val heading = MarkdownSyntax.headingLevel(value)
            if (heading > 0) {
                renderInline(line.piece.sub(heading).trim(), out, elements)
                continue
            }
            if (value.trimStart().startsWith(">")) {
                renderInline(line.piece.trimStart().sub(1).trimStart(), out, elements)
                continue
            }
            val ordered = MarkdownSyntax.ORDERED.find(value)
            if (ordered != null) {
                val number = ordered.groups[1]!!.range
                out.append(line.piece.sub(number))
                out.append('.', line.piece.positions[number.last + 1])
                out.append(' ', line.piece.positions[number.last + 2])
                renderInline(line.piece.sub(ordered.groups[2]!!.range), out, elements)
                continue
            }
            val unordered = MarkdownSyntax.UNORDERED.find(value)
            renderInline(if (unordered == null) line.piece else line.piece.sub(unordered.groups[1]!!.range), out, elements)
        }
        return Block(out.text.toString(), out.positions.toIntArray(), elements)
    }

    private fun renderInline(piece: Piece, out: Output, elements: MutableList<Element>) {
        var last = 0
        for (match in MarkdownSyntax.CODE_INLINE.findAll(piece.text)) {
            if (match.range.first > last) renderStyles(piece.sub(last, match.range.first), out, elements)
            out.append(piece.sub(match.groups[1]!!.range))
            elements += element(piece.positions.asList(), match.range, match.groups[1]!!.range)
            last = match.range.last + 1
        }
        if (last < piece.text.length) renderStyles(piece.sub(last), out, elements)
    }

    private fun renderStyles(piece: Piece, out: Output, elements: MutableList<Element>) {
        val styled = Output().apply { append(piece) }
        for ((regex, group) in INLINE_STYLES) {
            var from = 0
            while (true) {
                val match = regex.find(styled.text, from) ?: break
                val content = match.groups[group]!!.range
                elements += element(styled.positions, match.range, content)
                styled.delete(content.last + 1, match.range.last + 1)
                styled.delete(match.range.first, content.first)
                from = match.range.first + content.last + 1 - content.first
            }
        }
        out.append(styled.toPiece())
    }

    // Символы разметки по краям всегда есть в исходнике, даже если вложенные маркеры уже сняты.
    private fun element(positions: List<Int>, whole: IntRange, content: IntRange) = Element(
        positions[whole.first], positions[whole.last] + 1, positions[content.first - 1] + 1, positions[content.last + 1],
    )

    private fun split(piece: Piece, separator: Regex): List<Line> = buildList {
        var start = 0
        var breakPosition = SYNTHETIC
        for (match in separator.findAll(piece.text)) {
            add(Line(piece.sub(start, match.range.first), breakPosition))
            breakPosition = piece.positions[match.range.last]
            start = match.range.last + 1
        }
        add(Line(piece.sub(start), breakPosition))
    }

    private fun join(lines: List<Line>): Piece = Output().apply {
        lines.forEachIndexed { index, line ->
            if (index > 0) append('\n', line.breakPosition)
            append(line.piece)
        }
    }.toPiece()

    private fun synthetic(text: String) = Piece(text, IntArray(text.length) { SYNTHETIC })

    companion object {
        /** Ограничение сервера в единицах UTF-16. */
        const val MAX_QUOTE_LENGTH = 1024
        private const val SYNTHETIC = -1
        private const val FENCE = "```"
        private val NEW_LINE = Regex("\n")
        private val ANY_LINE_BREAK = Regex("\r\n|\n|\r")
        private val GRAPHEME = Regex("\\X")

        /** Порядок замен рендерера и номер группы с видимым текстом. */
        private val INLINE_STYLES = listOf(
            MarkdownSyntax.HTML_LINK to 2,
            MarkdownSyntax.HTML_STRONG to 1,
            MarkdownSyntax.HTML_SUB to 1,
            MarkdownSyntax.BOLD_STARS to 1,
            MarkdownSyntax.BOLD_UNDERS to 1,
            MarkdownSyntax.STRIKE to 1,
            MarkdownSyntax.ITALIC_STAR to 1,
            MarkdownSyntax.ITALIC_UNDER to 1,
            MarkdownSyntax.LINK to 1,
        )

        /** Обрезает до лимита, не разрывая эмодзи и другие составные символы. */
        private fun clip(text: String): String {
            if (text.length <= MAX_QUOTE_LENGTH) return text
            // Запас нужен, чтобы символ на границе лимита был виден целиком.
            val end = GRAPHEME.findAll(text.take(MAX_QUOTE_LENGTH + 64))
                .takeWhile { it.range.last < MAX_QUOTE_LENGTH }.lastOrNull()?.range?.last ?: return ""
            return text.substring(0, end + 1).trimEnd()
        }
    }
}
