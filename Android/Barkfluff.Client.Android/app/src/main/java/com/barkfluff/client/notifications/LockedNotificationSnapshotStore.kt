package com.barkfluff.client.notifications

import android.app.Notification
import android.content.Context
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import org.json.JSONArray
import org.json.JSONObject
import com.barkfluff.client.security.AppLockStore

internal data class LockedNotificationSnapshot(
    val scopeId: String,
    val chatId: String,
    val generation: Long,
    val messages: List<NotificationCompat.MessagingStyle.Message>,
)

internal object LockedNotificationSnapshotStore {
    private const val PREFIX = "locked_notification_"
    private const val VERSION = 1

    fun save(
        context: Context,
        scopeId: String,
        chatId: String,
        generation: Long,
        messages: List<NotificationCompat.MessagingStyle.Message>,
    ): Boolean {
        if (scopeId.isBlank() || chatId.isBlank() || generation <= 0L) return false
        val payload = JSONObject().apply {
            put("version", VERSION)
            put("scope", AppLockStore.sha256(scopeId))
            put("chat", AppLockStore.sha256(chatId))
            put("generation", generation)
            put("messages", JSONArray().apply {
                messages.takeLast(MAX_MESSAGES).forEach { message -> put(messageToJson(message)) }
            })
        }
        return store(context).saveSecureValue(key(scopeId, chatId), payload.toString())
    }

    fun read(context: Context, scopeId: String, chatId: String): LockedNotificationSnapshot? {
        val raw = store(context).secureValue(key(scopeId, chatId)) ?: return null
        return runCatching {
            val payload = JSONObject(raw)
            if (payload.optInt("version") != VERSION ||
                payload.optString("scope") != AppLockStore.sha256(scopeId) ||
                payload.optString("chat") != AppLockStore.sha256(chatId)) return null
            val generation = payload.optLong("generation")
            if (generation <= 0L) return null
            val storedMessages = payload.optJSONArray("messages") ?: return null
            val messages = buildList {
                for (index in 0 until storedMessages.length()) {
                    add(messageFromJson(storedMessages.getJSONObject(index)))
                }
            }
            LockedNotificationSnapshot(scopeId, chatId, generation, messages)
        }.getOrNull()
    }

    /** Import only a system card still on screen. A detached locked snapshot is never a delivery. */
    fun importCard(
        context: Context, scope: String, chat: String, notification: Notification, fallbackGeneration: Long,
    ): NotificationCard? {
        val extras = notification.extras
        val generation = extras.getLong(NotificationHelper.EXTRA_CARD_GENERATION).takeIf { it > 0 } ?: fallbackGeneration
        val snapshot = read(context, scope, chat)?.takeIf { it.generation == generation }
        val messages = snapshot?.messages ?: NotificationHelper.messagingHistoryFromNotification(notification)
        val title = extras.getString(NotificationHelper.EXTRA_CHAT_TITLE).orEmpty()
        var card = NotificationCard(scope, chat)
        for (message in messages) {
            val fields = message.extras
            val id = fields.getLong(NotificationHelper.EXTRA_SERVER_MESSAGE_ID)
            val stamp = fields.getLong(NotificationHelper.EXTRA_MESSAGE_GENERATION).takeIf { it > 0 } ?: generation
            if (id > 0) {
                val sender = message.person?.name?.toString().orEmpty()
                val input = RegularNotificationInput(
                    scope, chat, id, fields.getLong(NotificationHelper.EXTRA_SENDER_ID), sender,
                    title.ifBlank { sender }, extras.getBoolean(NotificationHelper.EXTRA_GROUP_CHAT),
                    message.timestamp, message.text?.toString().orEmpty().take(512),
                    senderNameIsFallback = fields.getBoolean(NotificationHelper.EXTRA_SENDER_NAME_FALLBACK),
                    chatTitleIsFallback = extras.getBoolean(NotificationHelper.EXTRA_CHAT_TITLE_FALLBACK),
                    contentIsComplete = fields.getBoolean(NotificationHelper.EXTRA_CONTENT_COMPLETE, true),
                )
                card = card.append(input, stamp, 0, false)
            } else {
                val operation = fields.getString(NotificationHelper.EXTRA_OPERATION_ID).orEmpty()
                if (operation.isBlank()) continue
                card = card.copy(generation = stamp).reply(operation, fields.getString(NotificationHelper.EXTRA_REPLY_BODY).orEmpty(),
                    fields.getString(NotificationHelper.EXTRA_REPLY_STATUS).orEmpty(), false, message.timestamp)
            }
        }
        if (!card.visible) return null
        return card.copy(generation = generation, cutoff = maxOf(card.cutoff, extras.getLong(NotificationHelper.EXTRA_RECEIVED_CUTOFF)))
    }

