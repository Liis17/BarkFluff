package com.barkfluff.client.notifications

import android.content.Context
import android.content.Intent
import org.json.JSONObject
import com.barkfluff.client.security.AppLockStore
import java.util.UUID

internal data class PendingNotificationAction(
    val id: String,
    val target: MessageNotificationTarget,
    val action: String,
    val replyText: String?,
)

internal object PendingNotificationActionStore {
    private const val PREFIX = "app_lock_pending_notification_action_"
    private const val VERSION = 1

    fun save(
        context: Context,
        target: MessageNotificationTarget,
        action: String,
        replyText: String? = null,
    ): String? {
        if (action !in setOf(NotificationHelper.ACTION_REPLY, NotificationHelper.ACTION_MARK_AS_READ)) return null
        if (target.kind != NotificationHelper.KIND_REGULAR ||
            target.eventId.toLongOrNull()?.let { it > 0L } != true) return null
        if (action == NotificationHelper.ACTION_REPLY && replyText.isNullOrBlank()) return null
        if (action == NotificationHelper.ACTION_MARK_AS_READ && replyText != null) return null
        val validated = NotificationHelper.currentTarget(
            context,
            NotificationHelper.actionIntent(context, target, action),
        ) ?: return null
        if (validated != target) return null

        val id = UUID.randomUUID().toString()
        val payload = JSONObject().apply {
            put("version", VERSION)
            put("scope", target.scopeId)
            put("kind", target.kind)
            put("chat", target.chatId)
            put("event", target.eventId)
            put("thread", target.threadId)
            put("action", action)
            replyText?.let { put("reply", it) }
        }
        return id.takeIf { AppLockStore(context).saveSecureValueDurably(key(it), payload.toString()) }
    }

    fun read(context: Context, id: String): PendingNotificationAction? {
        if (id.isBlank() || id.length > 64) return null
        val store = AppLockStore(context)
        val key = key(id)
        val raw = store.secureValue(key) ?: return null
        val action = runCatching {
            val payload = JSONObject(raw)
            if (payload.optInt("version") != VERSION) return@runCatching null
            val target = MessageNotificationTarget(
                scopeId = payload.getString("scope"),
                kind = payload.getString("kind"),
                chatId = payload.getString("chat"),
                eventId = payload.getString("event"),
                threadId = payload.getString("thread"),
            )
            val action = payload.getString("action")
            if (action !in setOf(NotificationHelper.ACTION_REPLY, NotificationHelper.ACTION_MARK_AS_READ)) return@runCatching null
            val replyText = payload.optString("reply").takeIf(String::isNotEmpty)
            if (action == NotificationHelper.ACTION_REPLY && replyText.isNullOrBlank()) return@runCatching null
            if (action == NotificationHelper.ACTION_MARK_AS_READ && replyText != null) return@runCatching null
            PendingNotificationAction(id, target, action, replyText)
        }.getOrNull()
        if (action == null) store.removeSecureValue(key)
        return action
    }

    fun actionIntent(context: Context, action: PendingNotificationAction): Intent =
        NotificationHelper.actionIntent(context, action.target, action.action).apply {
            action.replyText?.let { putExtra(NotificationActionActivity.EXTRA_REPLY_TEXT, it) }
        }

    fun remove(context: Context, id: String) = AppLockStore(context).removeSecureValue(key(id))

    private fun key(id: String) = "$PREFIX$id"
}
