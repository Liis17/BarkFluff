package com.barkfluff.client.notifications

import android.graphics.Bitmap
import android.util.Log
import barkfluff.shared.Shared
import coil.request.ImageRequest
import com.barkfluff.client.R
import com.barkfluff.client.calls.CallTelecomManager
import com.barkfluff.client.calls.IncomingCallPrefetch
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.PushRegistration
import com.barkfluff.client.data.PushTrust
import com.barkfluff.client.data.notificationDismissal
import com.barkfluff.client.utils.FirebaseTokenHelper
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.data.OpenChatManager
import com.barkfluff.client.grpc.RealtimeSideEffects
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.utils.AvatarLoader
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal suspend fun dispatchEncryptedMarker(
    data: Map<String, String>, effects: RealtimeSideEffects, expectedScopeId: String? = null
): Boolean {
    val senderUserId = data["sender_user_id"]?.toLongOrNull()?.takeIf { it > 0 } ?: return false
    return when (data["type"]) {
        "new_private_message" -> {
            val chatId = data["private_chat_id"]?.takeIf(String::isNotBlank) ?: return false
            val eventId = data["event_id"]?.toLongOrNull()?.takeIf { it > 0 } ?: return false
            effects.showPrivateMessageNotification(chatId, eventId, senderUserId, expectedScopeId)
            true
        }
        "new_secret_message" -> {
            val eventId = runCatching { UUID.fromString(data["event_id"]).toString() }.getOrNull() ?: return false
            val senderDeviceId = runCatching { UUID.fromString(data["sender_device_id"]).toString() }.getOrNull() ?: return false
            effects.showSecretMessageNotification(eventId, senderUserId, senderDeviceId, expectedScopeId)
            true
        }
        else -> false
    }
}

internal fun Map<String, String>.notificationPreview(
    scopeId: String, chatId: String, messageId: Long, sentTime: Long, fallbackName: String,
): RegularNotificationInput? {
    val sender = get("sender_name")?.takeIf(String::isNotBlank)
    val group = get("is_group_chat").toBoolean()
    val title = if (group) get("chat_title")?.takeIf(String::isNotBlank) else sender
    val sentAt = pushSentAtMillis(this, sentTime) ?: return null
    return RegularNotificationInput(
        scopeId = scopeId, chatId = chatId, messageId = messageId,
        senderId = get("sender_id")?.toLongOrNull() ?: 0L,
        senderName = sender ?: fallbackName,
        chatTitle = title.orEmpty(), isGroupChat = group,
        timestampMillis = sentAt, text = get("message_text").orEmpty(),
        attachmentKind = notificationAttachmentKind(Shared.MessageAttachmentType.forNumber(
            get("content_type")?.toIntOrNull() ?: 0)),
        attachmentCount = get("attachment_count")?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
        senderNameIsFallback = sender == null, chatTitleIsFallback = title == null,
        contentIsComplete = false,
        historyRevision = get("history_revision")?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
        editedAtMillis = get("edited_at")?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
        fileId = get("file_id").orEmpty(), previewFileId = get("preview_file_id").orEmpty(),
        originServer = get("origin_server").orEmpty(),
        attachmentSize = get("attachment_size")?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
    ).takeIf { get("type") != "message_edited" || it.historyRevision > 0 || it.editedAtMillis > 0 }
}

@AndroidEntryPoint
class BarkFluffFirebaseMessagingService : FirebaseMessagingService() {

    @javax.inject.Inject lateinit var notificationSync: NotificationSync
    @javax.inject.Inject lateinit var audioPlayback: com.barkfluff.client.audio.AudioPlayback
    @javax.inject.Inject lateinit var userProfileGateway: UserProfileGateway
    @javax.inject.Inject lateinit var realtimeSideEffects: RealtimeSideEffects
    @javax.inject.Inject lateinit var chatCacheRepository: ChatCacheRepository

    companion object {
        private const val TAG = "BarkFluffFCM"

        // Сколько ждём аватар звонящего перед показом звонка
        private const val AVATAR_PREFETCH_TIMEOUT_MS = 2500L

        // onMessageReceived must finish within 20 s. The timeout cancels at suspension points only, so a cold
        // SQLCipher open can still run past it; the notification is already shown by then.
        private const val PUSH_CACHE_WRITE_TIMEOUT_MS = 3000L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        runBlocking {
            withTimeoutOrNull(8_000) {
                FirebaseTokenHelper.onNewToken(applicationContext, userProfileGateway, token)
            }
        }
    }

