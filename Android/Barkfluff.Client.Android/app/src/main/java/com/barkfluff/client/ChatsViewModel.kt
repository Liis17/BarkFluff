package com.barkfluff.client

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import barkfluff.shared.Shared
import com.barkfluff.client.R
import com.barkfluff.client.adapter.ChatAdapter
import com.barkfluff.client.adapter.SecretChatListRow
import com.barkfluff.client.adapter.SecretChatRowKind
import com.barkfluff.client.repository.SecretChatRepository
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.CachedChatDisplay
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.ChatReadConfirmed
import com.barkfluff.client.cache.ChatReadMessages
import com.barkfluff.client.cache.ChatReadRejected
import com.barkfluff.client.cache.LocalReadBadgeOwner
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.drafts.ChatDraftRepository
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.repository.ChatRepository
import com.barkfluff.client.grpc.TokenValidity
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.ChatFolderGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.gateway.UserSettingsGateway
import com.barkfluff.client.domain.model.ChatFolder
import com.barkfluff.client.domain.model.ChatListActionUnsupportedException
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.PinnedChatLimitException
import com.barkfluff.client.chatlist.chatUnreadBadgeCount
import com.barkfluff.client.chatlist.chatsForPage
import com.barkfluff.client.chatlist.ChatListActionTarget
import com.barkfluff.client.chatlist.ChatStatePatch
import com.barkfluff.client.chatlist.archiveReturnOnNewMessage
import com.barkfluff.client.chatlist.chatStateFromRemote
import com.barkfluff.client.chat.isLocalSender
import com.barkfluff.client.utils.isSavedMessages
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.utils.FirebaseTokenHelper
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.matchesStoredMediaSession
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

enum class ChatsSyncStatus { UPDATING, OFFLINE }

data class ChatsUiState(
    val allChats: List<ChatSummary> = emptyList(),
    val folders: List<ChatFolder> = emptyList(),
    val selectedFolderId: String? = null,
    val totalChatsCount: Int = 0,
    /** Список выбранной страницы (тот же, что в [pageDisplayItems] под её ключом). */
    val displayItems: List<ChatAdapter.ChatDisplayItem> = emptyList(),
    /** Списки всех страниц: ключ — id папки, null — «Все». */
    val pageDisplayItems: Map<String?, List<ChatAdapter.ChatDisplayItem>> = emptyMap(),
    val syncStatus: ChatsSyncStatus? = null,
    val isRealtimeReconnecting: Boolean = false,
    val unreadCount: Int = 0,
    /** false, пока нет ни кэша, ни серверного списка — UI показывает скелетон. */
    val contentAvailable: Boolean = false,
    val isLoadingNextPage: Boolean = false,
    /** Архив: количество загруженных архивных чатов и их счётчик непрочитанного (для строки «Архив»). */
    val archivedCount: Int = 0,
    val archivedUnreadCount: Int = 0,
    /** Имена первых загруженных архивных чатов для второй строки «Архив»; неразрешённые имена пропускаются. */
    val archivedPreview: String = "",
)

/** Строка сообщения о неудачном действии над чатом в списке (главный список и архив). */
internal fun chatActionFailureMessageRes(error: Throwable): Int = when (error) {
    is ChatListActionUnsupportedException -> R.string.chat_list_action_unsupported
    is PinnedChatLimitException -> R.string.chat_pin_limit
    else -> R.string.chat_action_failed
}

sealed interface ChatsEvent {
    data object NavigateToLogin : ChatsEvent
    /** Identity rejected the refresh token: wipe account crypto state before Login. */
    data class SessionRejected(val validity: TokenValidity) : ChatsEvent
    /** Аватар/профиль могли подтянуться при первом входе — перерисовать шапку. */
    data object RefreshUserAvatar : ChatsEvent
    data class ChatLoadError(val message: String) : ChatsEvent
    /** Действие над чатом в списке не выполнено: показать сообщение и откатить изменение. */
    data class ChatArchived(val chatId: String) : ChatsEvent
    data class ChatActionFailed(val messageRes: Int) : ChatsEvent
    /** Входящий секретный инвайт принят: открыть созданный чат. */
    data class OpenSecretChat(val chatId: String) : ChatsEvent
}

internal fun validChatSummaries(chats: List<ChatSummary>): List<ChatSummary> =
    chats.filter { chat -> runCatching { UUID.fromString(chat.id) }.isSuccess }

internal val chatSummaryOrder: Comparator<ChatSummary> =
    compareByDescending<ChatSummary> { it.lastActivityAt }
        .thenByDescending { it.lastMessage?.id ?: 0L }
        .thenBy { it.id }

/** Порядок показа: закреплённые сверху (позже закреплённые выше), остальные — как в [chatSummaryOrder]. */
internal val chatDisplayOrder: Comparator<ChatSummary> =
    compareByDescending<ChatSummary> { it.pinned }
        .thenByDescending { it.pinnedAt }
        .thenByDescending { it.lastActivityAt }
        .thenByDescending { it.lastMessage?.id ?: 0L }
        .thenBy { it.id }

internal fun sortChatSummaries(chats: Iterable<ChatSummary>): List<ChatSummary> =
    chats.sortedWith(chatSummaryOrder)

internal fun reconcileChatList(
    cachedChats: List<ChatSummary>,
    remoteChats: List<ChatSummary>,
    isCompleteSnapshot: Boolean,
): List<ChatSummary> {
    val validRemoteChats = validChatSummaries(remoteChats)
    val candidates = if (isCompleteSnapshot) {
        validRemoteChats
    } else {
        // Сервер отдаёт страницы по убыванию активности: кешированный чат новее последнего
        // загруженного, но отсутствующий в ответе, скрыт или удалён (DeleteChat).
        val remoteIds = validRemoteChats.mapTo(HashSet()) { it.id }
        val oldestLoaded = validRemoteChats.minOfOrNull { it.lastActivityAt }
        validChatSummaries(cachedChats).filter { cached ->
            cached.id in remoteIds || oldestLoaded == null || cached.lastActivityAt < oldestLoaded
        } + validRemoteChats
    }
    return sortChatSummaries(candidates.associateBy { it.id }.values)
}

internal fun chatReadOverlayEventForScope(
    event: com.barkfluff.client.cache.ChatReadOverlayEvent,
    scopeId: String?,
): ChatListRealtimeEvent? {
    if (scopeId == null) return null
    return when (event) {
        is ChatReadMessages -> if (event.scopeId == scopeId) ChatListRealtimeEvent.ReadMessages(
            scopeId = event.scopeId,
            chatId = event.chatId,
            messageIds = event.messageIds,
            locallyAdjustedMessageIds = event.locallyAdjustedMessageIds,
            occurredAtMillis = event.occurredAtMillis,
        ) else null
        is ChatReadConfirmed -> if (event.scopeId == scopeId) ChatListRealtimeEvent.ReadConfirmed(
            event.scopeId, event.chatId, event.messageId, event.occurredAtMillis, event.requiresListRefresh,
        ) else null
        is ChatReadRejected -> if (event.scopeId == scopeId) ChatListRealtimeEvent.ReadRejected(
            scopeId = event.scopeId,
            chatId = event.chatId,
            messageIds = event.messageIds,
            locallyAdjustedMessageIds = event.locallyAdjustedMessageIds,
            occurredAtMillis = event.occurredAtMillis,
        ) else null
    }
}

internal fun filterReadEventsForSnapshot(
    events: List<ChatListRealtimeEvent>,
    scopeId: String,
    requestStartedAtMillis: Long,
    authoritativeChatIds: Set<String>? = null,
): List<ChatListRealtimeEvent> {
    fun shouldKeepReadEvent(eventScopeId: String, chatId: String, occurredAtMillis: Long): Boolean =
        eventScopeId == scopeId &&
            (authoritativeChatIds?.contains(chatId) == false || occurredAtMillis >= requestStartedAtMillis)
    return events.mapNotNull { event ->
        when (event) {
            is ChatListRealtimeEvent.ReadMessages -> event.takeIf {
                shouldKeepReadEvent(it.scopeId, it.chatId, it.occurredAtMillis)
            }
            is ChatListRealtimeEvent.ReadConfirmed -> event.takeIf {
                shouldKeepReadEvent(it.scopeId, it.chatId, it.occurredAtMillis)
            }
            is ChatListRealtimeEvent.ReadRejected -> event.takeIf {
                shouldKeepReadEvent(it.scopeId, it.chatId, it.occurredAtMillis)
            }
            else -> event
        }
    }
}

internal fun hiddenChatIds(events: List<ChatListRealtimeEvent>): Set<String> =
    events.filterIsInstance<ChatListRealtimeEvent.Hidden>().mapTo(LinkedHashSet()) { it.chatId }

internal fun retainLocalReadBadgeOwnersForUnlistedChats(
    owners: Set<LocalReadBadgeOwner>,
    authoritativeChatIds: Set<String>,
): Set<LocalReadBadgeOwner> = owners.filterTo(linkedSetOf()) { it.chatId !in authoritativeChatIds }

internal sealed interface ChatListRealtimeEvent {
    val chatId: String

    data class NewMessage(
        override val chatId: String,
        val senderId: Long,
        val messageId: Long,
        val text: String,
        val sentAtMillis: Long,
        val senderUuid: String = "",
    ) : ChatListRealtimeEvent

    data class PrivateMessage(
        override val chatId: String,
        val senderId: Long,
        val messageId: Long,
        val sentAtMillis: Long,
    ) : ChatListRealtimeEvent

