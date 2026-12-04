package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EncryptedChatCreationViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun privateChatCreateIsSingleFlightAndKnownResultRestores() = runTest(dispatcher) {
        val state = SavedStateHandle()
        val pending = CompletableDeferred<Result<EncryptedChatCreationResult>>()
        var createCount = 0
        val viewModel = viewModel(state) { _, _ ->
            createCount++
            pending.await()
        }

        viewModel.createPrivate(17, "secret-passphrase")
        runCurrent()
        viewModel.createPrivate(17, "secret-passphrase")
        runCurrent()
        assertEquals(1, createCount)

        pending.complete(Result.success(EncryptedChatCreationResult("private-1", "Chat", true)))
        advanceUntilIdle()
        val restored = viewModel(copyState(state)) { _, _ -> error("known create result must not retry") }
        val created = restored.state.value as EncryptedChatCreationState.Created
        assertEquals("private-1", created.chatId)
        assertTrue(restored.claimCreatedResult() != null)
        assertTrue(restored.claimCreatedResult() == null)
    }

    @Test
    fun processDeathWithUnknownPrivateCreateOutcomeDoesNotResubmit() = runTest(dispatcher) {
        val state = SavedStateHandle()
        val pending = CompletableDeferred<Result<EncryptedChatCreationResult>>()
        val original = viewModel(state) { _, _ -> pending.await() }
        original.createPrivate(17, "secret-passphrase")
        runCurrent()

        var restoredCreateCount = 0
        val restored = viewModel(copyState(state)) { _, _ ->
            restoredCreateCount++
            Result.success(EncryptedChatCreationResult("duplicate", "Chat"))
        }
        restored.createPrivate(17, "secret-passphrase")

        assertTrue(restored.state.value is EncryptedChatCreationState.Uncertain)
        assertEquals(0, restoredCreateCount)
        pending.complete(Result.success(EncryptedChatCreationResult("private-1", "Chat")))
        advanceUntilIdle()
    }

    private fun viewModel(
        state: SavedStateHandle,
        createPrivate: suspend (Long, String) -> Result<EncryptedChatCreationResult>,
    ) = EncryptedChatCreationViewModel(
        createPrivateOperation = createPrivate,
        createSecretOperation = { _, _, _ -> error("unexpected secret-chat create") },
        savedStateHandle = state,
        testConstructorMarker = Unit,
    )

    private fun copyState(state: SavedStateHandle) =
        SavedStateHandle(state.keys().associateWith { state.get<Any?>(it) })
}
