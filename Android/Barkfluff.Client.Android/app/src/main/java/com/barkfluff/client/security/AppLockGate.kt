package com.barkfluff.client.security

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.lifecycle.LifecycleOwner
import com.barkfluff.client.BarkFluffApplication

object AppLockGate {
    const val EXTRA_DEFERRED_ENTRY = "com.barkfluff.client.app_lock_deferred_entry"
    internal const val EXTRA_RESULT_STATE_TOKEN = "com.barkfluff.client.app_lock_result_state_token"
    internal const val SAVED_STATE_REGISTRY_KEY = "androidx.lifecycle.BundlableSavedStateRegistry.key"
    internal const val ACTIVITY_RESULT_REGISTRY_KEY = "android:support:activity-result"
    internal const val ACTIVITY_RESULT_PENDING_RESULTS_KEY = "KEY_COMPONENT_ACTIVITY_PENDING_RESULT"

    fun shouldDeferCreate(activity: Activity): Boolean = controller(activity)?.shouldDeferActivityCreate(activity) == true

    internal fun safeDeferredSavedState(state: Bundle?): Bundle? {
        val registryState = state?.getBundle(SAVED_STATE_REGISTRY_KEY)
            ?.getBundle(ACTIVITY_RESULT_REGISTRY_KEY) ?: return null
        val sanitizedRegistryState = Bundle(registryState).apply {
            remove(ACTIVITY_RESULT_PENDING_RESULTS_KEY)
        }
        return Bundle().apply {
            putBundle(SAVED_STATE_REGISTRY_KEY, Bundle().apply {
                putBundle(ACTIVITY_RESULT_REGISTRY_KEY, sanitizedRegistryState)
            })
        }
    }

    internal fun safeDeferredSavedState(activity: Activity, state: Bundle?): Bundle? =
        controller(activity)?.safeDeferredSavedState(activity, state) ?: safeDeferredSavedState(state)

    internal fun restoreDeferredSavedState(activity: Activity, state: Bundle?): Bundle? =
        controller(activity)?.restoreDeferredSavedState(activity, state) ?: state

    fun deferCreate(activity: Activity) {
        controller(activity)?.deferActivityCreate(activity)
    }

    fun deferNewIntent(activity: Activity, intent: Intent): Boolean =
        controller(activity)?.deferNewIntent(activity, intent) == true

    fun isDeferredCreate(activity: Activity): Boolean = controller(activity)?.isDeferredCreate(activity) == true

    fun recreateDeferredActivities(context: Context) {
        controller(context)?.recreateDeferredActivities()
    }

    fun isContentLocked(context: Context): Boolean = controller(context)?.isContentLocked() == true

    internal fun blocksSensitiveAction(context: Context, entryPoint: AppLockEntryPoint): Boolean =
        AppLockEntryPolicy.requiresUnlock(isContentLocked(context), entryPoint)

    fun shouldHideMessageText(context: Context): Boolean = controller(context)?.shouldHideMessageText() == true

    fun beginAuthentication(context: Context): Long? = controller(context)?.beginAuthentication()

    fun finishAuthentication(context: Context, attemptId: Long, succeeded: Boolean): Boolean =
        controller(context)?.finishAuthentication(attemptId, succeeded) == true

    fun updateSettings(context: Context, settings: AppLockSettings, authenticated: Boolean): Boolean =
        controller(context)?.updateSettings(settings, authenticated) == true

    fun <I, O> registerActivityResult(
        activity: ComponentActivity,
        contract: ActivityResultContract<I, O>,
        callback: ActivityResultCallback<O>,
    ): ActivityResultLauncher<I> =
        controller(activity)?.registerActivityResult(activity, contract, callback)
            ?: activity.registerForActivityResult(contract, callback)

    fun <I, O> registerActivityResult(
        activity: ComponentActivity,
        callbackOwner: LifecycleOwner,
        key: String,
        contract: ActivityResultContract<I, O>,
        callback: ActivityResultCallback<O>,
    ): ActivityResultLauncher<I> = controller(activity)?.registerActivityResult(
        activity,
        callbackOwner,
        key,
        contract,
        callback,
    ) ?: activity.activityResultRegistry.register(key, callbackOwner, contract, callback)

    fun settings(context: Context): Pair<String, AppLockSettings>? =
        controller(context)?.settingsForCurrentScope()

    fun markPendingPickerResult(context: Context): Boolean =
        controller(context)?.markPendingPickerResult() ?: true

    fun hasPendingPickerResult(context: Context): Boolean =
        controller(context)?.hasPendingPickerResult() == true

    fun consumePickerResultWasLocked(context: Context): Boolean =
        controller(context)?.consumePickerResultWasLocked() == true

    fun savePendingPickerCameraUri(context: Context, uri: String): Boolean =
        controller(context)?.savePendingPickerCameraUri(uri) ?: false

    fun consumePendingPickerCameraUri(context: Context): String? =
        controller(context)?.consumePendingPickerCameraUri()

    fun clearPendingPickerResult(context: Context) = controller(context)?.clearPendingPickerResult()

    fun showLockScreen(activity: Activity) = controller(activity)?.showLockFromExternalAction(activity)

    internal fun lockActivityDestroyed(activity: Activity) {
        controller(activity)?.onLockActivityDestroyed(activity)
    }

    @Volatile
    private var processController: AppLockController? = null

    internal fun install(controller: AppLockController) {
        processController = controller
    }

    // Активности регистрируют launcher-ы в инициализаторах полей, до attachBaseContext:
    // applicationContext там ещё недоступен, поэтому берём контроллер процесса.
    private fun controller(context: Context): AppLockController? =
        if (context is ContextWrapper && context.baseContext == null) {
            processController
        } else {
            (context.applicationContext as? BarkFluffApplication)?.appLockController
        }

}

internal interface AppLockDeferredIntentHost {
    fun dispatchDeferredAppLockIntent(intent: Intent)
}
