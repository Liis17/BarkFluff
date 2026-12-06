package com.barkfluff.client.stickers

/** Разбор ссылки на набор: `…/addstickers/<короткое имя>` или само короткое имя. */
object StickerLink {
    private val linkPattern = Regex("""/addstickers/([A-Za-z0-9_]+)""")
    private val shortNamePattern = Regex("""[A-Za-z][A-Za-z0-9_]{2,63}""")

    /** Короткое имя набора или null, если ввод не распознан. */
    fun parseShortName(input: String): String? {
        val text = input.trim()
        val name = linkPattern.find(text)?.groupValues?.get(1) ?: text
        return name.takeIf { shortNamePattern.matches(it) }
    }
}
