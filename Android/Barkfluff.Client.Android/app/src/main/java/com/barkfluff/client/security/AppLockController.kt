package com.barkfluff.client.security

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import com.barkfluff.client.AppLockActivity
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.calls.CallActivity
import com.barkfluff.client.calls.IncomingCallActivity
import com.barkfluff.client.data.GlobalParam
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList

internal class AppLockController(context: Context) : Application.ActivityLifecycleCallbacks {
    private val appContext = context.applicationContext
    private val store = AppLockStore(appContext)
    private val handler = Handler(Looper.getMainLooper())
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val startedActivities = java.util.Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
    private val callbacks = IdentityHashMap<Activity, Window.Callback>()
    private val authenticationFlow = AppLockAuthenticationFlow()

    @Volatile private var locked = false
    @Volatile private var currentSettings = AppLockSettings()
    @Volatile private var currentScopeId: String? = null
    @Volatile private var currentBinding: AppLockBinding? = null
    @Volatile private var unlockedInProcess = false
    private var processInitialized = false
    @Volatile private var backgroundSinceElapsedMillis: Long? = null
    private var lockScreenVisible = false
    private var authenticationBinding: AppLockBinding? = null

    private var deadlineRunnable: Runnable? = null

    fun initialize() {
        refreshSession(isProcessInitialization = true)
    }

    fun addLockStateListener(listener: (Boolean) -> Unit) {
        listeners += listener
    }

    fun settingsForCurrentScope(): Pair<String, AppLockSettings>? {
        refreshSession()
        val scope = currentScopeId ?: return null
        return scope to currentSettings
    }

    fun isContentLocked(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return offMainLockState().first
        refreshSession()
        if (!locked && currentSettings.enabled && backgroundSinceElapsedMillis != null) {
            val state = policyState(nowElapsedMillis = SystemClock.elapsedRealtime())
            if (AppLockPolicy.isLocked(state)) lockNow()
        }
        return locked
    }

