package com.barkfluff.client.utils

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Opaque generation captured when a network request starts writing a cache entry. */
class MediaCacheWriteToken internal constructor(
    internal val scopeId: String,
    internal val fileId: String,
    internal val scopeGeneration: Long,
    internal val fileGeneration: Long,
    internal val sessionToken: MediaSessionToken? = null,
)

internal fun interface CacheMaintenanceScheduler {
    fun schedule(delayMillis: Long, task: () -> Unit)
}

/** Filesystem implementation behind [FileCache], isolated so cache policy can be tested on the JVM. */
internal class ScopedMediaFileCache(
    private val root: File,
    private val maxBytes: () -> Long = { DEFAULT_MAX_BYTES },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val scheduler: CacheMaintenanceScheduler = DefaultCacheMaintenanceScheduler,
) {
    private val lock = Any()
    private val scopeGenerations = mutableMapOf<String, Long>()
    private val fileGenerations = mutableMapOf<String, Long>()
    private val scheduledTrims = mutableSetOf<String>()
    private val activePartPaths = mutableSetOf<String>()
    private val currentProcessTransientPaths = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var startupCleanupComplete = false

    fun hasFile(fileId: String, scopeId: String?): Boolean = hasOrdinaryFile(fileId, scopeId)

    fun captureWriteToken(
        fileId: String,
        scopeId: String?,
        sessionToken: MediaSessionToken? = null,
    ): MediaCacheWriteToken? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        if (fileId.isBlank()) return null
        return expectedGeneration(scope, fileId, sessionToken)
    }

    fun getFile(fileId: String, scopeId: String?): File? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        if (fileId.isBlank()) return null
        synchronized(lock) {
            val cached = file(scope, fileId)
            if (!cached.isFile) return null
            cached.setLastModified(nowMillis())
            scheduleTrimIfNeeded(scopeHash(scope))
            return cached
        }
    }

    fun hasOrdinaryFile(fileId: String, scopeId: String?): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        if (fileId.isBlank()) return false
        return synchronized(lock) { file(scope, fileId).isFile }
    }

    /** Finds only this process's temporary open copy for explicit offline-save actions. */
    fun getTransientFile(fileId: String, scopeId: String?): File? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        if (fileId.isBlank()) return null
        return synchronized(lock) {
            val prefix = "open_${fileHash(fileId)}_"
            val candidate = transientScopeDirectory(scope).listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith(prefix) && it.name.matches(TRANSIENT_FILE_REGEX) }
                .maxByOrNull(File::lastModified) ?: return@synchronized null
            candidate.setLastModified(nowMillis())
            scheduleTransientCleanup(scopeHash(scope))
            candidate
        }
    }

    fun saveFile(
        fileId: String,
        data: ByteArray,
        scopeId: String?,
        writeToken: MediaCacheWriteToken? = null,
    ): File {
        require(fileId.isNotBlank())
        val scope = requireNotNull(scopeId?.takeIf(String::isNotBlank)) { "A media cache scope is required" }
        return publish(scope, fileId, writeToken) { output -> output.write(data) }
    }

    fun saveFile(
        fileId: String,
        stream: InputStream,
        scopeId: String?,
        writeToken: MediaCacheWriteToken? = null,
    ): File {
        require(fileId.isNotBlank())
        val scope = requireNotNull(scopeId?.takeIf(String::isNotBlank)) { "A media cache scope is required" }
        return publish(scope, fileId, writeToken) { output -> stream.copyTo(output) }
    }

    fun adopt(fileId: String, source: File, scopeId: String?, sessionToken: MediaSessionToken? = null): File? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        if (fileId.isBlank() || !source.isFile) return null
        val destination = file(scope, fileId)
        val expected = expectedGeneration(scope, fileId, sessionToken)
        synchronized(lock) {
            if (destination.isFile) {
                destination.setLastModified(nowMillis())
                scheduleTrimIfNeeded(scopeHash(scope))
                return destination
            }
        }
        val temporary = tempFile(scope, forLink = true) ?: return null
        return try {
            runCatching { Files.createLink(temporary.toPath(), source.toPath()) }
                .getOrElse { source.copyTo(temporary, overwrite = true) }
            publishPrepared(scope, fileId, temporary, expected)
        } catch (_: Exception) {
            null
        } finally {
            releaseTemporary(temporary)
        }
    }

    suspend fun saveAuto(
        fileId: String,
        stream: InputStream,
        scopeId: String?,
        maxDownloadBytes: Long,
        contentLength: Long,
        onProgress: (Int) -> Unit,
        writeToken: MediaCacheWriteToken? = null,
    ): File {
        require(fileId.isNotBlank())
        val scope = requireNotNull(scopeId?.takeIf(String::isNotBlank)) { "A media cache scope is required" }
        val expected = matchingToken(scope, fileId, writeToken)
        val temporary = tempFile(scope) ?: throw IOException("Could not create media cache directory")
        try {
            BoundedFileDownload.writeStagingFile(
                input = stream,
                destination = temporary,
                maxBytes = maxDownloadBytes,
                contentLength = contentLength,
                onProgress = onProgress,
            )
            currentCoroutineContext().ensureActive()
            val result = publishPrepared(scope, fileId, temporary, expected)
            onProgress(100)
            return result
        } finally {
            releaseTemporary(temporary)
        }
    }

    /** Private staging file for a streamed download; finish it with [publishStaging] or [discardStaging]. */
    fun createStaging(writeToken: MediaCacheWriteToken): File =
        tempFile(writeToken.scopeId) ?: throw IOException("Could not create media cache directory")

    fun publishStaging(file: File, writeToken: MediaCacheWriteToken): File = try {
        publishPrepared(writeToken.scopeId, writeToken.fileId, file, writeToken)
    } finally {
        releaseTemporary(file)
    }

    fun discardStaging(file: File) = releaseTemporary(file)

    fun deleteFile(fileId: String, scopeId: String?): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        if (fileId.isBlank()) return false
        synchronized(lock) {
            bumpFileGeneration(scope, fileId)
            val destination = file(scope, fileId)
            return !destination.exists() || destination.delete()
        }
    }

    /** Removes only bounded ordinary cache entries for this scope. */
    fun clearScope(scopeId: String?): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        synchronized(lock) {
            scopeGenerations[scope] = (scopeGenerations[scope] ?: 0L) + 1L
            fileGenerations.keys.removeAll { it.startsWith("${scopeHash(scope)}|") }
            val directory = scopeDirectory(scope)
            return !directory.exists() || directory.deleteRecursively()
        }
    }

    /** Called only by logout/revocation cleanup. Cache-only cleanup leaves active open files alone. */
    fun clearTransientScope(scopeId: String?): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        synchronized(lock) {
            val directory = transientScopeDirectory(scope)
            return !directory.exists() || directory.deleteRecursively()
        }
    }

    fun sizeBytes(scopeId: String?): Long {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return 0L
        return synchronized(lock) { filesForScopeHash(scopeHash(scope)).sumOf(File::length) }
    }

    fun isTransientFile(source: File, scopeId: String?): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        val directory = transientScopeDirectory(scope).canonicalFile
        val candidate = runCatching { source.canonicalFile }.getOrNull() ?: return false
        return candidate.parentFile == directory && candidate.isFile && candidate.name.matches(TRANSIENT_FILE_REGEX)
    }

    fun isTransientFile(fileId: String, source: File, scopeId: String?): Boolean {
        if (fileId.isBlank()) return false
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        val directory = transientScopeDirectory(scope).canonicalFile
        val candidate = runCatching { source.canonicalFile }.getOrNull() ?: return false
        return candidate.parentFile == directory && candidate.isFile &&
            candidate.name.startsWith("open_${fileHash(fileId)}_") && candidate.name.matches(TRANSIENT_FILE_REGEX)
    }

    /** Startup-only cleanup; flat legacy entries have no trustworthy owner and are discarded. */
    fun cleanupAfterRestart() {
        synchronized(lock) {
            if (!root.exists()) {
                startupCleanupComplete = true
                return
            }
            root.listFiles().orEmpty().forEach { child ->
                when {
                    child.isFile && child.name.matches(LEGACY_FILE_NAME_REGEX) -> child.delete()
                    child.isFile && child.name == LEGACY_OWNER_FILE -> child.delete()
                    child.isDirectory && child.name.matches(SCOPE_HASH_REGEX) -> cleanupOwnedPartFiles(child)
                }
            }
            val transientRoot = File(root, TRANSIENT_DIR)
            transientRoot.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.matches(SCOPE_HASH_REGEX) }
                .forEach { directory ->
                    directory.listFiles().orEmpty()
                        .filter {
                            it.isFile && it.name.matches(TRANSIENT_FILE_REGEX) &&
                                it.canonicalPath !in currentProcessTransientPaths
                        }
                        .forEach(File::delete)
                    directory.delete()
                }
            startupCleanupComplete = true
            root.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.matches(SCOPE_HASH_REGEX) }
                .forEach { scheduleTrimIfNeeded(it.name) }
            currentProcessTransientPaths.clear()
        }
    }

    /** Schedules startup scans and trimming away from the main/UI thread. */
    fun scheduleStartupCleanup() {
        scheduler.schedule(0L) { cleanupAfterRestart() }
    }

    private fun publish(
        scope: String,
        fileId: String,
        writeToken: MediaCacheWriteToken?,
        write: (java.io.OutputStream) -> Unit,
    ): File {
        val expected = matchingToken(scope, fileId, writeToken)
        val temporary = tempFile(scope) ?: throw IOException("Could not create media cache directory")
        try {
            FileOutputStream(temporary).use { output ->
                write(output)
                output.fd.sync()
            }
            return publishPrepared(scope, fileId, temporary, expected)
        } finally {
            releaseTemporary(temporary)
        }
    }

    private fun publishPrepared(scope: String, fileId: String, temporary: File, expected: MediaCacheWriteToken): File {
        fun publishAtomic(): File = synchronized(lock) {
            if (!isCurrent(scope, fileId, expected)) {
                throw CancellationException("Media cache entry was removed during download")
            }
            val limit = maxBytes().coerceAtLeast(1L)
            if (temporary.length() > limit) {
                val transient = transientFile(scope, fileId)
                transient.parentFile?.mkdirs()
                atomicMove(temporary, transient, replace = true)
                transient.setLastModified(nowMillis())
                if (!startupCleanupComplete) currentProcessTransientPaths.add(transient.canonicalPath)
                scheduleTransientCleanup(scopeHash(scope))
                return transient
            }
            val destination = file(scope, fileId)
            destination.parentFile?.mkdirs()
            atomicMove(temporary, destination, replace = true)
            destination.setLastModified(nowMillis())
            return destination
        }
        val result = expected.sessionToken?.let { token ->
            MediaSessionGate.withCurrent(token) { publishAtomic() }
                ?: throw CancellationException("Media session ended during download")
        } ?: publishAtomic()
        if (result.parentFile?.canonicalFile == scopeDirectory(scope).canonicalFile) {
            synchronized(lock) { trim(scopeHash(scope), result) }
        }
        return result
    }

    private fun expectedGeneration(
        scope: String,
        fileId: String,
        sessionToken: MediaSessionToken? = null,
    ): MediaCacheWriteToken = synchronized(lock) {
        MediaCacheWriteToken(scope, fileId, scopeGenerations[scope] ?: 0L, fileGeneration(scope, fileId), sessionToken)
    }

    private fun matchingToken(scope: String, fileId: String, token: MediaCacheWriteToken?): MediaCacheWriteToken {
        val expected = token ?: expectedGeneration(scope, fileId)
        if (expected.scopeId != scope || expected.fileId != fileId) {
            throw CancellationException("Media cache write token belongs to another entry")
        }
        return expected
    }

    private fun isCurrent(scope: String, fileId: String, token: MediaCacheWriteToken): Boolean =
        token.scopeId == scope && token.fileId == fileId &&
            (scopeGenerations[scope] ?: 0L) == token.scopeGeneration &&
            fileGeneration(scope, fileId) == token.fileGeneration

    private fun fileGeneration(scope: String, fileId: String): Long =
        fileGenerations["${scopeHash(scope)}|${fileHash(fileId)}"] ?: 0L

    private fun bumpFileGeneration(scope: String, fileId: String) {
        val key = "${scopeHash(scope)}|${fileHash(fileId)}"
        fileGenerations[key] = (fileGenerations[key] ?: 0L) + 1L
    }

    private fun trim(scopeHash: String, protected: File?) {
        val files = filesForScopeHash(scopeHash)
        var total = files.sumOf(File::length)
        val limit = maxBytes().coerceAtLeast(1L)
        if (total <= limit) return

        val cutoff = nowMillis() - ACTIVE_FILE_GRACE_MS
        files.asSequence()
            .filter { (protected == null || it.absolutePath != protected.absolutePath) && it.lastModified() < cutoff }
            .sortedBy(File::lastModified)
            .forEach { candidate ->
                if (total <= limit) return
                val length = candidate.length()
                if (candidate.delete()) total -= length
            }
        if (total > limit) scheduleTrimIfNeeded(scopeHash)
    }

    private fun scheduleTrimIfNeeded(scopeHash: String) {
        if (filesForScopeHash(scopeHash).sumOf(File::length) <= maxBytes().coerceAtLeast(1L)) return
        if (!scheduledTrims.add(scopeHash)) return
        val oldest = filesForScopeHash(scopeHash).minOfOrNull(File::lastModified) ?: run {
            scheduledTrims.remove(scopeHash)
            return
        }
        val delay = (oldest + ACTIVE_FILE_GRACE_MS + 1L - nowMillis()).coerceAtLeast(1L)
        scheduler.schedule(delay) {
            synchronized(lock) {
                scheduledTrims.remove(scopeHash)
                trim(scopeHash, protected = null)
            }
        }
    }

    private fun scheduleTransientCleanup(scopeHash: String) {
        scheduler.schedule(TRANSIENT_MAX_AGE_MS) {
            synchronized(lock) {
                val directory = File(File(root, TRANSIENT_DIR), scopeHash)
                val cutoff = nowMillis() - TRANSIENT_MAX_AGE_MS
                directory.listFiles().orEmpty()
                    .filter { it.isFile && it.name.matches(TRANSIENT_FILE_REGEX) && it.lastModified() <= cutoff }
                    .forEach(File::delete)
            }
        }
    }

    private fun cleanupOwnedPartFiles(directory: File) {
        directory.listFiles().orEmpty()
            .filter { it.isFile && it.name.matches(OWNED_PART_FILE_REGEX) && it.canonicalPath !in activePartPaths }
            .forEach(File::delete)
    }

    private fun tempFile(scope: String, forLink: Boolean = false): File? = synchronized(lock) {
        val directory = scopeDirectory(scope)
        if (!directory.exists() && !directory.mkdirs()) return@synchronized null
        val temporary = if (forLink) {
            File(directory, ".media-" + UUID.randomUUID() + ".part").takeUnless(File::exists)
        } else {
            runCatching { File.createTempFile(".media-", ".part", directory) }.getOrNull()
        }
        temporary?.also { activePartPaths.add(it.canonicalPath) }
    }

    private fun releaseTemporary(file: File): Unit = synchronized(lock) {
        activePartPaths.remove(file.canonicalPath)
        file.delete()
    }

    private fun scopeDirectory(scope: String) = File(root, scopeHash(scope))

    private fun transientScopeDirectory(scope: String) = File(File(root, TRANSIENT_DIR), scopeHash(scope))

    private fun transientFile(scope: String, fileId: String) =
        File(transientScopeDirectory(scope), "open_${fileHash(fileId)}_${UUID.randomUUID()}")

    private fun filesForScopeHash(scopeHash: String): List<File> =
        File(root, scopeHash).listFiles().orEmpty().filter { it.isFile && it.name.matches(FILE_NAME_REGEX) }

    private fun file(scope: String, fileId: String) = File(scopeDirectory(scope), fileHash(fileId))

    private fun atomicMove(source: File, destination: File, replace: Boolean) {
        val options = if (replace) arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        else arrayOf(StandardCopyOption.ATOMIC_MOVE)
        try {
            Files.move(source.toPath(), destination.toPath(), *options)
        } catch (_: AtomicMoveNotSupportedException) {
            if (replace) Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            else Files.move(source.toPath(), destination.toPath())
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 512L * 1024L * 1024L
        const val ACTIVE_FILE_GRACE_MS = 60_000L
        const val TRANSIENT_MAX_AGE_MS = 24L * 60L * 60L * 1000L
        private const val LEGACY_OWNER_FILE = ".legacy-owner"
        private const val TRANSIENT_DIR = "opened_media"
        private val FILE_NAME_REGEX = Regex("[a-f0-9]{64}")
        private val SCOPE_HASH_REGEX = Regex("[a-f0-9]{64}")
        private val LEGACY_FILE_NAME_REGEX = Regex("[A-Za-z0-9_-]+")
        private val OWNED_PART_FILE_REGEX = Regex("(?:\\.media-|auto-|oversize-)[A-Za-z0-9_-]+\\.part")
        private val TRANSIENT_FILE_REGEX = Regex("open_[a-f0-9]{64}_[A-Za-z0-9-]+")
        private val DefaultCacheMaintenanceScheduler = CacheMaintenanceScheduler { delay, task ->
            maintenanceExecutor.schedule(task, delay.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        }
        private val maintenanceExecutor = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "media-cache-maintenance").apply { isDaemon = true }
        }

        fun scopeHash(scopeId: String): String = digest(scopeId)
        private fun fileHash(fileId: String): String = digest(fileId)
        private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
