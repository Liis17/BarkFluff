package com.barkfluff.client.notifications

import barkfluff.shared.Shared
import com.google.protobuf.Timestamp

// CloudMessaging FirebaseService.TruncateMessage(messagePreview, 100): longer text arrives cut with "...".
private const val PUSH_TEXT_LIMIT = 100

// Marks a push-built row. Server messages carry a UUID or nothing here, and the ID is only matched for own messages.
private const val PUSH_PREVIEW_OPERATION_ID = "push-preview"

internal fun Shared.Message.asPushPreview(): Shared.Message =
    toBuilder().setClientOperationId(PUSH_PREVIEW_OPERATION_ID).build()

internal fun pushSentAtMillis(data: Map<String, String>, fallback: Long): Long? {
    val sent = data["sent_at"] ?: return fallback.takeIf { it > 0 }
    val value = sent.toLongOrNull()?.takeIf { it > 0 } ?: return null
    // Second-resolution timestamps existed before versioned deliveries.
    return if ("history_revision" !in data && value < 10_000_000_000L) value * 1_000 else value
}

private fun timestamp(millis: Long) = Timestamp.newBuilder()
    .setSeconds(millis / 1_000)
    .setNanos(((millis % 1_000) * 1_000_000).toInt())
    .build()

/**
 * Push rows are sparse: they may sit next to messages that never reached the cache. Paging treats a cached
 * page as complete, so it must skip them and fall back to the server.
 */
internal fun Shared.Message.isPushPreview(): Boolean = clientOperationId == PUSH_PREVIEW_OPERATION_ID

/**
 * Builds a cache row from a regular-chat FCM payload so a chat opened from the notification shows the
 * new message before the server page arrives. Only plain text that the server did not truncate qualifies:
 * attachments, replies and own messages cannot be reconstructed from the payload. The server page later
 * replaces the row by message ID.
 */
internal fun pushedMessageForCache(
    data: Map<String, String>,
    currentUserId: Long,
    receivedAtMillis: Long,
): Shared.Message? {
    val messageId = data["message_id"]?.toLongOrNull()?.takeIf { it > 0 } ?: return null
    val senderId = data["sender_id"]?.toLongOrNull()?.takeIf { it > 0 && it != currentUserId } ?: return null
    if (data["content_type"] != "0" || data["attachment_count"] != "0") return null
    val text = data["message_text"]?.takeIf { it.isNotBlank() && it.length <= PUSH_TEXT_LIMIT } ?: return null
    val sent = pushSentAtMillis(data, receivedAtMillis) ?: return null

    return Shared.Message.newBuilder()
        .setId(messageId)
        .setSenderId(senderId)
        .setSentAt(timestamp(sent))
        .setHistoryRevision(data["history_revision"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0)
        .apply {
            data["edited_at"]?.toLongOrNull()?.takeIf { it > 0 }?.let {
                setIsEdited(true)
                setEditedAt(timestamp(it))
            }
        }
        .setContent(Shared.MessageContent.newBuilder().setText(text))
        .setType(Shared.MessageContentType.GENERIC)
        .setClientOperationId(PUSH_PREVIEW_OPERATION_ID)
        .build()
}
