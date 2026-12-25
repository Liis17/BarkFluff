package com.barkfluff.client.search

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.NetworkAvailability
import com.barkfluff.client.cache.CacheScope
import barkfluff.shared.Shared
import com.barkfluff.client.domain.gateway.MessageSearchGateway
import com.barkfluff.client.domain.model.MessageSearchAuthor
import com.barkfluff.client.domain.model.MessageSearchCursor
import com.barkfluff.client.domain.model.MessageSearchHit
import com.barkfluff.client.domain.model.MessageSearchPage
import com.barkfluff.client.domain.model.MessageSearchQuery
import com.barkfluff.client.domain.model.MessageSearchUnavailableException
import com.barkfluff.client.domain.model.SearchAttachmentPresence
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import java.time.LocalDate
import java.time.ZoneId
import kotlin.jvm.JvmSuppressWildcards
import javax.inject.Inject

enum class SearchTab { Chats, Messages }

data class MessageSearchFilters(
    val author: MessageSearchAuthor? = null,
    val fromEpochDay: Long? = null,
    val throughEpochDay: Long? = null,
    val attachmentPresence: SearchAttachmentPresence = SearchAttachmentPresence.Any,
    val attachmentTypes: Set<Shared.MessageAttachmentType> = emptySet(),
) {
    val isActive: Boolean get() = author != null || fromEpochDay != null || throughEpochDay != null ||
        attachmentPresence != SearchAttachmentPresence.Any || attachmentTypes.isNotEmpty()

    fun query(text: String, zone: ZoneId = ZoneId.systemDefault()) = MessageSearchQuery(
        text = text.trim(), author = author,
        sentFromSeconds = fromEpochDay?.let { LocalDate.ofEpochDay(it).atStartOfDay(zone).toEpochSecond() },
        sentBeforeSeconds = throughEpochDay?.let { LocalDate.ofEpochDay(it).plusDays(1).atStartOfDay(zone).toEpochSecond() },
        attachmentPresence = attachmentPresence, attachmentTypes = attachmentTypes,
    )
}

data class MessageSearchUiState(
    val query: String = "",
    val tab: SearchTab = SearchTab.Chats,
    val filters: MessageSearchFilters = MessageSearchFilters(),
    val phase: SearchPhase = SearchPhase.Idle,
    val hits: List<MessageSearchHit> = emptyList(),
    val nextCursor: MessageSearchCursor? = null,
    val isLoadingMore: Boolean = false,
    val moreFailed: Boolean = false,
    val isUnavailable: Boolean = false,
    val isLocalScope: Boolean = false,
    val isIndexing: Boolean = false,
    /** Чат, внутри которого идёт поиск; пусто — глобальный поиск. Поля ниже нужны только ему. */
    val chatId: String = "",
    val totalCount: Int? = null,
    /** Позиция выбранного результата в порядке выдачи (от новых к старым). */
    val selected: MessageSearchCursor? = null,
    /** Прежняя выдача показана, пока обновляется тот же запрос. */
    val isRefreshing: Boolean = false,
) {
    val selectedIndex: Int get() = selected?.let { key -> hits.indexOfFirst { it.position == key } } ?: -1
    /** Совпадения могли появиться после подсчёта, поэтому не меньше уже загруженных. */
    val matchCount: Int get() = maxOf(totalCount ?: 0, hits.size)
    private val canStep: Boolean get() = selectedIndex >= 0 && !isRefreshing && !isLoadingMore
    val canSelectOlder: Boolean get() = canStep && (selectedIndex < hits.lastIndex || nextCursor != null)
    val canSelectNewer: Boolean get() = canStep && selectedIndex > 0
}

/**
 * Позиция ленты до открытия поиска. [messageId] 0 — низ чата, тогда [latestMessageId] помогает
 * открыть его из кеша.
 */
data class ChatSearchOrigin(val messageId: Long = 0L, val offsetPx: Int = 0, val latestMessageId: Long = 0L)

