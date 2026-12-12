package com.barkfluff.client.calls

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import barkfluff.calls.CallsApiOuterClass
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.domain.gateway.CallGateway
import com.barkfluff.client.grpc.TokenRefreshResult
import com.barkfluff.client.grpc.TokenValidity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IncomingCallViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun acceptingCallIsSingleFlightAcrossActivityRecreation() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<CallsApiOuterClass.AcceptCallResponse>>()
        val gateway = FakeCallGateway { pending.await() }
        val viewModel = IncomingCallViewModel(FakeAuthGateway(), gateway, SavedStateHandle())

        viewModel.accept("call-1")
        runCurrent()
        viewModel.accept("call-1")
        runCurrent()

        assertEquals(1, gateway.acceptCount)
        assertTrue(viewModel.state.value is IncomingCallActionState.Accepting)
    }

    @Test
    fun processRestoredAcceptResultIsUncertainAndIsNotRetried() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<CallsApiOuterClass.AcceptCallResponse>>()
        val originalGateway = FakeCallGateway { pending.await() }
        val saved = SavedStateHandle()
        val original = IncomingCallViewModel(FakeAuthGateway(), originalGateway, saved)
        original.accept("call-1")
        runCurrent()

        val restoredGateway = FakeCallGateway { Result.success(CallsApiOuterClass.AcceptCallResponse.getDefaultInstance()) }
        val restored = IncomingCallViewModel(
            FakeAuthGateway(),
            restoredGateway,
            SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }),
        )
        restored.accept("call-1")
        advanceUntilIdle()

        assertTrue(restored.state.value is IncomingCallActionState.Uncertain)
        assertEquals(0, restoredGateway.acceptCount)
    }

    @Test
    fun processRestoredRejectedCallKeepsTerminalResult() = runTest(dispatcher) {
        val saved = SavedStateHandle()
        val originalGateway = FakeCallGateway()
        val original = IncomingCallViewModel(FakeAuthGateway(), originalGateway, saved)
        original.reject("call-1")
        advanceUntilIdle()

        val restoredGateway = FakeCallGateway()
        val restored = IncomingCallViewModel(
            FakeAuthGateway(),
            restoredGateway,
            SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }),
        )
        restored.accept("call-1")
        restored.reject("call-1")
        advanceUntilIdle()

        assertEquals(IncomingCallActionState.Rejected, restored.state.value)
        assertEquals(0, restoredGateway.acceptCount)
        assertEquals(0, restoredGateway.rejectCount)
    }

    private class FakeAuthGateway : AuthGateway {
        override suspend fun ensureValid(forceRefresh: Boolean) = true
        override suspend fun tokenValidity(forceRefresh: Boolean) = TokenValidity.VALID
        override suspend fun refresh(refreshToken: String, currentRefreshTokenExpiration: Long) =
            Result.failure<TokenRefreshResult>(UnsupportedOperationException())
        override suspend fun logout() = Result.failure<Unit>(UnsupportedOperationException())
        override fun createIdentity(address: String, context: Context?, includeDeviceInfo: Boolean) =
            Result.failure<Unit>(UnsupportedOperationException())
    }

    private class FakeCallGateway(
        private val onAccept: suspend () -> Result<CallsApiOuterClass.AcceptCallResponse> = {
            Result.success(CallsApiOuterClass.AcceptCallResponse.getDefaultInstance())
        },
    ) : CallGateway {
        var acceptCount = 0
        var rejectCount = 0

        override suspend fun listHistory(filter: CallsApiOuterClass.CallHistoryFilter, limit: Int) =
            Result.failure<CallsApiOuterClass.ListCallHistoryResponse>(UnsupportedOperationException())
        override suspend fun initiateDirect(calleeUserId: Long, mediaType: CallsApiOuterClass.CallMediaType) =
            Result.failure<CallsApiOuterClass.InitiateCallResponse>(UnsupportedOperationException())
        override suspend fun initiateGroup(chatId: String, mediaType: CallsApiOuterClass.CallMediaType) =
            Result.failure<CallsApiOuterClass.InitiateCallResponse>(UnsupportedOperationException())
        override suspend fun end(callId: String) = Result.failure<Unit>(UnsupportedOperationException())
        override suspend fun reject(callId: String): Result<Unit> {
            rejectCount++
            return Result.success(Unit)
        }
        override suspend fun accept(callId: String): Result<CallsApiOuterClass.AcceptCallResponse> {
            acceptCount++
            return onAccept()
        }
        override suspend fun join(callId: String) =
            Result.failure<CallsApiOuterClass.JoinCallResponse>(UnsupportedOperationException())
        override suspend fun setAudioQuality(callId: String, quality: CallsApiOuterClass.CallAudioQuality) =
            Result.failure<Unit>(UnsupportedOperationException())
    }
}