    fun remove(context: Context, scopeId: String, chatId: String) {
        store(context).removeSecureValue(key(scopeId, chatId))
    }

    fun removeScope(context: Context, scopeId: String) {
        val prefix = "$PREFIX${AppLockStore.sha256(scopeId)}_"
        store(context).clearSecureValues(prefix)
    }

    fun removeOrphans(context: Context, scopeId: String, activeChatIds: Set<String>) {
        val hashedChats = activeChatIds.mapTo(hashSetOf(), AppLockStore::sha256)
        val prefix = "$PREFIX${AppLockStore.sha256(scopeId)}_"
        val secureStore = store(context)
        secureStore.secureKeys(prefix)
            .filterNot { key -> key.removePrefix(prefix) in hashedChats }
            .forEach(secureStore::removeSecureValue)
    }

    private fun messageToJson(message: NotificationCompat.MessagingStyle.Message) = JSONObject().apply {
            put(JSON_TEXT, message.text?.toString().orEmpty())
            put(JSON_TIMESTAMP, message.timestamp)
        message.person?.let { person ->
            put("personName", person.name?.toString().orEmpty())
                put(JSON_PERSON_KEY, person.key.orEmpty())
        }
        val extras = message.extras
        put("serverMessageId", extras.getLong(NotificationHelper.EXTRA_SERVER_MESSAGE_ID, 0L))
        put("senderId", extras.getLong(NotificationHelper.EXTRA_SENDER_ID, 0L))
        put("operationId", extras.getString(NotificationHelper.EXTRA_OPERATION_ID).orEmpty())
        put("replyStatus", extras.getString(NotificationHelper.EXTRA_REPLY_STATUS).orEmpty())
        put("replyBody", extras.getString(NotificationHelper.EXTRA_REPLY_BODY).orEmpty())
        put("messageGeneration", extras.getLong(NotificationHelper.EXTRA_MESSAGE_GENERATION, 0L))
        put("senderNameFallback", extras.getBoolean(NotificationHelper.EXTRA_SENDER_NAME_FALLBACK, false))
        put("contentComplete", extras.getBoolean(NotificationHelper.EXTRA_CONTENT_COMPLETE, true))
    }

    private fun messageFromJson(value: JSONObject): NotificationCompat.MessagingStyle.Message {
        val personName = value.optString("personName").takeIf(String::isNotBlank)
        val personKey = value.optString(JSON_PERSON_KEY)
        val person = personName?.let {
            Person.Builder().setName(it).setKey(personKey).build()
        }
        return NotificationCompat.MessagingStyle.Message(
            value.optString(JSON_TEXT), value.optLong(JSON_TIMESTAMP), person,
        ).also { message ->
            val extras = Bundle()
            extras.putLong(NotificationHelper.EXTRA_SERVER_MESSAGE_ID, value.optLong("serverMessageId"))
            extras.putLong(NotificationHelper.EXTRA_SENDER_ID, value.optLong("senderId"))
            extras.putString(NotificationHelper.EXTRA_OPERATION_ID, value.optString("operationId"))
            extras.putString(NotificationHelper.EXTRA_REPLY_STATUS, value.optString("replyStatus"))
            extras.putString(NotificationHelper.EXTRA_REPLY_BODY, value.optString("replyBody"))
            extras.putLong(NotificationHelper.EXTRA_MESSAGE_GENERATION, value.optLong("messageGeneration"))
            extras.putBoolean(NotificationHelper.EXTRA_SENDER_NAME_FALLBACK, value.optBoolean("senderNameFallback"))
            extras.putBoolean(NotificationHelper.EXTRA_CONTENT_COMPLETE, value.optBoolean("contentComplete", true))
            message.extras.putAll(extras)
        }
    }

    private fun key(scopeId: String, chatId: String) =
        "$PREFIX${AppLockStore.sha256(scopeId)}_${AppLockStore.sha256(chatId)}"

    private fun store(context: Context) = com.barkfluff.client.security.AppLockStore(context)

    private const val MAX_MESSAGES = 25
    private const val JSON_TEXT = "text"
    private const val JSON_TIMESTAMP = "timestamp"
    private const val JSON_PERSON_KEY = "personKey"
}
