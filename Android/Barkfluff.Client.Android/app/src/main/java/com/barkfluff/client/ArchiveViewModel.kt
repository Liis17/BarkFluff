package com.barkfluff.client

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.adapter.ChatAdapter
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.chatlist.ChatListActionTarget
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.gateway.UserSettingsGateway
import com.barkfluff.client.domain.model.ChatListActionUnsupportedException
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.repository.ChatRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ArchiveUiState(
    val displayItems: List<ChatAdapter.ChatDisplayItem> = emptyList(),
    /** Ещё есть страницы ListChats: архив догружается при прокрутке до конца. */
    val hasMorePages: Boolean = false,
    val isLoadingNextPage: Boolean = false,
    val contentAvailable: Boolean = false,
)

/**
 * Экран архива. Облегчённая альтернатива [ChatsViewModel]: показывает кеш, затем догружает архивные чаты
 * страницами ListChats. Realtime-подписок, загрузки папок и записи списка в кеш здесь нет: это делает
 * главный список, а архив читает его результат при открытии. Поэтому новое сообщение в открытом архиве
 * не возвращает чат сразу, и строка может устареть до переоткрытия.
 */
@HiltViewModel
class ArchiveViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val userProfileGateway: UserProfileGateway,
    private val chatDirectoryGateway: ChatDirectoryGateway,
    private val chatRepository: ChatRepository,
    private val userSettingsGateway: UserSettingsGateway,
    private val chatCacheRepository: ChatCacheRepository,
) : ViewModel(), ChatListActionTarget {

    companion object {
        private const val TAG = "ArchiveViewModel"
        /** Страницы, которые грузим сразу: архивные чаты чередуются с остальными в порядке активности. */
        private const val INITIAL_PAGES = 3
        /** Догружаем дальше, пока архивных чатов меньше этого числа: короткий список не прокрутишь. */
        private const val MIN_ARCHIVED_BEFORE_PAUSE = 15
        /** Предел автодогрузки на старте; дальше страницы грузятся только при прокрутке к концу. */
        private const val MAX_STARTUP_PAGES = 20
    }

    private val globalParam = GlobalParam(appContext)

    private val _uiState = MutableStateFlow(ArchiveUiState())
    val uiState: StateFlow<ArchiveUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<ChatsEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<ChatsEvent> = _events.asSharedFlow()

    override var chatListStateSupported: Boolean = true
        private set

    private var archivedById = linkedMapOf<String, ChatSummary>()
    private var nextOffset = 0
    private var totalCount = 0
    private var lastPageSize = 0
    private var initialized = false
    private var loadJob: Job? = null
    private val displayResolver = ChatDisplayResolver(
        loadUser = userProfileGateway::user,
        // Отображения пишет главный список; архив только читает их из кеша.
        saveDisplay = { _, _ -> },
    )

    /** Идемпотентно: кеш для мгновенного показа, затем первые страницы ListChats. */
    fun initialize() {
        if (initialized) return
        initialized = true
        loadJob = viewModelScope.launch {
            showCachedArchive()
            loadFirstPages()
        }
    }

    /** Догрузка следующей страницы при прокрутке к концу архива. */
    fun loadNextPage() {
        if (!hasMorePages() || loadJob?.isActive == true) return
        loadJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoadingNextPage = true)
            try {
                fetchPage(archivedById)
            } finally {
                _uiState.value = _uiState.value.copy(isLoadingNextPage = false)
                publish()
            }
        }
    }

    private suspend fun showCachedArchive() {
        val scope = CacheScope.from(globalParam) ?: return
        val snapshot = runCatching { chatCacheRepository.readChatList(scope) }.getOrNull() ?: return
        displayResolver.loadCachedDisplays(snapshot.displays, globalParam.userId)
        archivedById = validChatSummaries(snapshot.chats).filter { it.archived }.associateByTo(linkedMapOf()) { it.id }
        publish(contentAvailable = true)
    }

    /** Первые страницы собираем в отдельный список и заменяем им кеш только при успехе. */
    private suspend fun loadFirstPages() {
        val fresh = linkedMapOf<String, ChatSummary>()
        nextOffset = 0
        var pages = 0
        do {
            if (!fetchPage(fresh)) break
            pages++
        } while (
            hasMorePages() && pages < MAX_STARTUP_PAGES &&
                (pages < INITIAL_PAGES || fresh.size < MIN_ARCHIVED_BEFORE_PAUSE)
        )
        if (pages == 0) return
        archivedById = fresh
        publish(contentAvailable = true)
    }

    /** Одна страница ListChats: архивные чаты страницы добавляются в [into]. false — страница не загрузилась. */
    private suspend fun fetchPage(into: MutableMap<String, ChatSummary>): Boolean {
        val page = chatDirectoryGateway.chats(offset = nextOffset).getOrElse { error ->
            Log.w(TAG, "Не удалось загрузить страницу архива", error)
            return false
        }
        nextOffset += page.chats.size
        totalCount = page.totalCount
        lastPageSize = page.chats.size
        validChatSummaries(page.chats).filter { it.archived }.forEach { into[it.id] = it }
        return true
    }

    private fun hasMorePages(): Boolean = lastPageSize > 0 && nextOffset < totalCount

    private fun publish(contentAvailable: Boolean = _uiState.value.contentAvailable) {
        _uiState.value = _uiState.value.copy(
            displayItems = displayItems(),
            hasMorePages = hasMorePages(),
            contentAvailable = contentAvailable,
        )
        viewModelScope.launch {
            displayResolver.resolveMissingProfiles(archivedById.values.toList(), globalParam.userId)
            _uiState.value = _uiState.value.copy(displayItems = displayItems())
        }
    }

    private fun displayItems(): List<ChatAdapter.ChatDisplayItem> = displayResolver.resolveCachedChats(
        archivedById.values.sortedWith(chatDisplayOrder),
        globalParam.userId,
        appContext.getString(R.string.chat_title_default),
        appContext.getString(R.string.account_blocked_user),
        appContext.getString(R.string.account_deleted_user),
    )

    override fun chatById(chatId: String): ChatSummary? = archivedById[chatId]

    override fun displayTitle(chatId: String): String =
        _uiState.value.displayItems.firstOrNull { it.chatData.id == chatId }?.displayTitle
            ?: chatById(chatId)?.title.orEmpty()

    override fun setArchived(chatId: String, archived: Boolean) {
        perform(chatId, { chatDirectoryGateway.setArchived(chatId, archived) }) { chat ->
            // Возврат из архива убирает чат с экрана; архивировать из архива нечего.
            if (archived) chat else null
        }
    }

    override fun setPinned(chatId: String, pinned: Boolean) {
        perform(chatId, { chatDirectoryGateway.setPinned(chatId, pinned) }) { chat ->
            chat.copy(pinned = pinned, pinnedAt = if (pinned) System.currentTimeMillis() else 0L)
        }
    }

    override fun setMarkedUnread(chatId: String, markedUnread: Boolean) {
        perform(chatId, { chatDirectoryGateway.setMarkedUnread(chatId, markedUnread) }) { chat ->
            chat.copy(markedUnread = markedUnread)
        }
    }

    override fun markChatRead(chatId: String) {
        val chat = chatById(chatId) ?: return
        val upToMessageId = chat.lastMessage?.id ?: run {
            if (chat.markedUnread) setMarkedUnread(chatId, false)
            return
        }
        perform(chatId, { chatRepository.markChatAsReadUpTo(chatId, upToMessageId).map { Unit } }) { current ->
            current.copy(countUnread = 0L, markedUnread = false)
        }
    }

    override fun setMuted(chatId: String, muted: Boolean) {
        perform(chatId, {
            userSettingsGateway.setChatMuted(chatId, muted).onSuccess {
                globalParam.setChatMutedLocal(chatId, muted)
            }
        }) { chat -> chat.copy(muted = muted, mutedUntil = 0L) }
    }

    override fun deleteChat(chatId: String, deleteForEveryone: Boolean) {
        perform(chatId, { chatDirectoryGateway.deleteChat(chatId, deleteForEveryone) }) { null }
    }

    override fun leaveChat(chatId: String) {
        perform(chatId, { chatDirectoryGateway.leaveChat(chatId) }) { null }
    }

    /** Действие на сервере; при успехе чат меняется в списке архива (или уходит из него, если [update] дал null). */
    private fun perform(
        chatId: String,
        request: suspend () -> Result<Unit>,
        update: (ChatSummary) -> ChatSummary?,
    ) {
        if (archivedById[chatId] == null) return
        viewModelScope.launch {
            request().fold(
                onSuccess = {
                    archivedById[chatId]?.let { current ->
                        val next = update(current)
                        if (next == null) archivedById.remove(chatId) else archivedById[chatId] = next
                    }
                    publish()
                },
                onFailure = { error ->
                    if (error is ChatListActionUnsupportedException) chatListStateSupported = false
                    Log.w(TAG, "Действие над чатом в архиве не выполнено", error)
                    _events.tryEmit(ChatsEvent.ChatActionFailed(chatActionFailureMessageRes(error)))
                },
            )
        }
    }
}
