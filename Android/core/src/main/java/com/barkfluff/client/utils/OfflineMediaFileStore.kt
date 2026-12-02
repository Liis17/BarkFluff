package com.barkfluff.client.utils

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class OfflineMediaRecord(
    val fileId: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val file: File,
)

data class OfflineMediaSnapshot(
    val limitBytes: Long,
    val usedBytes: Long,
    val files: List<OfflineMediaRecord>,
) {
    val acceptingSaves: Boolean get() = usedBytes < limitBytes
}

enum class OfflineMediaSaveResult { SAVED, ALREADY_SAVED, LIMIT_EXCEEDED, CANCELLED }

/** Opaque generation captured before resolving a source file for an offline-save request. */
class OfflineMediaWriteToken internal constructor(
    internal val scopeId: String,
    internal val fileId: String,
    internal val scopeGeneration: Long,
    internal val fileGeneration: Long,
    internal val sessionToken: MediaSessionToken? = null,
)

/** Durable per-scope files. Directory rename publishes payload and metadata as one complete entry. */
internal class OfflineMediaFileStore(
    private val root: File,
    private val defaultLimitBytes: Long = DEFAULT_LIMIT_BYTES,
    private val maxLimitBytes: Long = MAX_LIMIT_BYTES,
    private val minLimitBytes: Long = MIN_LIMIT_BYTES,
    private val onCopyProgress: (Long) -> Unit = {},
    private val isSessionCurrent: (MediaSessionToken) -> Boolean = MediaSessionGate::isCurrent,
    private val publishForSession: (MediaSessionToken, () -> Boolean) -> Boolean? = { token, publish ->
        MediaSessionGate.withCurrent(token, publish)
    },
) {
    private val scopeLocks = mutableMapOf<String, Mutex>()
    private val lock = Any()
    private val generationLock = Any()
    private val scopeGenerations = mutableMapOf<String, Long>()
    private val fileGenerations = mutableMapOf<String, Long>()

    fun getFile(scopeId: String?, fileId: String): File? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        if (fileId.isBlank()) return null
        val entry = entryDirectory(scope, fileId)
        val metadata = readMetadata(entry) ?: return null
        return if (metadata.fileId == fileId) metadata.file.takeIf(File::isFile) else null
    }

    fun isSaved(scopeId: String?, fileId: String): Boolean = getFile(scopeId, fileId) != null

    fun captureSaveToken(
        scopeId: String?,
        fileId: String,
        sessionToken: MediaSessionToken? = null,
    ): OfflineMediaWriteToken? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        if (fileId.isBlank()) return null
        return synchronized(generationLock) {
            OfflineMediaWriteToken(
                scope,
                fileId,
                scopeGenerations[scope] ?: 0L,
                fileGenerations[fileKey(scope, fileId)] ?: 0L,
                sessionToken,
            )
        }
    }

    suspend fun snapshot(scopeId: String?): OfflineMediaSnapshot = withContext(Dispatchers.IO) {
        val scope = scopeId?.takeIf(String::isNotBlank)
            ?: return@withContext OfflineMediaSnapshot(defaultLimitBytes, 0L, emptyList())
        scopeMutex(scope).withLock {
            val directory = scopeDirectory(scope)
            cleanupStaging(directory)
            val records = listRecords(directory).sortedByDescending { it.file.lastModified() }
            OfflineMediaSnapshot(
                limitBytes = readLimit(directory),
                usedBytes = records.sumOf { it.file.length() },
                files = records,
            )
        }
    }

    suspend fun setLimit(
        scopeId: String?,
        limitBytes: Long,
        sessionToken: MediaSessionToken? = null,
    ) = withContext(Dispatchers.IO) {
        val scope = requireNotNull(scopeId?.takeIf(String::isNotBlank)) { "An offline media scope is required" }
        require(limitBytes in minLimitBytes..maxLimitBytes) { "Offline media limit is out of range" }
        if (sessionToken != null && (sessionToken.scopeId != scope || !isSessionCurrent(sessionToken))) {
            throw CancellationException("Media session changed before saving the limit")
        }
        scopeMutex(scope).withLock {
            val directory = scopeDirectory(scope)
            if (!directory.exists() && !directory.mkdirs()) throw IOException("Could not create offline media directory")
            cleanupStaging(directory)
            val temp = File.createTempFile(".limit-", ".part", directory)
            try {
                temp.writeText(limitBytes.toString())
                currentCoroutineContext().ensureActive()
                val publish = { moveAtomic(temp, File(directory, LIMIT_FILE)); true }
                val published = if (sessionToken != null) publishForSession(sessionToken, publish) else publish()
                if (published != true) throw CancellationException("Media session changed before saving the limit")
            } finally {
                temp.delete()
            }
        }
    }

    suspend fun save(
        scopeId: String?,
        fileId: String,
        fileName: String,
        mimeType: String,
        source: File,
        writeToken: OfflineMediaWriteToken? = null,
    ): OfflineMediaSaveResult {
        val scope = requireNotNull(scopeId?.takeIf(String::isNotBlank)) { "An offline media scope is required" }
        require(fileId.isNotBlank())
        if (!source.isFile) throw IOException("Source media file is unavailable")
        val token = writeToken ?: captureSaveToken(scope, fileId) ?: return OfflineMediaSaveResult.CANCELLED
        if (token.scopeId != scope || token.fileId != fileId) return OfflineMediaSaveResult.CANCELLED
        return withContext(Dispatchers.IO) {
            scopeMutex(scope).withLock {
                currentCoroutineContext().ensureActive()
                if (!isCurrent(token)) return@withLock OfflineMediaSaveResult.CANCELLED
                val directory = scopeDirectory(scope)
                if (!directory.exists() && !directory.mkdirs()) throw IOException("Could not create offline media directory")
                cleanupStaging(directory)
                val target = entryDirectory(scope, fileId)
                if (readMetadata(target)?.fileId == fileId) return@withLock OfflineMediaSaveResult.ALREADY_SAVED

                val limit = readLimit(directory)
                val used = listRecords(directory).sumOf { it.file.length() }
                if (used >= limit || source.length() > limit - used) return@withLock OfflineMediaSaveResult.LIMIT_EXCEEDED

                val pending = File(directory, "$PENDING_PREFIX${UUID.randomUUID()}")
                if (!pending.mkdir()) throw IOException("Could not create offline media staging directory")
                try {
                    val payload = File(pending, PAYLOAD_FILE)
                    val maxBytes = (limit - used).coerceAtLeast(0L)
                    var copied = 0L
                    FileInputStream(source).use { input ->
                        FileOutputStream(payload).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count.toLong() > maxBytes - copied) {
                                    return@withLock OfflineMediaSaveResult.LIMIT_EXCEEDED
                                }
                                output.write(buffer, 0, count)
                                copied += count
                                onCopyProgress(copied)
                            }
                            output.fd.sync()
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    writeMetadata(pending, fileId, fileName, mimeType, copied)
                    currentCoroutineContext().ensureActive()
                    if (!isCurrent(token)) return@withLock OfflineMediaSaveResult.CANCELLED
                    val publish = {
                        synchronized(generationLock) {
                            if (!generationIsCurrent(token)) OfflineMediaSaveResult.CANCELLED
                            else {
                                if (target.exists()) target.deleteRecursively()
                                moveAtomic(pending, target)
                                OfflineMediaSaveResult.SAVED
                            }
                        }
                    }
                    val result = token.sessionToken?.let { session ->
                        MediaSessionGate.withCurrent(session, publish)
                    } ?: if (token.sessionToken == null) publish() else null
                    result ?: OfflineMediaSaveResult.CANCELLED
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } finally {
                    pending.deleteRecursively()
                }
            }
        }
    }

    suspend fun delete(scopeId: String?, fileId: String): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        if (fileId.isBlank()) return false
        invalidateFile(scope, fileId)
        return withContext(Dispatchers.IO) {
            scopeMutex(scope).withLock {
                cleanupStaging(scopeDirectory(scope))
                val entry = entryDirectory(scope, fileId)
                !entry.exists() || entry.deleteRecursively()
            }
        }
    }

    suspend fun clearScope(scopeId: String?): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        invalidateScope(scope)
        return withContext(Dispatchers.IO) {
            scopeMutex(scope).withLock {
                val directory = scopeDirectory(scope)
                !directory.exists() || directory.deleteRecursively()
            }
        }
    }

    private fun listRecords(directory: File): List<OfflineMediaRecord> = directory.listFiles().orEmpty()
        .filter { it.isDirectory && it.name.startsWith(ENTRY_PREFIX) }
        .mapNotNull(::readMetadata)

    private fun cleanupStaging(directory: File) {
        directory.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.startsWith(PENDING_PREFIX) }
            .forEach(File::deleteRecursively)
    }

    private fun readMetadata(entry: File): OfflineMediaRecord? = runCatching {
        val metadata = File(entry, METADATA_FILE)
        val payload = File(entry, PAYLOAD_FILE)
        if (!metadata.isFile || !payload.isFile) return null
        DataInputStream(FileInputStream(metadata)).use { input ->
            if (input.readInt() != FORMAT_VERSION) return null
            val id = input.readUTF()
            val name = input.readUTF()
            val mime = input.readUTF()
            val size = input.readLong()
            if (id.isBlank() || size < 0L || payload.length() != size) return null
            OfflineMediaRecord(id, name, mime, size, payload)
        }
    }.getOrNull()

    private fun writeMetadata(entry: File, fileId: String, fileName: String, mimeType: String, size: Long) {
        FileOutputStream(File(entry, METADATA_FILE)).use { stream ->
            DataOutputStream(stream).use { output ->
                output.writeInt(FORMAT_VERSION)
                output.writeUTF(fileId)
                output.writeUTF(fileName.take(MAX_METADATA_CHARS))
                output.writeUTF(mimeType.take(MAX_METADATA_CHARS))
                output.writeLong(size)
                output.flush()
                stream.fd.sync()
            }
        }
    }

    private fun readLimit(directory: File): Long = runCatching {
        File(directory, LIMIT_FILE).readText().toLong().coerceIn(minLimitBytes, maxLimitBytes)
    }.getOrDefault(defaultLimitBytes.coerceIn(minLimitBytes, maxLimitBytes))

    private fun scopeMutex(scope: String): Mutex = synchronized(lock) { scopeLocks.getOrPut(scope) { Mutex() } }

    private fun invalidateFile(scope: String, fileId: String) = synchronized(generationLock) {
        val key = fileKey(scope, fileId)
        fileGenerations[key] = (fileGenerations[key] ?: 0L) + 1L
    }

    private fun invalidateScope(scope: String) = synchronized(generationLock) {
        scopeGenerations[scope] = (scopeGenerations[scope] ?: 0L) + 1L
    }

    private fun isCurrent(token: OfflineMediaWriteToken): Boolean {
        if (token.sessionToken != null && !MediaSessionGate.isCurrent(token.sessionToken)) return false
        return synchronized(generationLock) { generationIsCurrent(token) }
    }

    private fun generationIsCurrent(token: OfflineMediaWriteToken): Boolean =
        (scopeGenerations[token.scopeId] ?: 0L) == token.scopeGeneration &&
            (fileGenerations[fileKey(token.scopeId, token.fileId)] ?: 0L) == token.fileGeneration

    private fun fileKey(scope: String, fileId: String) = "${digest(scope)}|${digest(fileId)}"

    private fun scopeDirectory(scope: String) = File(root, digest(scope))

    private fun entryDirectory(scope: String, fileId: String) = File(scopeDirectory(scope), "$ENTRY_PREFIX${digest(fileId)}")

    private fun moveAtomic(source: File, destination: File) {
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), destination.toPath())
        }
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    companion object {
        const val DEFAULT_LIMIT_BYTES = 512L * 1024L * 1024L
        const val MAX_LIMIT_BYTES = 4L * 1024L * 1024L * 1024L
        const val MIN_LIMIT_BYTES = 64L * 1024L * 1024L
        private const val FORMAT_VERSION = 1
        private const val MAX_METADATA_CHARS = 16_384
        private const val ENTRY_PREFIX = "entry-"
        private const val PENDING_PREFIX = ".pending-"
        private const val PAYLOAD_FILE = "payload"
        private const val METADATA_FILE = "metadata"
        private const val LIMIT_FILE = "limit"
    }
}
