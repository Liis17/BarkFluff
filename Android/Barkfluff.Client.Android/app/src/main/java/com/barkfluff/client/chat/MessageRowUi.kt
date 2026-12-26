package com.barkfluff.client.chat

import barkfluff.shared.Shared
import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.history.HistoryReplyPreviews
import com.barkfluff.client.send.OutgoingAttachmentUi

/** Immutable row contract shared by regular, pinned and E2E timelines. */
enum class MessageType { MESSAGE, DATE_SEPARATOR, UNREAD_SEPARATOR, FOOTER, SYSTEM }

/** Immutable row consumed by every message renderer and adapter. */
data class MessageRowUi(
    val messageId: Long,
    val senderId: Long,
    val senderUuid: String = "",
    val senderName: String? = null,
    val senderAvatarFileId: String? = null,
    val text: String,
    val timestamp: Long,
    val attachments: List<Shared.MessageAttachment>,
    val replyTo: Shared.ReplyInfo? = null,
    val replyQuote: Shared.ReplyQuote? = null,
    val readStatus: ReadStatus = ReadStatus.NONE,
    val type: MessageType = MessageType.MESSAGE,
    val dateText: String = "",
    val isEdited: Boolean = false,
    val localId: String? = null,
    val clientOperationId: String? = null,
    val outgoingState: OutgoingMessageState? = null,
    val uploadProgress: Int? = null,
    val localPreviewUris: List<android.net.Uri> = emptyList(),
    val outgoingAttachments: List<OutgoingAttachmentUi> = emptyList(),
    val isSelected: Boolean = false,
    val selectionEnabled: Boolean = false,
    val isWaitingForNetwork: Boolean = false,
    val continuesSenderGroup: Boolean = false,
) {
    companion object {
        fun createDateSeparator(dateText: String) = MessageRowUi(
            messageId = 0,
            senderId = 0,
            text = "",
            timestamp = 0,
            attachments = emptyList(),
            type = MessageType.DATE_SEPARATOR,
            dateText = dateText,
        )

        fun createUnreadSeparator(label: String) = MessageRowUi(
            messageId = -2,
            senderId = 0,
            text = "",
            timestamp = 0,
            attachments = emptyList(),
            type = MessageType.UNREAD_SEPARATOR,
            dateText = label,
        )

        fun createFooter() = MessageRowUi(
            messageId = Long.MIN_VALUE,
            senderId = 0,
            text = "",
            timestamp = 0,
            attachments = emptyList(),
            type = MessageType.FOOTER,
        )
    }
}

/** Ответ на удалённое сообщение теряет цитату и превью оригинала. */
internal fun MessageRowUi.withDeletedOriginals(messageIds: Set<Long>): MessageRowUi {
    val originalId = replyTo?.messageId?.takeIf { it in messageIds } ?: return this
    return copy(replyTo = HistoryReplyPreviews.unavailableReply(originalId), replyQuote = null)
}

fun MessageRowUi.isOwnMessage(currentUserId: Long): Boolean =
    senderId > 0L && currentUserId > 0L && senderId == currentUserId

fun isLocalSender(senderId: Long, currentUserId: Long): Boolean =
    senderId > 0L && currentUserId > 0L && senderId == currentUserId

/** Source-compatible name retained for E2E and pinned consumers during the row migration. */
typealias MessageItem = MessageRowUi

enum class ReadStatus { NONE, SENDING, SENT, DELIVERED, READ, FAILED }

internal fun List<Shared.MessageAttachment>.orderedForwards(): List<Shared.ForwardedMessageAttachment> =
    filter { it.type == Shared.MessageAttachmentType.FORWARDED_MESSAGE && it.hasForwardedMessage() }
        .map { it.forwardedMessage }
        .sortedBy { it.order }
