package com.barkfluff.client.notifications

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.media.AutoDownloadNetworkState
import com.barkfluff.client.grpc.MediaHttpTransport
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.MediaSessionToken
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object NotificationMedia {
    data class Preview(val uri: Uri?, val mimeType: String?, val durationMillis: Long)

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun fileMediaGateway(): FileMediaGateway
        fun mediaHttpTransport(): MediaHttpTransport
        fun autoDownloadNetworkState(): AutoDownloadNetworkState
    }

    private val permits = Semaphore(2)
    private val store = NotificationMediaStore(SystemClock::elapsedRealtime)
    private val expiry by lazy { Handler(Looper.getMainLooper()) }

    suspend fun load(context: Context, input: RegularNotificationInput): Preview? {
        val attachment = NotificationAttachment.from(input) ?: return null
        val app = context.applicationContext
        val chatId = input.chatId
        val uri = "content://${app.packageName}.notification-media/${UUID.randomUUID()}"
        store.begin(uri, input.scopeId, chatId)
        var delivered = false
        try {
            val preview = withContext(Dispatchers.IO) {
                permits.withPermit {
                    val session = MediaSessionGate.capture(input.scopeId) ?: return@withPermit null
                    val canRead = { allowed(app, session, chatId) }
                    if (!store.pending(uri) || !canRead()) return@withPermit null
                    val data = attachment.cached(app, session.scopeId)
                        ?: download(app, attachment) { store.pending(uri) && canRead() }
                        ?: return@withPermit null
                    currentCoroutineContext().ensureActive()
                    if (!store.pending(uri) || !canRead()) return@withPermit null
                    if (data.mimeType == null) {
                        store.remove(uri)
                        return@withPermit Preview(null, null, data.durationMillis)
                    }
                    store.publish(uri, data, canRead)?.let { revokeGrant(app, it) }
                    if (store.get(uri) == null) return@withPermit null
                    expiry.postDelayed({ discard(app, uri) }, NotificationMediaStore.LIFETIME_MILLIS)
                    Preview(Uri.parse(uri), data.mimeType, data.durationMillis)
                }
            }
            delivered = preview != null
            return preview
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        } finally {
            if (!delivered) discard(app, uri)
        }
    }

    fun revoke(context: Context, scopeId: String, chatId: String? = null) {
        store.revoke(scopeId, chatId).forEach { revokeGrant(context, it) }
    }

    internal fun lookup(context: Context, uri: Uri): NotificationMediaData? {
        val key = uri.toString()
        return store.get(key) ?: run {
            discard(context, key)
            null
        }
    }

    private fun allowed(app: Context, session: MediaSessionToken, chatId: String): Boolean = runCatching {
        val global = GlobalParam(app)
        MediaSessionGate.isCurrent(session) && global.notificationsEnabled && chatId !in global.mutedChatIds &&
            !AppLockGate.shouldHideMessageText(app) && !AppLockGate.isContentLocked(app)
    }.getOrDefault(false)

    internal fun discard(context: Context, uri: String) {
        if (store.remove(uri)) revokeGrant(context, uri)
    }

    private fun revokeGrant(context: Context, uri: String) {
        // Android grants notification readers access through Message.setData. Never grant a prefix.
        runCatching { context.revokeUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private suspend fun download(
        app: Context,
        attachment: NotificationAttachment,
        current: () -> Boolean,
    ): NotificationMediaData? {
        val previewId = attachment.remotePreviewId ?: return null
        val dependencies = EntryPointAccessors.fromApplication(app, Dependencies::class.java)
        fun mayStart() = current() && attachment.mayDownload(
            GlobalParam(app).autoDownloadSettings,
            dependencies.autoDownloadNetworkState().network.value,
        )
        if (!mayStart()) return null
        return withTimeoutOrNull(4_000L) {
            val url = dependencies.fileMediaGateway().downloadUrl(previewId, attachment.origin).getOrNull()
                ?: return@withTimeoutOrNull null
            currentCoroutineContext().ensureActive()
            if (!mayStart()) return@withTimeoutOrNull null
            val connection = dependencies.mediaHttpTransport().openConnection(url)
            val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    connection.disconnect()
                }
            }
            try {
                connection.connectTimeout = 2_000
                connection.readTimeout = 2_000
                connection.instanceFollowRedirects = false
                if (connection.responseCode != 200) return@withTimeoutOrNull null
                val length = connection.contentLengthLong
                val bytes = connection.inputStream.use { readPreviewBytes(it, length) } ?: return@withTimeoutOrNull null
                currentCoroutineContext().ensureActive()
                if (mayStart()) decodeNotificationImage(bytes) else null
            } finally {
                cancellation.cancel()
            }
        }
    }
}
