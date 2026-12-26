package com.barkfluff.client.adapter

import com.barkfluff.client.audio.AudioPlayback
import com.barkfluff.client.audio.AudioTrack
import java.io.File

/** View-independent audio playback controls. */
class AudioPlaybackController(private val playback: AudioPlayback) {
    fun remove(fileId: String) = playback.removeFile(fileId)

    fun isActiveFile(fileId: String): Boolean = playback.state.value.track?.fileId == fileId
    fun isPlaying(): Boolean = playback.state.value.isPlaying
    fun play(track: AudioTrack, file: File, voices: List<AudioTrack>) = playback.play(track, file, voices)
    fun pause() = playback.pause()
    fun resume(queuedVoice: Boolean) = if (queuedVoice) playback.resume() else playback.resumeSingle()
    fun seekTo(positionMs: Int) = playback.seekTo(positionMs.toLong())
    fun beginScrub() = playback.beginScrub()
    fun endScrub() = playback.endScrub()
    fun currentPosition(): Int = playback.state.value.positionMillis.toInt()
    fun duration(): Int = playback.state.value.durationMillis.toInt()
}