    data class Read(override val chatId: String, val throughMessageId: Long = 0L) : ChatListRealtimeEvent
    data class ReadMessages(
        val scopeId: String,
        override val chatId: String,
        val messageIds: List<Long>,
        val locallyAdjustedMessageIds: List<Long> = messageIds,
        val occurredAtMillis: Long = System.currentTimeMillis(),
    ) : ChatListRealtimeEvent
    data class ReadConfirmed(
        val scopeId: String,
        override val chatId: String,
        val messageId: Long,
        val occurredAtMillis: Long,
        val requiresListRefresh: Boolean = false,
    ) : ChatListRealtimeEvent
    data class ReadRejected(
        val scopeId: String,
        override val chatId: String,
        val messageIds: List<Long>,
        val locallyAdjustedMessageIds: List<Long>,
        val occurredAtMillis: Long = System.currentTimeMillis(),
    ) : ChatListRealtimeEvent
    data class Hidden(override val chatId: String) : ChatListRealtimeEvent

    /** Состояние чата в списке: с сервера (ChatListStateChanged) или локальное, оптимистичное и откат. */
    data class ChatStateChanged(override val chatId: String, val patch: ChatStatePatch) : ChatListRealtimeEvent
}

internal class ChatListEventJournal(initialEvents: List<ChatListRealtimeEvent> = emptyList()) {
    private val events = initialEvents.toMutableList()

    fun record(event: ChatListRealtimeEvent) {
        events += event
    }

    fun snapshot(): List<ChatListRealtimeEvent> = events.toList()
}

internal fun mergeChatListSnapshot(
    cachedChats: List<ChatSummary>,
    remoteChats: List<ChatSummary>,
    isCompleteSnapshot: Boolean,
    realtimeEvents: List<ChatListRealtimeEvent>,
    currentUserId: Long,
): List<ChatSummary> = applyChatListRealtimeEvents(
    reconcileChatList(cachedChats, remoteChats, isCompleteSnapshot),
    realtimeEvents,
    currentUserId,
)

internal fun applyChatListRealtimeEvents(
    initialChats: List<ChatSummary>,
    events: List<ChatListRealtimeEvent>,
    currentUserId: Long,
): List<ChatSummary> = reduceChatListRealtimeEvents(initialChats, events, currentUserId).chats

internal data class ChatListEventReduction(
    val chats: List<ChatSummary>,
    val localReadBadgeOwners: Set<LocalReadBadgeOwner>,
)

internal fun reduceChatListRealtimeEvents(
    initialChats: List<ChatSummary>,
    events: List<ChatListRealtimeEvent>,
    currentUserId: Long,
    initialLocalReadBadgeOwners: Set<LocalReadBadgeOwner> = emptySet(),
): ChatListEventReduction {
    val chats = initialChats.associateBy { it.id }.toMutableMap()
    val hiddenChatIds = mutableSetOf<String>()
    val readThroughByChat = mutableMapOf<String, Long>()
    val seenMessageIds = mutableMapOf<String, MutableSet<Long>>()
    val readMessageIdsByChat = mutableMapOf<Pair<String, String>, MutableSet<Long>>()
    val confirmedReadIdsByChat = mutableMapOf<Pair<String, String>, MutableSet<Long>>()
    val locallyAppliedBadgeIds = mutableMapOf<Pair<String, String>, MutableSet<Long>>()
    val rejectedMessageIdsByChat = mutableMapOf<Pair<String, String>, MutableSet<Long>>()
    val activeLocalReadBadgeOwners = initialLocalReadBadgeOwners.toMutableSet()
    initialLocalReadBadgeOwners.forEach { owner ->
        locallyAppliedBadgeIds.getOrPut(owner.scopeId to owner.chatId) { mutableSetOf() }.add(owner.messageId)
    }

    events.forEach { event ->
        when (event) {
            is ChatListRealtimeEvent.Hidden -> {
                hiddenChatIds += event.chatId
                chats.remove(event.chatId)
                activeLocalReadBadgeOwners.removeAll { it.chatId == event.chatId }
                locallyAppliedBadgeIds.keys.removeAll { it.second == event.chatId }
            }

            is ChatListRealtimeEvent.ChatStateChanged -> {
                val chat = chats[event.chatId] ?: return@forEach
                chats[event.chatId] = event.patch.applyTo(chat)
            }

            is ChatListRealtimeEvent.Read -> {
                val chat = chats[event.chatId]
                if (chat == null || event.throughMessageId <= 0L ||
                    chat.firstUnreadMessageId <= 0L || chat.firstUnreadMessageId <= event.throughMessageId
                ) {
                    readThroughByChat[event.chatId] = maxOf(
                        readThroughByChat[event.chatId] ?: 0L,
                        event.throughMessageId,
                    )
                    if (chat != null) {
                        chats[event.chatId] = chat.copy(countUnread = 0L, firstUnreadMessageId = 0L)
                    }
                    if (event.throughMessageId > 0L) {
                        val clearedOwners = activeLocalReadBadgeOwners.filter {
                            it.chatId == event.chatId && it.messageId <= event.throughMessageId
                        }
                        clearedOwners.forEach { owner ->
                            activeLocalReadBadgeOwners.remove(owner)
                            locallyAppliedBadgeIds[owner.scopeId to owner.chatId]?.remove(owner.messageId)
                        }
                    }
                }
            }

            is ChatListRealtimeEvent.ReadMessages -> {
                val chat = chats[event.chatId] ?: return@forEach
                val key = event.scopeId to event.chatId
                val seen = readMessageIdsByChat.getOrPut(key) { mutableSetOf() }
                val newlyReadIds = event.messageIds.asSequence()
                    .filter { it > 0L }
                    .distinct()
                    .filter { id -> seen.add(id) }
                    .toList()
                if (newlyReadIds.isEmpty()) return@forEach
                var current = chat
                newlyReadIds.forEach { id ->
                    if (id in event.locallyAdjustedMessageIds && current.countUnread > 0L &&
                        current.firstUnreadMessageId == id && id !in locallyAppliedBadgeIds[key].orEmpty()
                    ) {
                        locallyAppliedBadgeIds.getOrPut(key) { mutableSetOf() }.add(id)
                        activeLocalReadBadgeOwners += LocalReadBadgeOwner(event.scopeId, event.chatId, id)
                        current = current.copy(
                            countUnread = current.countUnread - 1L,
                            firstUnreadMessageId = 0L,
                        )
                    }
                    rejectedMessageIdsByChat.getOrPut(key) { mutableSetOf() }.remove(id)
                }
                chats[event.chatId] = current
            }

            is ChatListRealtimeEvent.ReadConfirmed -> {
                val chat = chats[event.chatId] ?: return@forEach
                val key = event.scopeId to event.chatId
                val seen = confirmedReadIdsByChat.getOrPut(key) { mutableSetOf() }
                if (!seen.add(event.messageId) || event.messageId in locallyAppliedBadgeIds[key].orEmpty()) {
                    return@forEach
                }
                if (chat.countUnread > 0L && chat.firstUnreadMessageId == event.messageId) {
                    chats[event.chatId] = chat.copy(
                        countUnread = chat.countUnread - 1L,
                        firstUnreadMessageId = 0L,
                    )
                }
            }

            is ChatListRealtimeEvent.ReadRejected -> {
                val chat = chats[event.chatId] ?: return@forEach
                val key = event.scopeId to event.chatId
                val newlyRejectedIds = event.messageIds.asSequence()
                    .filter { it > 0L }
                    .distinct()
                    .filter { id -> rejectedMessageIdsByChat.getOrPut(key) { mutableSetOf() }.add(id) }
                    .toList()
                if (newlyRejectedIds.isEmpty()) return@forEach
                val appliedIds = locallyAppliedBadgeIds.getOrPut(key) { mutableSetOf() }
                val alreadyReadThrough = readThroughByChat[event.chatId] ?: 0L
                val restorableIds = newlyRejectedIds.filter { id ->
                    id in appliedIds && id > alreadyReadThrough
                }
                restorableIds.forEach { id ->
                    appliedIds.remove(id)
                    activeLocalReadBadgeOwners.remove(LocalReadBadgeOwner(event.scopeId, event.chatId, id))
                    readMessageIdsByChat.getOrPut(key) { mutableSetOf() }.remove(id)
                }
                if (restorableIds.isNotEmpty()) {
                    val firstUnread = if (chat.firstUnreadMessageId > 0L) {
                        minOf(chat.firstUnreadMessageId, restorableIds.min())
                    } else restorableIds.min()
                    chats[event.chatId] = chat.copy(
                        countUnread = (chat.countUnread + restorableIds.size).coerceAtMost(Long.MAX_VALUE),
                        firstUnreadMessageId = firstUnread,
                    )
                }
            }

            is ChatListRealtimeEvent.NewMessage -> {
                if (event.chatId in hiddenChatIds) return@forEach

                val chat = chats[event.chatId] ?: ChatSummary(
                    id = event.chatId,
                    title = "",
                    picture = "",
                    isGroupChat = false,
                    lastMessage = null,
                    memberIds = listOf(currentUserId, event.senderId).filter { it > 0L }.distinct(),
                    remotePeerUuid = event.senderUuid.takeIf { event.senderId <= 0L }.orEmpty(),
                    isFederated = event.senderId <= 0L && event.senderUuid.isNotBlank(),
                    countUnread = 0L,
                    firstUnreadMessageId = 0L,
                )
                val previousMessageId = chat.lastMessage?.id ?: 0L
                val isNewer = event.messageId > previousMessageId || event.sentAtMillis > chat.lastActivityAt
                val messageIsNew = event.messageId > previousMessageId &&
                    seenMessageIds.getOrPut(event.chatId) { mutableSetOf() }.add(event.messageId)
                val isIncoming = !isLocalSender(event.senderId, currentUserId)
                val readThrough = readThroughByChat[event.chatId]
                val isAfterRead = readThrough != null && event.messageId > readThrough
                val unread = if (isIncoming && messageIsNew &&
                    (isAfterRead || (readThrough == null && isNewer))
                ) incrementUnread(chat.countUnread) else chat.countUnread
                val lastMessage = if (isNewer || chat.lastMessage == null) {
                    com.barkfluff.client.domain.model.LastMessageSummary(
                        id = event.messageId,
                        senderId = event.senderId,
                        text = event.text,
                        sentAt = event.sentAtMillis,
                        readBy = listOf(event.senderId),
                        senderUuid = event.senderUuid,
                    )
                } else {
                    chat.lastMessage
                }
                chats[event.chatId] = chat.copy(
                    lastMessage = lastMessage,
                    lastActivityAt = maxOf(chat.lastActivityAt, event.sentAtMillis),
                    countUnread = unread,
                    firstUnreadMessageId = when {
                        unread == 0L -> 0L
                        chat.countUnread == 0L && isIncoming -> event.messageId
                        else -> chat.firstUnreadMessageId
                    },
                )
            }

            is ChatListRealtimeEvent.PrivateMessage -> {
                if (event.chatId in hiddenChatIds) return@forEach

                val chat = chats[event.chatId] ?: ChatSummary(
                    id = event.chatId,
                    title = "",
                    picture = "",
                    isGroupChat = false,
                    lastMessage = null,
                    memberIds = listOf(currentUserId, event.senderId).filter { it > 0L }.distinct(),
                    countUnread = 0L,
                    firstUnreadMessageId = 0L,
                    chatType = Shared.ChatType.CHAT_TYPE_PRIVATE,
                )
                val isIncoming = !isLocalSender(event.senderId, currentUserId)
                val previousMessageId = chat.lastMessage?.id ?: 0L
                val isNewer = event.messageId > previousMessageId || event.sentAtMillis > chat.lastActivityAt
                val messageIsNew = event.messageId > previousMessageId &&
                    seenMessageIds.getOrPut(event.chatId) { mutableSetOf() }.add(event.messageId)
                val readThrough = readThroughByChat[event.chatId]
                val isAfterRead = readThrough != null && event.messageId > readThrough
                val unread = if (isIncoming && messageIsNew && isNewer &&
                    (readThrough == null || isAfterRead)
                ) {
                    incrementUnread(chat.countUnread)
                } else {
                    chat.countUnread
                }
                chats[event.chatId] = chat.copy(
                    lastMessage = if (isNewer || chat.lastMessage == null) {
                        com.barkfluff.client.domain.model.LastMessageSummary(
                            id = event.messageId,
                            senderId = event.senderId,
                            text = "",
                            sentAt = event.sentAtMillis,
                            readBy = listOf(event.senderId),
                        )
                    } else {
                        chat.lastMessage
                    },
                    lastActivityAt = maxOf(chat.lastActivityAt, event.sentAtMillis),
                    countUnread = unread,
                    firstUnreadMessageId = if (unread > 0L && chat.countUnread == 0L && isIncoming && messageIsNew) {
                        event.messageId
                    } else {
                        chat.firstUnreadMessageId
                    },
                )
            }
        }
    }

    return ChatListEventReduction(
        chats = sortChatSummaries(chats.values.filterNot { it.id in hiddenChatIds }),
        localReadBadgeOwners = activeLocalReadBadgeOwners,
    )
}

