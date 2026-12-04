package com.barkfluff.client.security

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Test

class AppLockResultLifecycleOwnerTest {
    @Before
    fun useSynchronousMainExecutor() {
        ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
            override fun executeOnDiskIO(runnable: Runnable) = runnable.run()
            override fun postToMainThread(runnable: Runnable) = runnable.run()
            override fun isMainThread() = true
        })
    }

    @After
    fun restoreMainExecutor() {
        ArchTaskExecutor.getInstance().setDelegate(null)
    }

    @Test
    fun `result callbacks remain below started while locked and resume after unlock`() {
        val activity = TestLifecycleOwner()
        val resultOwner = AppLockResultLifecycleOwner(activity.lifecycle, blocked = true)
        activity.moveTo(Lifecycle.Event.ON_CREATE)
        activity.moveTo(Lifecycle.Event.ON_START)

        assertEquals(Lifecycle.State.CREATED, resultOwner.lifecycle.currentState)

        resultOwner.setBlocked(false)
        assertEquals(Lifecycle.State.STARTED, resultOwner.lifecycle.currentState)
        activity.moveTo(Lifecycle.Event.ON_RESUME)
        assertEquals(Lifecycle.State.RESUMED, resultOwner.lifecycle.currentState)

        resultOwner.setBlocked(true)
        assertEquals(Lifecycle.State.CREATED, resultOwner.lifecycle.currentState)
        activity.moveTo(Lifecycle.Event.ON_PAUSE)
        activity.moveTo(Lifecycle.Event.ON_STOP)
        resultOwner.setBlocked(false)
        assertEquals(Lifecycle.State.CREATED, resultOwner.lifecycle.currentState)
    }

    @Test
    fun `fragment result owner waits for both fragment and activity start`() {
        val activity = TestLifecycleOwner()
        val fragment = TestLifecycleOwner()
        val resultOwner = AppLockResultLifecycleOwner(
            activityLifecycle = activity.lifecycle,
            callbackLifecycle = fragment.lifecycle,
            blocked = false,
        )
        activity.moveTo(Lifecycle.Event.ON_CREATE)
        activity.moveTo(Lifecycle.Event.ON_START)
        activity.moveTo(Lifecycle.Event.ON_RESUME)
        assertEquals(Lifecycle.State.INITIALIZED, resultOwner.lifecycle.currentState)

        fragment.moveTo(Lifecycle.Event.ON_CREATE)
        assertEquals(Lifecycle.State.CREATED, resultOwner.lifecycle.currentState)
        fragment.moveTo(Lifecycle.Event.ON_START)
        assertEquals(Lifecycle.State.STARTED, resultOwner.lifecycle.currentState)

        resultOwner.setBlocked(true)
        fragment.moveTo(Lifecycle.Event.ON_RESUME)
        assertEquals(Lifecycle.State.CREATED, resultOwner.lifecycle.currentState)
        resultOwner.setBlocked(false)
        assertEquals(Lifecycle.State.RESUMED, resultOwner.lifecycle.currentState)
    }

    private class TestLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun moveTo(event: Lifecycle.Event) = registry.handleLifecycleEvent(event)
    }

}
