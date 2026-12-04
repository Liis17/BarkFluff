package com.barkfluff.client.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockWindowCoordinatorTest {
    @Test
    fun `lock covers every live protected window synchronously and focus regain requests one lock screen`() {
        val effects = mutableListOf<Pair<String, Boolean>>()
        val lockScreens = mutableListOf<String>()
        val presentation = AppLockScreenPresentationState<String>()
        val coordinator = AppLockWindowCoordinator<String>(
            setCovered = { window, value -> effects += window to value },
            showLockScreen = { window -> if (presentation.beginLaunch()) lockScreens += window },
        )
        coordinator.register("chat")
        coordinator.register("media-editor")
        effects.clear()
        coordinator.setLocked(true)

        assertEquals(listOf("chat" to true, "media-editor" to true), effects)
        coordinator.onWindowFocusChanged("chat", hasFocus = true)
        presentation.onStarted("lock-screen")
        coordinator.onWindowFocusChanged("chat", hasFocus = false)
        coordinator.onWindowFocusChanged("chat", hasFocus = true)
        assertEquals(listOf("chat"), lockScreens)
        assertEquals(listOf("chat" to true, "media-editor" to true, "chat" to true, "chat" to true), effects)
    }

    @Test
    fun `unlock keeps deferred create windows covered until their recreation`() {
        val covered = linkedSetOf<String>()
        val coordinator = AppLockWindowCoordinator<String>(
            setCovered = { window, value -> if (value) covered += window else covered -= window },
            showLockScreen = {},
        )
        coordinator.register("existing-chat")
        coordinator.register("deferred-editor")
        coordinator.setLocked(true)
        coordinator.setLocked(false, keepCovered = setOf("deferred-editor"))

        assertEquals(setOf("deferred-editor"), covered)
    }
}

class AppLockScreenPresentationStateTest {
    @Test
    fun `visibility follows all lock activity lifecycles and denied launch can retry`() {
        val state = AppLockScreenPresentationState<String>()

        assertTrue(state.beginLaunch())
        assertFalse(state.isVisible)
        assertFalse(state.beginLaunch())
        state.onLaunchTimedOut()
        assertFalse(state.isVisible)
        assertTrue(state.beginLaunch())

        state.onStarted("first")
        assertTrue(state.isVisible)
        assertFalse(state.beginLaunch())
        state.onStarted("second")
        state.onStopped("first")
        assertTrue(state.isVisible)
        state.onStopped("second")
        assertFalse(state.isVisible)
        assertTrue(state.beginLaunch())
        state.onLaunchFailed()
        assertFalse(state.isVisible)
        assertTrue(state.beginLaunch())
    }
}
