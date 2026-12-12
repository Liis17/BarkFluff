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
import com.barkfluff.client.domain.model.MessageSearchQuery
import com.barkfluff.client.domain.model.SearchAttachmentPresence
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
)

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
                if (_uiState.value.isLocalScope && activeScope == changedScope) search()
            }
        }
        search()
    }

    private fun onScopeChanged(scope: CacheScope?) {
        activeScope = scope
        searchJob?.cancel()
        pageJob?.cancel()
        indexJob?.cancel()
        indexScope = null
        publishedLocalResult = null
        revision++
        _uiState.value = _uiState.value.copy(
            phase = SearchPhase.Idle,
            hits = emptyList(), nextCursor = null, isLoadingMore = false, moreFailed = false,
            isUnavailable = false, isLocalScope = false, isIndexing = false,
        )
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
        search(debounce = true)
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
        savedState["author_key"] = filters.author?.key
        savedState["author_id"] = filters.author?.userId
        savedState["author_uuid"] = filters.author?.userUuid
        savedState["author_name"] = filters.author?.name
        savedState["date_from"] = filters.fromEpochDay
        savedState["date_through"] = filters.throughEpochDay
        savedState["attachment_presence"] = filters.attachmentPresence.name
        savedState["attachment_types"] = filters.attachmentTypes.map { it.number }.toIntArray()
        _uiState.value = _uiState.value.copy(filters = filters)
        search()
    }

    private fun search(debounce: Boolean = false) {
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
