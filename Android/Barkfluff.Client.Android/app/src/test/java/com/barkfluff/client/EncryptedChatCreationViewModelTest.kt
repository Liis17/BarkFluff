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
        val viewModel = viewModel(state) { _, _, _ ->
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
        val restored = viewModel(copyState(state)) { _, _, _ -> error("known create result must not retry") }
        val created = restored.state.value as EncryptedChatCreationState.Created
        assertEquals("private-1", created.chatId)
        assertTrue(restored.claimCreatedResult() != null)
        assertTrue(restored.claimCreatedResult() == null)
    }

    @Test
    fun processDeathWithUnknownPrivateCreateOutcomeDoesNotResubmit() = runTest(dispatcher) {
        val state = SavedStateHandle()
        val pending = CompletableDeferred<Result<EncryptedChatCreationResult>>()
        val original = viewModel(state) { _, _, _ -> pending.await() }
        original.createPrivate(17, "secret-passphrase")
        runCurrent()

        var restoredCreateCount = 0
        val restored = viewModel(copyState(state)) { _, _, _ ->
            restoredCreateCount++
            Result.success(EncryptedChatCreationResult("duplicate", "Chat"))
        }
        restored.createPrivate(17, "secret-passphrase")

        assertTrue(restored.state.value is EncryptedChatCreationState.Uncertain)
        assertEquals(0, restoredCreateCount)
        pending.complete(Result.success(EncryptedChatCreationResult("private-1", "Chat")))
        advanceUntilIdle()
    }

    @Test
    fun privateChatCreatePassesRememberKeyThrough() = runTest(dispatcher) {
        val state = SavedStateHandle()
        var received: Triple<Long, String, Boolean>? = null
        val viewModel = viewModel(state, createPrivate = { peerUserId, passphrase, rememberKey ->
            received = Triple(peerUserId, passphrase, rememberKey)
            Result.success(EncryptedChatCreationResult("private-2", "Chat", true))
        })

        viewModel.createPrivate(303, "secret-passphrase", rememberKey = true)
        advanceUntilIdle()

        assertEquals(Triple(303L, "secret-passphrase", true), received)
    }

    @Test
    fun secretChatCreatePassesGreetingThroughAndReportsCreatedChat() = runTest(dispatcher) {
        val state = SavedStateHandle()
        var received: Pair<Long, String>? = null
        val viewModel = viewModel(state, createSecret = { peerUserId, greeting ->
            received = peerUserId to greeting
            Result.success(EncryptedChatCreationResult("secret-1"))
        })

        viewModel.createSecret(202, "hello")
        advanceUntilIdle()

        assertEquals(202L to "hello", received)
        val created = viewModel.state.value as EncryptedChatCreationState.Created
        assertEquals(EncryptedChatCreationType.SECRET, created.type)
        assertEquals("secret-1", created.chatId)
    }

    /** createPrivate stays last so that `viewModel(state) { ... }` keeps binding the private-chat operation. */
    private fun viewModel(
        state: SavedStateHandle,
        createSecret: suspend (Long, String) -> Result<EncryptedChatCreationResult> = { _, _ ->
            error("unexpected secret-chat create")
        },
        createPrivate: suspend (Long, String, Boolean) -> Result<EncryptedChatCreationResult> = { _, _, _ ->
            error("unexpected private-chat create")
        },
    ) = EncryptedChatCreationViewModel(
        createPrivateOperation = createPrivate,
        createSecretOperation = createSecret,
        savedStateHandle = state,
        testConstructorMarker = Unit,
    )

    private fun copyState(state: SavedStateHandle) =
        SavedStateHandle(state.keys().associateWith { state.get<Any?>(it) })
}
