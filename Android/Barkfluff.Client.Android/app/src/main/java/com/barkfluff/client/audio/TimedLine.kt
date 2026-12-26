package com.barkfluff.client.audio

import androidx.media3.common.Tracks
import androidx.media3.extractor.metadata.id3.BinaryFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import java.nio.ByteBuffer

internal data class TimedLine(val start: Long, val text: String, val end: Long = Long.MAX_VALUE)

internal fun List<TimedLine>.atPosition(ms: Long): String {
    val index = binarySearchBy(ms) { it.start }
    val line = getOrNull(if (index >= 0) index else -index - 2)
    return line?.takeIf { ms < it.end }?.text.orEmpty()
}

private val lrcTime = Regex("""\[(\d{1,4}):([0-5]\d)(?:[.:](\d{1,3}))?]""")

internal fun parseLrc(text: String): List<TimedLine> = buildList {
    for (line in text.lineSequence()) {
        val value = line.substringAfterLast(']').trim()
        for (match in lrcTime.findAll(line).take(16)) {
            val (minutes, seconds, fraction) = match.destructured
            add(TimedLine(minutes.toLong() * 60000 + seconds.toLong() * 1000 +
                fraction.padEnd(3, '0').toLong(), value.take(1024)))
            if (size >= 10000) return@buildList
        }
    }
}.sortedBy { it.start }

// ID3v2 SYLT with absolute millisecond timestamps, or LRC embedded in USLT.
internal fun id3Lyrics(data: ByteArray, synced: Boolean): List<TimedLine> {
    if (data.size !in 7..524288 || (synced && data[4].toInt() != 2)) return emptyList()
    val charset = when (data[0].toInt()) {
        0 -> Charsets.ISO_8859_1
        1 -> Charsets.UTF_16
        2 -> Charsets.UTF_16BE
        3 -> Charsets.UTF_8
        else -> return emptyList()
    }
    val step = if (data[0].toInt() in 1..2) 2 else 1
    var offset = if (synced) 6 else 4
    fun field(): String? {
        val start = offset
        while (offset + step <= data.size) {
            offset += step
            if (data[offset - 1].toInt() == 0 && (step == 1 || data[offset - 2].toInt() == 0)) {
                return String(data, start, offset - step - start, charset)
            }
        }
        return null
    }
    field() ?: return emptyList()
    if (!synced) return parseLrc(String(data, offset, data.size - offset, charset).trimEnd('\u0000'))
    val bytes = ByteBuffer.wrap(data)
    return buildList {
        while (size < 10000) {
            val text = field() ?: break
            if (offset + 4 > data.size) break
            add(TimedLine(bytes.getInt(offset).toLong() and 0xffffffffL, text.take(1024)))
            offset += 4
        }
    }.sortedBy { it.start }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun embeddedLyrics(tracks: Tracks): List<TimedLine> {
    for (group in tracks.groups) for (i in 0 until group.length) {
        val metadata = group.getTrackFormat(i).metadata ?: continue
        for (n in 0 until metadata.length()) {
            val lines = when (val entry = metadata[n]) {
                is VorbisComment -> if (entry.key.uppercase() in setOf("LYRICS", "SYNCEDLYRICS"))
                    parseLrc(entry.value.take(524288)) else continue
                is BinaryFrame -> when (entry.id) {
                    "SYLT", "USLT" -> id3Lyrics(entry.data, entry.id == "SYLT")
                    else -> continue
                }
                else -> continue
            }
            if (lines.isNotEmpty()) return lines
        }
    }
    return emptyList()
}
