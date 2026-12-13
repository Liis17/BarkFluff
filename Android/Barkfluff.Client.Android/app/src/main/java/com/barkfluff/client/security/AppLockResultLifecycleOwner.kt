package com.barkfluff.client.security

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

internal class AppLockResultLifecycleOwner(
    private val activityLifecycle: Lifecycle,
    private val callbackLifecycle: Lifecycle = activityLifecycle,
    blocked: Boolean,
    private val onDestroyed: (() -> Unit)? = null,
) : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    private var blocked = blocked
    private val observer = LifecycleEventObserver { _, _ -> syncToActivity() }

    override val lifecycle: Lifecycle
        get() = registry

    init {
        activityLifecycle.addObserver(observer)
        if (callbackLifecycle !== activityLifecycle) callbackLifecycle.addObserver(observer)
        syncToActivity()
    }

    fun setBlocked(value: Boolean) {
        blocked = value
        syncToActivity()
    }

    fun dispose() {
        activityLifecycle.removeObserver(observer)
        if (callbackLifecycle !== activityLifecycle) callbackLifecycle.removeObserver(observer)
        moveTo(Lifecycle.State.DESTROYED)
        onDestroyed?.invoke()
    }

    private fun syncToActivity() {
        val activityState = activityLifecycle.currentState
        val callbackState = callbackLifecycle.currentState
        val target = when {
            activityState == Lifecycle.State.DESTROYED || callbackState == Lifecycle.State.DESTROYED ->
                Lifecycle.State.DESTROYED
            blocked && activityState.isAtLeast(Lifecycle.State.CREATED) &&
                callbackState.isAtLeast(Lifecycle.State.CREATED) -> Lifecycle.State.CREATED
            !activityState.isAtLeast(Lifecycle.State.CREATED) ||
                !callbackState.isAtLeast(Lifecycle.State.CREATED) -> Lifecycle.State.INITIALIZED
            !activityState.isAtLeast(Lifecycle.State.STARTED) ||
                !callbackState.isAtLeast(Lifecycle.State.STARTED) -> Lifecycle.State.CREATED
            !activityState.isAtLeast(Lifecycle.State.RESUMED) ||
                !callbackState.isAtLeast(Lifecycle.State.RESUMED) -> Lifecycle.State.STARTED
            else -> Lifecycle.State.RESUMED
        }
        moveTo(target)
        if (target == Lifecycle.State.DESTROYED) {
            activityLifecycle.removeObserver(observer)
            if (callbackLifecycle !== activityLifecycle) callbackLifecycle.removeObserver(observer)
            onDestroyed?.invoke()
        }
    }

    private fun moveTo(target: Lifecycle.State) {
        while (registry.currentState != target) {
            when (registry.currentState) {
                Lifecycle.State.INITIALIZED -> registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
                Lifecycle.State.CREATED -> when (target) {
                    Lifecycle.State.DESTROYED -> registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
                    Lifecycle.State.STARTED, Lifecycle.State.RESUMED -> registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
                    else -> return
                }
                Lifecycle.State.STARTED -> when (target) {
                    Lifecycle.State.RESUMED -> registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
                    Lifecycle.State.CREATED, Lifecycle.State.DESTROYED -> registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
                    else -> return
                }
                Lifecycle.State.RESUMED -> registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                Lifecycle.State.DESTROYED -> return
            }
        }
    }
}
