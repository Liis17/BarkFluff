package com.barkfluff.client.chat

import barkfluff.shared.Shared

internal enum class PrivateHistoryDirection { BEFORE, AFTER }
internal enum class PrivateHistorySource { SERVER, CACHE }
internal enum class PrivateHistoryScrollAction { PRESERVE, TARGET, BOTTOM }

internal data class PrivateHistoryCursor(val messageId: Long, val seconds: Long, val nanos: Int)

internal data class PrivateHistoryScrollIntent(
    val generation: Long,
    val wasAtBottom: Boolean,
    val targetMessageId: Long?,
)

/** Cursor and source state for one private-chat timeline. Server and cache positions stay separate. */
internal class PrivateHistoryPagination(private val pageSize: Int) {
    private var serverBeforeCursor: PrivateHistoryCursor? = null
    private var serverAfterCursor: PrivateHistoryCursor? = null
    private var hasMoreServerBefore = false
    private var hasMoreServerAfter = false
    private var cacheBeforeMessageId: Long? = null
    private var cacheAfterMessageId: Long? = null
    private var hasMoreCacheBefore = false
    private var hasMoreCacheAfter = false
    private val unavailableServerDirections = mutableSetOf<PrivateHistoryDirection>()

    fun setCachedTailPage(beforeMessageId: Long?, afterMessageId: Long?) {
        cacheBeforeMessageId = beforeMessageId
        cacheAfterMessageId = afterMessageId
        hasMoreCacheBefore = beforeMessageId != null
        hasMoreCacheAfter = afterMessageId != null
    }

    fun setCachedSearchTarget(messageId: Long) {
        cacheBeforeMessageId = messageId
        cacheAfterMessageId = messageId
        hasMoreCacheBefore = true
        hasMoreCacheAfter = true
    }

    fun setInitialServerTail(messages: List<Shared.EncryptedMessage>) {
        val oldest = messages.minWithOrNull(PRIVATE_RAW_CHRONOLOGY)
        val newest = messages.maxWithOrNull(PRIVATE_RAW_CHRONOLOGY)
        serverBeforeCursor = oldest?.toPrivateHistoryCursor()
        serverAfterCursor = newest?.toPrivateHistoryCursor()
        hasMoreServerBefore = messages.size >= pageSize
        hasMoreServerAfter = false
        unavailableServerDirections.remove(PrivateHistoryDirection.BEFORE)
        unavailableServerDirections.remove(PrivateHistoryDirection.AFTER)
    }

    fun setInitialServerSearch(
        messages: List<Shared.EncryptedMessage>,
        targetMessageId: Long,
        searchWindowSize: Int,
    ) {
        val target = messages.firstOrNull { it.id == targetMessageId }
        serverBeforeCursor = messages.minWithOrNull(PRIVATE_RAW_CHRONOLOGY)?.toPrivateHistoryCursor()
        serverAfterCursor = messages.maxWithOrNull(PRIVATE_RAW_CHRONOLOGY)?.toPrivateHistoryCursor()
        hasMoreServerBefore = target != null && messages.count {
            PRIVATE_RAW_CHRONOLOGY.compare(it, target) < 0
        } >= searchWindowSize
        hasMoreServerAfter = target != null && messages.count {
            PRIVATE_RAW_CHRONOLOGY.compare(it, target) > 0
        } >= searchWindowSize
        unavailableServerDirections.remove(PrivateHistoryDirection.BEFORE)
        unavailableServerDirections.remove(PrivateHistoryDirection.AFTER)
    }

    fun serverCursor(direction: PrivateHistoryDirection): PrivateHistoryCursor? = when (direction) {
        PrivateHistoryDirection.BEFORE -> serverBeforeCursor
        PrivateHistoryDirection.AFTER -> serverAfterCursor
    }

    fun cacheCursor(direction: PrivateHistoryDirection): Long? = when (direction) {
        PrivateHistoryDirection.BEFORE -> cacheBeforeMessageId
        PrivateHistoryDirection.AFTER -> cacheAfterMessageId
    }

    fun source(direction: PrivateHistoryDirection, online: Boolean): PrivateHistorySource? {
        val hasServerPage = serverCursor(direction) != null && hasMoreServer(direction)
        val hasCachePage = cacheCursor(direction) != null && hasMoreCache(direction)
        if (online && direction !in unavailableServerDirections && hasServerPage) return PrivateHistorySource.SERVER
        if (hasCachePage) return PrivateHistorySource.CACHE
        return null
    }

    fun serverPageFailed(direction: PrivateHistoryDirection) {
        unavailableServerDirections += direction
    }

    fun networkRestored() {
        unavailableServerDirections.clear()
    }

    fun advanceServer(
        direction: PrivateHistoryDirection,
        anchor: Shared.EncryptedMessage,
        rawMessages: List<Shared.EncryptedMessage>,
    ): Boolean {
        if (serverCursor(direction) == null) return false
        unavailableServerDirections.remove(direction)
        val before = direction == PrivateHistoryDirection.BEFORE
        val sideRows = rawMessages.filter {
            val comparison = PRIVATE_RAW_CHRONOLOGY.compare(it, anchor)
            if (before) comparison < 0 else comparison > 0
        }
        val next = if (before) sideRows.minWithOrNull(PRIVATE_RAW_CHRONOLOGY)
        else sideRows.maxWithOrNull(PRIVATE_RAW_CHRONOLOGY)
        val progressed = next != null && if (before) {
            PRIVATE_RAW_CHRONOLOGY.compare(next, anchor) < 0
        } else {
            PRIVATE_RAW_CHRONOLOGY.compare(next, anchor) > 0
        }
        if (before) {
            serverBeforeCursor = next?.takeIf { progressed }?.toPrivateHistoryCursor()
            hasMoreServerBefore = progressed && sideRows.size >= pageSize
        } else {
            serverAfterCursor = next?.takeIf { progressed }?.toPrivateHistoryCursor()
            hasMoreServerAfter = progressed && sideRows.size >= pageSize
        }
        return progressed
    }

