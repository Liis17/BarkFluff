package com.barkfluff.client.notifications

import androidx.lifecycle.SavedStateHandle
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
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
class NotificationActionViewModelTest {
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
    fun directActionRemainsSingleFlightAcrossActivityRecreation() = runTest(dispatcher) {
        val operationCount = AtomicInteger()
        val result = CompletableDeferred<Boolean>()
        val viewModel = NotificationActionViewModel(SavedStateHandle())

        viewModel.startDirectAction("pending-1") {
            operationCount.incrementAndGet()
            result.await()
        }
        runCurrent()
        viewModel.startDirectAction("pending-1") {
            operationCount.incrementAndGet()
            true
        }
        runCurrent()

        assertEquals(1, operationCount.get())
        result.complete(true)
        advanceUntilIdle()
        assertEquals(NotificationActionExecution.Finished("pending-1", succeeded = true), viewModel.execution.value)
    }

    @Test
    fun processRestoreMarksInterruptedActionUncertainAndDoesNotRetry() = runTest(dispatcher) {
        val operationCount = AtomicInteger()
        val result = CompletableDeferred<Boolean>()
        val savedState = SavedStateHandle()
        val original = NotificationActionViewModel(savedState)
        original.startDirectAction("pending-1") {
            operationCount.incrementAndGet()
            result.await()
        }
        runCurrent()
        val restored = NotificationActionViewModel(copy(savedState))

        assertEquals(NotificationActionExecution.Uncertain("pending-1"), restored.execution.value)
        restored.startDirectAction("pending-1") {
            operationCount.incrementAndGet()
            true
        }
        runCurrent()
        assertEquals(1, operationCount.get())

        result.complete(false)
        advanceUntilIdle()
        assertTrue(original.execution.value is NotificationActionExecution.Finished)
    }

    private fun copy(source: SavedStateHandle): SavedStateHandle =
        SavedStateHandle(source.keys().associateWith { source.get<Any?>(it) })
}
