package com.barkfluff.client

/** A provisional cached list is renderable, but cannot acknowledge a notification or a read. */
sealed interface ChatOpening {
    data class Loading(val fromNotification: Boolean = false) : ChatOpening {
        // Neither a cache miss nor a user scroll proves the notification anchors are gone.
        fun atTail(serverConfirmed: Boolean): ChatOpening =
            if (fromNotification && !serverConfirmed) this else Position(0L)
    }

    data object Denied : ChatOpening
    data object Positioned : ChatOpening

    /** Zero means the end of the list, including confirmed empty history. */
    data class Position(val messageId: Long) : ChatOpening

    val awaitingNotification: Boolean get() = this is Loading && fromNotification

    fun canRead(navigationPending: Boolean): Boolean = this == Positioned && !navigationPending
}

/** After recreation a consumed notification must not override a gallery or search target. */
internal fun pendingNotificationMessageId(eventId: String?, handled: Boolean): Long =
    if (handled) 0L else eventId?.toLongOrNull() ?: 0L

internal fun openingAnchors(firstUnread: Long, event: Long): List<Long> =
    listOf(firstUnread, event).filter { it > 0 }.distinct()

internal fun ChatOpening.afterLayout(
    targetVisible: Boolean,
    confirmedEmpty: Boolean,
    listCommitted: Boolean,
): ChatOpening = if (this is ChatOpening.Position && listCommitted &&
    (targetVisible || (messageId == 0L && confirmedEmpty))
) ChatOpening.Positioned else this

internal fun visibleMessageIdsWithinViewport(
    isStarted: Boolean,
    firstVisiblePosition: Int,
    lastVisiblePosition: Int,
    messageIdAt: (Int) -> Long?,
): List<Long> {
    if (!isStarted || firstVisiblePosition < 0 || lastVisiblePosition < firstVisiblePosition) return emptyList()
    return (firstVisiblePosition..lastVisiblePosition).mapNotNull(messageIdAt).distinct()
}
