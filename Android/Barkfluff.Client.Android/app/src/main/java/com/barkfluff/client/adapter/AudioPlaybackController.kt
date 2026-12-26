package com.barkfluff.client.adapter

import com.barkfluff.client.audio.AudioPlayback
import com.barkfluff.client.audio.AudioTrack

/** Main-thread taps in chat and profile share the app player. A later tap always wins,
 * even if its own download has not finished yet. Do not retain the player or rows globally. */
internal class AudioRowPlaybackRequest(private val selected: AudioTrack?) {
    private val request = ++latest

    fun isCurrent(track: AudioTrack?): Boolean = request == latest && track == selected

    private companion object {
        var latest = 0L
    }
}

internal fun AudioTrack?.matchesAudioRow(
    fileId: String,
    chatId: String,
    rowId: Long,
    rowIndex: Int,
    voice: Boolean,
): Boolean {
    if (this == null || this.fileId != fileId || isVoice != voice) return false
    if (!voice) return true
    // Older standalone profile tracks only stored messageId.
    val selectedRow = if (this.rowId > 0L) this.rowId else messageId
    return this.chatId == chatId && selectedRow == rowId && this.rowIndex == rowIndex
}

/** View-independent audio playback controls. */
class AudioPlaybackController(private val playback: AudioPlayback) {
    fun remove(fileId: String) = playback.removeFile(fileId)

    fun isActiveFile(fileId: String): Boolean = playback.state.value.track?.fileId == fileId
    fun isPlaying(): Boolean = playback.state.value.isPlaying
    fun pause() = playback.pause()
    fun resume(queuedVoice: Boolean) = if (queuedVoice) playback.resume() else playback.resumeSingle()
    fun seekTo(positionMs: Int) = playback.seekTo(positionMs.toLong())
    fun beginScrub() = playback.beginScrub()
    fun endScrub() = playback.endScrub()
    fun currentPosition(): Int = playback.state.value.positionMillis.toInt()
    fun duration(): Int = playback.state.value.durationMillis.toInt()
}
