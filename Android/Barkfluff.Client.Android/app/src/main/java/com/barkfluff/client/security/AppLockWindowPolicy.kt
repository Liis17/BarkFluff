package com.barkfluff.client.security

import androidx.appcompat.app.AppCompatActivity
import com.barkfluff.client.AboutActivity
import com.barkfluff.client.AppLockActivity
import com.barkfluff.client.LoginActivity
import com.barkfluff.client.RegisterActivity
import com.barkfluff.client.ResetPasswordActivity
import com.barkfluff.client.SelectServerActivity
import com.barkfluff.client.SplashActivity
import com.barkfluff.client.WelcomeActivity
import com.barkfluff.client.calls.CallActivity
import com.barkfluff.client.calls.IncomingCallActivity
import com.barkfluff.client.notifications.NotificationActionActivity

internal object AppLockWindowPolicy {
    private val excludedActivities = setOf(
        AppLockActivity::class.java,
        CallActivity::class.java,
        IncomingCallActivity::class.java,
        SplashActivity::class.java,
        WelcomeActivity::class.java,
        SelectServerActivity::class.java,
        LoginActivity::class.java,
        RegisterActivity::class.java,
        ResetPasswordActivity::class.java,
        AboutActivity::class.java,
    )

    fun isProtected(activityType: Class<*>): Boolean =
        AppCompatActivity::class.java.isAssignableFrom(activityType) &&
            excludedActivities.none { it.isAssignableFrom(activityType) }
}
