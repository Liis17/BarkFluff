package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.model.ChatMember
import com.barkfluff.client.domain.model.ChatPage
import com.barkfluff.client.domain.model.ChatSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AddGroupMemberViewModelTest {
    private val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun addingMemberIsSingleFlightAcrossActivityRecreation() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<Unit>>()
        val gateway = FakeChatDirectoryGateway(pending)
        val viewModel = AddGroupMemberViewModel(gateway, SavedStateHandle())

        viewModel.addMember("group-1", 23L)
        runCurrent()
        viewModel.addMember("group-1", 23L)
        runCurrent()

        assertEquals(1, gateway.addMemberCount)
        assertTrue(viewModel.state.value is AddGroupMemberState.Adding)
        pending.complete(Result.success(Unit))
        advanceUntilIdle()
        assertTrue(viewModel.state.value is AddGroupMemberState.Added)
    }

    @Test
    fun processRestoredUnknownResultIsNotResubmitted() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<Unit>>()
        val savedState = SavedStateHandle()
        val originalGateway = FakeChatDirectoryGateway(pending)
        val original = AddGroupMemberViewModel(originalGateway, savedState)
        original.addMember("group-1", 23L)
        runCurrent()

        val restoredGateway = FakeChatDirectoryGateway()
        val restored = AddGroupMemberViewModel(
            restoredGateway,
            SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) }),
        )
        restored.addMember("group-1", 23L)

        assertTrue(restored.state.value is AddGroupMemberState.Uncertain)
        assertEquals(0, restoredGateway.addMemberCount)
        pending.complete(Result.success(Unit))
        advanceUntilIdle()
    }

    private class FakeChatDirectoryGateway(
        private val addMemberResult: CompletableDeferred<Result<Unit>> = CompletableDeferred(Result.success(Unit)),
    ) : ChatDirectoryGateway {
        var addMemberCount = 0

        override suspend fun chats(offset: Int, size: Int): Result<ChatPage> = failure()
        override suspend fun chat(chatId: String): Result<ChatSummary> = failure()
        override suspend fun members(chatId: String): Result<List<ChatMember>> = failure()
        override suspend fun addMember(chatId: String, userId: Long): Result<Unit> {
            addMemberCount++
            return addMemberResult.await()
        }
        override suspend fun removeMember(chatId: String, userId: Long): Result<Unit> = failure()
        override suspend fun createGroup(userIds: List<Long>, title: String, pictureFileId: String?): Result<ChatSummary> = failure()
        override suspend fun updateGroup(chatId: String, title: String?, pictureFileId: String?): Result<ChatSummary> = failure()

        private fun <T> failure() = Result.failure<T>(UnsupportedOperationException())
    }
}
