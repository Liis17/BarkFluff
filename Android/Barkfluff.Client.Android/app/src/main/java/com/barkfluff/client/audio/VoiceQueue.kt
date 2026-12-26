package com.barkfluff.client.audio

import java.io.File

/**
 * Очередь голосовых открытого чата: порядок, загруженные файлы и пропуски. Не знает о плеере и загрузке.
 * Голосовое определяется по [AudioTrack.voiceKey]: один и тот же файл может стоять в нескольких строках чата.
 */
class VoiceQueue {
    var current: AudioTrack? = null
        private set
    /** Очередь уже переходила к следующему голосовому, то есть текущее выбрал не пользователь. */
    var hasAdvanced = false
        private set
    private var upcoming: List<AudioTrack> = emptyList()
    private val files = mutableMapOf<VoiceKey, File>()
    private val skipped = mutableSetOf<VoiceKey>()
    private val removedRows = mutableSetOf<Long>()

    /** Осталось голосовое, которое уже загружено или ещё может загрузиться. */
    val hasPending: Boolean get() = pending().isNotEmpty()

    /** [voices] — все голосовые чата по порядку. Без [track] среди них очередь остаётся пустой. */
    fun start(track: AudioTrack, voices: List<AudioTrack>) {
        clear()
        if (voices.none { it.voiceKey == track.voiceKey }) return
        current = track
        update(voices)
    }

    fun clear() {
        current = null
        hasAdvanced = false
        upcoming = emptyList()
        files.clear()
        skipped.clear()
        removedRows.clear()
    }

    /**
     * Список чата изменился. Если текущего голосового в нём нет, показано другое место истории: очередь прежняя.
     * Окно истории может закончиться раньше очереди, поэтому известное продолжение за его концом сохраняется;
     * об удалениях сообщает [removeRows].
     */
    fun update(voices: List<AudioTrack>) {
        val index = voices.indexOfFirst { it.voiceKey == current?.voiceKey }
        if (index < 0) return
        val following = voices.subList(index + 1, voices.size).filterNot { it.rowId in removedRows }
        val last = following.lastOrNull()?.voiceKey
        val known = upcoming.indexOfFirst { it.voiceKey == last }
        val beyond = if (last == null || known >= 0) upcoming.drop(known + 1) else emptyList()
        upcoming = following + beyond
    }

    /** Следующее голосовое, которое пора загрузить, в пределах [PRELOAD_COUNT] ближайших. */
    fun nextToLoad(): AudioTrack? = pending().take(PRELOAD_COUNT).firstOrNull { it.voiceKey !in files }

    fun loaded(track: AudioTrack, file: File) {
        if (track.rowId !in removedRows) files[track.voiceKey] = file
    }
    fun skip(track: AudioTrack) { skipped += track.voiceKey }

    /** Голосовые для плейлиста. Незагруженное голосовое задерживает все после него, чтобы не нарушить порядок. */
    fun ready(): List<Pair<AudioTrack, File>> = pending().take(PRELOAD_COUNT)
        .map { it to files[it.voiceKey] }
        .takeWhile { it.second != null }
        .map { (track, file) -> track to file!! }

    /** Плеер перешёл к [track]. Возвращает его файл или null, если это не следующее голосовое очереди. */
    fun advanceTo(track: AudioTrack): File? {
        val index = upcoming.indexOfFirst { it.voiceKey == track.voiceKey }
        val file = files[track.voiceKey]
        if (index < 0 || file == null) return null
        current = upcoming[index]
        upcoming = upcoming.drop(index + 1)
        hasAdvanced = true
        return file
    }

    /** true, если в очереди были голосовые из [rowIds]. */
    fun removeRows(rowIds: Set<Long>): Boolean {
        if (current == null) return false
        // Запоздавший список чата может ещё содержать удалённые строки.
        removedRows += rowIds
        val remaining = upcoming.filterNot { it.rowId in rowIds }
        return (remaining.size < upcoming.size).also { upcoming = remaining }
    }

    /** Файл удалён пользователем из кеша: заново в этой очереди он не загружается. */
    fun removeFile(fileId: String): Boolean {
        val removed = pending().filter { it.fileId == fileId }
        removed.forEach(::skip)
        return removed.isNotEmpty()
    }

    private fun pending() = upcoming.filter { it.voiceKey !in skipped }

    companion object {
        const val PRELOAD_COUNT = 2
    }
}
