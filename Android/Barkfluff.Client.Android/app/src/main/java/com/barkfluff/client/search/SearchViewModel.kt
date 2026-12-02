package com.barkfluff.client.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.FederatedUserProfile
import com.barkfluff.client.domain.model.AccountStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.currentCoroutineContext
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
)

private data class SearchRequest(
    val query: String,
    val useDebounce: Boolean,
    val id: Long
)

@HiltViewModel
class SearchViewModel @Inject constructor(
    private val searchUsersGateway: SearchUsersGateway
) : ViewModel() {

    private val _uiState = MutableStateFlow(SearchUiState())
    val uiState = _uiState.asStateFlow()

    /** A StateFlow keeps the latest request available even if the collector is still starting. */
    private val searchRequests = MutableStateFlow<SearchRequest?>(null)
    private var nextRequestId = 0L
    private var federatedSearchEnabled = false

    init {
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
        val normalizedQuery = query.trim()
        val federated = federatedSearchEnabled && isCompleteFederatedAddress(normalizedQuery)
        val phase = when {
            normalizedQuery.isEmpty() -> SearchPhase.Idle
            normalizedQuery.length < MIN_SEARCH_LENGTH -> SearchPhase.TooShort
            else -> SearchPhase.Loading
        }

        _uiState.value = SearchUiState(
            query = query,
            phase = phase,
            federatedState = if (federated) FederatedSearchState.Loading else null,
        )
        enqueueSearch(query, useDebounce = true)
    }

    fun setFederatedSearchEnabled(enabled: Boolean) {
        federatedSearchEnabled = enabled
        if (!enabled && _uiState.value.federatedState != null) onQueryChanged(_uiState.value.query)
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

    private fun toSearchUser(user: UserProfile): SearchUser {
        val restricted = user.accountStatus != AccountStatus.ACTIVE
        val displayName = "${user.firstName} ${user.lastName}".trim().ifBlank { user.username }
        val displayUsername = if (restricted) "" else user.username.takeIf { it.isNotBlank() }?.let { "@$it" }.orEmpty()
        val avatarFileId = if (restricted) null else user.profilePicturePreviewFileId
            .ifBlank { user.profilePictureFileId }
            .ifBlank { user.profilePicturePreviewUrl }
            .ifBlank { user.profilePictureUrl }
            .ifBlank { null }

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
        const val MIN_SEARCH_LENGTH = 3
        const val SEARCH_DEBOUNCE_MS = 300L

        fun isCompleteFederatedAddress(value: String): Boolean =
            COMPLETE_FEDERATED_ADDRESS.matches(value.trim())

        private val COMPLETE_FEDERATED_ADDRESS = Regex("^@?[A-Za-z0-9_.-]+:[A-Za-z0-9.-]+$")
    }
}
