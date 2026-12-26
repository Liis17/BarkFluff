package com.barkfluff.client.viewer

import com.barkfluff.client.audio.TimedLine
import java.io.InputStream

private val timestamp = Regex("""(?:(\d{1,3}):)?([0-5]\d):([0-5]\d)[.,](\d{3})""")

private fun parseTime(value: String): Long? {
    val (hours, minutes, seconds, millis) = timestamp.matchEntire(value)?.destructured ?: return null
    return (hours.toLongOrNull() ?: 0) * 3600000 + minutes.toLong() * 60000 + seconds.toLong() * 1000 + millis.toLong()
}

internal fun readSubtitles(input: InputStream): List<TimedLine> {
    val limit = 2 * 1024 * 1024
    val bytes = ByteArray(limit + 1)
    var count = 0
    while (count <= limit) {
        val read = input.read(bytes, count, bytes.size - count)
        if (read < 0) break
        count += read
    }
    if (count > limit) return emptyList()
    val lines = bytes.decodeToString(0, count, throwOnInvalidSequence = true).removePrefix("\uFEFF").lineSequence().iterator()
    return buildList {
        while (lines.hasNext() && size < 20000) {
            val timing = lines.next()
            if ("-->" !in timing) continue
            val start = parseTime(timing.substringBefore("-->").trim()) ?: continue
            val end = parseTime(timing.substringAfter("-->").trim().substringBefore(' ')) ?: continue
            val text = StringBuilder()
            while (lines.hasNext()) {
                val line = lines.next().trim()
                if (line.isEmpty()) break
                if (text.length < 2048) text.appendLine(line.take(2048))
            }
            if (end > start && text.isNotEmpty()) add(TimedLine(start, text.toString().trim(), end))
        }
    }.sortedBy { it.start }
}
