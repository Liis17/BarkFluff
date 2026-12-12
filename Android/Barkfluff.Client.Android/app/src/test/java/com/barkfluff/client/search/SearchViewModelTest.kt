package com.barkfluff.client.search

import androidx.lifecycle.SavedStateHandle
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.FederatedUserProfile
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {

    private lateinit var dispatcher: TestDispatcher

    @Before
    fun setUp() {
        dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun queryShorterThanMinimumDoesNotCallGateway() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway()
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.onQueryChanged("ab")
        advanceUntilIdle()

        assertEquals(SearchPhase.TooShort, viewModel.uiState.value.phase)
        assertTrue(gateway.queries.isEmpty())
    }

    @Test
    fun queryIsWrittenToSavedStateForProcessRestoration() = runTest(dispatcher) {
        val savedState = SavedStateHandle()
        val viewModel = SearchViewModel(FakeSearchUsersGateway(), savedState)

        viewModel.onQueryChanged("alice")

        assertEquals("alice", savedState.get<String>("user_search_query"))
    }

    @Test
    fun restoredQueryIsResubmittedAfterActivityRecreation() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway()
        val viewModel = SearchViewModel(
            gateway,
            SavedStateHandle(mapOf("user_search_query" to "alice")),
        )

        assertEquals("alice", viewModel.uiState.value.query)
        viewModel.setFederatedSearchEnabled(false)
        advanceUntilIdle()

        assertEquals(listOf("alice"), gateway.queries)
    }

    @Test
    fun recentProfilesAreShownForAnEmptyQueryAndHiddenWhileSearching() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway()
        gateway.recentProfilesResponse = Result.success(listOf(user(7, "alice", "Alice", "Smith")))
        val viewModel = SearchViewModel(gateway, SavedStateHandle())
        advanceUntilIdle()

        assertTrue(shouldShowRecentProfiles(viewModel.uiState.value.query, viewModel.uiState.value.recentProfiles))
        assertEquals(listOf(SearchViewModel.RECENT_PROFILE_LIMIT), gateway.recentProfileLimits)

        viewModel.onQueryChanged("alice")

        assertFalse(shouldShowRecentProfiles(viewModel.uiState.value.query, viewModel.uiState.value.recentProfiles))
    }

    @Test
    fun recentProfilesRequestFailureLeavesTheEmptySearchStateAvailable() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway()
        gateway.recentProfilesResponse = Result.failure(IllegalStateException("offline"))
        val viewModel = SearchViewModel(gateway, SavedStateHandle())
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.recentProfiles.isEmpty())
        assertFalse(shouldShowRecentProfiles(viewModel.uiState.value.query, viewModel.uiState.value.recentProfiles))
    }

    @Test
    fun selectingAProfileRecordsItWithoutBlockingTheCaller() = runTest(dispatcher) {
        val selected = user(7, "alice", "Alice", "Smith")
        val gateway = FakeSearchUsersGateway()
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.recordRecentProfile(selected)
        assertTrue(gateway.addedRecentProfiles.isEmpty())
        advanceUntilIdle()

        assertEquals(listOf(selected.userId), gateway.addedRecentProfiles)
    }

    @Test
    fun failedRecentProfileRemovalRestoresTheProfile() = runTest(dispatcher) {
        val recent = user(7, "alice", "Alice", "Smith")
        val gateway = FakeSearchUsersGateway()
        gateway.recentProfilesResponse = Result.success(listOf(recent))
        gateway.removeRecentProfileResponse = Result.failure(IllegalStateException("offline"))
        val viewModel = SearchViewModel(gateway, SavedStateHandle())
        advanceUntilIdle()

        viewModel.removeRecentProfile(recent.userId)
        assertTrue(viewModel.uiState.value.recentProfiles.isEmpty())
        advanceUntilIdle()

        assertEquals(listOf(recent.userId), viewModel.uiState.value.recentProfiles.map { it.userData.userId })
        assertEquals(listOf(recent.userId), gateway.removedRecentProfiles)
    }

    @Test
    fun queryIsDebouncedFor300Milliseconds() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway()
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.onQueryChanged("alice")
        advanceTimeBy(SearchViewModel.SEARCH_DEBOUNCE_MS - 1)
        runCurrent()
        assertTrue(gateway.queries.isEmpty())

        advanceTimeBy(1)
        advanceUntilIdle()

        assertEquals(listOf("alice"), gateway.queries)
    }

    @Test
    fun newerQueryCancelsOlderRequestAndKeepsLatestResult() = runTest(dispatcher) {
        val gateway = CancellingSearchUsersGateway()
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.onQueryChanged("old")
        advanceTimeBy(SearchViewModel.SEARCH_DEBOUNCE_MS)
        runCurrent()
        gateway.oldRequestStarted.await()

        viewModel.onQueryChanged("new")
        advanceTimeBy(SearchViewModel.SEARCH_DEBOUNCE_MS)
        advanceUntilIdle()

        assertEquals(SearchPhase.Results, viewModel.uiState.value.phase)
        assertEquals("new", viewModel.uiState.value.query)
        assertEquals("New User", viewModel.uiState.value.users.single().displayFullName)
        assertTrue(gateway.oldRequestCancelled)
    }

    @Test
    fun successMapsDisplayFieldsAndAvatarFallback() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway {
            Result.success(
                listOf(
                    user(
                        id = 7,
                        username = "alice",
                        firstName = "Alice",
                        lastName = "Smith",
                        previewFileId = "preview-id",
                        fullFileId = "full-id"
                    )
                )
            )
        }
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.onQueryChanged("alice")
        advanceUntilIdle()

        val result = viewModel.uiState.value
        assertEquals(SearchPhase.Results, result.phase)
        assertEquals("Alice Smith", result.users.single().displayFullName)
        assertEquals("@alice", result.users.single().displayUsername)
        // Превью не разрешается через GetTempDownloadUrl, поэтому берётся полный файл.
        assertEquals("full-id", result.users.single().displayAvatarFileId)
    }

    @Test
    fun searchAvatarFallsBackToProfileUrlsWhenFileIdsAreMissing() = runTest(dispatcher) {
        val previewUrl = "https://files.example.test/preview.png"
        val gateway = FakeSearchUsersGateway {
            Result.success(
                listOf(
                    user(
                        id = 8,
                        username = "alice",
                        firstName = "Alice",
                        lastName = "Smith",
                        previewUrl = previewUrl,
                    )
                )
            )
        }
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.onQueryChanged("alice")
        advanceUntilIdle()

        assertEquals(previewUrl, viewModel.uiState.value.users.single().displayAvatarFileId)
    }

    @Test
    fun searchAvatarUsesMediaRewrittenUrlWhenTransportCannotExtractGuid() = runTest(dispatcher) {
        val rawFileUrl = "https://files.example.test/web/download/avatar.png?size=96"
        val mediaUrl = "https://media.example.test/web/download/avatar.png?size=96"
        val gateway = FakeSearchUsersGateway {
            Result.success(
                listOf(
                    user(
                        id = 8,
                        username = "alice",
                        firstName = "Alice",
                        lastName = "Smith",
                        previewFileId = rawFileUrl,
                        previewUrl = mediaUrl,
                    )
                )
            )
        }
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.onQueryChanged("alice")
        advanceUntilIdle()

        assertEquals(mediaUrl, viewModel.uiState.value.users.single().displayAvatarFileId)
    }

    @Test
    fun completeFederatedAddressUsesOnlineResolver() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway()
        gateway.federatedResponse = {
            Result.success(FederatedUserProfile("uuid-1", "alice", "node.test", "Alice", "Smith", "", ""))
        }
        val viewModel = SearchViewModel(gateway, SavedStateHandle())
        viewModel.setFederatedSearchEnabled(true)

        viewModel.onQueryChanged("@alice:node.test")
        advanceUntilIdle()

        assertEquals(listOf("@alice:node.test"), gateway.federatedQueries)
        assertTrue(gateway.queries.isEmpty())
        val state = viewModel.uiState.value.federatedState as FederatedSearchState.Found
        assertEquals("Alice Smith", state.user.displayName)
        assertEquals(0L, state.user.localUserId)
    }

    @Test
    fun ownNodeFederatedAddressUsesNormalLocalSearchResult() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway()
        gateway.federatedResponse = {
            Result.success(
                FederatedUserProfile(
                    "uuid-local", "alice", "own.test", "Alice", "Smith", "", "avatar-id", localUserId = 71,
                )
            )
        }
        val viewModel = SearchViewModel(gateway, SavedStateHandle())
        viewModel.setFederatedSearchEnabled(true)

        viewModel.onQueryChanged("@alice:own.test")
        advanceUntilIdle()

        val result = viewModel.uiState.value
        assertEquals(SearchPhase.Results, result.phase)
        assertEquals(null, result.federatedState)
        assertEquals(71L, result.users.single().userData.userId)
        assertEquals("Alice Smith", result.users.single().displayFullName)
        assertEquals("avatar-id", result.users.single().displayAvatarFileId)
    }

    @Test
    fun federatedLookupDistinguishesNotFoundAndIncompatibleNode() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway()
        val viewModel = SearchViewModel(gateway, SavedStateHandle())
        viewModel.setFederatedSearchEnabled(true)

        gateway.federatedResponse = { Result.success(null) }
        viewModel.onQueryChanged("nobody:node.test")
        advanceUntilIdle()
        assertEquals(FederatedSearchState.NotFound, viewModel.uiState.value.federatedState)

        gateway.federatedResponse = { Result.failure(io.grpc.Status.UNIMPLEMENTED.asRuntimeException()) }
        viewModel.onQueryChanged("alice:old-node.test")
        advanceUntilIdle()
        assertEquals(FederatedSearchState.Incompatible, viewModel.uiState.value.federatedState)
    }

    @Test
    fun emptyResponseUsesEmptyPhase() = runTest(dispatcher) {
        val gateway = FakeSearchUsersGateway { Result.success(emptyList()) }
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.onQueryChanged("nobody")
        advanceUntilIdle()

        assertEquals(SearchPhase.Empty, viewModel.uiState.value.phase)
    }

    @Test
    fun errorUsesErrorPhaseAndRetryRunsImmediately() = runTest(dispatcher) {
        val attempts = AtomicInteger(0)
        val gateway = FakeSearchUsersGateway {
            if (attempts.getAndIncrement() == 0) {
                Result.failure(IllegalStateException("offline"))
            } else {
                Result.success(listOf(user(9, "bob", "Bob", "Jones")))
            }
        }
        val viewModel = SearchViewModel(gateway, SavedStateHandle())

        viewModel.onQueryChanged("bob")
        advanceUntilIdle()
        assertEquals(SearchPhase.Error, viewModel.uiState.value.phase)

        viewModel.retry()
        advanceUntilIdle()

        assertEquals(SearchPhase.Results, viewModel.uiState.value.phase)
        assertEquals(2, gateway.queries.size)
    }

    private class FakeSearchUsersGateway(
        private val response: suspend (String) -> Result<List<UserProfile>> = {
            Result.success(emptyList())
        }
    ) : SearchUsersGateway {
        val queries = mutableListOf<String>()
        val federatedQueries = mutableListOf<String>()
        val recentProfileLimits = mutableListOf<Int>()
        val addedRecentProfiles = mutableListOf<Long>()
        val removedRecentProfiles = mutableListOf<Long>()
        var recentProfilesResponse: Result<List<UserProfile>> = Result.success(emptyList())
        var removeRecentProfileResponse: Result<Unit> = Result.success(Unit)
        var federatedResponse: suspend (String) -> Result<FederatedUserProfile?> = { Result.success(null) }

        override suspend fun search(query: String): Result<List<UserProfile>> {
            queries += query
            return response(query)
        }

        override suspend fun resolveFederatedUser(fid: String): Result<FederatedUserProfile?> {
            federatedQueries += fid
            return federatedResponse(fid)
        }

        override suspend fun getRecentProfiles(limit: Int): Result<List<UserProfile>> {
            recentProfileLimits += limit
            return recentProfilesResponse
        }

        override suspend fun addRecentProfile(userId: Long): Result<Unit> {
            addedRecentProfiles += userId
            return Result.success(Unit)
        }

        override suspend fun removeRecentProfile(userId: Long): Result<Unit> {
            removedRecentProfiles += userId
            return removeRecentProfileResponse
        }
    }

    private class CancellingSearchUsersGateway : SearchUsersGateway {
        val queries = mutableListOf<String>()
        val oldRequestStarted = CompletableDeferred<Unit>()
        var oldRequestCancelled = false

        override suspend fun resolveFederatedUser(fid: String): Result<FederatedUserProfile?> = Result.success(null)

        override suspend fun search(query: String): Result<List<UserProfile>> {
            queries += query
            if (query == "old") {
                oldRequestStarted.complete(Unit)
                try {
                    CompletableDeferred<Unit>().await()
                } finally {
                    oldRequestCancelled = true
                }
            }
            return Result.success(listOf(user(2, "new", "New", "User")))
        }
    }

    companion object {
        private fun user(
            id: Long,
            username: String,
            firstName: String,
            lastName: String,
            previewFileId: String = "",
            fullFileId: String = "",
            previewUrl: String = "",
            fullUrl: String = "",
        ) = UserProfile(
            userId = id,
            username = username,
            firstName = firstName,
            lastName = lastName,
            bio = "",
            profilePictureUrl = fullUrl,
            profilePicturePreviewUrl = previewUrl,
            profilePictureFileId = fullFileId,
            profilePicturePreviewFileId = previewFileId,
            registrationDate = 0L
        )
    }
}
