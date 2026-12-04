package com.barkfluff.client

import androidx.lifecycle.SavedStateHandle
import barkfluff.fast.auth.FastAuthApiOuterClass
import com.barkfluff.client.domain.gateway.FastAuthGateway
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
class QrScannerViewModelTest {
    private val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher()

    @Before
    fun setUp() { Dispatchers.setMain(dispatcher) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun scanIsSingleFlightAndResultIsClaimedOnce() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<FastAuthApiOuterClass.ScanFastAuthResponse>>()
        val gateway = FakeFastAuthGateway(pending)
        val viewModel = QrScannerViewModel(gateway, SavedStateHandle())

        viewModel.scan("fast-auth-1")
        runCurrent()
        viewModel.scan("fast-auth-1")
        runCurrent()
        assertEquals(1, gateway.scanCount)

        pending.complete(Result.success(response()))
        advanceUntilIdle()
        assertTrue(viewModel.state.value is QrScanState.Scanned)
        assertTrue(viewModel.claimResult())
        assertTrue(!viewModel.claimResult())
    }

    @Test
    fun processRestoredScanDoesNotReuseConfirmationCodeOrRescan() = runTest(dispatcher) {
        val pending = CompletableDeferred<Result<FastAuthApiOuterClass.ScanFastAuthResponse>>()
        val savedState = SavedStateHandle()
        val originalGateway = FakeFastAuthGateway(pending)
        val original = QrScannerViewModel(originalGateway, savedState)
        original.scan("fast-auth-1")
        runCurrent()

        val restoredGateway = FakeFastAuthGateway()
        val restored = QrScannerViewModel(
            restoredGateway,
            SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) }),
        )
        restored.scan("fast-auth-1")

        assertTrue(restored.state.value is QrScanState.Interrupted)
        assertEquals(0, restoredGateway.scanCount)
        assertTrue(savedState.keys().none { savedState.get<Any?>(it)?.toString()?.contains("proof") == true })
        pending.complete(Result.success(response()))
        advanceUntilIdle()
    }

    private class FakeFastAuthGateway(
        private val scanResult: CompletableDeferred<Result<FastAuthApiOuterClass.ScanFastAuthResponse>> =
            CompletableDeferred(Result.success(response())),
    ) : FastAuthGateway {
        var scanCount = 0
        override suspend fun scan(fastAuthId: String): Result<FastAuthApiOuterClass.ScanFastAuthResponse> {
            scanCount++
            return scanResult.await()
        }
        override suspend fun accept(fastAuthId: String, confirmationCode: String) = Result.success(Unit)
        override suspend fun reject(fastAuthId: String, confirmationCode: String) = Result.success(Unit)
    }

    companion object {
        private fun response() = FastAuthApiOuterClass.ScanFastAuthResponse.newBuilder()
            .setConfirmationCode("proof-only-in-memory")
            .build()
    }
}