    override fun onDeletedMessages() {
        val registration = PushRegistration.current(GlobalParam(applicationContext)) ?: return
        if (!NotificationSyncWorker.enqueue(applicationContext, registration.id)) notificationSync.request()
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val params = GlobalParam(applicationContext)
        val registration = PushRegistration.current(params) ?: return
        val trust = registration.trust(data)
        if (trust == PushTrust.REJECT || !registration.isCurrent(params)) return
        val scopeId = registration.owner.scopeId
        val type = data["type"] ?: "new_message"
        when (type) {
            "incoming_call" -> {
                if (trust == PushTrust.ACCEPT) handleIncomingCall(data, registration)
                return
            }
            "dismiss_call" -> {
                val callId = data["call_id"]?.takeIf(String::isNotBlank) ?: return
                if (trust == PushTrust.ACCEPT && registration.isCurrent(params)) {
                    NotificationHelper.dismissCall(applicationContext, callId)
                }
                return
            }
            "private_chat_invite" -> {
                if (trust == PushTrust.ACCEPT) handlePrivateChatInvite(data, registration)
                return
            }
            "new_private_message", "new_secret_message" -> {
                if (trust == PushTrust.ACCEPT) serviceScope.launch {
                    if (registration.isCurrent(params)) dispatchEncryptedMarker(data, realtimeSideEffects, scopeId)
                }
                return
            }
            "new_message", "dismiss_chat_notifications", "message_edited", "message_deleted", "chat_hidden" -> Unit
            else -> return
        }

        val chatId = data["chat_id"]?.takeIf(String::isNotBlank) ?: return
        if (trust == PushTrust.VERIFY && type != "new_message") {
            // Never apply a previous account's dismissal, edit or hide to the new one.
            notificationSync.request()
            return
        }
        when (type) {
            "dismiss_chat_notifications" -> {
                val dismissal = notificationDismissal(data)
                if (dismissal.ids.isNotEmpty()) {
                    NotificationCoordinator.read(applicationContext, scopeId, chatId, dismissal.ids)
                    NotificationCoordinator.flush(applicationContext, scopeId)
                }
                if (dismissal.reconcile) notificationSync.request()
                return
            }
            "chat_hidden" -> {
                val boundary = data["hidden_at"]?.toLongOrNull()?.takeIf { it > 0 } ?: return notificationSync.request()
                // Both kinds of hide have a server boundary. Even a wipe must keep later messages.
                NotificationCoordinator.hidden(applicationContext, scopeId, chatId, boundary)
                NotificationCoordinator.flush(applicationContext, scopeId)
                if (data["content_wiped"].toBoolean()) notificationSync.request()
                return
            }
        }
        val messageId = data["message_id"]?.toLongOrNull()?.takeIf { it > 0 } ?: return
        if (type == "message_deleted") {
            NotificationCoordinator.deleted(applicationContext, scopeId, chatId, messageId)
            NotificationCoordinator.flush(applicationContext, scopeId)
            updateCache(registration) { chatCacheRepository.deleteMessage(it, chatId, messageId) }
            return
        }
        if (type == "message_edited") {
            val edit = data.notificationPreview(scopeId, chatId, messageId, remoteMessage.sentTime,
                getString(R.string.notification_unknown_sender)) ?: return
            NotificationCoordinator.edited(applicationContext, edit)
            NotificationCoordinator.flush(applicationContext, scopeId)
            return
        }

        val senderId = data["sender_id"]?.toLongOrNull() ?: return
        if (senderId < 0 || senderId == registration.owner.userId) return
        val confirmed = if (trust == PushTrust.VERIFY) {
            runBlocking {
                notificationSync.verifyLegacy(registration, chatId, messageId, senderId)
            } ?: return
        } else null
        if (!registration.isCurrent(params)) return
        val input = confirmed?.notificationInput(applicationContext, scopeId, chatId)
            ?: data.notificationPreview(scopeId, chatId, messageId, remoteMessage.sentTime,
                getString(R.string.notification_unknown_sender)) ?: return
        try {
            if (params.notificationsEnabled && !OpenChatManager.isOpen(chatId) && chatId !in params.mutedChatIds) {
                NotificationCoordinator.incoming(applicationContext, input, fromPush = true)
                if (confirmed == null) enrichPush(input, data, registration)
            }
        } finally {
            // Still warm muted chats. A verified legacy message must use only server content.
            val cacheable = confirmed?.asPushPreview()
                ?: pushedMessageForCache(data, registration.owner.userId, remoteMessage.sentTime)
            if (cacheable != null) updateCache(registration) {
                chatCacheRepository.saveMessageIfAbsent(it, chatId, cacheable)
            }
        }
    }

    private fun updateCache(registration: PushRegistration, action: suspend (CacheScope) -> Unit) {
        runCatching {
            runBlocking {
                withTimeoutOrNull(PUSH_CACHE_WRITE_TIMEOUT_MS) {
                    if (registration.isCurrent(GlobalParam(applicationContext))) action(CacheScope(registration.owner.scopeId))
                }
            }
        }.onFailure { Log.w(TAG, "Push cache update failed: ${it.javaClass.simpleName}") }
    }

