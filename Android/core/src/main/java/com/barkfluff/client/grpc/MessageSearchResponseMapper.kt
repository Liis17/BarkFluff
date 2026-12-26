package com.barkfluff.client.grpc

import barkfluff.messages.MessagesApiOuterClass
import com.barkfluff.client.domain.model.MessageSearchAuthor
import com.barkfluff.client.domain.model.MessageSearchCursor
import com.barkfluff.client.domain.model.MessageSearchHit
import com.barkfluff.client.domain.model.MessageSearchPage
import com.barkfluff.client.domain.model.MessageSearchUnavailableException

/**
 * Старая нода игнорирует chat_id и отдаёт глобальную выдачу. Без подтверждения фильтра
 * такую страницу нельзя показывать как поиск внутри чата.
 */
internal fun MessagesApiOuterClass.SearchMessagesResponse.toMessageSearchPage(
    requestedChatId: String,
): Result<MessageSearchPage> {
    if (requestedChatId.isNotEmpty() && !chatId.equals(requestedChatId, ignoreCase = true)) {
        return Result.failure(MessageSearchUnavailableException())
    }
    return Result.success(MessageSearchPage(
        hits = hitsList.map { hit ->
            MessageSearchHit(
                hit.messageId, hit.chatId, hit.chatTitle, hit.isGroupChat, hit.chatPictureFileId, hit.otherUserId,
                MessageSearchAuthor(hit.author.userId, hit.author.userUuid, hit.author.displayName),
                hit.sentAt.seconds * 1000L + hit.sentAt.nanos / 1_000_000,
                hit.text, hit.attachmentTypesList.toSet(),
                sentAtSeconds = hit.sentAt.seconds, sentAtNanos = hit.sentAt.nanos,
            )
        },
        nextCursor = if (hasNextCursor()) nextCursor.let {
            MessageSearchCursor(it.sentAt.seconds, it.sentAt.nanos, it.messageId)
        } else null,
        totalCount = if (hasTotalCount()) totalCount else null,
    ))
}
