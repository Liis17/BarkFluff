package com.barkfluff.client.notifications

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.barkfluff.client.MainActivity
import com.barkfluff.client.R
import com.barkfluff.client.calls.CallActionReceiver
import com.barkfluff.client.calls.CallActivity
import com.barkfluff.client.calls.CallExtras
import com.barkfluff.client.calls.CallTelecomRegistry
import com.barkfluff.client.calls.IncomingCallActivity
import com.barkfluff.client.calls.IncomingCallPrefetch
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.utils.MarkdownRenderer
import java.util.Locale

object NotificationHelper {

    private const val TAG = "NotificationHelper"

    private const val DEDUP_MAX_SIZE = 100
    private const val DEDUP_PREFS = "message_notification_events"

    // Пул активных уведомлений — chatId'ы у которых сейчас висит уведомление в шторке
    val activeNotificationChats: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    private var incomingCallRingtone: Ringtone? = null
    private var ringingCallId: String? = null
    // Группа
    private const val GROUP_ID = "barkfluff"
    private const val GROUP_NAME = "BarkFluff"

    // Канал: Личные сообщения
    const val CHANNEL_CHAT_MESSAGES = "chat_messages"

    // Канал: Входящие звонки (отдельный ID, чтобы старые silent-настройки calls не гасили heads-up)
    const val CHANNEL_INCOMING_CALLS = "incoming_calls_v2"

    // Канал: Звонки
    const val CHANNEL_CALLS = "calls"

    // Канал: Системные
    const val CHANNEL_SYSTEM = "system"

    // Канал: Прочее
    const val CHANNEL_OTHER = "other"

    const val EXTRA_CHAT_ID = "extra_chat_id"
    const val EXTRA_MESSAGE_ID = "extra_message_id"
    const val EXTRA_IS_PRIVATE_CHAT = "extra_is_private_chat"
    const val EXTRA_SCOPE_ID = "extra_notification_scope"
    const val EXTRA_KIND = "extra_notification_kind"
    const val EXTRA_EVENT_ID = "extra_notification_event"
    const val EXTRA_THREAD_ID = "extra_notification_thread"
    const val EXTRA_OPEN_CHAT_LIST = "extra_notification_open_chat_list"
    const val EXTRA_SERVER_MESSAGE_ID = "extra_notification_server_message_id"
    const val EXTRA_MESSAGING_HISTORY = "extra_notification_messaging_history"
    const val EXTRA_RECEIVED_CUTOFF = "extra_notification_received_cutoff"
    const val EXTRA_GROUP_CHAT = "extra_notification_group_chat"
    const val EXTRA_CHAT_TITLE = "extra_notification_chat_title"
    const val EXTRA_SENDER_ID = "extra_notification_sender_id"
    const val EXTRA_OPERATION_ID = "extra_notification_operation_id"
    const val EXTRA_REPLY_STATUS = "extra_notification_reply_status"
    const val EXTRA_REPLY_BODY = "extra_notification_reply_body"
    const val EXTRA_SENDER_NAME_FALLBACK = "extra_notification_sender_name_fallback"
    const val EXTRA_CHAT_TITLE_FALLBACK = "extra_notification_chat_title_fallback"
    const val EXTRA_CONTENT_COMPLETE = "extra_notification_content_complete"
    const val EXTRA_CARD_GENERATION = "extra_notification_card_generation"
    internal const val EXTRA_MESSAGE_GENERATION = "extra_notification_message_generation"
    const val KIND_REGULAR = "regular"
    internal const val KIND_SUMMARY = "regular_summary"
    private const val IMMUTABLE = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    const val KIND_PRIVATE = "private"
    const val KIND_SECRET = "secret"
    const val ACTION_MARK_AS_READ = "com.barkfluff.client.ACTION_MARK_AS_READ"
    const val ACTION_REPLY = "com.barkfluff.client.ACTION_NOTIFICATION_REPLY"
    const val ACTION_HIDE = "com.barkfluff.client.ACTION_NOTIFICATION_HIDE"
    const val ACTION_DISMISSED = "com.barkfluff.client.ACTION_NOTIFICATION_DISMISSED"
    const val REPLY_INPUT_KEY = "notification_reply_text"
    internal const val ACTION_PENDING_UNLOCK = "com.barkfluff.client.ACTION_PENDING_UNLOCK"
    private const val PENDING_ACTION_NOTIFICATION_TAG = "app-lock-pending-action"

