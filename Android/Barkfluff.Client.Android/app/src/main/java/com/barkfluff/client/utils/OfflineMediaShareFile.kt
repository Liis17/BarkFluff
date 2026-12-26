package com.barkfluff.client.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class OfflineMediaShareCopy internal constructor(
    val file: File,
    val sessionToken: MediaSessionToken,
    internal val temporaryCopy: Boolean = false,
)

/** Creates a scoped, bounded FileProvider copy when a pinned no-backup file leaves the app. */
object OfflineMediaShareFile {
    private const val SHARE_DIR = "media_files/offline_shares"
    private const val MAX_AGE_MS = 24L * 60L * 60L * 1000L
    private const val MAX_FILES = 24
    private const val MAX_COPY_FILE_BYTES = 512L * 1024L * 1024L
    private const val MAX_TOTAL_COPY_BYTES = 1024L * 1024L * 1024L
    private const val GRANT_PREFS = "offline_media_share_grants"
    private const val GRANT_PREFIX = "scope_"
    private const val READ_GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val copyName = Regex("share_[A-Za-z0-9-]+(?:\\.[A-Za-z0-9]{1,10})?")
    private val partName = Regex("\\.share-[A-Za-z0-9-]+\\.part")
    private val scopeName = Regex("[a-f0-9]{64}")
    private val legacyClipboardName = Regex("img_[0-9]+\\.[A-Za-z0-9]{1,10}")
    private val shareLock = Any()
    private val activeTemporaries = mutableSetOf<String>()
    private val cleanupExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "media-share-cleanup").apply { isDaemon = true }
    }

    fun captureSession(scopeId: String?): MediaSessionToken? = MediaSessionGate.capture(scopeId)

    /** Startup cleanup and expiry revocation run away from the application/UI thread. */
    fun initialize(context: Context) {
        val appContext = context.applicationContext
        val root = File(appContext.cacheDir, SHARE_DIR)
        val legacyClipboard = File(appContext.cacheDir, "clipboard")
        cleanupExecutor.execute {
            synchronized(shareLock) {
                cleanupExpiredGrants(appContext, System.currentTimeMillis())
                cleanupRoot(root) { file -> revokeScopedFile(appContext, file.parentFile?.name.orEmpty(), file) }
                cleanupLegacyClipboard(legacyClipboard)
            }
        }
    }

    suspend fun providerFile(
        context: Context,
        source: File,
        fileId: String,
        displayName: String,
        scopeId: String,
        sessionToken: MediaSessionToken,
        forceCopy: Boolean = false,
    ): OfflineMediaShareCopy = withContext(Dispatchers.IO) {
        if (!FileCache.isValidOpenFile(fileId, source, scopeId, sessionToken)) {
            throw CancellationException("Selected media file is no longer available in this session")
        }

        val noBackupRoot = context.noBackupFilesDir.canonicalFile
        val sourcePath = source.canonicalFile
        if (!forceCopy && !sourcePath.toPath().startsWith(noBackupRoot.toPath())) {
            return@withContext OfflineMediaShareCopy(source, sessionToken)
        }
        if (!source.isFile) throw IOException("Saved media file is unavailable")
        if (!isCopySizeAllowed(source.length())) throw IOException("Media is too large to create a temporary share copy")

        createCopy(context, displayName, source.length(), sessionToken) { output ->
            source.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (!MediaSessionGate.isCurrent(sessionToken)) {
                        throw CancellationException("Media session ended while creating share copy")
                    }
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count.toLong() > MAX_COPY_FILE_BYTES - copied) {
                        throw IOException("Media is too large to create a temporary share copy")
                    }
                    output.write(buffer, 0, count)
                    copied += count
                }
            }
        }
    }

    internal suspend fun videoFrame(context: Context, frame: android.graphics.Bitmap, token: MediaSessionToken) =
        withContext(Dispatchers.IO) {
            createCopy(context, "frame.png", frame.byteCount.toLong(), token) { output ->
                if (!frame.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)) {
                    throw IOException("Frame encoding failed")
                }
            }
        }

    private suspend fun createCopy(
        context: Context,
        displayName: String,
        size: Long,
        sessionToken: MediaSessionToken,
        write: suspend (FileOutputStream) -> Unit,
    ): OfflineMediaShareCopy {
        val scopeId = sessionToken.scopeId
        val scopeKey = MediaSessionGate.scopeKey(scopeId)
        val scopeDirectory = File(File(context.applicationContext.cacheDir, SHARE_DIR), scopeKey)
        if (!scopeDirectory.exists() && !scopeDirectory.mkdirs()) {
            throw IOException("Could not create media share cache")
        }
        cleanup(scopeDirectory, onDelete = { revokeScopedFile(context, scopeKey, it) })
        reserveSpace(scopeDirectory, size, context, scopeKey)

        val extension = displayName.substringAfterLast('.', "")
            .takeIf { it.matches(Regex("[A-Za-z0-9]{1,10}")) }
            ?.let { ".$it" }.orEmpty()
        val target = File(scopeDirectory, "share_${UUID.randomUUID()}$extension")
        val temporary = synchronized(shareLock) {
            File.createTempFile(".share-", ".part", scopeDirectory).also {
                activeTemporaries.add(it.canonicalPath)
            }
        }
        return try {
            FileOutputStream(temporary).use { output ->
                write(output)
                currentCoroutineContext().ensureActive()
                output.fd.sync()
            }
            val published = MediaSessionGate.withCurrent(sessionToken) {
                synchronized(shareLock) {
                    moveAtomic(temporary, target)
                    target.setLastModified(System.currentTimeMillis())
                    target
                }
            } ?: throw CancellationException("Media session ended before share copy publication")
            cleanup(scopeDirectory, keep = published) { revokeScopedFile(context, scopeKey, it) }
            cleanupExecutor.schedule(
                { expireCopy(context.applicationContext, scopeKey, published, System.currentTimeMillis()) },
                MAX_AGE_MS,
                TimeUnit.MILLISECONDS,
            )
            OfflineMediaShareCopy(published, sessionToken, temporaryCopy = true)
        } finally {
            synchronized(shareLock) {
                activeTemporaries.remove(temporary.canonicalPath)
                temporary.delete()
            }
        }
    }

    /** URI creation, grant registration, and the caller's grant-bearing action share the gate lock. */
    fun <T> withCurrent(context: Context, copy: OfflineMediaShareCopy, action: (Uri) -> T): T? =
        MediaSessionGate.withCurrent(copy.sessionToken) {
            if (!copy.file.isFile) throw IOException("Selected media file was removed before opening")
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                copy.file,
            )
            val scopeKey = MediaSessionGate.scopeKey(copy.sessionToken.scopeId)
            synchronized(shareLock) { addGrant(context, scopeKey, uri, copy) }
            try {
                action(uri)
            } catch (error: Throwable) {
                synchronized(shareLock) { removeGrant(context, scopeKey, uri, copy.file) }
                revokeUri(context, uri)
                throw error
            }
        }

    /** Logout/revocation revokes every URI registered for this endpoint+user before deleting copies. */
    fun clearScope(context: Context, scopeId: String?): Boolean {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return false
        val appContext = context.applicationContext
        val scopeKey = MediaSessionGate.scopeKey(scope)
        val root = File(appContext.cacheDir, SHARE_DIR)
        synchronized(shareLock) {
            revokeScopeGrants(appContext, scopeKey)
            val directory = File(root, scopeKey)
            directory.listFiles().orEmpty()
                .filter { it.isFile && it.name.matches(copyName) }
                .forEach { revokeUriForFile(appContext, it) }
            return !directory.exists() || directory.deleteRecursively()
        }
    }

    internal fun clearScope(root: File, scopeId: String): Boolean {
        val scope = scopeId.takeIf(String::isNotBlank) ?: return false
        val directory = File(root, MediaSessionGate.scopeKey(scope))
        return !directory.exists() || directory.deleteRecursively()
    }

    internal fun cleanupRoot(root: File, nowMillis: Long = System.currentTimeMillis(), revoke: (File) -> Unit = {}) {
        synchronized(shareLock) {
            root.listFiles().orEmpty()
                .filter { it.isDirectory && it.name.matches(scopeName) }
                .forEach { cleanup(it, nowMillis = nowMillis, onDelete = revoke) }
        }
    }

    internal fun cleanupLegacyClipboard(directory: File) {
        directory.listFiles().orEmpty()
            .filter { it.isFile && it.name.matches(legacyClipboardName) }
            .forEach(File::delete)
        directory.delete()
    }

    internal fun isCopySizeAllowed(sizeBytes: Long): Boolean = sizeBytes in 0L..MAX_COPY_FILE_BYTES

    internal fun revokeScopeGrants(context: Context, scopeKey: String) = synchronized(shareLock) {
        val prefs = grantPreferences(context)
        readGrantEntries(prefs, scopeKey).forEach { entry ->
            decodeGrant(entry)?.let { (uri, _, _) -> revokeUri(context, Uri.parse(uri)) }
        }
        prefs.edit().remove(grantPreferenceKey(scopeKey)).commit()
    }

    internal fun cleanupRootAndRevoke(context: Context, root: File, nowMillis: Long = System.currentTimeMillis()) {
        synchronized(shareLock) {
            cleanupExpiredGrants(context.applicationContext, nowMillis)
            cleanupRoot(root, nowMillis) { file -> revokeScopedFile(context, file.parentFile?.name.orEmpty(), file) }
        }
    }

    private fun cleanupExpiredGrants(context: Context, nowMillis: Long) {
        grantPreferences(context).all.keys
            .filter { it.startsWith(GRANT_PREFIX) }
            .forEach { key ->
                val scopeKey = key.removePrefix(GRANT_PREFIX)
                val prefs = grantPreferences(context)
                val retained = readGrantEntries(prefs, scopeKey).filterTo(mutableSetOf()) { raw ->
                    val (uri, expiresAt, copyName) = decodeGrant(raw) ?: return@filterTo false
                    if (expiresAt > 0L && nowMillis >= expiresAt) {
                        revokeUri(context, Uri.parse(uri))
                        copyName?.takeIf { it.matches(this.copyName) }?.let { File(File(File(context.cacheDir, SHARE_DIR), scopeKey), it).delete() }
                        false
                    } else true
                }
                if (retained.isEmpty()) prefs.edit().remove(key).commit()
                else prefs.edit().putStringSet(key, retained).commit()
            }
    }

    private fun addGrant(context: Context, scopeKey: String, uri: Uri, copy: OfflineMediaShareCopy) {
        val expiresAt = if (copy.temporaryCopy) copy.file.lastModified() + MAX_AGE_MS else 0L
        val name = copy.file.name.takeIf { copy.temporaryCopy && it.matches(copyName) }.orEmpty()
        val encoded = encodeGrant(uri.toString(), expiresAt, name)
        val prefs = grantPreferences(context)
        val entries = readGrantEntries(prefs, scopeKey)
        entries += encoded
        prefs.edit().putStringSet(grantPreferenceKey(scopeKey), entries).commit()
    }

    private fun removeGrant(context: Context, scopeKey: String, uri: Uri, file: File) {
        val prefs = grantPreferences(context)
        val entries = readGrantEntries(prefs, scopeKey)
        val fileName = file.name
        entries.removeAll { raw ->
            val (savedUri, _, savedName) = decodeGrant(raw) ?: return@removeAll false
            savedUri == uri.toString() && (savedName.isNullOrBlank() || savedName == fileName)
        }
        if (entries.isEmpty()) prefs.edit().remove(grantPreferenceKey(scopeKey)).commit()
        else prefs.edit().putStringSet(grantPreferenceKey(scopeKey), entries).commit()
    }

    private fun revokeScopedFile(context: Context, scopeKey: String, file: File) {
        val prefs = grantPreferences(context)
        val entries = readGrantEntries(prefs, scopeKey)
        entries.filter { raw -> decodeGrant(raw)?.third == file.name }.forEach { raw ->
            decodeGrant(raw)?.first?.let { revokeUri(context, Uri.parse(it)) }
        }
        entries.removeAll { raw -> decodeGrant(raw)?.third == file.name }
        if (entries.isEmpty()) prefs.edit().remove(grantPreferenceKey(scopeKey)).commit()
        else prefs.edit().putStringSet(grantPreferenceKey(scopeKey), entries).commit()
        revokeUriForFile(context, file)
    }

    private fun revokeUriForFile(context: Context, file: File) {
        runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()?.let { revokeUri(context, it) }
    }

    private fun revokeUri(context: Context, uri: Uri) {
        runCatching { context.revokeUriPermission(uri, READ_GRANT) }
    }

    private fun grantPreferences(context: Context) =
        context.getSharedPreferences(GRANT_PREFS, Context.MODE_PRIVATE)

    private fun grantPreferenceKey(scopeKey: String) = "$GRANT_PREFIX$scopeKey"

    private fun readGrantEntries(
        prefs: android.content.SharedPreferences,
        scopeKey: String,
    ): MutableSet<String> = prefs.getStringSet(grantPreferenceKey(scopeKey), null)?.toMutableSet() ?: mutableSetOf()

    private fun encodeGrant(uri: String, expiresAt: Long, name: String): String = "$expiresAt\t$name\t$uri"

    private fun decodeGrant(value: String): Triple<String, Long, String?>? {
        val parts = value.split('\t', limit = 3)
        if (parts.size != 3) return null
        val expiresAt = parts[0].toLongOrNull() ?: return null
        return Triple(parts[2], expiresAt, parts[1].takeIf(String::isNotBlank))
    }

    private fun expireCopy(context: Context, scopeKey: String, file: File, nowMillis: Long) {
        synchronized(shareLock) {
            if (!file.exists()) {
                revokeScopedFile(context, scopeKey, file)
                return
            }
            val expiresAt = file.lastModified() + MAX_AGE_MS
            if (nowMillis < expiresAt) {
                cleanupExecutor.schedule(
                    { expireCopy(context, scopeKey, file, System.currentTimeMillis()) },
                    expiresAt - nowMillis,
                    TimeUnit.MILLISECONDS,
                )
                return
            }
            revokeScopedFile(context, scopeKey, file)
            file.delete()
        }
    }

    private fun cleanup(
        directory: File,
        nowMillis: Long = System.currentTimeMillis(),
        keep: File? = null,
        onDelete: (File) -> Unit = {},
    ) = synchronized(shareLock) {
        directory.listFiles().orEmpty()
            .filter { it.isFile && it.name.matches(partName) && it.canonicalPath !in activeTemporaries }
            .forEach(File::delete)
        val copies = directory.listFiles().orEmpty()
            .filter { it.isFile && it.name.matches(copyName) }
        copies.filter { it != keep && nowMillis - it.lastModified() > MAX_AGE_MS }.forEach {
            onDelete(it)
            it.delete()
        }
        trim(directory, keep, onDelete)
    }

    private fun reserveSpace(directory: File, incomingBytes: Long, context: Context, scopeKey: String) = synchronized(shareLock) {
        if (!isCopySizeAllowed(incomingBytes) || incomingBytes > MAX_TOTAL_COPY_BYTES) {
            throw IOException("Media is too large to create a temporary share copy")
        }
        val copies = directory.listFiles().orEmpty()
            .filter { it.isFile && it.name.matches(copyName) }
            .sortedBy(File::lastModified)
            .toMutableList()
        var total = copies.sumOf(File::length)
        while ((copies.size >= MAX_FILES || total + incomingBytes > MAX_TOTAL_COPY_BYTES) && copies.isNotEmpty()) {
            val removed = copies.removeAt(0)
            val length = removed.length()
            revokeScopedFile(context, scopeKey, removed)
            if (removed.delete()) total -= length
        }
        if (copies.size >= MAX_FILES || total + incomingBytes > MAX_TOTAL_COPY_BYTES) {
            throw IOException("Temporary media share cache is full")
        }
    }

    private fun trim(directory: File, keep: File?, onDelete: (File) -> Unit) = synchronized(shareLock) {
        val copies = directory.listFiles().orEmpty()
            .filter { it.isFile && it.name.matches(copyName) }
            .sortedBy(File::lastModified)
            .toMutableList()
        var total = copies.sumOf(File::length)
        while (copies.size > MAX_FILES || total > MAX_TOTAL_COPY_BYTES) {
            val candidate = copies.firstOrNull { it != keep } ?: return
            copies.remove(candidate)
            val length = candidate.length()
            onDelete(candidate)
            if (candidate.delete()) total -= length
        }
    }

    private fun moveAtomic(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath())
        }
    }
}
