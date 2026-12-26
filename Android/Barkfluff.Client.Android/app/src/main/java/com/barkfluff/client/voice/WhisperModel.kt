package com.barkfluff.client.voice

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.toByteString

/** A private, versioned directory. Publish only after verifying all three files. */
internal class WhisperModel(parent: File) {
    private val directory = File(parent, "whisper-tiny-65176e2")
    private val staging = File(parent, "whisper-tiny.part")
    private val paths = files.map { File(directory, it.name) }
    val installed: Boolean get() = directory.isDirectory

    suspend fun remove() = lock.withLock {
        runInterruptible(Dispatchers.IO) {
            verification.clear()
            check(directory.deleteRecursively() && staging.deleteRecursively())
        }
    }

    suspend fun transcribe(audio: File, allowDownload: Boolean, onReady: () -> Unit): String? =
        lock.withLock {
            runInterruptible(Dispatchers.IO) {
                if (!prepare(allowDownload)) return@runInterruptible null
                onReady()
                transcribeVoice(audio, directory)
            }
        }

    internal fun prepare(allowDownload: Boolean, fetch: (String) -> InputStream = ::download): Boolean {
        check(staging.deleteRecursively())
        if (directory.exists()) {
            if (verification.matches(paths) { files.all { it.matches(File(directory, it.name)) } }) return true
            check(directory.deleteRecursively())
        }
        verification.clear()
        if (!allowDownload) return false
        check(staging.mkdir())
        try {
            files.forEach { part ->
                val target = File(staging, part.name)
                fetch(part.name).use { part.install(it, target) }
            }
            check(staging.renameTo(directory))
            verification.remember(paths)
            return true
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun download(name: String): InputStream {
        val request = Request.Builder().url("$BASE/$name").build()
        val response = client.newCall(request).execute()
        if (!response.isSuccessful) {
            response.close()
            error("Whisper download failed")
        }
        return checkNotNull(response.body).byteStream()
    }

    companion object {
        // One native model at a time. Deletion waits for the current native call to finish.
        private val lock = Mutex()
        private val verification = WhisperVerification()
        private val client by lazy { OkHttpClient.Builder().followSslRedirects(false).build() }
        private const val BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/65176e2deb88badc814a94058666cadccc29b61c"
        const val ENCODER = "tiny-encoder.int8.onnx"
        const val DECODER = "tiny-decoder.int8.onnx"
        const val TOKENS = "tiny-tokens.txt"
        private val files = listOf(
            WhisperPart(ENCODER, 12_937_772, "d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434"),
            WhisperPart(DECODER, 89_855_401, "d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925"),
            WhisperPart(TOKENS, 816_730, "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"),
        )
    }
}

/** Shared under WhisperModel's mutex. Never persist verification across process restarts. */
internal class WhisperVerification {
    private data class Stamp(val path: String, val size: Long, val modified: Long)
    private var verified: List<Stamp>? = null

    private fun stamps(paths: List<File>) = paths.map { Stamp(it.absolutePath, it.length(), it.lastModified()) }

    fun clear() { verified = null }

    fun remember(paths: List<File>) { verified = stamps(paths) }

    fun matches(paths: List<File>, verify: () -> Boolean): Boolean {
        val current = stamps(paths)
        if (current == verified) return true
        clear()
        if (!verify()) return false
        verified = current
        return true
    }
}

internal class WhisperPart(val name: String, private val size: Long, private val sha256: String) {
    fun matches(file: File): Boolean =
        file.length() == size && file.inputStream().use { verify(it, null) }

    fun install(input: InputStream, target: File) {
        target.outputStream().use { check(verify(input, it)) }
    }

    private fun verify(input: InputStream, output: java.io.OutputStream?): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            check(!Thread.currentThread().isInterrupted)
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > size) return false
            digest.update(buffer, 0, count)
            output?.write(buffer, 0, count)
        }
        return total == size && digest.digest().toByteString().hex() == sha256
    }
}