private fun incrementUnread(count: Long): Long =
    if (count == Long.MAX_VALUE) count else count + 1L

internal fun resolveOtherUserId(
    memberIds: List<Long>,
    currentUserId: Long,
    cachedUserId: Long = 0L,
): Long? {
    if (currentUserId <= 0L) return null
    return memberIds.firstOrNull { it > 0L && it != currentUserId }
        ?: cachedUserId.takeIf { it > 0L && it != currentUserId }
}

internal class ChatDisplayResolver(
    private val loadUser: suspend (Long) -> Result<UserProfile>,
    private val saveDisplay: suspend (String, CachedChatDisplay) -> Unit,
    private val saveDisplays: suspend (Map<String, CachedChatDisplay>) -> Unit = { updates ->
        updates.forEach { (chatId, display) -> saveDisplay(chatId, display) }
    },
) {
    private val displays = linkedMapOf<String, CachedChatDisplay>()
    private val resolvedProfiles = mutableSetOf<String>()
    private val failedProfileLoads = mutableSetOf<String>()
    private val profilesInFlight = mutableSetOf<String>()

    fun loadCachedDisplays(cached: Map<String, CachedChatDisplay>, currentUserId: Long) {
        displays.clear()
        resolvedProfiles.clear()
        failedProfileLoads.clear()
        profilesInFlight.clear()
        cached.forEach { (chatId, display) ->
            displays[chatId] = display.copy(
                otherUserId = resolveOtherUserId(emptyList(), currentUserId, display.otherUserId) ?: 0L,
            )
        }
    }

    /** Ошибки профиля повторяются после следующего явного обновления списка. */
    fun beginChatListRefresh() {
        resolvedProfiles.clear()
        failedProfileLoads.clear()
    }

    suspend fun cacheChatList(chats: List<ChatSummary>, currentUserId: Long) {
        val updates = linkedMapOf<String, CachedChatDisplay>()
        chats.filterNot { it.isGroupChat }.forEach { chat ->
            val peerId = resolveOtherUserId(
                chat.memberIds,
                currentUserId,
                displays[chat.id]?.otherUserId ?: 0L,
            ) ?: 0L
            remember(
                chat.id,
                CachedChatDisplay(
                    title = chat.title,
                    avatarFileId = chatAvatarFileId(chat),
                    otherUserId = peerId,
                    accountStatus = displays[chat.id]?.accountStatus ?: AccountStatus.ACTIVE,
                ),
                currentUserId,
            )?.let { updates[chat.id] = it }
        }
        if (updates.isNotEmpty()) saveDisplays(updates)
    }

    fun resolveCached(
        chat: ChatSummary,
        currentUserId: Long,
        defaultTitle: String,
        blockedUserTitle: String,
        deletedUserTitle: String,
    ): ChatAdapter.ChatDisplayItem {
        if (chat.isGroupChat) {
            return ChatAdapter.ChatDisplayItem(
                chatData = chat,
                displayTitle = chat.title.ifBlank { defaultTitle },
                displayAvatarFileId = chatAvatarFileId(chat),
            )
        }

        val cached = displays[chat.id]
        val otherUserId = resolveOtherUserId(chat.memberIds, currentUserId, cached?.otherUserId ?: 0L)
        val restricted = cached?.accountStatus?.let { it != AccountStatus.ACTIVE } == true
        val title = when {
            restricted && cached?.accountStatus in setOf(AccountStatus.PENDING_DELETION, AccountStatus.DELETED) -> deletedUserTitle
            restricted -> blockedUserTitle
            else -> chat.title.ifBlank { cached?.title.orEmpty() }
        }
        val avatarFileId = if (restricted) null else chatAvatarFileId(chat).ifBlank { cached?.avatarFileId.orEmpty() }
        return ChatAdapter.ChatDisplayItem(
            chatData = chat,
            displayTitle = title.ifBlank { defaultTitle },
            displayAvatarFileId = avatarFileId?.ifBlank { null },
            otherUserId = otherUserId ?: 0L,
            accountStatus = cached?.accountStatus ?: AccountStatus.ACTIVE,
        )
    }

    fun resolveCachedChats(
        chats: List<ChatSummary>,
        currentUserId: Long,
        defaultTitle: String,
        blockedUserTitle: String,
        deletedUserTitle: String,
    ): List<ChatAdapter.ChatDisplayItem> = chats.map {
        resolveCached(it, currentUserId, defaultTitle, blockedUserTitle, deletedUserTitle)
    }

    suspend fun resolveMissingProfiles(chats: List<ChatSummary>, currentUserId: Long) {
        for (chat in chats) {
            if (chat.isGroupChat) continue
            val cached = displays[chat.id]

            val otherUserId = resolveOtherUserId(chat.memberIds, currentUserId, cached?.otherUserId ?: 0L)
                ?: continue
            if (chat.id in resolvedProfiles ||
                chat.id in failedProfileLoads || !profilesInFlight.add(chat.id)
            ) continue

            try {
                val result = try {
                    loadUser(otherUserId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                val user = result.getOrNull()
                if (user == null) {
                    result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                    // Ошибка не становится отрицательным кешем: следующая загрузка списка повторит запрос.
                    failedProfileLoads += chat.id
                    continue
                }

                resolvedProfiles += chat.id
                val restricted = user.accountStatus != AccountStatus.ACTIVE
                val avatarFileId = if (restricted) null else {
                    user.profilePicturePreviewFileId.ifBlank { user.profilePictureFileId }.ifBlank { null }
                }
                val title = if (restricted) "" else "${user.firstName} ${user.lastName}".trim().ifBlank { user.username }
                remember(
                    chat.id,
                    CachedChatDisplay(title, avatarFileId, otherUserId, user.accountStatus),
                    currentUserId,
                )?.let { saveDisplay(chat.id, it) }
            } finally {
                profilesInFlight -= chat.id
            }
        }
    }

    private fun remember(chatId: String, candidate: CachedChatDisplay, currentUserId: Long): CachedChatDisplay? {
        val existing = displays[chatId]
        val restricted = candidate.accountStatus != AccountStatus.ACTIVE
        val display = CachedChatDisplay(
            title = if (restricted) "" else candidate.title.ifBlank { existing?.title.orEmpty() },
            avatarFileId = if (restricted) null else candidate.avatarFileId?.takeIf { it.isNotBlank() } ?: existing?.avatarFileId,
            otherUserId = resolveOtherUserId(emptyList(), currentUserId, candidate.otherUserId)
                ?: resolveOtherUserId(emptyList(), currentUserId, existing?.otherUserId ?: 0L)
                ?: 0L,
            accountStatus = candidate.accountStatus,
        )
        if (display != existing &&
            (display.title.isNotBlank() || display.avatarFileId != null || display.otherUserId > 0L)
        ) {
            displays[chatId] = display
            return display
        }
        return null
    }

    private fun chatAvatarFileId(chat: ChatSummary): String =
        chat.picturePreviewFileId.ifBlank { chat.pictureFileId }
}

/**
 * Состояние списка чатов: домен (allChats/folders/пагинация), realtime-зеркалирование,
 * unread-счётчики и разрешение отображаемых имён/аватаров — в StateFlow. Fragment отвечает
 * только за рендер (DiffUtil в ChatAdapter) и жесты.
 */
@HiltViewModel
class ChatsViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val authGateway: AuthGateway,
    private val userProfileGateway: UserProfileGateway,
    private val chatDirectoryGateway: ChatDirectoryGateway,
    private val chatFolderGateway: ChatFolderGateway,
    private val realtimeService: RealtimeService,
    private val chatCacheRepository: ChatCacheRepository,
    private val chatDraftRepository: ChatDraftRepository,
    private val userSettingsGateway: UserSettingsGateway,
    private val chatRepository: ChatRepository,
    private val secretChatRepository: SecretChatRepository,
) : ViewModel(), ChatListActionTarget {

    companion object {
        private const val TAG = "ChatsViewModel"
        /** Сколько архивных чатов перечислять во второй строке «Архив». */
        private const val ARCHIVE_PREVIEW_CHATS = 3
    }

    private val _uiState = MutableStateFlow(ChatsUiState())
    val uiState: StateFlow<ChatsUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<ChatsEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<ChatsEvent> = _events.asSharedFlow()

    private val globalParam = GlobalParam(appContext)
    private val networkAvailability = (appContext as BarkFluffApplication).networkAvailability

    private var initialized = false
    private var cacheScope: CacheScope? = null
    private var hasAppliedRemoteChats = false
    private val displayResolver = ChatDisplayResolver(
        loadUser = userProfileGateway::user,
        saveDisplay = { chatId, display ->
            cacheScope?.let { scope ->
                runCatching { chatCacheRepository.saveDisplay(scope, chatId, display) }
                    .onFailure { Log.w(TAG, "Не удалось сохранить отображение чата", it) }
            }
        },
        saveDisplays = { displays ->
            cacheScope?.let { scope ->
                runCatching { chatCacheRepository.saveDisplays(scope, displays) }
                    .onFailure { Log.w(TAG, "Не удалось сохранить отображения чатов", it) }
            }
        },
    )
    private var localDraftStates: Map<String, Boolean> = emptyMap()
    private var secretRows: List<ChatAdapter.ChatDisplayItem> = emptyList()
    private val secretPeerTitles = mutableMapOf<Long, String>()
    private val secretInvitesInFlight = mutableSetOf<String>()
    private var loadChatsJob: Job? = null
    private var loadNextPageJob: Job? = null
    private var tokenCheckJob: Job? = null
    private var chatCacheHydrationJob: Job? = null
    private var refreshDisplayJob: Job? = null
    private var connectionCheckJob: Job? = null
    private var unknownChatRefreshJob: Job? = null
    private var activeChatListJournal: ChatListEventJournal? = null
    private val pendingChatListEvents = mutableListOf<ChatListRealtimeEvent>()
    private var pendingEventsBaseChats: List<ChatSummary>? = null
    private var pendingEventsBaseLocalReadBadgeOwners: Set<LocalReadBadgeOwner> = emptySet()
    private var activeLocalReadBadgeOwners: Set<LocalReadBadgeOwner> = emptySet()
    private val appliedReadMessagesByChat = mutableMapOf<Pair<String, String>, MutableSet<Long>>()
    private val appliedConfirmedReadMessagesByChat = mutableMapOf<Pair<String, String>, MutableSet<Long>>()
    private val rejectedReadMessagesByChat = mutableMapOf<Pair<String, String>, MutableSet<Long>>()
    private val lastChatListSnapshotStartedAtByChat = mutableMapOf<String, Long>()
    private var hasSeenRealtimeConnection = false
    private var realtimeConnectionInterrupted = false
    private var pendingDisplayRefresh = false
    private val chatListCacheMutex = Mutex()

    /** Идемпотентная инициализация: подписки + первая загрузка. */
    fun initialize() {
        if (initialized) return
        initialized = true
        cacheScope = CacheScope.from(globalParam)

        subscribeToRealtimeEvents()
        subscribeToSecretChats()

        viewModelScope.launch {
            chatDraftRepository.drafts.collect { drafts ->
                localDraftStates = drafts.mapValues { it.value.isActive }
                applyFolderFilter()
            }
        }
        viewModelScope.launch {
            try {
                chatDraftRepository.loadLocal()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not load cached drafts", error)
            }
        }

        hydrateChatsFromCache()
        checkTokenAndLoadChats()
        viewModelScope.launch {
            var previous = networkAvailability.value
            networkAvailability.collect { availability ->
                if (availability == NetworkAvailability.NONE) showOffline()
                else if (availability.isRestoredFrom(previous)) checkTokenAndLoadChats()
                previous = availability
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Загрузка
    // ═══════════════════════════════════════════════════════════════

    private fun hydrateChatsFromCache() {
        val scope = cacheScope ?: return
        chatCacheHydrationJob = viewModelScope.launch {
            val snapshot = runCatching { chatCacheRepository.readChatList(scope) }.getOrNull()
                ?: return@launch
            if (hasAppliedRemoteChats) return@launch

            val cachedChats = validChatSummaries(snapshot.chats)
            val cachedChatIds = cachedChats.mapTo(HashSet()) { it.id }
            pendingEventsBaseChats = cachedChats
            pendingEventsBaseLocalReadBadgeOwners = snapshot.localReadBadgeOwners
                .filterTo(linkedSetOf()) { it.scopeId == scope.id && it.chatId in cachedChatIds }
            val reduction = reduceChatListRealtimeEvents(
                cachedChats,
                pendingChatListEvents,
                globalParam.userId,
                pendingEventsBaseLocalReadBadgeOwners,
            )
            val hydratedChats = reduction.chats
            activeLocalReadBadgeOwners = reduction.localReadBadgeOwners
            val hiddenCachedIds = pendingChatListEvents
                .filterIsInstance<ChatListRealtimeEvent.Hidden>()
                .mapTo(HashSet()) { it.chatId }
                .intersect(cachedChats.mapTo(HashSet()) { it.id })
            _uiState.value = _uiState.value.copy(
                allChats = hydratedChats,
                folders = snapshot.folders,
                totalChatsCount = (snapshot.totalCount - hiddenCachedIds.size).coerceAtLeast(0),
                contentAvailable = true,
            )
            displayResolver.loadCachedDisplays(snapshot.displays, globalParam.userId)
            realtimeService.changeOnlineSubscription(hydratedChats.flatMap { it.memberIds }.distinct())
            applyFolderFilter()
        }
    }

    /** Кнопка «повторить» в шапке: полный проход проверки токена + загрузка. */
    fun retry() {
        checkTokenAndLoadChats()
    }

    private fun checkTokenAndLoadChats() {
        tokenCheckJob?.cancel()
        tokenCheckJob = viewModelScope.launch {
            chatCacheHydrationJob?.join()
            _uiState.value = _uiState.value.copy(syncStatus = ChatsSyncStatus.UPDATING)
            if (globalParam.refreshToken == null) {
                _events.tryEmit(ChatsEvent.NavigateToLogin)
                return@launch
            }
            if (!applyTokenValidity()) return@launch

            val expectedUserId = globalParam.userId
            val expectedScopeId = CacheScope.from(globalParam)?.id
            val needsSessionActivation = expectedScopeId == null || !MediaSessionGate.isOpen(expectedScopeId)
            val needsProfileRefresh = globalParam.pictureFileId.isBlank() && globalParam.picturePreviewFileId.isBlank()
            if (needsSessionActivation || needsProfileRefresh) {
                val mediaActivationAttempt = MediaSessionGate.captureActivationAttempt()
                val userDataResult = userProfileGateway.currentUser()
                if (userDataResult.isSuccess) {
                    val userData = userDataResult.getOrNull()
                    if (userData != null) {
                        val currentScopeId = CacheScope.from(globalParam)?.id
                        if (matchesStoredMediaSession(
                                expectedScopeId,
                                currentScopeId,
                                expectedUserId,
                                userData.userId,
                            )
                        ) {
                            val activated = !needsSessionActivation ||
                                MediaSessionGate.activate(expectedScopeId, mediaActivationAttempt) != null
                            if (activated) {
                                globalParam.pictureFileId = userData.profilePictureFileId
                                globalParam.picturePreviewFileId = userData.profilePicturePreviewFileId
                                globalParam.picturePreviewUrl = userData.profilePicturePreviewUrl
                                globalParam.profilePictureUrl = userData.profilePictureUrl
                            }
                        }
                    }
                }
            }

            _events.tryEmit(ChatsEvent.RefreshUserAvatar)
            loadChats()
            sendFirebaseToken()
        }
    }

    fun loadChats() {
        if (networkAvailability.value == NetworkAvailability.NONE) {
            showOffline()
            return
        }
        loadChatsJob?.cancel()
        loadNextPageJob?.cancel()
        if (_uiState.value.isLoadingNextPage) {
            _uiState.value = _uiState.value.copy(isLoadingNextPage = false)
        }
        val requestStartState = _uiState.value
        val requestBaseChats = pendingEventsBaseChats ?: requestStartState.allChats
        val journal = ChatListEventJournal(pendingChatListEvents)
        activeChatListJournal = journal
        displayResolver.beginChatListRefresh()
        loadChatsJob = viewModelScope.launch {
            chatCacheHydrationJob?.join()
            _uiState.value = _uiState.value.copy(syncStatus = ChatsSyncStatus.UPDATING)
            try {
                // Параллельно: чаты и папки. Чаты критичны, папки — нет.
                val requestStartedAtMillis = System.currentTimeMillis()
                val (chatsResult, foldersResult) = coroutineScope {
                    val chatsDeferred = async { chatDirectoryGateway.chats() }
                    val foldersDeferred = async { chatFolderGateway.folders() }
                    chatsDeferred.await() to foldersDeferred.await()
                }

                if (chatsResult.isSuccess) {
                    val page = chatsResult.getOrNull()!!
                    val refreshedChats = page.chats.toMutableList()
                    var nextOffset = refreshedChats.size
                    for (pageIndex in 1 until 3) {
                        if (nextOffset >= page.totalCount) break
                        val nextPage = chatDirectoryGateway.chats(offset = nextOffset).getOrNull() ?: break
                        refreshedChats += nextPage.chats
                        nextOffset += nextPage.chats.size
                        if (nextPage.chats.isEmpty()) break
                    }

                    val isCompleteSnapshot = refreshedChats.size >= page.totalCount
                    val remoteChats = validChatSummaries(refreshedChats)
                    val remoteIds = remoteChats.mapTo(HashSet()) { it.id }
                    val events = filterReadEventsForSnapshot(
                        journal.snapshot(),
                        cacheScope?.id.orEmpty(),
                        requestStartedAtMillis,
                        authoritativeChatIds = remoteIds,
                    )
                    if (activeChatListJournal !== journal) return@launch
                    remoteChats.forEach { chat ->
                        lastChatListSnapshotStartedAtByChat[chat.id] = maxOf(
                            lastChatListSnapshotStartedAtByChat[chat.id] ?: 0L,
                            requestStartedAtMillis,
                        )
                    }
                    val mergeBaseChats = pendingEventsBaseChats ?: requestBaseChats
                    val baseReadBadgeOwners = if (isCompleteSnapshot) emptySet() else {
                        retainLocalReadBadgeOwnersForUnlistedChats(
                            pendingEventsBaseLocalReadBadgeOwners,
                            remoteIds,
                        )
                    }
                    val reduction = reduceChatListRealtimeEvents(
                        initialChats = reconcileChatList(mergeBaseChats, remoteChats, isCompleteSnapshot),
                        events = events,
                        currentUserId = globalParam.userId,
                        initialLocalReadBadgeOwners = baseReadBadgeOwners,
                    )
                    val merged = reduction.chats
                    activeLocalReadBadgeOwners = reduction.localReadBadgeOwners
                    val state = _uiState.value
                    val newFolders = if (foldersResult.isSuccess) foldersResult.getOrNull() ?: emptyList() else {
                        Log.w(TAG, "Не удалось загрузить папки, продолжаем с прежним списком", foldersResult.exceptionOrNull())
                        state.folders
                    }
                    val selectedFolder = if (
                        state.selectedFolderId != null && newFolders.none { it.folderId == state.selectedFolderId }
                    ) null else state.selectedFolderId
                    val hiddenIds = hiddenChatIds(events)
                    val hiddenIdsStillInResponse = hiddenIds.intersect(remoteIds)
                    val totalCount = (page.totalCount - hiddenIdsStillInResponse.size).coerceAtLeast(0)
                    val removedChatIds = if (isCompleteSnapshot) {
                        (mergeBaseChats.mapTo(HashSet()) { it.id } - merged.mapTo(HashSet()) { it.id }) + hiddenIds
                    } else {
                        hiddenIds
                    }

                    hasAppliedRemoteChats = true
                    _uiState.value = state.copy(
                        allChats = merged,
                        folders = newFolders,
                        totalChatsCount = totalCount,
                        selectedFolderId = selectedFolder,
                        contentAvailable = true,
                        syncStatus = null,
                    )
                    Log.d(TAG, "Загружено ${merged.size} из $totalCount чатов")

                    val replayBase = reconcileChatList(mergeBaseChats, remoteChats, isCompleteSnapshot)
                    pendingChatListEvents.clear()
                    if (isCompleteSnapshot) {
                        pendingEventsBaseChats = merged
                        pendingEventsBaseLocalReadBadgeOwners = reduction.localReadBadgeOwners
                    } else {
                        pendingChatListEvents += events
                        pendingEventsBaseChats = replayBase
                        pendingEventsBaseLocalReadBadgeOwners = baseReadBadgeOwners
                    }
                    activeChatListJournal = null
                    realtimeService.changeOnlineSubscription(merged.flatMap { it.memberIds }.distinct())
                    cacheScope?.let { scope ->
                        runCatching {
                            chatListCacheMutex.withLock {
                                val latest = _uiState.value
                                chatCacheRepository.saveChatPage(
                                    scope = scope,
                                    chats = latest.allChats,
                                    totalCount = latest.totalChatsCount,
                                    folders = latest.folders,
                                    replaceExisting = isCompleteSnapshot,
                                    removedChatIds = removedChatIds,
                                    localReadBadgeOwners = activeLocalReadBadgeOwners,
                                    authoritativeChatIds = remoteIds,
                                    readSnapshotStartedAtMillis = requestStartedAtMillis,
                                )
                            }
                        }.onFailure { Log.w(TAG, "Не удалось сохранить объединённый список чатов", it) }
                    }
                    displayResolver.cacheChatList(merged, globalParam.userId)
                    applyFolderFilter()
                } else {
                    Log.e(TAG, "Ошибка загрузки чатов", chatsResult.exceptionOrNull())
                    if (!_uiState.value.contentAvailable && networkAvailability.value != NetworkAvailability.NONE) {
                        _events.tryEmit(ChatsEvent.ChatLoadError(chatsResult.exceptionOrNull()?.message.orEmpty()))
                    }
                    showOffline()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not refresh chats", error)
                showOffline()
            } finally {
                if (activeChatListJournal === journal) activeChatListJournal = null
            }
        }
    }

    fun loadNextPage() {
        if (networkAvailability.value == NetworkAvailability.NONE || activeChatListJournal != null) return
        val state = _uiState.value
        if (state.isLoadingNextPage || state.allChats.size >= state.totalChatsCount) return
        _uiState.value = state.copy(isLoadingNextPage = true)
        loadNextPageJob = viewModelScope.launch {
            val requestStartedAtMillis = System.currentTimeMillis()
            chatDirectoryGateway.chats(offset = _uiState.value.allChats.size).onSuccess { page ->
                currentCoroutineContext().ensureActive()
                val currentChats = _uiState.value.allChats
                val remoteChats = validChatSummaries(page.chats)
                currentCoroutineContext().ensureActive()
                remoteChats.forEach { chat ->
                    lastChatListSnapshotStartedAtByChat[chat.id] = maxOf(
                        lastChatListSnapshotStartedAtByChat[chat.id] ?: 0L,
                        requestStartedAtMillis,
                    )
                }
                val replayBase = (pendingEventsBaseChats ?: currentChats)
                    .associateBy { it.id }
                    .toMutableMap()
                remoteChats.forEach { replayBase.putIfAbsent(it.id, it) }
                val pageReplayBase = sortChatSummaries(replayBase.values)
                pendingEventsBaseChats = pageReplayBase
                val remoteIds = remoteChats.mapTo(HashSet()) { it.id }
                val baseReadBadgeOwners = retainLocalReadBadgeOwnersForUnlistedChats(
                    pendingEventsBaseLocalReadBadgeOwners,
                    remoteIds,
                )
                pendingEventsBaseLocalReadBadgeOwners = baseReadBadgeOwners
                val events = filterReadEventsForSnapshot(
                    pendingChatListEvents,
                    cacheScope?.id.orEmpty(),
                    requestStartedAtMillis,
                    authoritativeChatIds = remoteIds,
                )
                val reduction = reduceChatListRealtimeEvents(
                    pageReplayBase,
                    events,
                    globalParam.userId,
                    baseReadBadgeOwners,
                )
                val merged = reduction.chats
                activeLocalReadBadgeOwners = reduction.localReadBadgeOwners
                pendingChatListEvents.clear()
                pendingChatListEvents += events
                val hiddenIds = hiddenChatIds(events)
                val totalCount = (page.totalCount - hiddenIds.intersect(remoteIds).size).coerceAtLeast(0)
                _uiState.value = _uiState.value.copy(
                    allChats = merged,
                    totalChatsCount = totalCount,
                )
                cacheScope?.let { scope ->
                    runCatching {
                        chatListCacheMutex.withLock {
                            val latest = _uiState.value
                            chatCacheRepository.saveChatPage(
                                scope,
                                latest.allChats,
                                latest.totalChatsCount,
                                removedChatIds = hiddenIds,
                                localReadBadgeOwners = activeLocalReadBadgeOwners,
                                authoritativeChatIds = remoteIds,
                                readSnapshotStartedAtMillis = requestStartedAtMillis,
                            )
                        }
                    }.onFailure { Log.w(TAG, "Не удалось сохранить следующую страницу чатов", it) }
                }
                currentCoroutineContext().ensureActive()
                realtimeService.changeOnlineSubscription(merged.flatMap { it.memberIds }.distinct())
                applyFolderFilter()
            }.onFailure {
                Log.w(TAG, "Не удалось загрузить следующую страницу чатов", it)
            }
            currentCoroutineContext().ensureActive()
            _uiState.value = _uiState.value.copy(isLoadingNextPage = false)
        }
    }

    /** Возврат из фона: realtime-события терялись — проверяем токен и перезагружаем список. */
    fun reloadFromBackground() {
        if (globalParam.socketMessages.isBlank()) return
        Log.d(TAG, "reloadFromBackground: checking token and reloading chats")
        viewModelScope.launch {
            if (applyTokenValidity()) loadChats()
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Папки и отображаемый список
    // ═══════════════════════════════════════════════════════════════

    /** Выбор папки меняет только показанную страницу: списки всех страниц уже посчитаны в [applyFolderFilter]. */
    fun selectFolder(folderId: String?) {
        val state = _uiState.value
        if (state.selectedFolderId == folderId) return
        _uiState.value = state.copy(
            selectedFolderId = folderId,
            displayItems = state.pageDisplayItems[folderId] ?: resolveCachedDisplayItems(filteredChats(state, folderId)),
        )
    }

    /** Пересчитывает отображаемый список (фильтр папки + черновики + разрешение имён). */
    private fun applyFolderFilter() {
        val state = _uiState.value
        val archived = state.allChats.filter { it.archived }
        val pages = pageDisplayItemsFor(state)
        _uiState.value = state.copy(
            displayItems = selectedDisplayItems(state, pages),
            pageDisplayItems = pages,
            unreadCount = totalUnread(state.allChats),
            archivedCount = archived.size,
            archivedUnreadCount = archived.sumOf { chatUnreadBadgeCount(it) }.toInt(),
            archivedPreview = archivedPreview(archived),
        )

        if (networkAvailability.value == NetworkAvailability.NONE) return
        if (refreshDisplayJob?.isActive == true) {
            pendingDisplayRefresh = true
            return
        }

        refreshDisplayJob = viewModelScope.launch {
            do {
                pendingDisplayRefresh = false
                displayResolver.resolveMissingProfiles(profileChats(_uiState.value), globalParam.userId)
                val latest = _uiState.value
                val pages = pageDisplayItemsFor(latest)
                _uiState.value = latest.copy(
                    displayItems = selectedDisplayItems(latest, pages),
                    pageDisplayItems = pages,
                    unreadCount = totalUnread(latest.allChats),
                )
            } while (pendingDisplayRefresh)
        }
    }

    /** Списки всех страниц списка (фильтр папки + черновики + порядок). */
    private fun pageDisplayItemsFor(state: ChatsUiState): Map<String?, List<ChatAdapter.ChatDisplayItem>> {
        val keys: List<String?> = listOf(null) + state.folders.map { it.folderId }
        return keys.associateWith { key ->
            val chats = resolveCachedDisplayItems(filteredChats(state, key))
            // Секретные чаты не входят в папки; на странице «Все» они над обычными чатами.
            if (key == null) secretRows + chats else chats
        }
    }

    private fun subscribeToSecretChats() {
        viewModelScope.launch {
            secretChatRepository.chatsRevision.collect { refreshSecretRows() }
        }
    }

    /** Строки секретных чатов: входящие приглашения, ожидающие исходящие и принятые чаты. */
    private suspend fun refreshSecretRows() {
        val chats = if (globalParam.secretChatsEnabled) {
            withContext(Dispatchers.IO) { secretChatRepository.listChats() }.filterNot { it.invitationExpired }
        } else {
            emptyList()
        }
        val fallbackTitle = appContext.getString(R.string.chat_title_default)
        secretRows = chats.map { chat ->
            val title = secretPeerTitle(chat.peerUserId) ?: fallbackTitle
            val kind = when {
                chat.accepted -> SecretChatRowKind.ACCEPTED
                chat.role == SecretChatRepository.SecretChatRole.RECIPIENT -> SecretChatRowKind.INCOMING_INVITE
                else -> SecretChatRowKind.OUTGOING_PENDING
            }
            ChatAdapter.ChatDisplayItem(
                chatData = ChatSummary(
                    id = chat.id,
                    title = title,
                    picture = "",
                    isGroupChat = false,
                    lastMessage = null,
                    memberIds = emptyList(),
                    countUnread = 0,
                    firstUnreadMessageId = 0,
                ),
                displayTitle = title,
                displayAvatarFileId = null,
                otherUserId = chat.peerUserId,
                secret = SecretChatListRow(
                    chatId = chat.id,
                    peerUserId = chat.peerUserId,
                    kind = kind,
                    inviteId = if (kind == SecretChatRowKind.INCOMING_INVITE) chat.inviteId else "",
                    greeting = if (kind == SecretChatRowKind.INCOMING_INVITE) chat.initialPlaintext else "",
                ),
            )
        }
        applyFolderFilter()
    }

    private suspend fun secretPeerTitle(userId: Long): String? {
        secretPeerTitles[userId]?.let { return it }
        val profile = userProfileGateway.user(userId).getOrNull() ?: return null
        val title = when (profile.accountStatus) {
            AccountStatus.ACTIVE -> "${profile.firstName} ${profile.lastName}".trim().ifBlank { profile.username }
            AccountStatus.BLOCKED, AccountStatus.UNKNOWN -> appContext.getString(R.string.account_blocked_user)
            AccountStatus.PENDING_DELETION, AccountStatus.DELETED -> appContext.getString(R.string.account_deleted_user)
        }.ifBlank { return null }
        secretPeerTitles[userId] = title
        return title
    }

    fun acceptSecretInvite(row: SecretChatListRow) {
        if (!beginSecretInviteAction(row.inviteId)) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { secretChatRepository.acceptIncomingInvite(row.inviteId) }
                    .onSuccess { chat -> _events.emit(ChatsEvent.OpenSecretChat(chat.id)) }
                    .onFailure { _events.emit(ChatsEvent.ChatActionFailed(R.string.secret_invite_unavailable)) }
            } finally {
                secretInvitesInFlight.remove(row.inviteId)
            }
        }
    }

    fun rejectSecretInvite(row: SecretChatListRow) {
        if (!beginSecretInviteAction(row.inviteId)) return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { secretChatRepository.rejectIncomingInvite(row.inviteId) }
                    .onFailure { _events.emit(ChatsEvent.ChatActionFailed(R.string.secret_invite_reject_failed)) }
            } finally {
                secretInvitesInFlight.remove(row.inviteId)
            }
        }
    }

    /** Отмена собственного ожидающего приглашения: локальный чат удаляется, инвайт на сервере истечёт сам. */
    fun cancelOutgoingSecretChat(row: SecretChatListRow) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { secretChatRepository.cancelOutgoingInvite(row.chatId) }
                .onFailure { _events.emit(ChatsEvent.ChatActionFailed(R.string.secret_invite_cancel_failed)) }
        }
    }

    /**
     * Одно действие на приглашение до ответа: повторное нажатие игнорируется, иначе второй accept
     * увидел бы уже принятое приглашение как недоступное. Уведомление о приглашении снимается сразу.
     */
    private fun beginSecretInviteAction(inviteId: String): Boolean {
        if (!secretInvitesInFlight.add(inviteId)) return false
        NotificationHelper.cancelSecretInviteNotification(appContext, inviteId)
        return true
    }

    private fun selectedDisplayItems(
        state: ChatsUiState,
        pages: Map<String?, List<ChatAdapter.ChatDisplayItem>>,
    ): List<ChatAdapter.ChatDisplayItem> =
        pages[state.selectedFolderId] ?: resolveCachedDisplayItems(filteredChats(state))

    /** Чаты, у которых нужно разрешить имена: все страницы, чтобы соседняя папка не показывала заглушки. */
    private fun profileChats(state: ChatsUiState): List<ChatSummary> = state.allChats.filterNot { it.archived }

    private fun filteredChats(state: ChatsUiState, folderId: String? = state.selectedFolderId): List<ChatSummary> {
        val page = chatsForPage(
            allChats = state.allChats,
            folders = state.folders,
            folderId = folderId,
            excludeFolderChatsFromAll = globalParam.excludeFolderChatsFromAll,
        )
        return page.map { chat ->
            localDraftStates[chat.id]?.let { chat.copy(hasDraft = it) } ?: chat
        }.sortedWith(chatDisplayOrder)
    }

    private fun resolveCachedDisplayItems(chats: List<ChatSummary>): List<ChatAdapter.ChatDisplayItem> =
        displayResolver.resolveCachedChats(
            chats,
            globalParam.userId,
            appContext.getString(R.string.chat_title_default),
            appContext.getString(R.string.account_blocked_user),
            appContext.getString(R.string.account_deleted_user),
        )

    private fun archivedPreview(archived: List<ChatSummary>): String {
        val defaultTitle = appContext.getString(R.string.chat_title_default)
        return resolveCachedDisplayItems(archived.sortedWith(chatDisplayOrder).take(ARCHIVE_PREVIEW_CHATS))
            .map {
                if (it.chatData.isSavedMessages(globalParam.userId)) appContext.getString(R.string.saved_messages_title)
                else it.displayTitle
            }
            .filter { it.isNotBlank() && it != defaultTitle }
            .joinToString(", ")
    }

    /** Архивные чаты не учитываются в общем счётчике, как и в Telegram. */
    private fun totalUnread(chats: List<ChatSummary>): Int =
        chats.fold(0L) { total, chat ->
            if (chat.archived) total
            else (total + chatUnreadBadgeCount(chat)).coerceAtMost(Int.MAX_VALUE.toLong())
        }.toInt()

    // ═══════════════════════════════════════════════════════════════
    // Realtime
    // ═══════════════════════════════════════════════════════════════

    private fun subscribeToRealtimeEvents() {
        viewModelScope.launch {
            chatCacheRepository.clearedEvents.collect {
                loadChatsJob?.cancel()
                loadNextPageJob?.cancel()
                chatCacheHydrationJob?.cancel()
                chatCacheHydrationJob = null
                activeChatListJournal = null
                pendingChatListEvents.clear()
                pendingEventsBaseChats = null
                pendingEventsBaseLocalReadBadgeOwners = emptySet()
                activeLocalReadBadgeOwners = emptySet()
                appliedReadMessagesByChat.clear()
                appliedConfirmedReadMessagesByChat.clear()
                rejectedReadMessagesByChat.clear()
                lastChatListSnapshotStartedAtByChat.clear()
                hasAppliedRemoteChats = false
                displayResolver.loadCachedDisplays(emptyMap(), globalParam.userId)
                _uiState.value = ChatsUiState()
            }
        }
        viewModelScope.launch {
            chatCacheRepository.chatReadLocally.collect { read ->
                recordAndApplyRealtimeEvent(ChatListRealtimeEvent.Read(read.chatId, read.throughMessageId))
                applyFolderFilter()
                persistChatList()
            }
        }
        viewModelScope.launch {
            chatCacheRepository.chatReadOverlayEvents.collect { event ->
                val recorded = chatReadOverlayEventForScope(event, cacheScope?.id) ?: return@collect
                recordAndApplyRealtimeEvent(recorded)
                applyFolderFilter()
                if (recorded is ChatListRealtimeEvent.ReadConfirmed && recorded.requiresListRefresh) {
                    scheduleChatListRefresh()
                }
                persistChatList()
            }
        }
        viewModelScope.launch {
            realtimeService.newMessages.collect { event ->
                handleNewMessage(event)
            }
        }
        viewModelScope.launch {
            realtimeService.messagesRead.collect { event ->
                handleMessageRead(event)
            }
        }
        viewModelScope.launch {
            realtimeService.privateMessages.collect { event ->
                handlePrivateMessage(
                    event.chatId,
                    event.message.senderId,
                    event.message.id,
                    event.message.sentAt.seconds * 1000,
                )
            }
        }
        viewModelScope.launch {
            realtimeService.chatHidden.collect { event ->
                handleChatHidden(event.chatId, event.contentWiped)
            }
        }
        viewModelScope.launch {
            realtimeService.chatListStateChanged.collect { event -> applyRemoteChatListState(event) }
        }
        // Папки изменились (в том числе на другом устройстве): перечитываем только папки.
        // collect последователен, а поток сигналов схлопывает повторы — пока идёт обновление,
        // в очереди остаётся не больше одного сигнала, и последнее изменение не теряется.
        viewModelScope.launch {
            realtimeService.chatFoldersChanged.collect { refreshFolders() }
        }
        viewModelScope.launch {
            realtimeService.privateMessagesRead.collect { event ->
                if (event.userId == globalParam.userId) {
                    recordAndApplyRealtimeEvent(
                        ChatListRealtimeEvent.Read(event.chatId, event.lastReadMessageId)
                    )
                    applyFolderFilter()
                    persistChatList()
                }
            }
        }
        // Состояние соединения: «Соединение...» показываем только если не соединились за 1 секунду.
        viewModelScope.launch {
            realtimeService.connectionState.collect { state ->
                when (state) {
                    RealtimeService.ConnectionState.CONNECTED -> {
                        val shouldReloadChats = hasSeenRealtimeConnection && realtimeConnectionInterrupted
                        hasSeenRealtimeConnection = true
                        realtimeConnectionInterrupted = false
                        connectionCheckJob?.cancel()
                        connectionCheckJob = null
                        _uiState.value = _uiState.value.copy(isRealtimeReconnecting = false)
                        if (shouldReloadChats) loadChats()
                    }
                    RealtimeService.ConnectionState.CONNECTING,
                    RealtimeService.ConnectionState.DISCONNECTED -> {
                        if (hasSeenRealtimeConnection) realtimeConnectionInterrupted = true
                        if (connectionCheckJob == null) {
                            connectionCheckJob = launch {
                                delay(1000)
                                _uiState.value = _uiState.value.copy(isRealtimeReconnecting = true)
                            }
                        }
                    }
                    RealtimeService.ConnectionState.IDLE -> Unit
                }
            }
        }
    }

    private fun handleNewMessage(event: barkfluff.updates.UpdatesApiOuterClass.NewMessageEvent) {
        val msg = event.message
        val wasListed = _uiState.value.allChats.any { it.id == event.chatId }
        recordAndApplyRealtimeEvent(
            ChatListRealtimeEvent.NewMessage(
                chatId = event.chatId,
                senderId = msg.senderId,
                messageId = msg.id,
                text = msg.content?.text ?: "",
                sentAtMillis = msg.sentAt.seconds * 1000,
                senderUuid = msg.senderUuid,
            )
        )
        if (!wasListed) scheduleChatListRefresh()
        applyFolderFilter()
        persistChatList()
        returnFromArchiveIfNeeded(event.chatId, msg.senderId)
    }

    private suspend fun handleMessageRead(event: barkfluff.updates.UpdatesApiOuterClass.MessageReadEvent) {
        val scope = cacheScope ?: return
        if (chatCacheRepository.currentScopeId() != scope.id || globalParam.userId !in event.newReadByList) return
        val update = chatCacheRepository.updateReadBy(scope, event.chatId, event.messageId, event.newReadByList)
        if (update.needsListRefresh) scheduleChatListRefresh()
    }

    private fun handlePrivateMessage(chatId: String, senderId: Long, messageId: Long, sentAtMillis: Long) {
        val wasListed = _uiState.value.allChats.any { it.id == chatId }
        recordAndApplyRealtimeEvent(ChatListRealtimeEvent.PrivateMessage(chatId, senderId, messageId, sentAtMillis))
        if (!wasListed) scheduleChatListRefresh()
        applyFolderFilter()
        persistChatList()
        returnFromArchiveIfNeeded(chatId, senderId)
    }

    // ═══════════════════════════════════════════════════════════════
    // Состояние чата в списке: архив, закрепление, отметка, мьют, удаление
    // ═══════════════════════════════════════════════════════════════

    /** false, когда нода не поддерживает состояние чата: пункты меню скрываются. */
    override var chatListStateSupported: Boolean = true
        private set

    override fun chatById(chatId: String): ChatSummary? = _uiState.value.allChats.firstOrNull { it.id == chatId }

    /** Название чата, как его видит пользователь (для личных чатов — имя собеседника). */
    override fun displayTitle(chatId: String): String =
        _uiState.value.displayItems.firstOrNull { it.chatData.id == chatId }?.displayTitle
            ?: chatById(chatId)?.title.orEmpty()

    override fun setArchived(chatId: String, archived: Boolean) {
        changeChatState(chatId, ChatStatePatch(archived = archived)) {
            chatDirectoryGateway.setArchived(chatId, archived).onSuccess {
                if (archived && chatById(chatId)?.archived == true) _events.tryEmit(ChatsEvent.ChatArchived(chatId))
            }
        }
    }

    override fun setPinned(chatId: String, pinned: Boolean) {
        changeChatState(
            chatId,
            ChatStatePatch(pinned = pinned, pinnedAt = if (pinned) System.currentTimeMillis() else 0L),
        ) { chatDirectoryGateway.setPinned(chatId, pinned) }
    }

    override fun setMarkedUnread(chatId: String, markedUnread: Boolean) {
        changeChatState(chatId, ChatStatePatch(markedUnread = markedUnread)) {
            chatDirectoryGateway.setMarkedUnread(chatId, markedUnread)
        }
    }

    /** Открытие чата снимает отметку «непрочитанный». */
    fun onChatOpened(chatId: String) {
        if (chatById(chatId)?.markedUnread == true) setMarkedUnread(chatId, false)
    }

    /**
     * Пункт «Прочитано»: отмечаем чат прочитанным до последнего сообщения на сервере. Состояние меняется
     * только после ответа, но через журнал, поэтому снимок списка, начатый раньше, его не откатит.
     */
    override fun markChatRead(chatId: String) {
        val chat = chatById(chatId) ?: return
        val upToMessageId = chat.lastMessage?.id ?: run {
            if (chat.markedUnread) setMarkedUnread(chatId, false)
            return
        }
        viewModelScope.launch {
            chatRepository.markChatAsReadUpTo(chatId, upToMessageId).fold(
                onSuccess = {
                    applyChatListChange(
                        ChatListRealtimeEvent.Read(chatId, upToMessageId),
                        ChatListRealtimeEvent.ChatStateChanged(chatId, ChatStatePatch(markedUnread = false)),
                    )
                },
                onFailure = { reportChatActionFailure(it) },
            )
        }
    }

    override fun setMuted(chatId: String, muted: Boolean) {
        changeChatState(chatId, ChatStatePatch(muted = muted, mutedUntil = 0L)) {
            // Локальный набор мьютов нужен уведомлениям: он меняется вместе со списком и откатывается с ним.
            val previousLocal = globalParam.mutedChatIds.contains(chatId)
            globalParam.setChatMutedLocal(chatId, muted)
            userSettingsGateway.setChatMuted(chatId, muted).onFailure {
                globalParam.setChatMutedLocal(chatId, previousLocal)
            }
        }
    }

    /**
     * Удаление и выход выполняются после ответа сервера: чат убирается из списка и кеша
     * тем же путём, что и DeleteChat с другого устройства.
     */
    override fun deleteChat(chatId: String, deleteForEveryone: Boolean) {
        viewModelScope.launch {
            chatDirectoryGateway.deleteChat(chatId, deleteForEveryone).fold(
                onSuccess = { handleChatHidden(chatId, contentWiped = deleteForEveryone) },
                onFailure = { reportChatActionFailure(it) },
            )
        }
    }

    override fun leaveChat(chatId: String) {
        viewModelScope.launch {
            chatDirectoryGateway.leaveChat(chatId).fold(
                onSuccess = { handleChatHidden(chatId, contentWiped = false) },
                onFailure = { reportChatActionFailure(it) },
            )
        }
    }

    /** Чужое изменение состояния (с другого устройства) применяется через журнал: к списку и кешу. */
    private fun applyRemoteChatListState(event: barkfluff.updates.UpdatesApiOuterClass.ChatListStateChangedEvent) {
        val pinnedAtMillis = event.pinnedAt.seconds * 1000L + event.pinnedAt.nanos / 1_000_000L
        applyChatListChange(
            ChatListRealtimeEvent.ChatStateChanged(
                event.chatId,
                chatStateFromRemote(event.archived, event.pinned, pinnedAtMillis, event.markedUnread),
            ),
        )
    }

    /**
     * Сначала показываем изменение, при ошибке сервера откатываем только изменённые поля. Патч применяется
     * к текущему чату, поэтому последнее сообщение и счётчики, пришедшие во время вызова, не затираются.
     */
    private fun changeChatState(chatId: String, patch: ChatStatePatch, request: suspend () -> Result<Unit>) {
        val chat = chatById(chatId) ?: return
        val rollback = patch.rollbackFor(chat)
        applyChatListChange(ChatListRealtimeEvent.ChatStateChanged(chatId, patch))
        viewModelScope.launch {
            request().onFailure { error ->
                applyChatListChange(ChatListRealtimeEvent.ChatStateChanged(chatId, rollback))
                reportChatActionFailure(error)
            }
        }
    }

    /** Событие журнала: пересчитывает список и сохраняет его в кеш. */
    private fun applyChatListChange(vararg events: ChatListRealtimeEvent) {
        events.forEach(::recordAndApplyRealtimeEvent)
        applyFolderFilter()
        persistChatList()
    }

    private fun reportChatActionFailure(error: Throwable) {
        if (error is ChatListActionUnsupportedException) chatListStateSupported = false
        Log.w(TAG, "Действие над чатом в списке не выполнено", error)
        _events.tryEmit(ChatsEvent.ChatActionFailed(chatActionFailureMessageRes(error)))
    }

    /**
     * Входящее сообщение возвращает архивный чат в список, если его уведомления не выключены. Возврат только
     * локальный: RPC не шлём, сервер зафиксирует его при следующем ListChats.
     */
    private fun returnFromArchiveIfNeeded(chatId: String, senderId: Long) {
        val chat = chatById(chatId) ?: return
        val patch = archiveReturnOnNewMessage(chat, senderId, globalParam.userId) ?: return
        applyChatListChange(ChatListRealtimeEvent.ChatStateChanged(chatId, patch))
    }

    /** DeleteChat на другом устройстве: чат исчезает из списка и кеша, как в веб-клиенте. */
    private suspend fun refreshFolders() {
        // loadChats тоже читает папки: даём ему завершиться, чтобы его более ранний
        // снимок не перезаписал свежий результат этого обновления.
        while (loadChatsJob?.isActive == true) loadChatsJob?.join()
        val folders = chatFolderGateway.folders().getOrElse {
            Log.w(TAG, "Не удалось обновить папки после сигнала об изменении", it)
            return
        }
        val state = _uiState.value
        if (folders == state.folders) return
        val selectedFolderId = state.selectedFolderId?.takeIf { id -> folders.any { it.folderId == id } }
        _uiState.value = state.copy(folders = folders, selectedFolderId = selectedFolderId)
        applyFolderFilter()
        persistChatList()
    }

    private fun handleChatHidden(chatId: String, contentWiped: Boolean) {
        val state = _uiState.value
        val wasListed = state.allChats.any { it.id == chatId }
        recordAndApplyRealtimeEvent(ChatListRealtimeEvent.Hidden(chatId))
        cacheScope?.let { scope ->
            val key = scope.id to chatId
            appliedReadMessagesByChat.remove(key)
            appliedConfirmedReadMessagesByChat.remove(key)
            rejectedReadMessagesByChat.remove(key)
        }
        val totalCount = _uiState.value.totalChatsCount
        if (wasListed) applyFolderFilter()
        val scope = cacheScope ?: return
        viewModelScope.launch {
            runCatching {
                chatListCacheMutex.withLock {
                    chatCacheRepository.removeChat(scope, chatId, totalCount, contentWiped)
                }
            }
                .onFailure { Log.w(TAG, "Не удалось удалить чат из кеша", it) }
        }
    }

    private fun recordAndApplyRealtimeEvent(event: ChatListRealtimeEvent) {
        val exactReadOccurredAt = when (event) {
            is ChatListRealtimeEvent.ReadMessages -> event.occurredAtMillis
            is ChatListRealtimeEvent.ReadConfirmed -> event.occurredAtMillis
            is ChatListRealtimeEvent.ReadRejected -> event.occurredAtMillis
            else -> null
        }
        if (exactReadOccurredAt != null &&
            exactReadOccurredAt < (lastChatListSnapshotStartedAtByChat[event.chatId] ?: 0L)
        ) return
        when (event) {
            is ChatListRealtimeEvent.ReadMessages,
            is ChatListRealtimeEvent.ReadConfirmed,
            is ChatListRealtimeEvent.ReadRejected -> {
                val eventScopeId = when (event) {
                    is ChatListRealtimeEvent.ReadMessages -> event.scopeId
                    is ChatListRealtimeEvent.ReadConfirmed -> event.scopeId
                    is ChatListRealtimeEvent.ReadRejected -> event.scopeId
                    else -> error("unreachable")
                }
                if (cacheScope?.id != eventScopeId || chatCacheRepository.currentScopeId() != eventScopeId) return
            }
            else -> Unit
        }
        val recordedEvent = when (event) {
            is ChatListRealtimeEvent.ReadMessages -> {
                val key = event.scopeId to event.chatId
                val seen = appliedReadMessagesByChat.getOrPut(key) { mutableSetOf() }
                val newIds = event.messageIds.asSequence()
                    .filter { it > 0L }
                    .distinct()
                    .filter { seen.add(it) }
                    .toList()
                if (newIds.isEmpty()) return
                rejectedReadMessagesByChat[key]?.removeAll(newIds.toSet())
                event.copy(
                    messageIds = newIds,
                    locallyAdjustedMessageIds = event.locallyAdjustedMessageIds.filter { it in newIds },
                )
            }
            is ChatListRealtimeEvent.ReadConfirmed -> {
                val key = event.scopeId to event.chatId
                if (!appliedConfirmedReadMessagesByChat.getOrPut(key) { mutableSetOf() }.add(event.messageId)) {
                    return
                }
                event
            }
            is ChatListRealtimeEvent.ReadRejected -> {
                val key = event.scopeId to event.chatId
                val seen = rejectedReadMessagesByChat.getOrPut(key) { mutableSetOf() }
                val newIds = event.messageIds.asSequence()
                    .filter { it > 0L }
                    .distinct()
                    .filter { seen.add(it) }
                    .toList()
                if (newIds.isEmpty()) return
                appliedReadMessagesByChat[key]?.removeAll(newIds.toSet())
                event.copy(
                    messageIds = newIds,
                    locallyAdjustedMessageIds = event.locallyAdjustedMessageIds.filter { it in newIds },
                )
            }
            else -> event
        }
        val state = _uiState.value
        if (pendingChatListEvents.isEmpty()) {
            pendingEventsBaseChats = state.allChats
            pendingEventsBaseLocalReadBadgeOwners = activeLocalReadBadgeOwners
        }
        pendingChatListEvents += recordedEvent
        activeChatListJournal?.record(recordedEvent)

        val wasListed = state.allChats.any { it.id == recordedEvent.chatId }
        val reduction = reduceChatListRealtimeEvents(
            pendingEventsBaseChats ?: state.allChats,
            pendingChatListEvents,
            globalParam.userId,
            pendingEventsBaseLocalReadBadgeOwners,
        )
        activeLocalReadBadgeOwners = reduction.localReadBadgeOwners
        val totalCount = if (recordedEvent is ChatListRealtimeEvent.Hidden && wasListed) {
            (state.totalChatsCount - 1).coerceAtLeast(0)
        } else {
            state.totalChatsCount
        }
        _uiState.value = state.copy(allChats = reduction.chats, totalChatsCount = totalCount)
    }

    private fun scheduleChatListRefresh() {
        if (unknownChatRefreshJob?.isActive == true) return
        unknownChatRefreshJob = viewModelScope.launch {
            delay(250)
            while (loadChatsJob?.isActive == true) loadChatsJob?.join()
            loadChats()
        }
    }

    private fun persistChatList() {
        val scope = cacheScope ?: return
        viewModelScope.launch {
            runCatching {
                chatListCacheMutex.withLock {
                    val state = _uiState.value
                    chatCacheRepository.saveChatPage(
                        scope = scope,
                        chats = state.allChats,
                        totalCount = state.totalChatsCount,
                        folders = state.folders,
                        preserveCachedDisplayWhenEmpty = true,
                        localReadBadgeOwners = activeLocalReadBadgeOwners,
                    )
                }
            }
                .onFailure { Log.w(TAG, "Не удалось обновить кеш чатов", it) }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Токен
    // ═══════════════════════════════════════════════════════════════

    /**
     * Обновляет токен через общий TokenCoordinator. Отвергнутая Identity сессия (refresh токен
     * истёк или устройство отвязано) ведёт на логин — иначе список вечно висит на кеше,
     * а стримы бесконечно получают 401. Недоступность Identity — только статус offline.
     */
    private suspend fun applyTokenValidity(): Boolean {
        if (networkAvailability.value == NetworkAvailability.NONE) {
            showOffline()
            return false
        }
        val validity = authGateway.tokenValidity()
        if (networkAvailability.value == NetworkAvailability.NONE) {
            showOffline()
            return false
        }
        return when (validity) {
            TokenValidity.VALID -> true
            TokenValidity.REJECTED,
            TokenValidity.ACCOUNT_BLOCKED,
            TokenValidity.ACCOUNT_PENDING_DELETION -> {
                Log.w(TAG, "Refresh token rejected, navigating to login")
                _events.tryEmit(ChatsEvent.SessionRejected(validity))
                false
            }
            TokenValidity.UNAVAILABLE -> {
                showOffline()
                false
            }
        }
    }

    private fun showOffline() {
        _uiState.value = _uiState.value.copy(syncStatus = ChatsSyncStatus.OFFLINE)
    }

    /**
     * Отправляет Firebase токен на сервер при каждом запуске — нужно для push-уведомлений.
     */
    private fun sendFirebaseToken() {
        viewModelScope.launch {
            FirebaseTokenHelper.getTokenAndSendToServer(appContext, userProfileGateway)
        }
    }
}