/** Переход ленты к выбранному результату. */
data class ChatSearchTarget(val messageId: Long, val fromLocalCache: Boolean)

private data class SourceSelection(val position: MessageSearchCursor, val isLocal: Boolean)

private val MessageSearchHit.position get() = MessageSearchCursor(sentAtSeconds, sentAtNanos, messageId)

/** По возрастанию времени: меньшее значение старше. */
private val searchPositionOrder =
    compareBy<MessageSearchCursor>({ it.sentAtSeconds }, { it.sentAtNanos }, { it.messageId })

data class PrivateSearchNavigationAccess(val scopeId: String, val keyEpoch: Long)

@HiltViewModel
class MessageSearchViewModel @Inject constructor(
    private val gateway: MessageSearchGateway,
    private val savedState: SavedStateHandle,
    private val localSearch: MessageSearchLocalGateway,
    private val networkAvailability: @JvmSuppressWildcards StateFlow<NetworkAvailability>,
) : ViewModel() {
    private val _uiState = MutableStateFlow(MessageSearchUiState(
        query = savedState["message_query"] ?: "",
        tab = SearchTab.entries.firstOrNull { it.name == savedState.get<String>("search_tab") } ?: SearchTab.Chats,
        chatId = savedState["search_chat_id"] ?: "",
        selected = savedState.get<LongArray>("search_selected")?.let { MessageSearchCursor(it[0], it[1].toInt(), it[2]) },
        filters = MessageSearchFilters(
            author = savedState.get<String>("author_key")?.let {
                MessageSearchAuthor(savedState["author_id"] ?: 0L, savedState["author_uuid"] ?: "", savedState["author_name"] ?: "")
            },
            fromEpochDay = savedState["date_from"], throughEpochDay = savedState["date_through"],
            attachmentPresence = SearchAttachmentPresence.entries.firstOrNull { it.name == savedState.get<String>("attachment_presence") }
                ?: SearchAttachmentPresence.Any,
            attachmentTypes = savedState.get<IntArray>("attachment_types")?.map { Shared.MessageAttachmentType.forNumber(it) }?.filterNotNull()?.toSet() ?: emptySet(),
        ),
    ))
    val uiState = _uiState.asStateFlow()
    private var searchJob: Job? = null
    private var pageJob: Job? = null
    private var indexJob: Job? = null
    private var indexScope: CacheScope? = null
    private var revision = 0L
    private var activeScope = localSearch.currentScope()
    private var publishedLocalResult: LocalMessageSearchResult? = null

    // Поиск внутри чата
    private val chatTargetChannel = Channel<ChatSearchTarget>(Channel.CONFLATED)
    val chatTargets = chatTargetChannel.receiveAsFlow()
    /** Выдача восстановлена из SavedStateHandle и ждёт подтверждения чата в [restoreChat]. */
    private var isChatRestorePending = _uiState.value.chatId.isNotEmpty()
    /** Источник текущего запроса; обновления по изменениям кеша не возвращаются к RPC. */
    private var isChatSearchLocal = false
    /** Нода не подтвердила фильтр чата: до смены сети ищем только в сохранённых сообщениях. */
    private var isChatFilterUnsupported = false
    private var navigateOnPublish = false
    private var isOlderStepPending = false
    /** Выбор до смены источника: в другом источнике сообщения может не быть, хотя его не удаляли. */
    private var sourceSelection: SourceSelection? = null

    init {
        viewModelScope.launch {
            localSearch.observeScopeChanges().collect { scope ->
                if (scope != activeScope) onScopeChanged(scope)
            }
        }
        viewModelScope.launch {
            var previous = networkAvailability.value
            networkAvailability.collect { availability ->
                if (availability != previous) {
                    previous = availability
                    isChatFilterUnsupported = false
                    search()
                }
            }
        }
        viewModelScope.launch {
            localSearch.privateKeyChanges.collect {
                refreshAfterPrivateKeyChange()
            }
        }
        viewModelScope.launch {
            localSearch.messageChanges.collect { changedScope ->
                if (_uiState.value.chatId.isNotEmpty()) {
                    // Идущий поиск сам сверяет ревизию кеша перед публикацией.
                    if (isChatSearchLocal && activeScope == changedScope && searchJob?.isActive != true) {
                        searchChat(keepResults = true, localOnly = true)
                    }
                } else if (_uiState.value.isLocalScope && activeScope == changedScope) search()
            }
        }
        if (!isChatRestorePending) search()
    }

    fun openChat(chatId: String, origin: ChatSearchOrigin = ChatSearchOrigin()) {
        savedState["search_chat_id"] = chatId
        savedState["search_origin"] = longArrayOf(origin.messageId, origin.offsetPx.toLong(), origin.latestMessageId)
        navigateOnPublish = true
        _uiState.value = MessageSearchUiState(chatId = chatId)
    }

    /** Продолжает поиск после пересоздания процесса, если экран открыт для того же чата. */
    fun restoreChat(chatId: String) {
        val restoredChatId = _uiState.value.chatId
        if (restoredChatId.isEmpty()) return
        if (restoredChatId != chatId) {
            closeChat()
        } else if (isChatRestorePending) {
            isChatRestorePending = false
            navigateOnPublish = true
            searchChat(keepResults = true)
        }
    }

    /** Закрывает поиск и отдаёт позицию, с которой он был открыт. */
    fun closeChat(): ChatSearchOrigin {
        val origin = savedState.get<LongArray>("search_origin")
            ?.let { ChatSearchOrigin(it[0], it[1].toInt(), it[2]) } ?: ChatSearchOrigin()
        searchJob?.cancel()
        pageJob?.cancel()
        revision++
        isChatRestorePending = false
        isChatSearchLocal = false
        navigateOnPublish = false
        isOlderStepPending = false
        sourceSelection = null
        publishedLocalResult = null
        chatTargetChannel.tryReceive()
        savedState["search_chat_id"] = null
        savedState["search_origin"] = null
        savedState["search_selected"] = null
        savedState["message_query"] = null
        saveFilters(MessageSearchFilters())
        _uiState.value = MessageSearchUiState()
        return origin
    }

    fun selectOlder() {
        val state = _uiState.value
        if (!state.canSelectOlder) return
        sourceSelection = null
        if (state.selectedIndex < state.hits.lastIndex) selectChatHit(state.selectedIndex + 1)
        else {
            isOlderStepPending = true
            loadMore()
        }
    }

    fun selectNewer() {
        val state = _uiState.value
        if (!state.canSelectNewer) return
        sourceSelection = null
        selectChatHit(state.selectedIndex - 1)
    }

    private fun selectChatHit(index: Int, navigate: Boolean = true) {
        val state = _uiState.value
        val hit = state.hits[index]
        setSelected(hit.position)
        if (navigate) chatTargetChannel.trySend(ChatSearchTarget(hit.messageId, state.isLocalScope))
    }

    private fun setSelected(position: MessageSearchCursor?) {
        savedState["search_selected"] = position?.let { longArrayOf(it.sentAtSeconds, it.sentAtNanos.toLong(), it.messageId) }
        _uiState.value = _uiState.value.copy(selected = position)
    }

    /**
     * Поиск внутри чата. [keepResults] — обновление того же запроса: прежняя выдача и выбор
     * остаются на экране до атомарной замены, лента не прокручивается.
     */
    private fun searchChat(keepResults: Boolean, debounce: Boolean = false, localOnly: Boolean = false) {
        searchJob?.cancel()
        pageJob?.cancel()
        val requestRevision = ++revision
        val scope = localSearch.currentScope()
        if (scope != activeScope) {
            onScopeChanged(scope)
            return
        }
        if (!keepResults) {
            setSelected(null)
            navigateOnPublish = true
            isOlderStepPending = false
            sourceSelection = null
        }
        val state = _uiState.value
        val active = state.query.isNotBlank() || state.filters.isActive
        if (!active || scope == null || !keepResults) {
            publishedLocalResult = null
            _uiState.value = MessageSearchUiState(
                query = state.query, tab = state.tab, filters = state.filters, chatId = state.chatId,
                phase = if (active && scope != null) SearchPhase.Loading else SearchPhase.Idle,
            )
            if (!active || scope == null) return
        } else {
            _uiState.value = state.copy(
                phase = if (state.phase == SearchPhase.Results || state.phase == SearchPhase.Empty) state.phase else SearchPhase.Loading,
                isRefreshing = true, isLoadingMore = false, moreFailed = false,
            )
        }
        val query = state.filters.query(state.query).copy(chatId = state.chatId)
        searchJob = viewModelScope.launch {
            if (debounce) delay(300)
            if (!localOnly) {
                isChatSearchLocal = networkAvailability.value == NetworkAvailability.NONE || isChatFilterUnsupported
            }
            if (!isChatSearchLocal) {
                val page = try {
                    collectChatPages(query) { gateway.search(it).getOrThrow() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (error is MessageSearchUnavailableException) isChatFilterUnsupported = true
                    null
                }
                if (!isCurrent(requestRevision, scope)) return@launch
                if (page != null) {
                    publishedLocalResult = null
                    publishChatPage(page, isLocal = false, isIndexing = false)
                    return@launch
                }
                isChatSearchLocal = true
            }
            try {
                loadChatLocal(scope, query.copy(pageSize = LOCAL_PAGE_SIZE), requestRevision)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!isCurrent(requestRevision, scope)) return@launch
                _uiState.value = _uiState.value.copy(
                    phase = if (_uiState.value.hits.isEmpty()) SearchPhase.Error else SearchPhase.Results,
                    isRefreshing = false, isIndexing = false,
                )
            }
        }
    }

    private suspend fun loadChatLocal(scope: CacheScope, query: MessageSearchQuery, requestRevision: Long) {
        var isIndexPending = true
        while (true) {
            val results = mutableListOf<LocalMessageSearchResult>()
            val page = collectChatPages(query) { localSearch.search(scope, it).also(results::add).page }
            if (!isCurrent(requestRevision, scope)) return
            if (results.any { !localSearch.isCurrent(scope, it) }) {
                yield()
                continue
            }
            val isIndexing = isIndexPending && results.last().isIndexing
            publishedLocalResult = results.last()
            publishChatPage(page, isLocal = true, isIndexing = isIndexing)
            if (!isIndexing) return
            while (localSearch.backfill(scope) != 0) yield()
            if (!isCurrent(requestRevision, scope)) return
            isIndexPending = false
            pageJob?.cancel()
            _uiState.value = _uiState.value.copy(isRefreshing = true, isLoadingMore = false)
        }
    }

    /** Первая страница и следующие, пока выдача не дойдёт до выбранного сообщения. */
    private suspend fun collectChatPages(
        query: MessageSearchQuery,
        fetch: suspend (MessageSearchQuery) -> MessageSearchPage,
    ): MessageSearchPage {
        val first = fetch(query)
        val hits = first.hits.toMutableList()
        var cursor = first.nextCursor
        val selected = sourceSelection?.position ?: _uiState.value.selected
        while (cursor != null && selected != null) {
            val reached = hits.lastOrNull()?.let { searchPositionOrder.compare(it.position, selected) } ?: 1
            if (reached < 0 || (reached == 0 && !isOlderStepPending)) break
            val page = fetch(query.copy(cursor = cursor))
            hits += page.hits
            cursor = page.nextCursor
        }
        return MessageSearchPage(hits.distinctBy { it.messageId }, cursor, first.totalCount)
    }

    /** Единственная точка замены выдачи поиска внутри чата. */
    private fun publishChatPage(page: MessageSearchPage, isLocal: Boolean, isIndexing: Boolean) {
        val state = _uiState.value
        if (sourceSelection == null && state.selected != null && isLocal != state.isLocalScope) {
            sourceSelection = SourceSelection(state.selected, state.isLocalScope)
        }
        val previous = sourceSelection?.position ?: state.selected
        // В прежнем источнике отсутствие сообщения снова означает удаление.
        if (sourceSelection?.isLocal == isLocal) sourceSelection = null
        _uiState.value = state.copy(
            hits = page.hits, nextCursor = page.nextCursor, totalCount = page.totalCount,
            phase = when {
                page.hits.isNotEmpty() -> SearchPhase.Results
                isIndexing -> SearchPhase.Loading
                else -> SearchPhase.Empty
            },
            isLoadingMore = false, moreFailed = false, isRefreshing = false,
            isLocalScope = isLocal, isIndexing = isIndexing,
        )
        if (page.hits.isEmpty()) {
            if (!isIndexing) {
                navigateOnPublish = false
                isOlderStepPending = false
                setSelected(null)
            }
            return
        }
        // Выбранное сообщение удалили: ближайшее более старое, иначе последнее в выдаче.
        val index = if (previous == null) 0 else page.hits
            .indexOfFirst { searchPositionOrder.compare(it.position, previous) <= 0 }
            .let { if (it < 0) page.hits.lastIndex else it }
        val navigate = navigateOnPublish
        navigateOnPublish = false
        // Лента уходит к найденному сообщению либо выбор уже на месте: возвращать нечего.
        if (navigate || isOlderStepPending || page.hits[index].position == previous) sourceSelection = null
        selectChatHit(index, navigate)
        // Удалённое выбранное уже заменено более старым результатом: это и есть запрошенный шаг.
        if (isOlderStepPending && page.hits[index].position != previous) {
            isOlderStepPending = false
            selectChatHit(index)
        } else finishOlderStep()
    }

    private fun finishOlderStep() {
        if (!isOlderStepPending) return
        isOlderStepPending = false
        selectOlder()
    }

    private fun loadMoreChat(state: MessageSearchUiState, cursor: MessageSearchCursor) {
        val requestRevision = revision
        val scope = activeScope ?: return
        val query = state.filters.query(state.query).copy(chatId = state.chatId, cursor = cursor)
        _uiState.value = state.copy(isLoadingMore = true, moreFailed = false)
        pageJob = viewModelScope.launch {
            val page = try {
                if (state.isLocalScope) {
                    val result = localSearch.search(scope, query.copy(pageSize = LOCAL_PAGE_SIZE))
                    if (!isCurrent(requestRevision, scope)) return@launch
                    if (!localSearch.isCurrent(scope, result) ||
                        result.messageRevision != publishedLocalResult?.messageRevision
                    ) {
                        if (searchJob?.isActive != true) searchChat(keepResults = true, localOnly = true)
                        return@launch
                    }
                    result.page
                } else gateway.search(query).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(requestRevision, scope)) {
                    isOlderStepPending = false
                    _uiState.value = _uiState.value.copy(isLoadingMore = false, moreFailed = true)
                }
                return@launch
            }
            if (!isCurrent(requestRevision, scope)) return@launch
            _uiState.value = _uiState.value.copy(
                hits = (_uiState.value.hits + page.hits).distinctBy { it.messageId },
                nextCursor = page.nextCursor, isLoadingMore = false,
            )
            finishOlderStep()
        }
    }

    private fun onScopeChanged(scope: CacheScope?) {
        activeScope = scope
        searchJob?.cancel()
        pageJob?.cancel()
        indexJob?.cancel()
        indexScope = null
        publishedLocalResult = null
        sourceSelection = null
        revision++
        _uiState.value = _uiState.value.copy(
            phase = SearchPhase.Idle,
            hits = emptyList(), nextCursor = null, isLoadingMore = false, moreFailed = false,
            isUnavailable = false, isLocalScope = false, isIndexing = false, totalCount = null, isRefreshing = false,
        )
        isChatFilterUnsupported = false
        if (scope != null) search()
    }

    fun onTabChanged(tab: SearchTab) {
        if (_uiState.value.tab == tab) return
        savedState["search_tab"] = tab.name
        _uiState.value = _uiState.value.copy(tab = tab)
        search()
    }

    fun onQueryChanged(query: String) {
        val limited = query.take(256)
        if (_uiState.value.query == limited) return
        savedState["message_query"] = limited
        _uiState.value = _uiState.value.copy(query = limited)
        if (_uiState.value.chatId.isEmpty()) search(debounce = true) else searchChat(keepResults = false, debounce = true)
    }

    fun setAuthor(author: MessageSearchAuthor?) = setFilters(_uiState.value.filters.copy(author = author))
    fun setDates(fromEpochDay: Long?, throughEpochDay: Long?) =
        setFilters(_uiState.value.filters.copy(fromEpochDay = fromEpochDay, throughEpochDay = throughEpochDay))

    fun setAttachments(presence: SearchAttachmentPresence, types: Set<Shared.MessageAttachmentType>) =
        setFilters(_uiState.value.filters.copy(
            attachmentPresence = if (types.isNotEmpty() && presence != SearchAttachmentPresence.Without) SearchAttachmentPresence.With else presence,
            attachmentTypes = if (presence == SearchAttachmentPresence.Without) emptySet() else types,
        ))

    fun clearFilters() = setFilters(MessageSearchFilters())
    fun submitQuery() = search()
    fun retry() = search()

    private fun setFilters(filters: MessageSearchFilters) {
        if (_uiState.value.filters == filters) return
        saveFilters(filters)
        _uiState.value = _uiState.value.copy(filters = filters)
        if (_uiState.value.chatId.isEmpty()) search() else searchChat(keepResults = false)
    }

    private fun saveFilters(filters: MessageSearchFilters) {
        savedState["author_key"] = filters.author?.key
        savedState["author_id"] = filters.author?.userId
        savedState["author_uuid"] = filters.author?.userUuid
        savedState["author_name"] = filters.author?.name
        savedState["date_from"] = filters.fromEpochDay
        savedState["date_through"] = filters.throughEpochDay
        savedState["attachment_presence"] = filters.attachmentPresence.name
        savedState["attachment_types"] = filters.attachmentTypes.map { it.number }.toIntArray()
    }

    private fun search(debounce: Boolean = false) {
        if (_uiState.value.chatId.isNotEmpty()) {
            searchChat(keepResults = true)
            return
        }
        searchJob?.cancel()
        pageJob?.cancel()
        val requestRevision = ++revision
        val state = _uiState.value
        val scope = localSearch.currentScope()
        if (scope != activeScope) {
            onScopeChanged(scope)
            return
        }
        val active = state.tab == SearchTab.Messages && (state.query.isNotBlank() || state.filters.isActive)
        val isOffline = networkAvailability.value == NetworkAvailability.NONE
        _uiState.value = state.copy(
            phase = if (active && scope != null) SearchPhase.Loading else SearchPhase.Idle,
            hits = emptyList(), nextCursor = null, isLoadingMore = false, moreFailed = false, isUnavailable = false,
            isLocalScope = active && isOffline, isIndexing = false,
        )
        publishedLocalResult = null
        if (!active || scope == null) return
        val query = state.filters.query(state.query)
        searchJob = viewModelScope.launch {
            if (debounce) delay(300)
            if (networkAvailability.value == NetworkAvailability.NONE) {
                loadLocal(scope, query, requestRevision)
                return@launch
            }
            val result = try {
                gateway.search(query)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            if (!isCurrent(requestRevision, scope)) return@launch
            result.fold(
                onSuccess = { page ->
                    publishedLocalResult = null
                    _uiState.value = _uiState.value.copy(
                        hits = page.hits.distinctBy { it.messageId }, nextCursor = page.nextCursor,
                        phase = if (page.hits.isEmpty()) SearchPhase.Empty else SearchPhase.Results,
                        isLocalScope = false, isIndexing = false,
                    )
                },
                onFailure = {
                    _uiState.value = _uiState.value.copy(
                        phase = SearchPhase.Loading,
                        hits = emptyList(),
                        nextCursor = null,
                        isLoadingMore = false,
                        moreFailed = false,
                        isUnavailable = false,
                        isLocalScope = true,
                        isIndexing = false,
                    )
                    loadLocal(scope, query, requestRevision)
                },
            )
        }
    }

    private suspend fun loadLocal(scope: CacheScope, query: MessageSearchQuery, requestRevision: Long) {
        if (!isCurrent(requestRevision, scope)) return
        try {
            val result = localSearch.search(scope, query.copy(pageSize = LOCAL_PAGE_SIZE))
            if (!isCurrent(requestRevision, scope)) return
            val currentResult = localSearch.currentResult(scope, result) ?: return
            if (!isCurrent(requestRevision, scope) || !localSearch.isCurrent(scope, currentResult)) return
            publishedLocalResult = currentResult
            _uiState.value = _uiState.value.copy(
                hits = currentResult.page.hits,
                nextCursor = currentResult.page.nextCursor,
                phase = when {
                    currentResult.page.hits.isNotEmpty() -> SearchPhase.Results
                    currentResult.isIndexing -> SearchPhase.Loading
                    else -> SearchPhase.Empty
                },
                isLoadingMore = false,
                moreFailed = false,
                isUnavailable = false,
                isLocalScope = true,
                isIndexing = currentResult.isIndexing,
            )
            if (!localSearch.isCurrent(scope, currentResult)) {
                search()
                return
            }
            if (currentResult.isIndexing) continueIndexing(scope)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!isCurrent(requestRevision, scope)) return
            _uiState.value = _uiState.value.copy(
                phase = SearchPhase.Error,
                isLocalScope = true,
                isIndexing = false,
                isUnavailable = false,
            )
        }
    }

    private fun continueIndexing(scope: CacheScope) {
        if (indexScope == scope && indexJob?.isActive == true) return
        indexJob?.cancel()
        indexScope = scope
        indexJob = viewModelScope.launch {
            while (isActive && localSearch.currentScope() == scope) {
                if (localSearch.backfill(scope) == 0) break
                yield()
            }
            if (localSearch.currentScope() != scope || activeScope != scope || !_uiState.value.isLocalScope) return@launch
            val state = _uiState.value
            val requestRevision = revision
            searchJob?.cancel()
            searchJob = viewModelScope.launch {
                loadLocal(scope, state.filters.query(state.query), requestRevision)
            }
        }
    }

    private fun isCurrent(requestRevision: Long, scope: CacheScope): Boolean =
        revision == requestRevision && activeScope == scope && localSearch.currentScope() == scope

    fun isSearchHitCurrent(hit: MessageSearchHit): Boolean {
        val state = _uiState.value
        if (state.hits.none { it.isPrivateChat == hit.isPrivateChat && it.chatId == hit.chatId && it.messageId == hit.messageId }) {
            return false
        }
        if (!state.isLocalScope) return !hit.isPrivateChat
        val scope = activeScope ?: return false
        if (publishedLocalResult?.let { localSearch.isCurrent(scope, it) } != true) return false
        return !hit.isPrivateChat || localSearch.isPrivateHitCurrent(scope, hit)
    }

    fun privateNavigationAccess(hit: MessageSearchHit): PrivateSearchNavigationAccess? {
        if (!hit.isPrivateChat || !isSearchHitCurrent(hit)) return null
        val scope = activeScope ?: return null
        val epoch = hit.privateKeyEpoch ?: return null
        return PrivateSearchNavigationAccess(scope.id, epoch)
    }

    private fun refreshAfterPrivateKeyChange() {
        val state = _uiState.value
        if (state.chatId.isNotEmpty()) return
        val scope = activeScope
        if (!state.isLocalScope || scope == null || state.tab != SearchTab.Messages) return
        val visibleHits = state.hits.filter { hit ->
            !hit.isPrivateChat || localSearch.isPrivateHitCurrent(scope, hit)
        }
        val removedPrivateHits = visibleHits.size != state.hits.size
        revision++
        val requestRevision = revision
        searchJob?.cancel()
        pageJob?.cancel()
        publishedLocalResult = null
        _uiState.value = state.copy(
            hits = visibleHits,
            nextCursor = if (removedPrivateHits) null else state.nextCursor,
            phase = if (visibleHits.isEmpty()) SearchPhase.Loading else SearchPhase.Results,
            isLoadingMore = false,
            moreFailed = false,
            isLocalScope = true,
        )
        searchJob = viewModelScope.launch {
            loadLocal(scope, state.filters.query(state.query), requestRevision)
        }
    }

    fun loadMore() {
        val state = _uiState.value
        val cursor = state.nextCursor ?: return
        if (state.isLoadingMore || state.phase != SearchPhase.Results) return
        if (state.chatId.isNotEmpty()) {
            loadMoreChat(state, cursor)
            return
        }
        val requestRevision = revision
        val scope = activeScope
        _uiState.value = state.copy(isLoadingMore = true, moreFailed = false)
        pageJob = viewModelScope.launch {
            if (state.isLocalScope) {
                if (scope == null) return@launch
                if (publishedLocalResult?.let { localSearch.isCurrent(scope, it) } != true) {
                    search()
                    return@launch
                }
                val result = try {
                    localSearch.search(scope, state.filters.query(state.query).copy(cursor = cursor, pageSize = LOCAL_PAGE_SIZE))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (isCurrent(requestRevision, scope)) _uiState.value = _uiState.value.copy(isLoadingMore = false, moreFailed = true)
                    return@launch
                }
                if (!isCurrent(requestRevision, scope)) return@launch
                val currentResult = localSearch.currentResult(scope, result) ?: return@launch
                if (!isCurrent(requestRevision, scope) || !localSearch.isCurrent(scope, currentResult)) return@launch
                publishedLocalResult = currentResult
                val hits = (_uiState.value.hits + currentResult.page.hits)
                    .distinctBy { Triple(it.isPrivateChat, it.chatId, it.messageId) }
                _uiState.value = _uiState.value.copy(
                    hits = hits,
                    nextCursor = currentResult.page.nextCursor,
                    isLoadingMore = false,
                    isLocalScope = true,
                    isIndexing = currentResult.isIndexing,
                )
                if (!localSearch.isCurrent(scope, currentResult)) {
                    search()
                    return@launch
                }
                if (currentResult.isIndexing) continueIndexing(scope)
                return@launch
            }
            val result = try {
                gateway.search(state.filters.query(state.query).copy(cursor = cursor))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            if (revision != requestRevision || scope == null || localSearch.currentScope() != scope) return@launch
            result.fold(
                onSuccess = { page -> _uiState.value = _uiState.value.copy(
                    hits = (state.hits + page.hits).distinctBy { it.messageId }, nextCursor = page.nextCursor, isLoadingMore = false,
                ) },
                onFailure = { _uiState.value = _uiState.value.copy(isLoadingMore = false, moreFailed = true) },
            )
        }
    }

    override fun onCleared() {
        indexJob?.cancel()
        localSearch.release()
        super.onCleared()
    }

    private companion object {
        const val LOCAL_PAGE_SIZE = 30
    }
}
