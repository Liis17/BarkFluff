package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import barkfluff.fast.auth.FastAuthApiOuterClass
import com.barkfluff.client.domain.gateway.FastAuthGateway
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
class FastAuthConfirmViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun acceptIsSingleFlightAndResultIsClaimedOnce() = runTest(dispatcher) {
        val gateway = FakeFastAuthGateway()
        val viewModel = FastAuthConfirmViewModel(gateway, SavedStateHandle())

        viewModel.setConfirmationCode("code")
        viewModel.accept("fast-auth-1")
        viewModel.accept("fast-auth-1")
        runCurrent()
        gateway.acceptResult.complete(Result.success(Unit))
        advanceUntilIdle()

        assertEquals(1, gateway.acceptCount)
        assertTrue(viewModel.claimResult())
        assertTrue(!viewModel.claimResult())
    }

    @Test
    fun processRestoredActionIsUncertainAndCannotBeRepeated() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<Unit>>()
        val savedState = SavedStateHandle()
        val original = FastAuthConfirmViewModel(FakeFastAuthGateway(pending), savedState)
        original.setConfirmationCode("code")
        original.accept("fast-auth-1")
        runCurrent()

        val restoredGateway = FakeFastAuthGateway()
        val restored = FastAuthConfirmViewModel(
            restoredGateway,
            SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) }),
        )
        restored.accept("fast-auth-1")
        assertTrue(restored.state.value is FastAuthActionState.Uncertain)
        assertEquals(0, restoredGateway.acceptCount)

        pending.complete(Result.success(Unit))
        advanceUntilIdle()
    }

    private class FakeFastAuthGateway(
        val acceptResult: CompletableDeferred<Result<Unit>> = CompletableDeferred(Result.success(Unit)),
    ) : FastAuthGateway {
        var acceptCount = 0

        override suspend fun scan(fastAuthId: String) =
            Result.failure<FastAuthApiOuterClass.ScanFastAuthResponse>(UnsupportedOperationException())
        override suspend fun accept(fastAuthId: String, confirmationCode: String): Result<Unit> {
            acceptCount++
            return acceptResult.await()
        }
        override suspend fun reject(fastAuthId: String, confirmationCode: String) = Result.success(Unit)
    }
}
