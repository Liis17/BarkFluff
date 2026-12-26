package com.barkfluff.client.notifications

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileNotFoundException

/** Only exact MessagingStyle data URIs are readable. Never expose a path into the app's caches. */
class NotificationMediaProvider : ContentProvider() {
    private val reader by lazy {
        Handler(HandlerThread("NotificationMedia").apply { start() }.looper)
    }

    override fun onCreate() = true

    override fun getType(uri: Uri): String? = context?.let { NotificationMedia.lookup(it, uri)?.mimeType }
    override fun getTypeAnonymous(uri: Uri): String? = null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = context ?: throw FileNotFoundException()
        if (mode != "r" || NotificationMedia.lookup(app, uri) == null) throw FileNotFoundException()
        // Keep the descriptor seekable for audio. Re-check the lease even for an already open FD.
        val callback = object : ProxyFileDescriptorCallback() {
            private fun bytes() = NotificationMedia.lookup(app, uri)?.bytes
                ?: throw ErrnoException("read", OsConstants.EACCES)

            override fun onGetSize() = bytes().size.toLong()

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                val source = bytes()
                if (offset < 0 || offset >= source.size) return 0
                val start = offset.toInt()
                val count = minOf(size, data.size, source.size - start)
                source.copyInto(data, 0, start, start + count)
                return count
            }

            override fun onRelease() = Unit
        }
        return try {
            val storage = app.getSystemService(StorageManager::class.java) ?: throw FileNotFoundException()
            storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, reader)
        } catch (_: Exception) {
            NotificationMedia.discard(app, uri.toString())
            throw FileNotFoundException()
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