    fun advanceCache(direction: PrivateHistoryDirection, nextMessageId: Long?): Boolean {
        val current = cacheCursor(direction) ?: return false
        val progressed = nextMessageId != null && if (direction == PrivateHistoryDirection.BEFORE) {
            nextMessageId < current
        } else {
            nextMessageId > current
        }
        when (direction) {
            PrivateHistoryDirection.BEFORE -> {
                cacheBeforeMessageId = nextMessageId.takeIf { progressed }
                hasMoreCacheBefore = progressed
            }
            PrivateHistoryDirection.AFTER -> {
                cacheAfterMessageId = nextMessageId.takeIf { progressed }
                hasMoreCacheAfter = progressed
            }
        }
        return progressed
    }

    fun directionsAtEdges(
        itemCount: Int,
        firstVisiblePosition: Int,
        lastVisiblePosition: Int,
        edgeThreshold: Int,
        online: Boolean,
    ): List<PrivateHistoryDirection> {
        if (itemCount <= 0) {
            return when {
                source(PrivateHistoryDirection.BEFORE, online) != null -> listOf(PrivateHistoryDirection.BEFORE)
                source(PrivateHistoryDirection.AFTER, online) != null -> listOf(PrivateHistoryDirection.AFTER)
                else -> emptyList()
            }
        }
        return buildList {
            if (firstVisiblePosition in 0..edgeThreshold &&
                source(PrivateHistoryDirection.BEFORE, online) != null
            ) add(PrivateHistoryDirection.BEFORE)
            if (lastVisiblePosition >= itemCount - 1 - edgeThreshold &&
                source(PrivateHistoryDirection.AFTER, online) != null
            ) add(PrivateHistoryDirection.AFTER)
        }
    }

    fun shouldContinueAfterPage(
        direction: PrivateHistoryDirection,
        online: Boolean,
        cursorAdvanced: Boolean,
        addedVisibleRow: Boolean,
        stillAtEdge: Boolean,
    ): Boolean = cursorAdvanced && !addedVisibleRow && stillAtEdge && source(direction, online) != null

    fun clear() {
        serverBeforeCursor = null
        serverAfterCursor = null
        hasMoreServerBefore = false
        hasMoreServerAfter = false
        cacheBeforeMessageId = null
        cacheAfterMessageId = null
        hasMoreCacheBefore = false
        hasMoreCacheAfter = false
        unavailableServerDirections.clear()
    }

    private fun hasMoreServer(direction: PrivateHistoryDirection): Boolean = when (direction) {
        PrivateHistoryDirection.BEFORE -> hasMoreServerBefore
        PrivateHistoryDirection.AFTER -> hasMoreServerAfter
    }

    private fun hasMoreCache(direction: PrivateHistoryDirection): Boolean = when (direction) {
        PrivateHistoryDirection.BEFORE -> hasMoreCacheBefore
        PrivateHistoryDirection.AFTER -> hasMoreCacheAfter
    }

    private companion object {
        val PRIVATE_RAW_CHRONOLOGY = compareBy<Shared.EncryptedMessage> { it.sentAt.seconds }
            .thenBy { it.sentAt.nanos }
            .thenBy { it.id }

        fun Shared.EncryptedMessage.toPrivateHistoryCursor() =
            PrivateHistoryCursor(id, sentAt.seconds, sentAt.nanos)
    }
}

/** Captures the user's intent so delayed cache or network results cannot override later scrolling. */
internal class PrivateHistoryScrollPolicy {
    private var userScrollGeneration = 0L

    fun capture(wasAtBottom: Boolean, targetMessageId: Long?): PrivateHistoryScrollIntent =
        PrivateHistoryScrollIntent(userScrollGeneration, wasAtBottom, targetMessageId)

    fun userStartedDragging() {
        userScrollGeneration++
    }

    fun isCurrent(intent: PrivateHistoryScrollIntent): Boolean =
        intent.generation == userScrollGeneration

    fun resolveAtCommit(
        intent: PrivateHistoryScrollIntent,
        requestedAction: PrivateHistoryScrollAction,
    ): PrivateHistoryScrollAction =
        if (isCurrent(intent)) requestedAction else PrivateHistoryScrollAction.PRESERVE

    fun resolve(
        intent: PrivateHistoryScrollIntent,
        isAtBottomNow: Boolean,
        targetWasMissingBeforePage: Boolean,
        pageContainsTarget: Boolean,
    ): PrivateHistoryScrollAction {
        if (!isCurrent(intent)) return PrivateHistoryScrollAction.PRESERVE
        if (intent.targetMessageId != null) {
            return if (targetWasMissingBeforePage && pageContainsTarget) {
                PrivateHistoryScrollAction.TARGET
            } else {
                PrivateHistoryScrollAction.PRESERVE
            }
        }
        return if (intent.wasAtBottom && isAtBottomNow) PrivateHistoryScrollAction.BOTTOM
        else PrivateHistoryScrollAction.PRESERVE
    }
}