    private fun enrichPush(input: RegularNotificationInput, data: Map<String, String>, registration: PushRegistration) {
        val avatar = data["avatar_url"]
        val chatAvatar = data["chat_avatar_url"]
        if (avatar.isNullOrBlank() && chatAvatar.isNullOrBlank()) return
        serviceScope.launch {
            val params = GlobalParam(applicationContext)
            if (!registration.isCurrent(params)) return@launch
            val senderBitmap = loadBitmapFromUrl(avatar)
            val chatBitmap = if (input.isGroupChat) loadBitmapFromUrl(chatAvatar) else senderBitmap
            if (registration.isCurrent(params)) {
                NotificationCoordinator.enrich(applicationContext, input, senderBitmap, chatBitmap)
            }
        }
    }

    private fun handlePrivateChatInvite(data: Map<String, String>, registration: PushRegistration) {
        val chatId = data["chat_id"]
        if (chatId.isNullOrBlank()) {
            Log.w(TAG, "private_chat_invite без chat_id, пропускаем")
            return
        }
        val inviterName = data["inviter_name"]?.takeIf { it.isNotBlank() } ?: "BarkFluff"
        val avatarUrl = data["avatar_url"]?.takeIf { it.isNotBlank() }

        serviceScope.launch {
            if (!registration.isCurrent(GlobalParam(applicationContext))) return@launch
            val avatarBitmap = loadBitmapFromUrl(avatarUrl)
            withContext(Dispatchers.Main) {
                if (!registration.isCurrent(GlobalParam(applicationContext))) return@withContext
                NotificationHelper.showPrivateInviteNotification(
                    context = applicationContext,
                    inviterName = inviterName,
                    chatId = chatId,
                    avatarBitmap = avatarBitmap
                )
            }
        }
    }

    private fun handleIncomingCall(data: Map<String, String>, registration: PushRegistration) {
        val callId = data["call_id"]
        if (callId.isNullOrBlank()) {
            Log.w(TAG, "incoming_call без call_id, пропускаем")
            return
        }

        val rawMediaType = data["media_type"].orEmpty()
        val mediaType = if (rawMediaType.equals("2") || rawMediaType.contains("VIDEO", ignoreCase = true)) {
            "video"
        } else {
            "audio"
        }
        val callerName = data["caller_name"]?.takeIf { it.isNotBlank() }
            ?: data["chat_title"]?.takeIf { it.isNotBlank() }
            ?: applicationContext.getString(R.string.app_name)

        val callerUserId = data["caller_user_id"]?.toLongOrNull() ?: 0L
        val chatId = data["chat_id"].orEmpty()
        val chatTitle = data["chat_title"].orEmpty()
        val avatarUrl = data["avatar_url"]?.takeIf { it.isNotBlank() }

        serviceScope.launch {
            val params = GlobalParam(applicationContext)
            if (!registration.isCurrent(params)) return@launch
            // Аватар готовим до показа звонка: при убитом приложении процесс поднимает FCM,
            // gRPC-клиентов ещё нет, и звонок успевал показаться только с инициалами.
            val prefetched = withTimeoutOrNull(AVATAR_PREFETCH_TIMEOUT_MS) {
                IncomingCallPrefetch.prepareAvatar(applicationContext, callId, callerUserId, avatarUrl)
            }
            if (prefetched == null) {
                Log.w(TAG, "incoming_call: аватар не готов за ${AVATAR_PREFETCH_TIMEOUT_MS}мс, показываем с инициалами")
            }

            withContext(Dispatchers.Main) {
                if (!registration.isCurrent(params)) {
                    IncomingCallPrefetch.clear(callId)
                    return@withContext
                }
                audioPlayback.pause()
                CallTelecomManager.reportIncomingCall(
                    context = applicationContext,
                    callId = callId,
                    callerName = callerName,
                    mediaType = mediaType,
                    callerUserId = callerUserId,
                    chatId = chatId,
                    chatTitle = chatTitle
                )

                if (!registration.isCurrent(params)) return@withContext
                NotificationHelper.showIncomingCallNotification(
                    context = applicationContext,
                    callId = callId,
                    callerName = callerName,
                    mediaType = mediaType,
                    callerUserId = callerUserId,
                    chatId = chatId,
                    chatTitle = chatTitle
                )
            }
        }
    }

    /**
     * Загружает Bitmap из URL с использованием Coil.
     */
    private suspend fun loadBitmapFromUrl(url: String?): Bitmap? {
        if (url.isNullOrBlank()) return null

        return try {
            val imageLoader = AvatarLoader.getImageLoader(applicationContext)
            val request = ImageRequest.Builder(applicationContext)
                .data(url)
                .memoryCacheKey(url)
                .diskCacheKey(url)
                .size(512) // Ограничиваем размер для уведомлений
                .build()

            val result = imageLoader.execute(request)
            (result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
        } catch (e: Exception) {
            Log.w(TAG, "Avatar loading failed: ${e.javaClass.simpleName}")
            null
        }
    }
}
