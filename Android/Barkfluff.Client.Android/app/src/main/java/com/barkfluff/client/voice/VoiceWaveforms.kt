package com.barkfluff.client.voice

import android.util.LruCache
import com.barkfluff.client.adapter.ViewBoundOperationController
import com.barkfluff.client.utils.AudioWaveformExtractor
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.VoiceWaveformCodec
import com.barkfluff.client.view.VoiceWaveformView
import com.google.protobuf.ByteString
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Local legacy files only. Serialize codec work and recheck after waiting for another row. */
internal class VoiceWaveforms(
    private val currentScope: () -> String? = FileCache::currentScopeId,
    private val extract: (File) -> ByteString = { AudioWaveformExtractor.extractVoice(it) },
) {
    private data class Entry(val samples: FloatArray?, val length: Long, val modified: Long)

    private val cache = LruCache<Pair<String, String>, Entry>(128)
    private val decoder = Mutex()

    private suspend fun local(key: Pair<String, String>, file: File) = withContext(Dispatchers.IO) {
        decoder.withLock {
            val previous = cache.get(key)
            if (previous?.samples != null) return@withLock previous.samples
            val length = file.length()
            val modified = file.lastModified()
            if (length == 0L || previous?.length == length && previous.modified == modified) return@withLock null
            val samples = VoiceWaveformCodec.unpack(extract(file))
            cache.put(key, Entry(samples, length, modified))
            samples
        }
    }

    fun bind(
        view: VoiceWaveformView,
        bytes: ByteString,
        fileId: String,
        operations: ViewBoundOperationController,
    ): ((File) -> Unit)? {
        VoiceWaveformCodec.unpack(bytes)?.let {
            view.setAmplitudes(it)
            return null
        }
        val scope = currentScope() ?: return null
        val key = scope to fileId
        cache.get(key)?.samples?.let {
            view.setAmplitudes(it)
            return null
        }
        return { file ->
            operations.launch(view) {
                val samples = local(key, file)
                if (samples != null && currentScope() == scope) {
                    view.setAmplitudes(samples)
                }
            }
        }
    }

    companion object {
        val shared = VoiceWaveforms()
    }
}
