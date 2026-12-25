package com.barkfluff.client.search

import androidx.lifecycle.SavedStateHandle
import com.barkfluff.client.NetworkAvailability
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.domain.gateway.MessageSearchGateway
import com.barkfluff.client.domain.model.MessageSearchAuthor
import com.barkfluff.client.domain.model.MessageSearchHit
import com.barkfluff.client.domain.model.MessageSearchPage
import com.barkfluff.client.domain.model.MessageSearchQuery
import com.barkfluff.client.domain.model.MessageSearchCursor
import com.barkfluff.client.domain.model.MessageSearchUnavailableException
import com.barkfluff.client.domain.model.SearchAttachmentPresence
import barkfluff.shared.Shared
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class MessageSearchViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun authorFilterSearchesWithoutTextOnlyOnMessagesTab() = runTest(dispatcher) {
        val gateway = FakeGateway()
        val vm = viewModel(gateway)
        vm.setAuthor(MessageSearchAuthor(userId = 7, name = "Анна"))
        advanceUntilIdle()
        assertEquals(0, gateway.requests.size)

        vm.onTabChanged(SearchTab.Messages)
        advanceUntilIdle()
        assertEquals(7L, gateway.requests.single().author?.userId)
        assertEquals(SearchPhase.Results, vm.uiState.value.phase)
    }

    @Test fun typingDebouncesAndOnlySearchesLatestText() = runTest(dispatcher) {
        val gateway = FakeGateway()
        val vm = viewModel(gateway)
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("старый")
        advanceTimeBy(200)
        vm.onQueryChanged("новый")
        advanceUntilIdle()
        assertEquals(listOf("новый"), gateway.requests.map { it.text })
    }

    @Test fun appendsDistinctResultsAndResetsCursorWhenFiltersChange() = runTest(dispatcher) {
        val cursor = MessageSearchCursor(123, 123456789, 1)
        val gateway = FakeGateway { query -> Result.success(MessageSearchPage(
            if (query.cursor == null) listOf(hit(1)) else listOf(hit(1), hit(2)),
            if (query.cursor == null) cursor else null,
        )) }
        val vm = viewModel(gateway)
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        vm.loadMore()
        advanceUntilIdle()
        assertEquals(cursor, gateway.requests.last().cursor)
        assertEquals(listOf(1L, 2L), vm.uiState.value.hits.map { it.messageId })

        vm.setAuthor(MessageSearchAuthor(userId = 7))
        advanceUntilIdle()
        assertNull(gateway.requests.last().cursor)
        assertEquals(listOf(1L), vm.uiState.value.hits.map { it.messageId })
    }

    @Test fun latePageCannotOverwriteNewQueryResults() = runTest(dispatcher) {
        val latePage = CompletableDeferred<Result<MessageSearchPage>>()
        val gateway = FakeGateway { query ->
            when {
                query.cursor != null -> withContext(NonCancellable) { latePage.await() }
                query.text == "новый" -> Result.success(MessageSearchPage(listOf(hit(70)), null))
                else -> Result.success(MessageSearchPage(listOf(hit(1)), MessageSearchCursor(1, 0, 1)))
            }
        }
        val vm = viewModel(gateway)
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("старый")
        advanceUntilIdle()
        vm.loadMore()
        runCurrent()
        vm.onQueryChanged("новый")
        advanceTimeBy(301)
        runCurrent()
        latePage.complete(Result.success(MessageSearchPage(listOf(hit(2)), null)))
        advanceUntilIdle()
        assertEquals(listOf(70L), vm.uiState.value.hits.map { it.messageId })
    }

    @Test fun restoresRemoteAuthorDatesAndAttachmentFilters() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val original = viewModel(FakeGateway(), savedState = saved)
        original.setAuthor(MessageSearchAuthor(userUuid = "9f78b089-6015-45d6-bdaf-ef405d43e7b7", name = "Олег"))
        original.setDates(20000, 20002)
        original.setAttachments(SearchAttachmentPresence.With, setOf(Shared.MessageAttachmentType.IMAGE))
        original.onTabChanged(SearchTab.Messages)
        advanceUntilIdle()
        val restored = viewModel(
            FakeGateway(),
            SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }),
        )
        advanceUntilIdle()
        assertEquals(original.uiState.value.filters, restored.uiState.value.filters)
        assertEquals(SearchTab.Messages, restored.uiState.value.tab)
        assertEquals(SearchPhase.Results, restored.uiState.value.phase)
        restored.setAttachments(SearchAttachmentPresence.Without, restored.uiState.value.filters.attachmentTypes)
        assertTrue(restored.uiState.value.filters.attachmentTypes.isEmpty())
    }

    @Test fun unsupportedNodeFallsBackToSavedMessages() = runTest(dispatcher) {
        val offline = FakeOfflineSearch { Result.success(MessageSearchPage(listOf(hit(42)), null)) }
        val vm = viewModel(FakeGateway { Result.failure(MessageSearchUnavailableException()) }, offline = offline)
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("текст")
        advanceUntilIdle()
        assertEquals(SearchPhase.Results, vm.uiState.value.phase)
        assertTrue(vm.uiState.value.isLocalScope)
        assertEquals(listOf(42L), vm.uiState.value.hits.map { it.messageId })
    }

    @Test fun localScopeIsPublishedBeforeAnOnlineRpcFallbackStarts() = runTest(dispatcher) {
        lateinit var vm: MessageSearchViewModel
        var localStartedInLocalScope = false
        val offline = FakeOfflineSearch { query ->
            localStartedInLocalScope = vm.uiState.value.isLocalScope
            Result.success(MessageSearchPage(listOf(hit(42)), null))
        }
        vm = viewModel(FakeGateway { Result.failure(MessageSearchUnavailableException()) }, offline = offline)
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("local fallback")
        advanceUntilIdle()

        assertTrue(localStartedInLocalScope)
        assertEquals(listOf(42L), vm.uiState.value.hits.map { it.messageId })
    }

    @Test fun losingPrivateKeyRemovesPrivateHitsAndKeepsPublicMatches() = runTest(dispatcher) {
        val public = hit(1)
        val private = hit(2).copy(isPrivateChat = true, privateKeyEpoch = 7L)
        val offline = FakeOfflineSearch {
            Result.success(MessageSearchPage(listOf(public, private), null))
        }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("match")
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L), vm.uiState.value.hits.map { it.messageId })

        offline.privateKeyAvailable = false
        offline.privateKeyChanges.tryEmit(Unit)
        advanceUntilIdle()

        assertEquals(listOf(1L), vm.uiState.value.hits.map { it.messageId })
        assertEquals(SearchPhase.Results, vm.uiState.value.phase)
    }

    @Test fun cacheMutationBetweenLocalScanAndPublishRetriesWithoutShowingStaleHits() = runTest(dispatcher) {
        val offline = FakeOfflineSearch { Result.success(MessageSearchPage(listOf(hit(1)), null)) }
        offline.afterSearch = {
            offline.revision++
            offline.result = { Result.success(MessageSearchPage(listOf(hit(2)), null)) }
            offline.messageChanges.tryEmit(checkNotNull(offline.scopeForTest()))
            offline.afterSearch = null
        }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("mutation")
        advanceUntilIdle()

        assertEquals(listOf(2L), vm.uiState.value.hits.map { it.messageId })
        offline.revision++
        offline.result = { Result.success(MessageSearchPage(listOf(hit(3)), null)) }
        offline.messageChanges.tryEmit(checkNotNull(offline.scopeForTest()))
        advanceUntilIdle()
        assertEquals(listOf(3L), vm.uiState.value.hits.map { it.messageId })
    }

    @Test fun emptyLocalResultsRemainPendingUntilTheSavedIndexIsBackfilled() = runTest(dispatcher) {
        val offline = FakeOfflineSearch().apply { isIndexing = true }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("missing")
        advanceUntilIdle()

        assertEquals(SearchPhase.Empty, vm.uiState.value.phase)
        assertTrue(vm.uiState.value.hits.isEmpty())
        assertTrue(!vm.uiState.value.isIndexing)
        assertEquals(1, offline.backfillBatches)
    }

    @Test fun noNetworkSearchesSavedMessagesAndNetworkRecoveryRestoresRemoteSearch() = runTest(dispatcher) {
        val gateway = FakeGateway()
        val offline = FakeOfflineSearch { Result.success(MessageSearchPage(listOf(hit(42)), null)) }
        val availability = MutableStateFlow(NetworkAvailability.NONE)
        val vm = viewModel(gateway, offline = offline, availability = availability)
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("текст")
        advanceUntilIdle()

        assertTrue(gateway.requests.isEmpty())
        assertEquals(listOf(42L), vm.uiState.value.hits.map { it.messageId })
        assertTrue(vm.uiState.value.isLocalScope)

        availability.value = NetworkAvailability.LOCAL
        advanceUntilIdle()
        assertEquals(1, gateway.requests.size)
        assertEquals(SearchPhase.Results, vm.uiState.value.phase)
        assertTrue(!vm.uiState.value.isLocalScope)
    }

    @Test fun scopeAndPrivateKeyChangesReplaceLocalResults() = runTest(dispatcher) {
        val offline = FakeOfflineSearch { Result.success(MessageSearchPage(listOf(hit(1)), null)) }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("first")
        advanceUntilIdle()
        assertEquals(listOf(1L), vm.uiState.value.hits.map { it.messageId })

        offline.result = { Result.success(MessageSearchPage(listOf(hit(2)), null)) }
        offline.changeScope(CacheScope("server|2"))
        advanceUntilIdle()
        assertEquals(listOf(2L), vm.uiState.value.hits.map { it.messageId })

        offline.result = { Result.success(MessageSearchPage(listOf(hit(4)), null)) }
        offline.privateKeyChanges.tryEmit(Unit)
        advanceUntilIdle()
        assertEquals(listOf(4L), vm.uiState.value.hits.map { it.messageId })
    }

    @Test fun cancelledLocalSearchCannotPublishAfterTheQueryChanges() = runTest(dispatcher) {
        val latePage = CompletableDeferred<Result<MessageSearchPage>>()
        val offline = FakeOfflineSearch { query ->
            if (query.text == "old") withContext(NonCancellable) { latePage.await() }
            else Result.success(MessageSearchPage(listOf(hit(80)), null))
        }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        vm.onTabChanged(SearchTab.Messages)
        vm.onQueryChanged("old")
        advanceTimeBy(301)
        runCurrent()
        vm.onQueryChanged("new")
        advanceTimeBy(301)
        runCurrent()
        latePage.complete(Result.success(MessageSearchPage(listOf(hit(2)), null)))
        advanceUntilIdle()
        assertEquals(listOf(80L), vm.uiState.value.hits.map { it.messageId })
    }

    @Test fun chatSearchSelectsNewestMatchAndNavigatesOnce() = runTest(dispatcher) {
        val gateway = pagedGateway((5L downTo 1L).toList())
        val vm = viewModel(gateway)
        val targets = collectTargets(vm)
        vm.openChat("chat")
        advanceUntilIdle()
        assertTrue(gateway.requests.isEmpty())

        vm.onQueryChanged("отчёт")
        advanceUntilIdle()

        assertEquals("chat", gateway.requests.single().chatId)
        assertEquals(0, vm.uiState.value.selectedIndex)
        assertEquals(5, vm.uiState.value.matchCount)
        assertEquals(listOf(ChatSearchTarget(5, fromLocalCache = false)), targets)
        assertTrue(!vm.uiState.value.canSelectNewer)
        vm.selectNewer()
        assertEquals(0, vm.uiState.value.selectedIndex)
    }

    @Test fun olderStepLoadsNextPageAndStopsAtTheOldestMatch() = runTest(dispatcher) {
        val vm = viewModel(pagedGateway(listOf(3, 2, 1)))
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        vm.selectOlder()
        vm.selectOlder()
        advanceUntilIdle()

        assertEquals(listOf(3L, 2L, 1L), targets.map { it.messageId })
        assertEquals(2, vm.uiState.value.selectedIndex)
        assertEquals(3, vm.uiState.value.totalCount)
        assertTrue(!vm.uiState.value.canSelectOlder)
        vm.selectNewer()
        advanceUntilIdle()
        assertEquals(2L, targets.last().messageId)
    }

    @Test fun failedNextPageKeepsSelectionAndCanBeRepeated() = runTest(dispatcher) {
        var fail = true
        val pages = pagedGateway(listOf(3, 2, 1))
        val vm = viewModel(FakeGateway { query ->
            if (query.cursor != null && fail) Result.failure(IllegalStateException()) else pages.search(query)
        })
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        vm.selectOlder()
        vm.selectOlder()
        advanceUntilIdle()
        assertEquals(1, vm.uiState.value.selectedIndex)
        assertTrue(vm.uiState.value.moreFailed)

        fail = false
        vm.selectOlder()
        advanceUntilIdle()
        assertEquals(2, vm.uiState.value.selectedIndex)
    }

    @Test fun newQueryResetsSelectionAndIgnoresLatePage() = runTest(dispatcher) {
        val late = CompletableDeferred<Result<MessageSearchPage>>()
        val vm = viewModel(FakeGateway { query ->
            if (query.text == "старый") withContext(NonCancellable) { late.await() }
            else Result.success(MessageSearchPage(listOf(hit(70)), null, 1))
        })
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("старый")
        advanceTimeBy(301)
        runCurrent()
        vm.onQueryChanged("новый")
        advanceTimeBy(301)
        late.complete(Result.success(MessageSearchPage(listOf(hit(9)), null, 1)))
        advanceUntilIdle()

        assertEquals(listOf(70L), targets.map { it.messageId })
        assertEquals(listOf(70L), vm.uiState.value.hits.map { it.messageId })
    }

    @Test fun networkRefreshKeepsDeepSelectionWithoutScrolling() = runTest(dispatcher) {
        val availability = MutableStateFlow(NetworkAvailability.INTERNET)
        var ids = listOf(5L, 4L, 3L, 2L, 1L)
        val gate = CompletableDeferred<Unit>()
        var hold = false
        val vm = viewModel(FakeGateway { query ->
            if (hold) gate.await()
            Result.success(page(ids, query))
        }, availability = availability)
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        repeat(2) { vm.selectOlder(); advanceUntilIdle() }
        assertEquals(3L, targets.last().messageId)

        hold = true
        ids = listOf(7L, 6L, 5L, 4L, 3L, 2L, 1L)
        availability.value = NetworkAvailability.LOCAL
        runCurrent()
        assertEquals(listOf(5L, 4L, 3L, 2L), vm.uiState.value.hits.map { it.messageId })
        assertTrue(vm.uiState.value.isRefreshing && !vm.uiState.value.canSelectOlder)
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(3L, vm.uiState.value.selected?.messageId)
        assertEquals(4, vm.uiState.value.selectedIndex)
        assertEquals(7, vm.uiState.value.matchCount)
        assertEquals(3, targets.size)
    }

    @Test fun selectionReturnsAfterLocalResultsWithoutIt() = runTest(dispatcher) {
        val availability = MutableStateFlow(NetworkAvailability.INTERNET)
        val offline = FakeOfflineSearch { Result.success(page(listOf(5, 1), it, size = 30)) }
        val vm = viewModel(pagedGateway(listOf(5, 4, 3, 2, 1)), offline = offline, availability = availability)
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        repeat(2) { vm.selectOlder(); advanceUntilIdle() }
        assertEquals(3L, vm.uiState.value.selected?.messageId)

        availability.value = NetworkAvailability.NONE
        advanceUntilIdle()
        assertEquals(1L, vm.uiState.value.selected?.messageId)
        offline.revision++
        offline.messageChanges.tryEmit(checkNotNull(offline.scopeForTest()))
        advanceUntilIdle()
        availability.value = NetworkAvailability.INTERNET
        advanceUntilIdle()

        assertEquals(3L, vm.uiState.value.selected?.messageId)
        assertEquals(2, vm.uiState.value.selectedIndex)
        assertEquals(listOf(5L, 4L, 3L), targets.map { it.messageId })
    }

    @Test fun selectionReturnsAfterEmptyLocalResults() = runTest(dispatcher) {
        val availability = MutableStateFlow(NetworkAvailability.INTERNET)
        val vm = viewModel(pagedGateway(listOf(5, 4, 3, 2, 1)), availability = availability)
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        repeat(3) { vm.selectOlder(); advanceUntilIdle() }

        availability.value = NetworkAvailability.NONE
        advanceUntilIdle()
        assertEquals(SearchPhase.Empty, vm.uiState.value.phase)
        availability.value = NetworkAvailability.INTERNET
        advanceUntilIdle()

        assertEquals(2L, vm.uiState.value.selected?.messageId)
        assertEquals(3, vm.uiState.value.selectedIndex)
        assertEquals(listOf(5L, 4L, 3L, 2L), targets.map { it.messageId })
    }

    @Test fun stepInLocalResultsCancelsSelectionReturn() = runTest(dispatcher) {
        val availability = MutableStateFlow(NetworkAvailability.INTERNET)
        val offline = FakeOfflineSearch { Result.success(page(listOf(5, 2, 1), it, size = 30)) }
        val vm = viewModel(pagedGateway(listOf(5, 4, 3, 2, 1)), offline = offline, availability = availability)
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        repeat(2) { vm.selectOlder(); advanceUntilIdle() }

        availability.value = NetworkAvailability.NONE
        advanceUntilIdle()
        vm.selectOlder()
        availability.value = NetworkAvailability.INTERNET
        advanceUntilIdle()

        assertEquals(1L, vm.uiState.value.selected?.messageId)
        assertEquals(listOf(5L, 4L, 3L, 1L), targets.map { it.messageId })
    }

    @Test fun deletedSelectionMovesToNearestOlderMatch() = runTest(dispatcher) {
        val offline = FakeOfflineSearch { Result.success(page(listOf(3, 2, 1), it, size = 30)) }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        vm.selectOlder()
        offline.revision++
        offline.result = { Result.success(page(listOf(3, 1), it, size = 30)) }
        offline.messageChanges.tryEmit(checkNotNull(offline.scopeForTest()))
        advanceUntilIdle()

        assertEquals(1L, vm.uiState.value.selected?.messageId)
        assertEquals(listOf(3L, 2L), targets.map { it.messageId })
    }

    @Test fun nodeWithoutChatFilterIsAskedOnceUntilNetworkChanges() = runTest(dispatcher) {
        val gateway = FakeGateway { Result.failure(MessageSearchUnavailableException()) }
        val offline = FakeOfflineSearch { Result.success(page(listOf(2, 1), it, size = 30)) }
        val availability = MutableStateFlow(NetworkAvailability.INTERNET)
        val vm = viewModel(gateway, offline = offline, availability = availability)
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("первый")
        advanceUntilIdle()
        repeat(3) {
            offline.revision++
            offline.messageChanges.tryEmit(checkNotNull(offline.scopeForTest()))
            advanceUntilIdle()
        }
        vm.onQueryChanged("второй")
        advanceUntilIdle()

        assertEquals(1, gateway.requests.size)
        assertTrue(vm.uiState.value.isLocalScope)
        assertEquals(2, vm.uiState.value.matchCount)
        assertEquals(List(2) { ChatSearchTarget(2, fromLocalCache = true) }, targets)

        availability.value = NetworkAvailability.LOCAL
        advanceUntilIdle()
        assertEquals(2, gateway.requests.size)
    }

    @Test fun localChatSearchRetriesWhenCacheChangesDuringScan() = runTest(dispatcher) {
        val offline = FakeOfflineSearch { Result.success(page(listOf(1), it, size = 30)) }
        offline.afterSearch = {
            offline.revision++
            offline.result = { Result.success(page(listOf(2, 1), it, size = 30)) }
            offline.messageChanges.tryEmit(checkNotNull(offline.scopeForTest()))
            offline.afterSearch = null
        }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()

        assertEquals(listOf(2L, 1L), vm.uiState.value.hits.map { it.messageId })
        assertTrue(!vm.uiState.value.isRefreshing)
    }

    @Test fun olderStepSurvivesCacheChangeAtPageBoundary() = runTest(dispatcher) {
        val offline = FakeOfflineSearch { Result.success(page(listOf(4, 3, 2, 1), it)) }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        vm.selectOlder()
        offline.revision++
        vm.selectOlder()
        advanceUntilIdle()

        assertEquals(listOf(4L, 3L, 2L), targets.map { it.messageId })
        assertEquals(2, vm.uiState.value.selectedIndex)
    }

    @Test fun chatResultsAreCompletedAfterIndexing() = runTest(dispatcher) {
        val offline = FakeOfflineSearch().apply { isIndexing = true }
        offline.afterSearch = {
            offline.afterSearch = null
            offline.result = { Result.success(page(listOf(8), it)) }
        }
        val vm = viewModel(FakeGateway(), offline = offline, availability = MutableStateFlow(NetworkAvailability.NONE))
        val targets = collectTargets(vm)
        vm.openChat("chat")
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()

        assertEquals(1, offline.backfillBatches)
        assertEquals(listOf(8L), targets.map { it.messageId })
        assertTrue(!vm.uiState.value.isIndexing && !vm.uiState.value.isRefreshing)
    }

    @Test fun restoresChatQueryAndSelectionOnlyForTheSameChat() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val original = viewModel(pagedGateway(listOf(5, 4, 3, 2, 1)), savedState = saved)
        original.openChat("chat")
        original.onQueryChanged("отчёт")
        advanceUntilIdle()
        repeat(3) { original.selectOlder(); advanceUntilIdle() }
        assertEquals(2L, original.uiState.value.selected?.messageId)
        fun copy() = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })

        val restored = viewModel(pagedGateway(listOf(5, 4, 3, 2, 1)), savedState = copy())
        val targets = collectTargets(restored)
        restored.restoreChat("chat")
        advanceUntilIdle()
        assertEquals(3, restored.uiState.value.selectedIndex)
        assertEquals(listOf(2L), targets.map { it.messageId })

        val gateway = pagedGateway(listOf(5))
        val other = viewModel(gateway, savedState = copy())
        other.restoreChat("other")
        advanceUntilIdle()
        assertEquals("", other.uiState.value.chatId)
        assertEquals("", other.uiState.value.query)
        assertTrue(gateway.requests.isEmpty())
    }

    @Test fun closingChatSearchDropsQueryAndPendingNavigation() = runTest(dispatcher) {
        val vm = viewModel(pagedGateway(listOf(2, 1)))
        val origin = ChatSearchOrigin(messageId = 7, offsetPx = -12, latestMessageId = 9)
        vm.openChat("chat", origin)
        vm.onQueryChanged("отчёт")
        advanceUntilIdle()
        assertEquals(origin, vm.closeChat())
        val targets = collectTargets(vm)
        advanceUntilIdle()

        assertEquals(MessageSearchUiState(), vm.uiState.value)
        assertTrue(targets.isEmpty())
    }

    @Test fun selectedDatesCoverWholeLocalDaysAcrossDst() {
        val zone = ZoneId.of("Europe/Berlin")
        val spring = LocalDate.of(2026, 3, 29).toEpochDay()
        val autumn = LocalDate.of(2026, 10, 25).toEpochDay()
        fun duration(day: Long): Long {
            val query = MessageSearchFilters(fromEpochDay = day, throughEpochDay = day).query("", zone)
            return query.sentBeforeSeconds!! - query.sentFromSeconds!!
        }
        assertEquals(23 * 3600L, duration(spring))
        assertEquals(25 * 3600L, duration(autumn))
    }

    private fun TestScope.collectTargets(vm: MessageSearchViewModel): List<ChatSearchTarget> {
        val targets = mutableListOf<ChatSearchTarget>()
        // advanceUntilIdle не выполняет оставшиеся задачи backgroundScope, поэтому сборщик получает событие сразу.
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.chatTargets.collect(targets::add) }
        return targets
    }

    private fun pagedGateway(ids: List<Long>) = FakeGateway { Result.success(page(ids, it)) }

    private class FakeGateway(private val handler: suspend (MessageSearchQuery) -> Result<MessageSearchPage> = {
        Result.success(MessageSearchPage(listOf(hit(1)), null))
    }) : MessageSearchGateway {
        val requests = mutableListOf<MessageSearchQuery>()
        override suspend fun search(query: MessageSearchQuery): Result<MessageSearchPage> {
            requests += query
            return handler(query)
        }
    }

    private fun viewModel(
        gateway: MessageSearchGateway,
        savedState: SavedStateHandle = SavedStateHandle(),
        offline: FakeOfflineSearch = FakeOfflineSearch(),
        availability: MutableStateFlow<NetworkAvailability> = MutableStateFlow(NetworkAvailability.INTERNET),
    ) = MessageSearchViewModel(gateway, savedState, offline, availability)

    private class FakeOfflineSearch(
        var result: suspend (MessageSearchQuery) -> Result<MessageSearchPage> = {
            Result.success(MessageSearchPage(emptyList(), null))
        },
    ) : MessageSearchLocalGateway {
        private var scope: CacheScope? = CacheScope("server|1")
        private val scopeChanges = MutableSharedFlow<CacheScope?>(extraBufferCapacity = 8)
        override val privateKeyChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override val messageChanges = MutableSharedFlow<CacheScope>(extraBufferCapacity = 8)
        val requests = mutableListOf<MessageSearchQuery>()
        var isIndexing = false
        var backfillBatches = 0
        var privateKeyAvailable = true
        var revision = 0L
        var afterSearch: (() -> Unit)? = null

        override fun currentScope(): CacheScope? = scope
        fun scopeForTest(): CacheScope? = scope
        override fun observeScopeChanges(): Flow<CacheScope?> = scopeChanges
        override fun isCurrent(scope: CacheScope, result: LocalMessageSearchResult): Boolean =
            this.scope == scope && result.messageRevision == revision
        override fun isPrivateHitCurrent(scope: CacheScope, hit: MessageSearchHit): Boolean =
            this.scope == scope && privateKeyAvailable
        override fun currentResult(scope: CacheScope, result: LocalMessageSearchResult): LocalMessageSearchResult? =
            if (!isCurrent(scope, result)) null else result.copy(page = result.page.copy(
                hits = result.page.hits.filter { !it.isPrivateChat || privateKeyAvailable },
                nextCursor = if (privateKeyAvailable) result.page.nextCursor else null,
            ))
        override suspend fun search(scope: CacheScope, query: MessageSearchQuery): LocalMessageSearchResult {
            requests += query
            val page = result(query).getOrThrow()
            val localResult = LocalMessageSearchResult(page, isIndexing = isIndexing, messageRevision = revision)
            afterSearch?.invoke()
            return localResult
        }
        override suspend fun backfill(scope: CacheScope): Int {
            if (!isIndexing) return 0
            isIndexing = false
            backfillBatches++
            return 1
        }
        override fun release() = Unit
        suspend fun changeScope(value: CacheScope?) {
            scope = value
            scopeChanges.emit(value)
        }
    }

    companion object {
        /** Страница по [size] результатов из [ids], упорядоченных от новых к старым. */
        private fun page(ids: List<Long>, query: MessageSearchQuery, size: Int = 2): MessageSearchPage {
            val rest = ids.filter { id -> query.cursor?.let { id < it.messageId } ?: true }
            return MessageSearchPage(
                rest.take(size).map(::hit),
                rest.getOrNull(size - 1)?.takeIf { rest.size > size }?.let { MessageSearchCursor(0, 0, it) },
                ids.size.takeIf { query.cursor == null },
            )
        }

        private fun hit(id: Long) = MessageSearchHit(id, "chat", "Работа", true, "", 0,
            MessageSearchAuthor(userId = 7, name = "Анна"), 0, "Отчёт", emptySet())
    }
}