    fun shouldHideMessageText(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val (isLocked, settings) = offMainLockState()
            return AppLockNotificationPolicy.shouldHideMessageText(isLocked, settings)
        }
        isContentLocked()
        return AppLockNotificationPolicy.shouldHideMessageText(locked, currentSettings)
    }

    fun beginAuthentication(): Long? {
        refreshSession()
        val id = authenticationFlow.begin() ?: return null
        authenticationBinding = currentBinding
        return id
    }

    fun finishAuthentication(attemptId: Long, succeeded: Boolean): Boolean {
        if (!authenticationFlow.finish(attemptId)) return false
        val startedFor = authenticationBinding
        authenticationBinding = null
        if (!succeeded) return false
        refreshSession()
        if (startedFor != currentBinding) return false
        if (!currentSettings.enabled) return true
        return unlockAfterAuthentication()
    }

    fun updateSettings(requested: AppLockSettings, authenticated: Boolean): Boolean {
        refreshSession()
        val scope = currentScopeId ?: return false
        if (AppLockPolicy.requiresFreshAuthentication(currentSettings, requested) && !authenticated) return false
        if (!store.saveSettings(scope, requested)) return false

        val previous = currentSettings
        currentSettings = requested
        if (!requested.enabled) {
            store.clearGrant(scope)
            unlockedInProcess = true
            setLocked(false)
            backgroundSinceElapsedMillis = null
            cancelDeadline()
        } else {
            if (requested.timeout == AppLockTimeout.UNTIL_REBOOT && authenticated) {
                if (!persistCurrentGrant(scope)) {
                    currentSettings = previous
                    store.saveSettings(scope, previous)
                    return false
                }
            } else if (requested.timeout != AppLockTimeout.UNTIL_REBOOT) {
                store.clearGrant(scope)
            }
            if (authenticated || !locked) {
                unlockedInProcess = true
                setLocked(false)
            }
            if (requested.timeout != previous.timeout && backgroundSinceElapsedMillis != null) {
                scheduleDeadline(backgroundSinceElapsedMillis!!)
            }
        }
        publishLockState()
        return true
    }

    fun onProtectedWindowFocusChanged(activity: Activity, hasFocus: Boolean) {
        if (!isProtectedActivity(activity) || authenticationFlow.isRunning) return
        refreshSession()
        if (!currentSettings.enabled || currentScopeId == null) return

        if (hasFocus) {
            if (!locked) resumeProtectedUi(SystemClock.elapsedRealtime())
        } else if (powerManager?.isInteractive == false) {
            beginProtectedUiBackground(SystemClock.elapsedRealtime())
        }
    }

    fun onProcessStopped() {
        if (authenticationFlow.isRunning) return
        refreshSession()
        if (currentSettings.enabled && currentScopeId != null) {
            beginProtectedUiBackground(SystemClock.elapsedRealtime())
        }
    }

    fun onProtectedActivityPreResumed(activity: Activity) {
        if (authenticationFlow.isRunning) return
        if (AppLockEntryPolicy.requiresUnlock(isContentLocked(), entryPoint(activity))) {
            showLockForExistingActivity(activity)
        }
    }

    fun showLockFromExternalAction(context: Context, deferredIntent: android.content.Intent? = null) {
        refreshSession()
        if (!locked) return
        presentLockUi(context, deferredIntent)
    }

    fun shouldDeferActivityCreate(activity: Activity): Boolean =
        AppLockEntryPolicy.requiresUnlock(isContentLocked(), entryPoint(activity))

    fun deferActivityCreate(activity: Activity) {
        presentLockUi(activity, activity.intent)
        activity.finish()
    }

    fun deferNewIntent(activity: Activity, intent: android.content.Intent): Boolean {
        if (!isProtectedActivity(activity) || !isContentLocked()) return false
        presentLockUi(activity, intent)
        return true
    }

    fun onLockActivityDestroyed() {
        lockScreenVisible = false
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {
        if (!isProtectedActivity(activity)) return
        val window = activity.window ?: return
        val original = window.callback ?: return
        if (callbacks.containsKey(activity)) return
        callbacks[activity] = original
        window.callback = object : Window.Callback by original {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                original.onWindowFocusChanged(hasFocus)
                onProtectedWindowFocusChanged(activity, hasFocus)
            }
        }
        applyWindowPrivacy(activity)
    }

    override fun onActivityPreResumed(activity: Activity) {
        onProtectedActivityPreResumed(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        startedActivities.remove(activity)
        callbacks.remove(activity)?.let { activity.window?.callback = it }
        if (activity is AppLockActivity) onLockActivityDestroyed()
    }

    override fun onActivityStarted(activity: Activity) {
        startedActivities.add(activity)
        if (activity is CallActivity || activity is IncomingCallActivity) {
            refreshSession()
            beginProtectedUiBackground(SystemClock.elapsedRealtime())
        }
        applyWindowPrivacy(activity)
    }
    override fun onActivityResumed(activity: Activity) = applyWindowPrivacy(activity)
    override fun onActivityPaused(activity: Activity) {
        if (isProtectedActivity(activity) && powerManager?.isInteractive == false) {
            beginProtectedUiBackground(SystemClock.elapsedRealtime())
        }
    }
    override fun onActivityStopped(activity: Activity) {
        startedActivities.remove(activity)
        if (startedActivities.isEmpty() && !activity.isChangingConfigurations) {
            beginProtectedUiBackground(SystemClock.elapsedRealtime())
        }
    }
    override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) = Unit

    private fun refreshSession(isProcessInitialization: Boolean = false) {
        val snapshot = currentSessionSnapshot()
        val scopeId = snapshot.scopeId
        val hasSession = snapshot.hasSession
        val effectiveScopeId = scopeId.takeIf { hasSession }
        val binding = snapshot.binding

        if (effectiveScopeId == currentScopeId && binding == currentBinding && snapshot.settings == currentSettings) return

        val isFirstSession = !processInitialized
        cancelDeadline()
        backgroundSinceElapsedMillis = null
        currentScopeId = effectiveScopeId
        currentBinding = binding
        currentSettings = snapshot.settings

        if (!currentSettings.enabled || !hasSession) {
            unlockedInProcess = !currentSettings.enabled
            setLocked(false)
        } else if (isFirstSession && isProcessInitialization) {
            val grant = store.grant(scopeId!!)
            val initialState = AppLockPolicyState(
                settings = currentSettings,
                hasSession = true,
                processStartedCold = true,
                unlockedInProcess = false,
                backgroundSinceElapsedMillis = null,
                nowElapsedMillis = SystemClock.elapsedRealtime(),
                currentBinding = binding,
                persistedGrant = grant,
            )
            val startsLocked = AppLockPolicy.isLocked(initialState)
            unlockedInProcess = !startsLocked
            setLocked(startsLocked)
        } else {
            unlockedInProcess = false
            setLocked(true)
        }

        processInitialized = true
        publishLockState()
    }

    private fun offMainLockState(): Pair<Boolean, AppLockSettings> {
        val snapshot = currentSessionSnapshot()
        val sessionChanged = snapshot.scopeId != currentScopeId || snapshot.binding != currentBinding
        val settingsChanged = snapshot.settings != currentSettings
        if (sessionChanged || settingsChanged) handler.post { refreshSession() }
        if (!snapshot.hasSession || !snapshot.settings.enabled) return false to snapshot.settings

        if (sessionChanged || settingsChanged || locked || !unlockedInProcess) return true to snapshot.settings
        val backgroundAt = backgroundSinceElapsedMillis ?: return false to snapshot.settings
        val timeout = snapshot.settings.timeout.durationMillis ?: return false to snapshot.settings
        val now = SystemClock.elapsedRealtime()
        if (now >= backgroundAt && now - backgroundAt >= timeout) {
            handler.post { if (!locked) lockNow() }
            return true to snapshot.settings
        }
        return false to snapshot.settings
    }

    private fun currentSessionSnapshot(): SessionSnapshot {
        val global = GlobalParam(appContext)
        val scopeId = CacheScope.from(global)?.id
        val sessionToken = global.refreshToken?.takeIf(String::isNotBlank)
            ?: global.accessToken?.takeIf(String::isNotBlank)
        val hasSession = scopeId != null && sessionToken != null && global.userId > 0L
        if (!hasSession) return SessionSnapshot(null, null, AppLockSettings(), false)

        val binding = AppLockBinding(
            scopeHash = AppLockStore.sha256(scopeId!!),
            deviceHash = global.deviceId.takeIf(String::isNotBlank)?.let(AppLockStore::sha256).orEmpty(),
            sessionHash = AppLockStore.sha256(store.sessionGeneration() ?: sessionToken!!),
            bootCount = readBootCount(),
        )
        return SessionSnapshot(scopeId, binding, store.settings(scopeId), true)
    }

    private fun policyState(nowElapsedMillis: Long): AppLockPolicyState {
        val scope = currentScopeId
        return AppLockPolicyState(
            settings = currentSettings,
            hasSession = scope != null,
            processStartedCold = false,
            unlockedInProcess = unlockedInProcess,
            backgroundSinceElapsedMillis = backgroundSinceElapsedMillis,
            nowElapsedMillis = nowElapsedMillis,
            currentBinding = currentBinding,
            persistedGrant = scope?.let(store::grant),
        )
    }

    private fun unlockAfterAuthentication(): Boolean {
        refreshSession()
        val scope = currentScopeId
        if (!currentSettings.enabled || scope == null || currentBinding == null) return false
        if (currentSettings.timeout == AppLockTimeout.UNTIL_REBOOT && !persistCurrentGrant(scope)) return false
        unlockedInProcess = true
        backgroundSinceElapsedMillis = null
        cancelDeadline()
        setLocked(false)
        publishLockState()
        return true
    }

    private fun persistCurrentGrant(scopeId: String): Boolean {
        val binding = currentBinding ?: return false
        val bootCount = binding.bootCount ?: return false
        val grant = AppLockGrant(binding.scopeHash, binding.deviceHash, binding.sessionHash, bootCount)
        return store.saveGrant(scopeId, grant)
    }

    private fun resumeProtectedUi(now: Long) {
        if (backgroundSinceElapsedMillis != null &&
            AppLockPolicy.isLocked(policyState(nowElapsedMillis = now))) {
            lockNow()
        } else {
            backgroundSinceElapsedMillis = null
            cancelDeadline()
        }
    }

    private fun beginProtectedUiBackground(now: Long) {
        if (!currentSettings.enabled || currentScopeId == null || locked || authenticationFlow.isRunning) return
        if (currentSettings.timeout == AppLockTimeout.UNTIL_REBOOT) return
        if (backgroundSinceElapsedMillis == null) backgroundSinceElapsedMillis = now
        scheduleDeadline(backgroundSinceElapsedMillis!!)
    }

    private fun scheduleDeadline(backgroundAt: Long) {
        cancelDeadline()
        if (currentSettings.timeout == AppLockTimeout.UNTIL_REBOOT) return
        val timeout = currentSettings.timeout.durationMillis ?: return
        val dueAt = backgroundAt + timeout
        val now = SystemClock.elapsedRealtime()
        if (now >= dueAt) {
            lockNow()
            return
        }
        deadlineRunnable = Runnable { if (SystemClock.elapsedRealtime() >= dueAt) lockNow() }
        handler.postDelayed(deadlineRunnable!!, dueAt - now)
    }

    private fun cancelDeadline() {
        deadlineRunnable?.let(handler::removeCallbacks)
        deadlineRunnable = null
    }

    private fun lockNow() {
        if (!currentSettings.enabled || currentScopeId == null || locked) return
        unlockedInProcess = false
        backgroundSinceElapsedMillis = null
        cancelDeadline()
        setLocked(true)
        publishLockState()
    }

    private fun setLocked(value: Boolean) {
        if (locked == value) return
        locked = value
        applyWindowPrivacyToActivities()
    }

    private fun publishLockState() {
        val value = locked
        applyWindowPrivacyToActivities()
        listeners.forEach { listener -> runCatching { listener(value) } }
    }

    private fun applyWindowPrivacyToActivities() {
        for (activity in callbacks.keys.toList()) applyWindowPrivacy(activity)
    }

    private fun applyWindowPrivacy(activity: Activity) {
        if (!isProtectedActivity(activity)) return
        val shouldHide = shouldHideMessageText()
        if (Build.VERSION.SDK_INT >= 33) {
            if (shouldHide) {
                activity.setRecentsScreenshotEnabled(false)
            } else if (activity !is com.barkfluff.client.DeepLinkActivity) {
                activity.setRecentsScreenshotEnabled(true)
            }
        } else if (shouldHide) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun showLockForExistingActivity(activity: Activity) {
        presentLockUi(activity, null)
    }

    private fun presentLockUi(context: Context, deferredIntent: android.content.Intent?) {
        if (lockScreenVisible) {
            if (deferredIntent != null) AppLockActivity.updateDeferredIntent(context, deferredIntent)
            return
        }
        lockScreenVisible = true
        context.startActivity(AppLockActivity.createIntent(context, deferredIntent))
    }

    private fun isProtectedActivity(activity: Activity): Boolean {
        if (activity !is AppCompatActivity) return false
        if (activity is AppLockActivity || activity is CallActivity || activity is IncomingCallActivity) return false
        return activity !is com.barkfluff.client.SplashActivity &&
            activity !is com.barkfluff.client.WelcomeActivity &&
            activity !is com.barkfluff.client.SelectServerActivity &&
            activity !is com.barkfluff.client.LoginActivity &&
            activity !is com.barkfluff.client.RegisterActivity &&
            activity !is com.barkfluff.client.ResetPasswordActivity &&
            activity !is com.barkfluff.client.AboutActivity
    }

    private fun entryPoint(activity: Activity): AppLockEntryPoint = when {
        activity is CallActivity || activity is IncomingCallActivity -> AppLockEntryPoint.CALL_UI
        activity is AppLockActivity -> AppLockEntryPoint.PUBLIC_SCREEN
        activity is com.barkfluff.client.SplashActivity ||
            activity is com.barkfluff.client.WelcomeActivity ||
            activity is com.barkfluff.client.SelectServerActivity ||
            activity is com.barkfluff.client.LoginActivity ||
            activity is com.barkfluff.client.RegisterActivity ||
            activity is com.barkfluff.client.ResetPasswordActivity ||
            activity is com.barkfluff.client.AboutActivity ||
            activity !is AppCompatActivity -> AppLockEntryPoint.PUBLIC_SCREEN
        activity is com.barkfluff.client.ChatActivity -> AppLockEntryPoint.CHAT
        activity is com.barkfluff.client.DeepLinkActivity -> AppLockEntryPoint.DEEP_LINK
        activity is com.barkfluff.client.share.ShareReceiverActivity -> AppLockEntryPoint.SHARE
        activity is com.barkfluff.client.widget.WidgetConfigureActivity -> AppLockEntryPoint.WIDGET
        else -> AppLockEntryPoint.PROTECTED_SCREEN
    }

    private fun readBootCount(): Int? = runCatching {
        Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT)
            .takeIf { it >= 0 }
    }.getOrNull()

    private data class SessionSnapshot(
        val scopeId: String?,
        val binding: AppLockBinding?,
        val settings: AppLockSettings,
        val hasSession: Boolean,
    )
}

internal class AppLockAuthenticationFlow {
    private var nextAttemptId = 1L
    private var activeAttemptId: Long? = null

    val isRunning: Boolean get() = activeAttemptId != null

    fun begin(): Long? {
        if (activeAttemptId != null) return null
        return nextAttemptId++.also { activeAttemptId = it }
    }

    fun finish(attemptId: Long): Boolean {
        if (activeAttemptId != attemptId) return false
        activeAttemptId = null
        return true
    }
}
