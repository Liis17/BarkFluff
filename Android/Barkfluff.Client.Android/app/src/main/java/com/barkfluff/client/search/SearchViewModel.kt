package com.barkfluff.client.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.FederatedUserProfile
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.utils.avatarSource
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class SearchPhase {
    Idle,
    TooShort,
    Loading,
    Results,
    Empty,
    Error
}

sealed interface FederatedSearchState {
    data object Loading : FederatedSearchState
    data class Found(val user: FederatedUserProfile) : FederatedSearchState
    data object NotFound : FederatedSearchState
    data object TemporarilyUnavailable : FederatedSearchState
    data object Incompatible : FederatedSearchState
}

data class SearchUser(
    val userData: UserProfile,
    val displayFullName: String,
    val displayUsername: String,
    val displayAvatarFileId: String?
)

data class SearchUiState(
    val query: String = "",
    val phase: SearchPhase = SearchPhase.Idle,
    val users: List<SearchUser> = emptyList(),
    val federatedState: FederatedSearchState? = null,
    val recentProfiles: List<SearchUser> = emptyList(),
)

internal fun shouldShowRecentProfiles(query: String, recentProfiles: List<SearchUser>): Boolean =
    query.isBlank() && recentProfiles.isNotEmpty()

private data class SearchRequest(
    val query: String,
    val useDebounce: Boolean,
    val id: Long
)

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val searchUsersGateway: SearchUsersGateway,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val restoredQuery = savedStateHandle.get<String>(KEY_QUERY).orEmpty()
    private val _uiState = MutableStateFlow(
        SearchUiState(
            query = restoredQuery,
            phase = when {
                restoredQuery.isBlank() -> SearchPhase.Idle
                restoredQuery.trim().length < MIN_SEARCH_LENGTH -> SearchPhase.TooShort
                else -> SearchPhase.Loading
            },
        ),
    )
    val uiState = _uiState.asStateFlow()

    /** A StateFlow keeps the latest request available even if the collector is still starting. */
    private val searchRequests = MutableStateFlow<SearchRequest?>(null)
    private var nextRequestId = 0L
    private var federatedSearchEnabled = false
    private var recentProfilesModified = false

    init {
        viewModelScope.launch {
            searchUsersGateway.getRecentProfiles(RECENT_PROFILE_LIMIT).fold(
                onSuccess = { users ->
                    if (!recentProfilesModified) {
                        _uiState.value = _uiState.value.copy(recentProfiles = users.map(::toSearchUser))
                    }
                },
                onFailure = { },
            )
        }
        viewModelScope.launch {
            searchRequests.collectLatest { request ->
                request ?: return@collectLatest

                val query = request.query.trim()
                if (query.length < MIN_SEARCH_LENGTH) return@collectLatest
                if (request.useDebounce) delay(SEARCH_DEBOUNCE_MS)
                loadUsers(query)
            }
        }
    }

    fun onQueryChanged(query: String) {
        savedStateHandle[KEY_QUERY] = query
        val normalizedQuery = query.trim()
        val federated = federatedSearchEnabled && isCompleteFederatedAddress(normalizedQuery)
        val phase = when {
            normalizedQuery.isEmpty() -> SearchPhase.Idle
            normalizedQuery.length < MIN_SEARCH_LENGTH -> SearchPhase.TooShort
            else -> SearchPhase.Loading
        }

        _uiState.value = _uiState.value.copy(
            query = query,
            phase = phase,
            users = emptyList(),
            federatedState = if (federated) FederatedSearchState.Loading else null,
        )
        enqueueSearch(query, useDebounce = true)
    }

    fun recordRecentProfile(user: UserProfile) {
        if (user.userId <= 0L) return
        viewModelScope.launch {
            // Экран поиска закрывается сразу после выбора пользователя: запись не должна отменяться вместе с ViewModel.
            val result = withContext(NonCancellable) { searchUsersGateway.addRecentProfile(user.userId) }
            if (result.isSuccess) {
                recentProfilesModified = true
                val searchUser = toSearchUser(user)
                _uiState.value = _uiState.value.copy(
                    recentProfiles = (listOf(searchUser) + _uiState.value.recentProfiles.filterNot {
                        it.userData.userId == user.userId
                    }).take(RECENT_PROFILE_LIMIT),
                )
            }
        }
    }

    fun removeRecentProfile(userId: Long) {
        val previous = _uiState.value.recentProfiles
        val removedIndex = previous.indexOfFirst { it.userData.userId == userId }
        if (removedIndex < 0) return
        val removed = previous[removedIndex]
        recentProfilesModified = true
        _uiState.value = _uiState.value.copy(
            recentProfiles = previous.filterNot { it.userData.userId == userId },
        )
        viewModelScope.launch {
            val result = searchUsersGateway.removeRecentProfile(userId)
            if (result.isFailure && _uiState.value.recentProfiles.none { it.userData.userId == userId }) {
                val current = _uiState.value.recentProfiles.toMutableList()
                current.add(removedIndex.coerceAtMost(current.size), removed)
                _uiState.value = _uiState.value.copy(recentProfiles = current)
            }
        }
    }

    fun setFederatedSearchEnabled(enabled: Boolean) {
        federatedSearchEnabled = enabled
        val query = _uiState.value.query
        if (query.isNotBlank()) {
            val normalizedQuery = query.trim()
            val federated = enabled && isCompleteFederatedAddress(normalizedQuery)
            _uiState.value = _uiState.value.copy(
                phase = if (normalizedQuery.length < MIN_SEARCH_LENGTH) SearchPhase.TooShort else SearchPhase.Loading,
                users = emptyList(),
                federatedState = if (federated) FederatedSearchState.Loading else null,
            )
            enqueueSearch(query, useDebounce = false)
        }
    }

    fun submitQuery() {
        val query = _uiState.value.query.trim()
        if (query.length < MIN_SEARCH_LENGTH) {
            _uiState.value = _uiState.value.copy(
                phase = if (query.isEmpty()) SearchPhase.Idle else SearchPhase.TooShort,
                users = emptyList()
            )
            enqueueSearch(_uiState.value.query, useDebounce = true)
            return
        }

        _uiState.value = _uiState.value.copy(phase = SearchPhase.Loading, users = emptyList())
        if (federatedSearchEnabled && isCompleteFederatedAddress(query)) {
            _uiState.value = _uiState.value.copy(federatedState = FederatedSearchState.Loading)
        }
        enqueueSearch(query, useDebounce = false)
    }

    fun retry() {
        val query = _uiState.value.query.trim()
        if (query.length < MIN_SEARCH_LENGTH) {
            onQueryChanged(_uiState.value.query)
            return
        }

        _uiState.value = _uiState.value.copy(phase = SearchPhase.Loading, users = emptyList())
        if (federatedSearchEnabled && isCompleteFederatedAddress(query)) {
            _uiState.value = _uiState.value.copy(federatedState = FederatedSearchState.Loading)
        }
        enqueueSearch(query, useDebounce = false)
    }

    private fun enqueueSearch(query: String, useDebounce: Boolean) {
        searchRequests.value = SearchRequest(
            query = query,
            useDebounce = useDebounce,
            id = ++nextRequestId
        )
    }

    private suspend fun loadUsers(query: String) {
        if (federatedSearchEnabled && isCompleteFederatedAddress(query)) {
            val result = searchUsersGateway.resolveFederatedUser(query)
            if (!currentCoroutineContext().isActive || _uiState.value.query.trim() != query) return
            result.fold(
                onSuccess = { user ->
                    val localProfile = user?.toLocalUserProfile()
                    if (localProfile != null) {
                        _uiState.value = _uiState.value.copy(
                            phase = SearchPhase.Results,
                            users = listOf(toSearchUser(localProfile)),
                            federatedState = null,
                        )
                    } else {
                        _uiState.value = _uiState.value.copy(
                            phase = SearchPhase.Results,
                            users = emptyList(),
                            federatedState = user?.let(FederatedSearchState::Found)
                                ?: FederatedSearchState.NotFound,
                        )
                    }
                },
                onFailure = { error ->
                    val code = io.grpc.Status.fromThrowable(error).code
                    val state = when (code) {
                        io.grpc.Status.Code.UNIMPLEMENTED -> FederatedSearchState.Incompatible
                        io.grpc.Status.Code.NOT_FOUND -> FederatedSearchState.NotFound
                        else -> FederatedSearchState.TemporarilyUnavailable
                    }
                    _uiState.value = _uiState.value.copy(
                        phase = SearchPhase.Results,
                        users = emptyList(),
                        federatedState = state,
                    )
                }
            )
            return
        }

        val result = searchUsersGateway.search(query)

        // The gateway wraps CancellationException in Result.failure. The checks below make sure
        // an obsolete response can never replace the state for the newer query.
        if (!currentCoroutineContext().isActive) return
        if (_uiState.value.query.trim() != query) return

        result.fold(
            onSuccess = { users ->
                val displayItems = users.map(::toSearchUser)
                _uiState.value = _uiState.value.copy(
                    phase = if (displayItems.isEmpty()) SearchPhase.Empty else SearchPhase.Results,
                    users = displayItems,
                    federatedState = null,
                )
            },
            onFailure = {
                _uiState.value = _uiState.value.copy(
                    phase = SearchPhase.Error,
                    users = emptyList(),
                    federatedState = null,
                )
            }
        )
    }

    internal fun toSearchUser(user: UserProfile): SearchUser {
        val restricted = user.accountStatus != AccountStatus.ACTIVE
        val displayName = "${user.firstName} ${user.lastName}".trim().ifBlank { user.username }
        val displayUsername = if (restricted) "" else user.username.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty()
        val avatarFileId = if (restricted) null else user.avatarSource()

        return SearchUser(
            userData = user,
            displayFullName = displayName,
            displayUsername = displayUsername,
            displayAvatarFileId = avatarFileId
        )
    }

    private fun FederatedUserProfile.toLocalUserProfile(): UserProfile? {
        if (localUserId <= 0L) return null

        return UserProfile(
            userId = localUserId,
            username = username,
            firstName = firstName,
            lastName = lastName,
            bio = bio,
            profilePictureUrl = "",
            profilePicturePreviewUrl = "",
            profilePictureFileId = avatarUrl.takeUnless {
                it.startsWith("http://") || it.startsWith("https://")
            }.orEmpty(),
            registrationDate = 0L,
        )
    }

    companion object {
        private const val KEY_QUERY = "user_search_query"
        const val MIN_SEARCH_LENGTH = 3
        const val SEARCH_DEBOUNCE_MS = 300L
        const val RECENT_PROFILE_LIMIT = 20

        fun isCompleteFederatedAddress(value: String): Boolean =
            COMPLETE_FEDERATED_ADDRESS.matches(value.trim())

        private val COMPLETE_FEDERATED_ADDRESS = Regex("^@?[A-Za-z0-9_.-]+:[A-Za-z0-9.-]+$")
    }
}