    // A receiver can start the process before an AppCompat Activity applies the saved locale.
    internal fun localizedContext(context: Context): Context {
        val language = GlobalParam(context).appLanguage
        if (language !in setOf(GlobalParam.LANGUAGE_RU, GlobalParam.LANGUAGE_EN,
                GlobalParam.LANGUAGE_DE, GlobalParam.LANGUAGE_ES, GlobalParam.LANGUAGE_ZH)) return context
        val configuration = Configuration(context.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(language))
        return context.createConfigurationContext(configuration)
    }

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java)

            // Удаляем старый канал, если есть
            manager.deleteNotificationChannel("messages")

            // Группа
            manager.createNotificationChannelGroup(
                NotificationChannelGroup(GROUP_ID, GROUP_NAME)
            )

            val chatChannel = NotificationChannel(
                CHANNEL_CHAT_MESSAGES,
                context.getString(R.string.notification_channel_messages_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notification_channel_messages_description)
                group = GROUP_ID
                enableVibration(true)
                setShowBadge(true)
            }

            val incomingCallsChannel = NotificationChannel(
                CHANNEL_INCOMING_CALLS,
                context.getString(R.string.notification_channel_incoming_calls_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notification_channel_incoming_calls_description)
                group = GROUP_ID
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 600, 600, 600)
                setShowBadge(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }

            val callsChannel = NotificationChannel(
                CHANNEL_CALLS,
                context.getString(R.string.notification_channel_calls_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.notification_channel_calls_description)
                group = GROUP_ID
                enableVibration(true)
                setShowBadge(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }

            val systemChannel = NotificationChannel(
                CHANNEL_SYSTEM,
                context.getString(R.string.notification_channel_system_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notification_channel_system_description)
                group = GROUP_ID
                setShowBadge(false)
            }

            val otherChannel = NotificationChannel(
                CHANNEL_OTHER,
                context.getString(R.string.notification_channel_other_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notification_channel_other_description)
                group = GROUP_ID
                setShowBadge(false)
            }

            manager.createNotificationChannels(listOf(chatChannel, incomingCallsChannel, callsChannel, systemChannel, otherChannel))
            Log.d(TAG, "Notification channels created")
        }
    }

    fun showMessageNotification(
        context: Context,
        senderName: String,
        messageText: String,
        avatarBitmap: Bitmap?,
        chatId: String,
        messageId: Long = 0,
        imageBitmap: Bitmap? = null,
        expectedScopeId: String? = CacheScope.from(GlobalParam(context))?.id
    ) {
        val scopeId = expectedScopeId ?: return
        showRegularMessageNotification(
            context,
            RegularNotificationInput(
                scopeId = scopeId,
                chatId = chatId,
                messageId = messageId,
                senderId = 0,
                senderName = senderName,
                chatTitle = senderName,
                isGroupChat = false,
                timestampMillis = System.currentTimeMillis(),
                text = messageText,
                attachmentKind = if (imageBitmap != null) "image" else "",
                contentIsComplete = true,
            ),
            senderAvatarBitmap = avatarBitmap,
            chatAvatarBitmap = avatarBitmap,
        )
    }

    fun showRegularMessageNotification(
        context: Context,
        input: RegularNotificationInput,
        senderAvatarBitmap: Bitmap? = null,
        chatAvatarBitmap: Bitmap? = null,
    ) {
        NotificationCoordinator.post(context, input, senderAvatarBitmap, chatAvatarBitmap)
    }

    internal fun render(
        context: Context,
        card: NotificationCard,
        grouped: Boolean,
        alert: Boolean,
        senderAvatar: Bitmap?,
        chatAvatar: Bitmap?,
        preview: NotificationMedia.Preview?,
        error: Int? = null,
    ) {
        val scope = card.scopeId
        if (CacheScope.from(GlobalParam(context))?.id != scope) return
        val chat = card.chatId
        val identity = scopedChatKey(scope, chat)
        val strings = localizedContext(context)
        val hide = AppLockGate.shouldHideMessageText(context)
        val input = card.history.lastOrNull { it.operation.isEmpty() }?.input
        val chatInfo = card.history.lastOrNull { it.operation.isEmpty() && !it.input.chatTitleIsFallback }?.input ?: input
        val isGroup = chatInfo?.isGroupChat == true
        val title = if (hide) "" else chatInfo?.chatTitle.orEmpty().ifBlank {
            if (isGroup) strings.getString(R.string.notification_group_chat)
            else input?.senderName.orEmpty().ifBlank { strings.getString(R.string.app_name) }
        }
        val target = MessageNotificationTarget(scope, KIND_REGULAR, chat, card.cutoff.toString(), generation = card.generation)
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtras(metadata(target))
            data = actionUri(target, Intent.ACTION_VIEW)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val builder = NotificationCompat.Builder(strings, CHANNEL_CHAT_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(context.resources.getColor(R.color.primary, null))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setNumber(if (hide) 0 else card.incomingCount)
            .setOnlyAlertOnce(!alert)
            .setContentIntent(PendingIntent.getActivity(context, 0, contentIntent, IMMUTABLE))
            .setDeleteIntent(dismissPendingIntent(context, target, card.generation))
            .addExtras(metadata(target, title, !hide && isGroup))
        if (grouped && !hide) builder.setGroup(groupKey(scope))
        // setSilent synthesizes a group named "silent" on API 26+. Updating an existing
        // standalone card needs only FLAG_ONLY_ALERT_ONCE, including the 2 -> 1 transition.
        if (!alert && ((grouped && !hide) || context.getSystemService(NotificationManager::class.java)
                .activeNotifications.none { it.tag == regularTag(scope, chat) })) builder.setSilent(true)
        if (hide) {
            builder.setContentTitle(strings.getString(R.string.app_name))
                .setContentText(strings.getString(R.string.app_lock_notification_hidden))
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setAllowSystemGeneratedContextualActions(false)
        } else {
            val latest = card.history.indexOfLast { it.operation.isEmpty() }
            val messages = card.history.mapIndexed { index, line ->
                message(strings, line, if (index == latest) senderAvatar else null, index == latest,
                    preview.takeIf { line === card.attachment })
            }
            val style = NotificationCompat.MessagingStyle(
                Person.Builder().setName(strings.getString(R.string.notification_me)).build()
            ).setGroupConversation(isGroup)
            if (isGroup) style.setConversationTitle(title)
            messages.forEach(style::addMessage)
            builder.setContentTitle(title)
                .setContentText(messages.lastOrNull()?.text ?: strings.getString(R.string.notification_remaining, card.incomingCount))
                .addExtras(Bundle().apply {
                    putBoolean(EXTRA_CHAT_TITLE_FALLBACK, chatInfo?.chatTitleIsFallback != false)
                    putParcelableArrayList(EXTRA_MESSAGING_HISTORY, serializedMessagingHistory(messages))
                })
            if (messages.isNotEmpty() && (input != null || card.incomingCount == 0)) builder.setStyle(style)
            if (input == null && card.incomingCount > 0) {
                builder.setContentText(strings.getString(R.string.notification_remaining, card.incomingCount))
            }
            if (error != null) builder.setSubText(strings.getString(error))
            if (card.cutoff > 0) {
                val reply = PendingIntent.getActivity(context, 0, notificationActionIntent(context, target, ACTION_REPLY),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                val remote = RemoteInput.Builder(REPLY_INPUT_KEY)
                    .setLabel(strings.getString(R.string.notification_reply_hint)).build()
                builder.addAction(NotificationCompat.Action.Builder(0, strings.getString(R.string.notification_reply), reply)
                    .addRemoteInput(remote).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY).build())
                val read = PendingIntent.getActivity(context, 0, notificationActionIntent(context, target, ACTION_MARK_AS_READ), IMMUTABLE)
                builder.addAction(0, strings.getString(R.string.notification_mark_read), read)
            }
            val icon = scaledBitmap(chatAvatar ?: senderAvatar?.takeUnless { isGroup }
                ?: createPlaceholderBitmap(title, chat.hashCode().toLong()), 64)
            builder.setLargeIcon(icon)
            if (input != null) {
                val shortcutId = "conversation:$identity"
                builder.setShortcutId(shortcutId)
                val chatIcon = IconCompat.createWithBitmap(icon)
                val person = Person.Builder().setName(title).setKey(identity).setIcon(chatIcon).build()
                val shortcut = ShortcutInfoCompat.Builder(context, shortcutId)
                    .setShortLabel(title.take(40)).setLongLabel(title).setIcon(chatIcon)
                    .setIntent(contentIntent).setLongLived(true).setPerson(person).build()
                runCatching { ShortcutManagerCompat.pushDynamicShortcut(context, shortcut) }
                    .onFailure { Log.w(TAG, "Unable to update conversation shortcut", it) }
            }
        }
        if (CacheScope.from(GlobalParam(context))?.id != scope || (!hide && AppLockGate.shouldHideMessageText(context))) return
        NotificationManagerCompat.from(context).notify(regularTag(scope, chat), REGULAR_NOTIFICATION_ID, builder.build())
        activeNotificationChats.add(identity)
    }

    private fun message(
        strings: Context,
        line: NotificationLine,
        avatar: Bitmap?,
        latest: Boolean,
        preview: NotificationMedia.Preview?,
    ): NotificationCompat.MessagingStyle.Message {
        val input = line.input
        val reply = line.operation.isNotBlank()
        val name = input.senderName.ifBlank { strings.getString(R.string.notification_unknown_sender) }
        val senderKey = input.senderId.takeIf { it > 0 }?.toString() ?: "${input.scopeId}:${input.chatId}:sender"
        val sender = if (reply) null else Person.Builder().setName(name)
            .setKey(senderKey)
            .apply {
                if (latest) setIcon(IconCompat.createWithBitmap(
                    scaledBitmap(avatar ?: createPlaceholderBitmap(name, input.senderId), 48)))
            }.build()
        val duration = (preview?.durationMillis ?: 0) / 1000
        val body = if (reply) "${input.text} · ${replyStatusText(strings, line.status)}"
            else formatNotificationText(strings, input) +
                if (duration > 0) String.format(Locale.ROOT, " · %d:%02d", duration / 60, duration % 60) else ""
        return NotificationCompat.MessagingStyle.Message(body, input.timestampMillis, sender).apply {
            extras.putLong(EXTRA_MESSAGE_GENERATION, line.generation)
            if (reply) {
                extras.putString(EXTRA_OPERATION_ID, line.operation)
                extras.putString(EXTRA_REPLY_BODY, input.text)
                extras.putString(EXTRA_REPLY_STATUS, line.status)
            } else {
                extras.putLong(EXTRA_SERVER_MESSAGE_ID, input.messageId)
                extras.putLong(EXTRA_SENDER_ID, input.senderId)
                extras.putBoolean(EXTRA_SENDER_NAME_FALLBACK, input.senderNameIsFallback)
                extras.putBoolean(EXTRA_CONTENT_COMPLETE, input.contentIsComplete)
                if (preview?.uri != null && preview.mimeType != null) setData(preview.mimeType, preview.uri)
            }
        }
    }

    private fun groupKey(scope: String) = "regular-group:$scope"

    internal fun summary(context: Context, scope: String, group: NotificationGroup) {
        val tag = groupKey(scope)
        if (!group.grouped || AppLockGate.shouldHideMessageText(context) || CacheScope.from(GlobalParam(context))?.id != scope) {
            context.getSystemService(NotificationManager::class.java).cancel(tag, 0)
            return
        }
        val target = MessageNotificationTarget(scope, KIND_SUMMARY, "summary", group.generation.toString(),
            generation = group.generation)
        val intent = Intent(context, MainActivity::class.java).apply {
            action = "com.barkfluff.client.OPEN_NOTIFICATION_SUMMARY"
            data = actionUri(target, requireNotNull(action))
            putExtra(EXTRA_SCOPE_ID, scope)
            putExtra(EXTRA_CARD_GENERATION, group.generation)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val strings = localizedContext(context)
        val notification = NotificationCompat.Builder(strings, CHANNEL_CHAT_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(strings.getString(R.string.app_name))
            .setContentText(strings.getString(R.string.notification_summary, group.count, group.chats))
            .setNumber(group.count)
            .setGroup(tag).setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(true).setSilent(true)
            .setContentIntent(PendingIntent.getActivity(context, 0, intent, IMMUTABLE))
            .setDeleteIntent(dismissPendingIntent(context, target, group.generation))
            .addExtras(metadata(target)).build()
        NotificationManagerCompat.from(context).notify(tag, 0, notification)
    }

    internal fun cancelRegular(context: Context, scope: String, chat: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(regularTag(scope, chat), REGULAR_NOTIFICATION_ID)
        activeNotificationChats.remove(scopedChatKey(scope, chat))
    }

    internal fun removeShortcuts(context: Context, scope: String, chats: Collection<String>) {
        val ids = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }
            .filter { it.startsWith("conversation:$scope|") } + chats.map { "conversation:$scope|$it" }
        if (ids.isNotEmpty()) {
            ShortcutManagerCompat.removeDynamicShortcuts(context, ids)
            ShortcutManagerCompat.removeLongLivedShortcuts(context, ids)
        }
    }

    fun showEncryptedMessageNotification(
        context: Context,
        kind: String,
        threadId: String,
        eventId: String,
        chatId: String = threadId,
        expectedScopeId: String? = CacheScope.from(GlobalParam(context))?.id
    ) {
        if (kind != KIND_PRIVATE && kind != KIND_SECRET) return
        val scopeId = expectedScopeId ?: return
        if (threadId.isBlank() || eventId.isBlank()) return
        val target = MessageNotificationTarget(scopeId, kind, chatId, eventId, threadId)
        val strings = localizedContext(context)
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(EXTRA_OPEN_CHAT_LIST, true)
            putExtras(metadata(target))
            data = actionUri(target, Intent.ACTION_VIEW)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context, 0, contentIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val hidePendingIntent = PendingIntent.getBroadcast(
            context, 0, actionIntent(context, target, ACTION_HIDE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(strings, CHANNEL_CHAT_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(context.resources.getColor(R.color.primary, null))
            .setContentTitle(strings.getString(R.string.app_name))
            .setContentText(strings.getString(R.string.notification_encrypted_message))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(contentPendingIntent)
            .setAllowSystemGeneratedContextualActions(false)
            .addExtras(metadata(target))
            .addAction(NotificationCompat.Action.Builder(
                0, strings.getString(R.string.notification_hide), hidePendingIntent
            ).setAllowGeneratedReplies(false).build())
        try {
            postMessage(context, target, encryptedTag(target), 0, builder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "No notification permission")
        }
    }

    internal fun actionIntent(context: Context, target: MessageNotificationTarget, action: String) =
        Intent(context, if (action == ACTION_MARK_AS_READ) MarkAsReadReceiver::class.java
            else NotificationActionReceiver::class.java).apply {
            this.action = action
            data = actionUri(target, action)
            putExtras(metadata(target))
        }

    internal fun notificationActionIntent(context: Context, target: MessageNotificationTarget, action: String) =
        Intent(context, NotificationActionActivity::class.java).apply {
            this.action = action
            data = actionUri(target, action)
            putExtras(metadata(target))
        }

    internal fun showPendingUnlockAction(context: Context, pendingId: String) {
        if (pendingId.isBlank()) return
        val strings = localizedContext(context)
        val intent = pendingUnlockActionIntent(context, pendingId)
        val pendingIntent = PendingIntent.getActivity(
            context, pendingId.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(strings, CHANNEL_SYSTEM)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(context.resources.getColor(R.color.primary, null))
            .setContentTitle(strings.getString(R.string.app_name))
            .setContentText(strings.getString(R.string.app_lock_notification_action_pending))
            .setContentIntent(pendingIntent)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(
                PENDING_ACTION_NOTIFICATION_TAG, pendingId.hashCode(), notification,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "No notification permission for a pending protected action")
        }
    }

    internal fun pendingUnlockActionIntent(context: Context, pendingId: String) =
        Intent(context, NotificationActionActivity::class.java).apply {
            action = ACTION_PENDING_UNLOCK
            data = Uri.Builder().scheme("barkfluff").authority("app-lock-action")
                .appendPath(pendingId).build()
            putExtra(NotificationActionActivity.EXTRA_PENDING_ACTION_ID, pendingId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

    internal fun cancelPendingUnlockAction(context: Context, pendingId: String) {
        NotificationManagerCompat.from(context).cancel(PENDING_ACTION_NOTIFICATION_TAG, pendingId.hashCode())
    }

    private fun actionUri(target: MessageNotificationTarget, action: String, generation: Long? = target.generation.takeIf { it > 0 }) = Uri.Builder()
        .scheme("barkfluff").authority("message-notification")
        .appendPath(target.scopeId).appendPath(target.kind).appendPath(target.threadId)
        .appendPath(target.eventId).appendPath(action).apply {
            generation?.let { appendPath(it.toString()) }
        }.build()

    private fun dismissPendingIntent(context: Context, target: MessageNotificationTarget, generation: Long): PendingIntent {
        val intent = actionIntent(context, target, ACTION_DISMISSED).apply {
            putExtra(EXTRA_CARD_GENERATION, generation)
            data = actionUri(target, ACTION_DISMISSED, generation)
        }
        return PendingIntent.getBroadcast(
            context,
            scopedChatKey(target.scopeId, target.chatId).hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun metadata(
        target: MessageNotificationTarget,
        chatTitle: String = "",
        isGroupChat: Boolean = false,
        receivedCutoff: Long = target.eventId.toLongOrNull() ?: 0,
    ) = Bundle().apply {
        putString(EXTRA_SCOPE_ID, target.scopeId)
        if (target.generation > 0) putLong(EXTRA_CARD_GENERATION, target.generation)
        putString(EXTRA_KIND, target.kind)
        putString(EXTRA_CHAT_ID, target.chatId)
        putString(EXTRA_THREAD_ID, target.threadId)
        putString(EXTRA_EVENT_ID, target.eventId)
        putLong(EXTRA_MESSAGE_ID, receivedCutoff)
        putLong(EXTRA_RECEIVED_CUTOFF, receivedCutoff)
        if (chatTitle.isNotBlank()) putString(EXTRA_CHAT_TITLE, chatTitle)
        putBoolean(EXTRA_GROUP_CHAT, isGroupChat)
    }

    internal fun currentTarget(context: Context, intent: Intent): MessageNotificationTarget? {
        val scopeId = intent.getStringExtra(EXTRA_SCOPE_ID)?.takeIf(String::isNotBlank) ?: return null
        if (CacheScope.from(GlobalParam(context))?.id != scopeId) return null
        val kind = intent.getStringExtra(EXTRA_KIND) ?: return null
        if (kind !in setOf(KIND_REGULAR, KIND_PRIVATE, KIND_SECRET, KIND_SUMMARY)) return null
        val chatId = intent.getStringExtra(EXTRA_CHAT_ID)?.takeIf(String::isNotBlank) ?: return null
        val eventId = intent.getStringExtra(EXTRA_EVENT_ID)?.takeIf(String::isNotBlank) ?: return null
        val threadId = intent.getStringExtra(EXTRA_THREAD_ID)?.takeIf(String::isNotBlank) ?: return null
        val action = intent.action ?: return null
        val generation = intent.getLongExtra(EXTRA_CARD_GENERATION, 0)
        if (generation < 0 || (action == ACTION_DISMISSED && generation == 0L)) return null
        if (kind == KIND_SUMMARY && (action != ACTION_DISMISSED || eventId != generation.toString())) return null
        if (kind == KIND_REGULAR) {
            val cutoff = eventId.toLongOrNull() ?: return null
            if (threadId != chatId || intent.getLongExtra(EXTRA_RECEIVED_CUTOFF, cutoff) != cutoff) return null
        }
        val target = MessageNotificationTarget(scopeId, kind, chatId, eventId, threadId, generation)
        if (intent.data != actionUri(target, action)) return null
        return target
    }

    private fun encryptedTag(target: MessageNotificationTarget) =
        "encrypted:${target.scopeId}:${target.kind}:${target.threadId}"

    @Synchronized
    private fun postMessage(
        context: Context, target: MessageNotificationTarget, tag: String?, id: Int, notification: Notification
    ) {
        if (CacheScope.from(GlobalParam(context))?.id != target.scopeId) return
        val prefs = context.getSharedPreferences(DEDUP_PREFS, Context.MODE_PRIVATE)
        val key = Uri.Builder().appendPath(target.scopeId).appendPath(target.kind)
            .appendPath(target.chatId).appendPath(target.eventId).build().toString()
        val recent = LinkedHashSet(prefs.getStringSet("shown", emptySet()).orEmpty())
        val deduplicate = target.eventId != "0"
        val manager = context.getSystemService(NotificationManager::class.java)
        val alreadyActive = manager.activeNotifications.any { it.tag == tag && it.id == id }
        if (deduplicate && key in recent && !alreadyActive) return
        if (deduplicate && alreadyActive) return
        NotificationManagerCompat.from(context).notify(tag, id, notification)
        if (deduplicate) {
            recent.add(key)
            while (recent.size > DEDUP_MAX_SIZE) recent.remove(recent.first())
            prefs.edit().putStringSet("shown", recent).apply()
        }
    }

    internal fun addNotificationReply(
        context: Context, target: MessageNotificationTarget, operationId: String, body: String,
        status: String, onlyIfPresent: Boolean = false,
    ) = updateNotificationReplyStatus(context, target.scopeId, target.chatId, operationId, body, status, onlyIfPresent)

    internal fun removeNotificationReply(context: Context, scopeId: String, chatId: String, operationId: String) =
        NotificationCoordinator.reply(context, scopeId, chatId, operationId, "", null, true)

    internal fun updateNotificationReplyStatus(
        context: Context, scopeId: String, chatId: String, operationId: String, body: String,
        status: String, onlyIfPresent: Boolean = false,
    ) = NotificationCoordinator.reply(context, scopeId, chatId, operationId, body, status, onlyIfPresent)

    internal fun dismissReadMessages(
        context: Context,
        target: MessageNotificationTarget,
        exactMessageIds: Set<Long>? = null,
    ) {
        if (target.kind != KIND_REGULAR) return
        if (exactMessageIds != null) NotificationCoordinator.read(context, target.scopeId, target.chatId, exactMessageIds)
        else NotificationCoordinator.readThrough(context, target)
    }

    internal fun dismissRegularNotificationHistory(
        context: Context, target: MessageNotificationTarget, dismissedGeneration: Long,
    ) = NotificationCoordinator.dismiss(context, target.copy(generation = dismissedGeneration))

    internal fun messagingHistoryFromNotification(
        notification: Notification,
    ): List<NotificationCompat.MessagingStyle.Message> {
        val history = notification.extras.getParcelableArrayList<Bundle>(EXTRA_MESSAGING_HISTORY)
        if (!history.isNullOrEmpty()) {
            return history.map { stored ->
                val person = stored.getBundle("person")?.let { Person.fromBundle(it) }
                NotificationCompat.MessagingStyle.Message(
                    stored.getCharSequence("text"), stored.getLong("timestamp"), person,
                ).also { message ->
                    message.extras.putAll(stored.getBundle("message_extras") ?: Bundle())
                    stored.getString("uri")?.let { message.setData(stored.getString("mime"), Uri.parse(it)) }
                }
            }
        }
        return NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
            ?.messages.orEmpty()
    }

    internal fun serializedMessagingHistory(
        messages: List<NotificationCompat.MessagingStyle.Message>,
    ): ArrayList<Bundle> = ArrayList(messages.takeLast(MAX_MESSAGING_HISTORY).map { message ->
        Bundle().apply {
            putCharSequence("text", message.text)
            putLong("timestamp", message.timestamp)
            message.person?.let { putBundle("person", it.toBundle()) }
            putBundle("message_extras", Bundle(message.extras))
            message.dataUri?.let {
                putString("uri", it.toString())
                putString("mime", message.dataMimeType)
            }
        }
    })

    private fun replyStatusText(context: Context, status: String): String = when (status) {
        "sent" -> localizedContext(context).getString(R.string.notification_reply_sent)
        "failed" -> localizedContext(context).getString(R.string.notification_reply_failed_short)
        else -> localizedContext(context).getString(R.string.notification_reply_queued)
    }

    internal fun showReadError(context: Context, target: MessageNotificationTarget) =
        NotificationCoordinator.error(context, target, R.string.notification_mark_read_failed)

    internal fun showReplyError(context: Context, target: MessageNotificationTarget) =
        NotificationCoordinator.error(context, target, R.string.notification_reply_failed)

    internal fun hideEncryptedNotification(context: Context, target: MessageNotificationTarget) {
        if (target.kind != KIND_PRIVATE && target.kind != KIND_SECRET) return
        context.getSystemService(NotificationManager::class.java).cancel(encryptedTag(target), 0)
    }

    /**
     * Уведомление о запросе на приватный чат (type=private_chat_invite).
     * Упрощённая версия showMessageNotification: без action «Прочитано»,
     * тап открывает приватный чат в ChatActivity через MainActivity (EXTRA_IS_PRIVATE_CHAT).
     */
    fun showPrivateInviteNotification(
        context: Context,
        inviterName: String,
        chatId: String,
        avatarBitmap: Bitmap?
    ) {
        val scopeId = CacheScope.from(GlobalParam(context))?.id ?: return
        if (chatId.isBlank()) return
        try {
            val identity = scopedChatKey(scopeId, chatId)
            val target = MessageNotificationTarget(scopeId, KIND_PRIVATE, chatId, "invite", chatId)
            val notificationTag = "invite:$scopeId:$chatId"

            val contentIntent = Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_CHAT_ID, chatId)
                putExtra(EXTRA_IS_PRIVATE_CHAT, true)
                putExtras(metadata(target))
                action = Intent.ACTION_VIEW
                data = actionUri(target, Intent.ACTION_VIEW)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val contentPendingIntent = PendingIntent.getActivity(
                context,
                identity.hashCode(),
                contentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val effectiveBitmap = avatarBitmap ?: createPlaceholderBitmap(inviterName, chatId.hashCode().toLong())
            val softBitmap = scaledBitmap(effectiveBitmap, 64)

            val builder = NotificationCompat.Builder(context, CHANNEL_CHAT_MESSAGES)
                .setSmallIcon(R.drawable.ic_notification)
                .setLargeIcon(softBitmap)
                .setColor(context.resources.getColor(R.color.primary, null))
                .setContentTitle(inviterName)
                .setContentText(context.getString(R.string.private_chat_invite_incoming))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(contentPendingIntent)

            try {
                NotificationManagerCompat.from(context).notify(notificationTag, 0, builder.build())
                activeNotificationChats.add(identity)
            } catch (e: SecurityException) {
                Log.w(TAG, "No notification permission", e)
            }
            Log.d(TAG, "Private invite notification shown: chatId=$chatId, inviter=$inviterName")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show private invite notification", e)
        }
    }

    /**
     * Нейтральное уведомление о входящем секретном инвайте: без имени собеседника и приветствия.
     * Тап открывает список чатов, где приглашение принимается или отклоняется.
     */
    fun showSecretInviteNotification(context: Context, inviteId: String) {
        val scopeId = CacheScope.from(GlobalParam(context))?.id ?: return
        if (inviteId.isBlank()) return
        postSecretInviteNotification(
            context,
            notificationTag = secretInviteNotificationTag(scopeId, inviteId),
            textRes = R.string.secret_invite_notification_text,
            priority = NotificationCompat.PRIORITY_HIGH,
            failureLabel = "secret invite",
        )
    }

    /**
     * Уведомление инициатору: собеседник принял или отклонил его группу инвайтов. Тап открывает список чатов.
     */
    fun showSecretInviteResolutionNotification(context: Context, inviteId: String, accepted: Boolean) {
        val scopeId = CacheScope.from(GlobalParam(context))?.id ?: return
        if (inviteId.isBlank()) return
        postSecretInviteNotification(
            context,
            notificationTag = "secret-invite-resolved:$scopeId:$inviteId",
            textRes = if (accepted) R.string.secret_invite_resolved_accepted else R.string.secret_invite_resolved_declined,
            priority = NotificationCompat.PRIORITY_DEFAULT,
            failureLabel = "secret invite resolution",
        )
    }

    private fun postSecretInviteNotification(
        context: Context,
        notificationTag: String,
        textRes: Int,
        priority: Int,
        failureLabel: String,
    ) {
        try {
            val contentIntent = PendingIntent.getActivity(
                context,
                notificationTag.hashCode(),
                Intent(context, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = NotificationCompat.Builder(context, CHANNEL_CHAT_MESSAGES)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(context.resources.getColor(R.color.primary, null))
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(context.getString(textRes))
                .setAutoCancel(true)
                .setPriority(priority)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setContentIntent(contentIntent)
            try {
                NotificationManagerCompat.from(context).notify(notificationTag, 0, builder.build())
            } catch (e: SecurityException) {
                Log.w(TAG, "No notification permission", e)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show $failureLabel notification", e)
        }
    }

    /** Убирает уведомление инвайта, если он закрыт на другом устройстве, истёк или удалён. */
    fun cancelSecretInviteNotification(context: Context, inviteId: String) {
        val scopeId = CacheScope.from(GlobalParam(context))?.id ?: return
        NotificationManagerCompat.from(context).cancel(secretInviteNotificationTag(scopeId, inviteId), 0)
    }

    private fun secretInviteNotificationTag(scopeId: String, inviteId: String) = "secret-invite:$scopeId:$inviteId"

    fun showIncomingCallNotification(
        context: Context,
        callId: String,
        callerName: String,
        mediaType: String,
        callerUserId: Long = 0L,
        chatId: String = "",
        chatTitle: String = ""
    ) {
        if (callId.isBlank()) return

        val identity = callNotificationIdentity(context, callId)
        val notificationTag = "call:$identity"
        val notificationId = identity.hashCode()
        val displayName = callerName.ifBlank { chatTitle.ifBlank { context.getString(R.string.app_name) } }
        val contentIntent = Intent(context, IncomingCallActivity::class.java).apply {
            putExtra(CallExtras.EXTRA_CALL_ID, callId)
            putExtra(CallExtras.EXTRA_CALLER_NAME, displayName)
            putExtra(CallExtras.EXTRA_CALLER_USER_ID, callerUserId)
            putExtra(CallExtras.EXTRA_CHAT_ID, chatId)
            putExtra(CallExtras.EXTRA_CHAT_TITLE, chatTitle)
            putExtra(CallExtras.EXTRA_MEDIA_TYPE, mediaType)
            putExtra(EXTRA_SCOPE_ID, CacheScope.from(GlobalParam(context))?.id)
            data = Uri.parse("barkfluff://call/$identity/open")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val acceptIntent = Intent(context, IncomingCallActivity::class.java).apply {
            action = CallExtras.ACTION_ACCEPT_CALL
            putExtra(CallExtras.EXTRA_CALL_ID, callId)
            putExtra(CallExtras.EXTRA_CALLER_NAME, displayName)
            putExtra(CallExtras.EXTRA_CALLER_USER_ID, callerUserId)
            putExtra(CallExtras.EXTRA_CHAT_ID, chatId)
            putExtra(CallExtras.EXTRA_CHAT_TITLE, chatTitle)
            putExtra(CallExtras.EXTRA_MEDIA_TYPE, mediaType)
            putExtra(EXTRA_SCOPE_ID, CacheScope.from(GlobalParam(context))?.id)
            data = Uri.parse("barkfluff://call/$identity/accept")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION
        }
        val acceptPendingIntent = PendingIntent.getActivity(
            context,
            notificationId + 1,
            acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rejectIntent = Intent(context, CallActionReceiver::class.java).apply {
            action = CallExtras.ACTION_REJECT_CALL
            putExtra(CallExtras.EXTRA_CALL_ID, callId)
            putExtra(EXTRA_SCOPE_ID, CacheScope.from(GlobalParam(context))?.id)
            data = Uri.parse("barkfluff://call/$identity/reject")
        }
        val rejectPendingIntent = PendingIntent.getBroadcast(
            context,
            notificationId + 2,
            rejectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Аватар, загруженный при обработке push до показа звонка; иначе — инициалы
        val avatarBitmap = IncomingCallPrefetch.avatarBitmap(callId)
            ?: createPlaceholderBitmap(displayName, callerUserId.takeIf { it > 0 } ?: callId.hashCode().toLong())

        val person = Person.Builder()
            .setName(displayName)
            .setKey(if (callerUserId > 0) callerUserId.toString() else callId)
            .setImportant(true)
            .setIcon(IconCompat.createWithBitmap(toSoftwareBitmap(avatarBitmap)))
            .build()

        val title = context.getString(
            if (mediaType.equals("video", ignoreCase = true)) {
                R.string.incoming_call_video
            } else {
                R.string.incoming_call_audio
            }
        )
        val alertIssue = incomingCallAlertIssue(context)
        when (alertIssue) {
            IncomingCallAlertIssue.NOTIFICATIONS_DISABLED -> {
                Log.e(TAG, "Incoming call alert skipped: notifications are disabled")
                return
            }
            IncomingCallAlertIssue.CHANNEL_NOT_ALERTING -> {
                Log.w(TAG, "Incoming call channel is not alerting; full-screen UI may not be shown")
            }
            IncomingCallAlertIssue.FULL_SCREEN_INTENT_DISABLED -> {
                Log.w(TAG, "Incoming call full-screen access is disabled; Android will show only the notification")
            }
            null -> Unit
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_INCOMING_CALLS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(context.resources.getColor(R.color.primary, null))
            .setContentTitle(displayName)
            .setContentText(title)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setDefaults(NotificationCompat.DEFAULT_VIBRATE)
            .setVibrate(longArrayOf(0, 600, 600, 600))
            .setContentIntent(contentPendingIntent)
            .setFullScreenIntent(contentPendingIntent, true)
            .addPerson(person)
            .setStyle(NotificationCompat.CallStyle.forIncomingCall(person, rejectPendingIntent, acceptPendingIntent))
            .addExtras(Bundle().apply {
                putString(EXTRA_SCOPE_ID, CacheScope.from(GlobalParam(context))?.id)
                putString(CallExtras.EXTRA_CALL_ID, callId)
            })

        try {
            NotificationManagerCompat.from(context).notify(notificationTag, 0, builder.build())
            startIncomingCallRingtone(context, callId)
        } catch (e: SecurityException) {
            Log.w(TAG, "No notification permission for incoming call", e)
        }
    }


    fun buildOngoingCallNotification(
        context: Context,
        callId: String,
        title: String,
        mediaType: String,
        livekitUrl: String,
        accessToken: String
    ): android.app.Notification {
        val displayName = title.ifBlank { context.getString(R.string.call_title_default) }
        val identity = callNotificationIdentity(context, callId)
        val notificationId = identity.hashCode()
        val contentIntent = Intent(context, CallActivity::class.java).apply {
            putExtra(CallExtras.EXTRA_CALL_ID, callId)
            putExtra(CallExtras.EXTRA_CALLER_NAME, displayName)
            putExtra(CallExtras.EXTRA_MEDIA_TYPE, mediaType)
            putExtra(CallExtras.EXTRA_LIVEKIT_URL, livekitUrl)
            putExtra(CallExtras.EXTRA_ACCESS_TOKEN, accessToken)
            data = Uri.parse("barkfluff://call/$identity/ongoing")
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            notificationId + 3,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val endIntent = Intent(context, CallActionReceiver::class.java).apply {
            action = CallExtras.ACTION_END_CALL
            putExtra(CallExtras.EXTRA_CALL_ID, callId)
            data = Uri.parse("barkfluff://call/$identity/end")
        }
        val endPendingIntent = PendingIntent.getBroadcast(
            context,
            notificationId + 4,
            endIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val person = Person.Builder()
            .setName(displayName)
            .setKey(callId)
            .setIcon(IconCompat.createWithBitmap(createPlaceholderBitmap(displayName, callId.hashCode().toLong())))
            .build()

        val callType = context.getString(
            if (mediaType.equals("video", ignoreCase = true)) {
                R.string.incoming_call_video
            } else {
                R.string.incoming_call_audio
            }
        )
        return NotificationCompat.Builder(context, CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(context.resources.getColor(R.color.primary, null))
            .setContentTitle(displayName)
            .setContentText(context.getString(R.string.notification_call_in_progress, callType))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setSilent(true)
            .setAutoCancel(false)
            .setContentIntent(contentPendingIntent)
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(person, endPendingIntent))
            .addExtras(Bundle().apply { putString(EXTRA_SCOPE_ID, CacheScope.from(GlobalParam(context))?.id) })
            .build()
    }
    fun dismissCall(context: Context, callId: String) {
        if (callId.isBlank()) return
        clearIncomingCallAlert(context, callId)
        // Не разрываем Telecom-соединение если звонок уже принят локально —
        // сервер рассылает dismiss_call на все устройства включая то, что ответило.
        if (!CallTelecomRegistry.isAnsweringOrActive(callId)) {
            CallTelecomRegistry.disconnect(callId, DisconnectCause.LOCAL)
        }
        Log.d(TAG, "Call notification dismissed: callId=$callId")
    }

    fun clearIncomingCallAlert(context: Context, callId: String) {
        if (callId.isBlank()) return
        stopIncomingCallRingtone(callId)
        IncomingCallPrefetch.clear(callId)
        val manager = context.getSystemService(NotificationManager::class.java)
        val scopeId = CacheScope.from(GlobalParam(context))?.id ?: return
        val tag = "call:$scopeId:$callId"
        manager.cancel(tag, 0)
        manager.activeNotifications.filter {
            it.tag == null && it.id == callId.hashCode() &&
                it.notification.extras.getString(EXTRA_SCOPE_ID) == scopeId &&
                it.notification.extras.getString(CallExtras.EXTRA_CALL_ID) == callId
        }.forEach { manager.cancel(it.tag, it.id) }
    }

    fun dismissForChat(
        context: Context,
        chatId: String,
        messageId: Long = 0,
        exactMessageIds: Set<Long>? = null,
    ) {
        val scopeId = CacheScope.from(GlobalParam(context))?.id ?: return
        if (exactMessageIds != null || messageId > 0) {
            dismissReadMessages(context, MessageNotificationTarget(scopeId, KIND_REGULAR, chatId,
                messageId.toString()), exactMessageIds)
            return
        }
        NotificationCoordinator.dismissChat(context, scopeId, chatId)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { active ->
            val extras = active.notification.extras
            extras.getString(EXTRA_SCOPE_ID) == scopeId && extras.getString(EXTRA_CHAT_ID) == chatId &&
                extras.getString(EXTRA_KIND) in setOf(KIND_PRIVATE, KIND_SECRET)
        }.forEach { manager.cancel(it.tag, it.id) }
    }

    fun dismissAllForScope(context: Context, scopeId: String) {
        if (scopeId.isBlank()) return
        NotificationCoordinator.clear(context, scopeId)
        val manager = context.getSystemService(NotificationManager::class.java)
        val prefixes = listOf("regular:$scopeId:", "encrypted:$scopeId:", "invite:$scopeId:", "call:$scopeId:")
        manager.activeNotifications.filter { active ->
            active.notification.extras.getString(EXTRA_SCOPE_ID) == scopeId ||
                prefixes.any { active.tag?.startsWith(it) == true }
        }.forEach { manager.cancel(it.tag, it.id) }
        LockedNotificationSnapshotStore.removeScope(context, scopeId)
        activeNotificationChats.removeAll { it.startsWith("$scopeId|") }
    }

    fun onAppLockStateChanged(context: Context, locked: Boolean) =
        NotificationCoordinator.lockChanged(context, locked)

    internal fun redactMessageNotification(
        context: Context,
        source: Notification,
        onlyAlertOnce: Boolean = source.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0,
    ): Notification {
        val genericText = localizedContext(context).getString(R.string.app_lock_notification_hidden)
        fun generic(channel: String?) = NotificationCompat.Builder(context, channel ?: CHANNEL_CHAT_MESSAGES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(genericText)
            .setOnlyAlertOnce(onlyAlertOnce)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setAllowSystemGeneratedContextualActions(false)
        return generic(source.channelId)
            .setContentIntent(source.contentIntent)
            .setDeleteIntent(source.deleteIntent)
            .setPublicVersion(source.publicVersion?.let { generic(it.channelId).build() })
            .build().apply {
                actions = emptyArray()
                // The platform builder adds these keys even for an empty history.
                extras.remove(Notification.EXTRA_REMOTE_INPUT_HISTORY)
                extras.remove(Notification.EXTRA_SUMMARY_TEXT)
            }
    }

    fun showSystemNotification(
        context: Context,
        title: String,
        text: String,
        notificationId: Int = title.hashCode()
    ) {
        try {
            val builder = NotificationCompat.Builder(context, CHANNEL_SYSTEM)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(context.resources.getColor(R.color.primary, null))
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)

            try {
                NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            } catch (e: SecurityException) {
                Log.w(TAG, "No notification permission", e)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show system notification", e)
        }
    }

    private fun toSoftwareBitmap(bitmap: Bitmap): Bitmap {
        return if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        }
    }

    @Synchronized
    private fun startIncomingCallRingtone(context: Context, callId: String) {
        val currentRingtone = incomingCallRingtone
        if (ringingCallId == callId && currentRingtone?.isPlaying == true) return

        stopIncomingCallRingtone()

        val ringtoneUri = RingtoneManager.getActualDefaultRingtoneUri(
            context,
            RingtoneManager.TYPE_RINGTONE
        ) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)

        incomingCallRingtone = RingtoneManager.getRingtone(context.applicationContext, ringtoneUri)?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            isLooping = true
            play()
        }
        ringingCallId = callId
    }

    @Synchronized
    private fun stopIncomingCallRingtone(callId: String? = null) {
        if (callId != null && ringingCallId != callId) return

        runCatching { incomingCallRingtone?.stop() }
            .onFailure { Log.w(TAG, "Failed to stop incoming call ringtone", it) }
        incomingCallRingtone = null
        ringingCallId = null
    }

    fun canUseFullScreenIntent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        return context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()
    }

    fun fullScreenIntentSettingsIntent(context: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || canUseFullScreenIntent(context)) {
            return null
        }
        return Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
            data = Uri.parse("package:${context.packageName}")
        }
    }

    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }

    private fun incomingCallAlertIssue(context: Context): IncomingCallAlertIssue? {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channelImportance = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.getNotificationChannel(CHANNEL_INCOMING_CALLS)?.importance
                ?: IncomingCallAlertPolicy.MIN_ALERTING_CHANNEL_IMPORTANCE
        } else {
            IncomingCallAlertPolicy.MIN_ALERTING_CHANNEL_IMPORTANCE
        }

        return IncomingCallAlertPolicy.issue(
            notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            channelImportance = channelImportance,
            fullScreenIntentEnabled = canUseFullScreenIntent(context)
        )
    }

    private val PLACEHOLDER_COLORS = intArrayOf(
        0xFFE57373.toInt(), 0xFFFF8A65.toInt(), 0xFFFFB74D.toInt(),
        0xFFFFD54F.toInt(), 0xFFAED581.toInt(), 0xFF4DB6AC.toInt(),
        0xFF4FC3F7.toInt(), 0xFF7986CB.toInt(), 0xFFBA68C8.toInt(),
        0xFFF06292.toInt(), 0xFF90A4AE.toInt(), 0xFFA1887F.toInt(),
    )

    /**
     * Генерирует Bitmap-placeholder с инициалами на цветном круге.
     * Используется когда реальный аватар недоступен.
     */
    private fun createPlaceholderBitmap(name: String, id: Long): Bitmap {
        val size = 256
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val colorIndex = (id.hashCode() and 0x7FFFFFFF) % PLACEHOLDER_COLORS.size
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = PLACEHOLDER_COLORS[colorIndex]
            style = Paint.Style.FILL
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bgPaint)

        val initials = getInitials(name)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size * 0.38f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val textY = size / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(initials, size / 2f, textY, textPaint)

        return bitmap
    }

    private const val REGULAR_NOTIFICATION_ID = 0
    private const val MAX_MESSAGING_HISTORY = HISTORY_LIMIT

    private fun regularTag(scopeId: String, chatId: String) = "regular:$scopeId:$chatId"
    private fun scopedChatKey(scopeId: String, chatId: String) = "$scopeId|$chatId"
    private fun callNotificationIdentity(context: Context, callId: String) =
        "${CacheScope.from(GlobalParam(context))?.id ?: "unscoped"}:$callId"

    internal fun legacyShownIds(context: Context, scope: String): Map<String, Set<Long>> {
        val prefs = context.getSharedPreferences(DEDUP_PREFS, Context.MODE_PRIVATE)
        return prefs.getStringSet("shown", emptySet()).orEmpty().mapNotNull { key ->
            val parts = Uri.parse(key).pathSegments
            if (parts.size != 4 || parts[0] != scope || parts[1] != KIND_REGULAR) return@mapNotNull null
            parts[2] to (parts[3].toLongOrNull() ?: return@mapNotNull null)
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
    }

    @Synchronized
    internal fun forgetLegacyKeys(context: Context, scope: String) {
        val prefs = context.getSharedPreferences(DEDUP_PREFS, Context.MODE_PRIVATE)
        val old = prefs.getStringSet("shown", emptySet()).orEmpty()
        val keep = old.filterNot { key ->
            val parts = Uri.parse(key).pathSegments
            parts.size == 4 && parts[0] == scope && parts[1] == KIND_REGULAR
        }.toSet()
        if (keep.size != old.size) prefs.edit().putStringSet("shown", keep).apply()
    }

    private fun formatNotificationText(context: Context, input: RegularNotificationInput): String {
        val caption = MarkdownRenderer.strip(input.text).trim().take(512)
        val count = input.attachmentCount.coerceAtLeast(1)
        val text = when (input.attachmentKind.lowercase(Locale.ROOT)) {
            "image" -> if (caption.isBlank()) context.getString(R.string.notification_photo)
                else context.getString(R.string.notification_photo_caption, caption)
            "video" -> "🎬 ${context.resources.getQuantityString(R.plurals.videos_count, count, count)}"
            "gif" -> "🎞 ${context.resources.getQuantityString(R.plurals.gifs_count, count, count)}"
            "document", "file" -> "📄 ${context.resources.getQuantityString(R.plurals.files_count, count, count)}"
            "audio" -> "🎵 ${context.resources.getQuantityString(R.plurals.audios_count, count, count)}"
            "voice" -> context.getString(R.string.reply_voice)
            "sticker" -> context.getString(R.string.reply_sticker)
            else -> caption
        }
        return text.take(512)
    }

    internal fun thumbnail(bitmap: Bitmap) = scaledBitmap(bitmap, 64)

    private fun scaledBitmap(bitmap: Bitmap, size: Int): Bitmap {
        val software = toSoftwareBitmap(bitmap)
        return if (software.width == size && software.height == size) software
        else Bitmap.createScaledBitmap(software, size, size, true)
    }

    private fun getInitials(name: String): String {
        if (name.isBlank()) return "?"
        val parts = name.trim().split("\\s+".toRegex())
        return when {
            parts.size >= 2 -> "${parts[0].first().uppercaseChar()}${parts[1].first().uppercaseChar()}"
            parts[0].length >= 2 -> "${parts[0][0].uppercaseChar()}${parts[0][1].lowercaseChar()}"
            else -> parts[0].first().uppercaseChar().toString()
        }
    }
}
