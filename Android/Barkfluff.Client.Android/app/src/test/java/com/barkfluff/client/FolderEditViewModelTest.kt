package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import com.barkfluff.client.domain.gateway.ChatFolderGateway
import com.barkfluff.client.domain.model.ChatFolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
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
class FolderEditViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun createIsSingleFlightWhileActivityIsRecreated() = runTest(dispatcher) {
        val gateway = FakeChatFolderGateway()
        gateway.createResult.complete(Result.success(folder("folder-1")))
        val viewModel = FolderEditViewModel(gateway, SavedStateHandle())

        viewModel.save(null, "Friends", "👥", emptyList())
        viewModel.save(null, "Friends", "👥", emptyList())
        advanceUntilIdle()

        assertEquals(1, gateway.createCount)
        assertTrue(viewModel.state.value is FolderEditOperationState.Saved)
    }

    @Test
    fun restoredUnknownCreateResultCannotBeSubmittedAgain() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<ChatFolder>>()
        val originalGateway = FakeChatFolderGateway(pending)
        val savedState = SavedStateHandle()
        val original = FolderEditViewModel(originalGateway, savedState)
        original.save(null, "Friends", "👥", emptyList())
        runCurrent()

        val restoredGateway = FakeChatFolderGateway()
        val restored = FolderEditViewModel(
            restoredGateway,
            SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) }),
        )
        restored.save(null, "Friends", "👥", emptyList())
        assertTrue(restored.state.value is FolderEditOperationState.Uncertain)
        assertEquals(0, restoredGateway.createCount)

        pending.complete(Result.success(folder("folder-1")))
        advanceUntilIdle()
    }

    private class FakeChatFolderGateway(
        val createResult: CompletableDeferred<Result<ChatFolder>> =
            CompletableDeferred(Result.success(folder("folder-1"))),
    ) : ChatFolderGateway {
        var createCount = 0

        override suspend fun folders() = Result.success(emptyList<ChatFolder>())
        override suspend fun create(name: String, icon: String, iconKey: String): Result<ChatFolder> {
            createCount++
            return createResult.await()
        }
        override suspend fun update(
            folderId: String,
            name: String,
            icon: String,
            chatIds: List<String>,
            iconKey: String?,
        ) = Result.success(folder(folderId))
        override suspend fun delete(folderId: String) = Result.success(Unit)
        override suspend fun addChat(folderId: String, chatId: String) = Result.success(folder(folderId))
        override suspend fun removeChat(folderId: String, chatId: String) = Result.success(folder(folderId))
        override suspend fun reorder(orders: List<Pair<String, Int>>) = Result.success(Unit)
    }

    companion object {
        private fun folder(id: String) = ChatFolder(id, "Friends", "👥", emptyList(), 0)
    }
}
