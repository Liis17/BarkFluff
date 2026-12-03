package com.barkfluff.client.security

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.MainActivity

object AppLockGate {
    fun shouldDeferCreate(activity: Activity): Boolean = controller(activity)?.shouldDeferActivityCreate(activity) == true

    fun deferCreate(activity: Activity) {
        controller(activity)?.deferActivityCreate(activity)
    }

    fun deferNewIntent(activity: Activity, intent: Intent): Boolean =
        controller(activity)?.deferNewIntent(activity, intent) == true

    fun isContentLocked(context: Context): Boolean = controller(context)?.isContentLocked() == true

    internal fun blocksSensitiveAction(context: Context, entryPoint: AppLockEntryPoint): Boolean =
        AppLockEntryPolicy.requiresUnlock(isContentLocked(context), entryPoint)

    fun shouldHideMessageText(context: Context): Boolean = controller(context)?.shouldHideMessageText() == true

    fun beginAuthentication(context: Context): Long? = controller(context)?.beginAuthentication()

    fun finishAuthentication(context: Context, attemptId: Long, succeeded: Boolean): Boolean =
        controller(context)?.finishAuthentication(attemptId, succeeded) == true

    fun updateSettings(context: Context, settings: AppLockSettings, authenticated: Boolean): Boolean =
        controller(context)?.updateSettings(settings, authenticated) == true

    fun settings(context: Context): Pair<String, AppLockSettings>? =
        controller(context)?.settingsForCurrentScope()

    fun openAfterBlockedAction(context: Context) {
        val mainIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        controller(context)?.showLockFromExternalAction(context, mainIntent)
    }

    internal fun lockActivityDestroyed(context: Context) {
        controller(context)?.onLockActivityDestroyed()
    }

    private fun controller(context: Context): AppLockController? =
        (context.applicationContext as? BarkFluffApplication)?.appLockController
}
