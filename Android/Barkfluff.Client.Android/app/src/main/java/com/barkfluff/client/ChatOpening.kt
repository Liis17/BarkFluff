package com.barkfluff.client

/** A provisional cached list is renderable, but cannot acknowledge a notification or a read. */
sealed interface ChatOpening {
    data object Loading : ChatOpening
    data object Denied : ChatOpening
    data object Positioned : ChatOpening

    /** Zero means the end of the list, including confirmed empty history. */
    data class Position(val messageId: Long) : ChatOpening

    fun canRead(navigationPending: Boolean): Boolean = this == Positioned && !navigationPending
}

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
