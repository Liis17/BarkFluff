package com.barkfluff.client.security

internal class AppLockWindowCoordinator<K : Any>(
    private val setCovered: (K, Boolean) -> Unit,
    private val showLockScreen: (K) -> Unit,
) {
    private val windows = linkedSetOf<K>()
    private var locked = false

    fun register(window: K) {
        if (windows.add(window)) setCovered(window, locked)
    }

    fun unregister(window: K) {
        if (windows.remove(window)) setCovered(window, false)
    }

    fun setLocked(value: Boolean, keepCovered: Set<K> = emptySet()) {
        locked = value
        windows.forEach { window -> setCovered(window, value || window in keepCovered) }
    }

    fun onWindowFocusChanged(window: K, hasFocus: Boolean) {
        if (hasFocus && locked && window in windows) {
            setCovered(window, true)
            showLockScreen(window)
        }
    }
}

internal class AppLockScreenPresentationState<K : Any> {
    private val startedActivities = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<K, Boolean>())
    val isVisible: Boolean get() = startedActivities.isNotEmpty()
    private var launchPending = false

    fun beginLaunch(): Boolean {
        if (isVisible || launchPending) return false
        launchPending = true
        return true
    }

    fun onStarted(activity: K) {
        startedActivities.add(activity)
        launchPending = false
    }

    fun onStopped(activity: K) {
        startedActivities.remove(activity)
        launchPending = false
    }

    fun onLaunchFailed() {
        launchPending = false
    }

    fun onLaunchTimedOut() {
        if (!isVisible) launchPending = false
    }
}

internal enum class NotificationActionRoute { REJECT, EXECUTE, STORE_FOR_UNLOCK_CONFIRMATION }

internal object NotificationActionRoutingPolicy {
    fun route(locked: Boolean, validTarget: Boolean): NotificationActionRoute = when {
        !validTarget -> NotificationActionRoute.REJECT
        locked -> NotificationActionRoute.STORE_FOR_UNLOCK_CONFIRMATION
        else -> NotificationActionRoute.EXECUTE
    }
}
