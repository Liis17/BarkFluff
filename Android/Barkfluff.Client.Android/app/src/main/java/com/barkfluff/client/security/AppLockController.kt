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
import android.util.Base64
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.LifecycleOwner
import com.barkfluff.client.AppLockActivity
import com.barkfluff.client.notifications.NotificationActionActivity
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.calls.CallActivity
import com.barkfluff.client.calls.IncomingCallActivity
import com.barkfluff.client.data.GlobalParam
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

internal class AppLockController(context: Context) : Application.ActivityLifecycleCallbacks {
    private val appContext = context.applicationContext
    private val store = AppLockStore(appContext)
    private val handler = Handler(Looper.getMainLooper())
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val startedActivities = java.util.Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
    private val callbacks = IdentityHashMap<Activity, Window.Callback>()
    private val deferredCreateActivities = java.util.Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>())
    private val deferredNewIntents = IdentityHashMap<Activity, android.content.Intent>()
    private val windowCovers = IdentityHashMap<Activity, AppLockWindowCover>()
    private val resultOwners = IdentityHashMap<Activity, MutableSet<AppLockResultLifecycleOwner>>()
    private val resultStateRestoreSucceeded = IdentityHashMap<Activity, Boolean>()
    private val nextActivityResultCode = IdentityHashMap<ComponentActivity, Int>()
    private val authenticationFlow = AppLockAuthenticationFlow()
    private val windowCoordinator = AppLockWindowCoordinator<Activity>(
        setCovered = { activity, covered -> setWindowCovered(activity, covered) },
        showLockScreen = { activity -> if (!authenticationFlow.isRunning) presentLockUi(activity) },
    )
    private val lockScreenPresentation = AppLockScreenPresentationState<Activity>()

    @Volatile private var locked = false
    @Volatile private var currentSettings = AppLockSettings()
    @Volatile private var currentScopeId: String? = null
    @Volatile private var currentBinding: AppLockBinding? = null
    @Volatile private var unlockedInProcess = false
    private var processInitialized = false
    @Volatile private var backgroundSinceElapsedMillis: Long? = null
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

    fun safeDeferredSavedState(activity: Activity, state: android.os.Bundle?): android.os.Bundle? {
        refreshSession()
        val identity = savedResultStateIdentity(activity, state?.getString(AppLockGate.EXTRA_RESULT_STATE_TOKEN))
            ?: return null
        if (state == null) return null
        val boundToken = boundResultStateToken(identity.second)
        val snapshot = snapshotWithoutSecrets(state)
        if (!store.saveDeferredActivityStateIfAbsent(identity.first, boundToken, encodeBundle(snapshot))) return null
        return (AppLockGate.safeDeferredSavedState(state) ?: android.os.Bundle()).apply {
            putString(AppLockGate.EXTRA_RESULT_STATE_TOKEN, identity.second)
        }
    }

    fun restoreDeferredSavedState(activity: Activity, state: android.os.Bundle?): android.os.Bundle? {
        refreshSession()
        val (scope, token) = savedResultStateIdentity(activity, state?.getString(AppLockGate.EXTRA_RESULT_STATE_TOKEN)) ?: run {
            resultStateRestoreSucceeded[activity] = false
            return state
        }
        val boundToken = boundResultStateToken(token)
        val encodedSnapshot = store.deferredActivityState(scope, boundToken)
        val restored = encodedSnapshot?.let { decodeBundle(activity, it) }
        if (encodedSnapshot != null && restored == null) {
            resultStateRestoreSucceeded[activity] = false
            return state
        }
        val base = restored ?: state?.let(::androidBundleCopy) ?: android.os.Bundle()
        base.putString(AppLockGate.EXTRA_RESULT_STATE_TOKEN, token)

        // Read pending results written by older app-lock versions; current snapshots keep the whole
        // registry state encrypted together with the screen and SavedStateHandle providers.
        val encodedPending = store.deferredActivityResultState(scope, boundToken)
        val pending = encodedPending?.let { decodeBundle(activity, it) }
        if (encodedPending != null && pending == null) {
            resultStateRestoreSucceeded[activity] = false
            return state
        }
        if (pending != null) {
            val registryProvider = base.getBundle(AppLockGate.SAVED_STATE_REGISTRY_KEY)
            ?.let { android.os.Bundle(it) } ?: android.os.Bundle()
            val registryState = registryProvider.getBundle(AppLockGate.ACTIVITY_RESULT_REGISTRY_KEY)
            ?.let { android.os.Bundle(it) } ?: android.os.Bundle()
            registryState.putBundle(AppLockGate.ACTIVITY_RESULT_PENDING_RESULTS_KEY, pending)
            registryProvider.putBundle(AppLockGate.ACTIVITY_RESULT_REGISTRY_KEY, registryState)
            base.putBundle(AppLockGate.SAVED_STATE_REGISTRY_KEY, registryProvider)
        }
        resultStateRestoreSucceeded[activity] = true
        if (state != null) {
            state.clear()
            state.putAll(base)
            return state
        }
        return base
    }

    fun markPendingPickerResult(): Boolean {
        refreshSession()
        return currentScopeId?.let(store::markPickerResultPending) ?: false
    }

    fun hasPendingPickerResult(): Boolean {
        refreshSession()
        return currentScopeId?.let(store::hasPickerResultPending) ?: false
    }

    fun consumePickerResultWasLocked(): Boolean {
        refreshSession()
        return currentScopeId?.let(store::consumePickerResultWasLocked) ?: false
    }

    fun savePendingPickerCameraUri(uri: String): Boolean {
        refreshSession()
        return currentScopeId?.let { store.savePendingPickerCameraUri(it, uri) } ?: false
    }

    fun consumePendingPickerCameraUri(): String? {
        refreshSession()
        return currentScopeId?.let(store::consumePendingPickerCameraUri)
    }

    fun clearPendingPickerResult() {
        refreshSession()
        currentScopeId?.let(store::clearPickerResult)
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

    fun <I, O> registerActivityResult(
        activity: ComponentActivity,
        contract: ActivityResultContract<I, O>,
        callback: ActivityResultCallback<O>,
    ): ActivityResultLauncher<I> {
        val requestCode = nextActivityResultCode[activity] ?: 0
        nextActivityResultCode[activity] = requestCode + 1
        val owner = resultOwner(activity)
        return activity.activityResultRegistry.register("activity_rq#$requestCode", owner, contract, callback)
    }

    fun <I, O> registerActivityResult(
        activity: ComponentActivity,
        callbackOwner: LifecycleOwner,
        key: String,
        contract: ActivityResultContract<I, O>,
        callback: ActivityResultCallback<O>,
    ): ActivityResultLauncher<I> {
        require(key.isNotBlank())
        val owner = resultOwner(activity, callbackOwner.lifecycle)
        return activity.activityResultRegistry.register(key, owner, contract, callback)
    }

    fun onProtectedWindowFocusChanged(activity: Activity, hasFocus: Boolean) {
        if (!isProtectedActivity(activity)) return
        refreshSession()
        windowCoordinator.onWindowFocusChanged(activity, hasFocus)
        if (authenticationFlow.isRunning) return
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

    fun showLockFromExternalAction(context: Context) {
        refreshSession()
        if (!locked) return
        presentLockUi(context)
    }

    fun shouldDeferActivityCreate(activity: Activity): Boolean =
        AppLockEntryPolicy.requiresUnlock(isContentLocked(), entryPoint(activity))

    fun deferActivityCreate(activity: Activity) {
        retainDeferredCreateActivity(activity)
        presentLockUi(activity)
    }

    internal fun retainDeferredCreateActivity(activity: Activity) {
        deferredCreateActivities.add(activity)
        resultOwners[activity]?.toList()?.forEach { it.setBlocked(true) }
        activity.intent?.putExtra(AppLockGate.EXTRA_DEFERRED_ENTRY, true)
        windowCoordinator.register(activity)
        setWindowCovered(activity, true)
    }

    fun deferNewIntent(activity: Activity, intent: android.content.Intent): Boolean {
        if (!isProtectedActivity(activity)) return false
        if (!deferredCreateActivities.contains(activity) && !isContentLocked()) return false
        savedResultStateIdentity(activity)?.second?.let {
            intent.putExtra(AppLockGate.EXTRA_RESULT_STATE_TOKEN, it)
        }
        intent.putExtra(AppLockGate.EXTRA_DEFERRED_ENTRY, true)
        activity.intent = intent
        deferredNewIntents[activity] = intent
        if (!deferredCreateActivities.contains(activity)) windowCoordinator.register(activity)
        setWindowCovered(activity, true)
        presentLockUi(activity)
        return true
    }

    fun isDeferredCreate(activity: Activity): Boolean = deferredCreateActivities.contains(activity)

    fun recreateDeferredActivities() {
        deferredNewIntents.toMap().forEach { (activity, intent) ->
            if (activity in deferredCreateActivities) return@forEach
            deferredNewIntents.remove(activity)
            if (activity.isFinishing || activity.isDestroyed) return@forEach
            activity.intent = intent
            if (activity is AppLockDeferredIntentHost) {
                intent.removeExtra(AppLockGate.EXTRA_DEFERRED_ENTRY)
                activity.intent = intent
                activity.dispatchDeferredAppLockIntent(intent)
            } else {
                activity.recreate()
            }
        }
        deferredCreateActivities.toList().forEach { activity ->
            if (!activity.isFinishing && !activity.isDestroyed) activity.recreate()
        }
    }

    fun onLockActivityDestroyed(activity: Activity) {
        lockScreenPresentation.onStopped(activity)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {
        if (!isProtectedActivity(activity)) return
        savedResultStateIdentity(activity)
        if (!locked && resultStateRestoreSucceeded.remove(activity) == true) {
            clearDeferredActivityResultState(activity)
        }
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
        windowCoordinator.register(activity)
        applyWindowPrivacy(activity)
    }

    override fun onActivityPreResumed(activity: Activity) {
        onProtectedActivityPreResumed(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        startedActivities.remove(activity)
        callbacks.remove(activity)?.let { activity.window?.callback = it }
        windowCoordinator.unregister(activity)
        windowCovers.remove(activity)?.hide()
        resultOwners.remove(activity)?.forEach(AppLockResultLifecycleOwner::dispose)
        nextActivityResultCode.remove(activity)
        if (activity.isFinishing) clearDeferredActivityResultState(activity)
        deferredCreateActivities.remove(activity)
        deferredNewIntents.remove(activity)
        resultStateRestoreSucceeded.remove(activity)
        if (activity is AppLockActivity) onLockActivityDestroyed(activity)
    }

    override fun onActivityStarted(activity: Activity) {
        startedActivities.add(activity)
        if (activity is AppLockActivity) {
            lockScreenPresentation.onStarted(activity)
        }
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
        if (activity is AppLockActivity) lockScreenPresentation.onStopped(activity)
        if (startedActivities.isEmpty() && !activity.isChangingConfigurations) {
            beginProtectedUiBackground(SystemClock.elapsedRealtime())
        }
    }
    override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {
        if (!isProtectedActivity(activity)) return
        val saved = if (locked) {
            safeDeferredSavedState(activity, outState)
        } else {
            val identity = savedResultStateIdentity(activity)
            android.os.Bundle(outState).apply {
                identity?.second?.let { putString(AppLockGate.EXTRA_RESULT_STATE_TOKEN, it) }
            }
        }
        outState.clear()
        saved?.let(outState::putAll)
    }

    private fun savedResultStateIdentity(activity: Activity, savedToken: String? = null): Pair<String, String>? {
        val scope = currentScopeId ?: return null
        val intent = activity.intent ?: android.content.Intent()
        val token = intent.getStringExtra(AppLockGate.EXTRA_RESULT_STATE_TOKEN)
            ?.takeIf(String::isNotBlank)
            ?: savedToken?.takeIf(String::isNotBlank)
            ?: UUID.randomUUID().toString().also {
                intent.putExtra(AppLockGate.EXTRA_RESULT_STATE_TOKEN, it)
                activity.intent = intent
            }
        if (intent.getStringExtra(AppLockGate.EXTRA_RESULT_STATE_TOKEN) != token) {
            intent.putExtra(AppLockGate.EXTRA_RESULT_STATE_TOKEN, token)
            activity.intent = intent
        }
        return scope to token
    }

    private fun boundResultStateToken(token: String): String {
        val binding = currentBinding ?: return token
        return "${binding.deviceHash}:${binding.sessionHash}:$token"
    }

    private fun androidBundleCopy(bundle: android.os.Bundle): android.os.Bundle = android.os.Bundle(bundle)

    private fun snapshotWithoutSecrets(bundle: android.os.Bundle): android.os.Bundle = androidBundleCopy(bundle).apply {
        keySet().toList().forEach { key ->
            if (isSecretSavedStateKey(key)) {
                remove(key)
            } else {
                val nested = runCatching { get(key) as? android.os.Bundle }.getOrNull()
                if (nested != null) putBundle(key, snapshotWithoutSecrets(nested))
            }
        }
    }

    private fun isSecretSavedStateKey(key: String): Boolean {
        val compact = key.replace(Regex("([a-z])([A-Z])")) { match ->
            "${match.groupValues[1]}_${match.groupValues[2]}"
        }
            .lowercase()
            .filter(Char::isLetterOrDigit)
        return SECRET_SAVED_STATE_KEY_PARTS.any(compact::contains)
    }

    private fun clearDeferredActivityResultState(activity: Activity) {
        val identity = savedResultStateIdentity(activity) ?: return
        val boundToken = boundResultStateToken(identity.second)
        store.clearDeferredActivityResultState(identity.first, boundToken)
        store.clearDeferredActivityState(identity.first, boundToken)
    }

    private fun encodeBundle(bundle: android.os.Bundle): String {
        val parcel = android.os.Parcel.obtain()
        return try {
            parcel.writeBundle(bundle)
            Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP)
        } finally {
            parcel.recycle()
        }
    }

    private fun decodeBundle(activity: Activity, encoded: String): android.os.Bundle? = runCatching {
        val parcel = android.os.Parcel.obtain()
        try {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            parcel.readBundle(activity.classLoader)?.apply { classLoader = activity.classLoader }
        } finally {
            parcel.recycle()
        }
    }.getOrNull()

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
        val previousScopeId = currentScopeId
        val previousBinding = currentBinding
        currentScopeId = effectiveScopeId
        currentBinding = binding
        currentSettings = snapshot.settings
        if (previousScopeId != effectiveScopeId || previousBinding != binding) {
            previousScopeId?.let(store::clearPickerResult)
            previousScopeId?.let(store::clearDeferredActivityResultStates)
            previousScopeId?.let(store::clearDeferredActivityStates)
        }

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
        callbacks.keys.filterIsInstance<ComponentActivity>()
            .filterNot(deferredCreateActivities::contains)
            .forEach(::clearDeferredActivityResultState)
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
        if (locked == value) {
            windowCoordinator.setLocked(value, deferredCreateActivities)
            return
        }
        if (value) currentScopeId?.let(store::markPickerResultLocked)
        locked = value
        windowCoordinator.setLocked(value, deferredCreateActivities)
        updateResultOwners()
        applyWindowPrivacyToActivities()
    }

    private fun resultOwner(
        activity: ComponentActivity,
        callbackLifecycle: androidx.lifecycle.Lifecycle = activity.lifecycle,
    ): AppLockResultLifecycleOwner {
        lateinit var owner: AppLockResultLifecycleOwner
        owner = AppLockResultLifecycleOwner(
            activityLifecycle = activity.lifecycle,
            callbackLifecycle = callbackLifecycle,
            blocked = locked || activity in deferredCreateActivities,
            onDestroyed = { resultOwners[activity]?.remove(owner) },
        )
        resultOwners.getOrPut(activity) { linkedSetOf() }.add(owner)
        return owner
    }

    private fun updateResultOwners() {
        resultOwners.forEach { (activity, owners) ->
            val blocked = locked || activity in deferredCreateActivities
            owners.toList().forEach { it.setBlocked(blocked) }
        }
    }

    private fun publishLockState() {
        val value = locked
        applyWindowPrivacyToActivities()
        listeners.forEach { listener -> runCatching { listener(value) } }
    }

    private fun applyWindowPrivacyToActivities() {
        windowCoordinator.setLocked(locked, deferredCreateActivities)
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
        presentLockUi(activity)
    }

    private fun presentLockUi(context: Context) {
        if (!lockScreenPresentation.beginLaunch()) return
        try {
            context.startActivity(AppLockActivity.createIntent(context))
            handler.postDelayed({
                lockScreenPresentation.onLaunchTimedOut()
            }, LOCK_LAUNCH_RETRY_MILLIS)
        } catch (_: RuntimeException) {
            lockScreenPresentation.onLaunchFailed()
        }
    }

    private fun setWindowCovered(activity: Activity, covered: Boolean) {
        if (!isProtectedActivity(activity)) return
        if (covered) {
            (activity as? NotificationActionActivity)?.onAppLockWindowCovered(true)
            val windowCover = windowCovers[activity] ?: AppLockWindowCover(activity).also {
                windowCovers[activity] = it
            }
            windowCover.show()
        } else if (activity !in deferredCreateActivities) {
            windowCovers.remove(activity)?.hide()
            if (!activity.isFinishing && !activity.isDestroyed) {
                (activity as? NotificationActionActivity)?.onAppLockWindowCovered(false)
            }
        }
    }

    private fun isProtectedActivity(activity: Activity): Boolean {
        return AppLockWindowPolicy.isProtected(activity.javaClass)
    }

    private fun entryPoint(activity: Activity): AppLockEntryPoint = when {
        activity is CallActivity || activity is IncomingCallActivity -> AppLockEntryPoint.CALL_UI
        activity is AppLockActivity -> AppLockEntryPoint.PUBLIC_SCREEN
        activity is NotificationActionActivity -> AppLockEntryPoint.PUBLIC_SCREEN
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

    companion object {
        private const val LOCK_LAUNCH_RETRY_MILLIS = 750L
        private val SECRET_SAVED_STATE_KEY_PARTS = setOf(
            "password",
            "passphrase",
            "authproof",
            "authenticationproof",
            "recoveryproof",
            "securityproof",
            "challengecode",
            "otp",
            "privatekey",
            "secretkey",
            "accesstoken",
            "refreshtoken",
        )
    }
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
