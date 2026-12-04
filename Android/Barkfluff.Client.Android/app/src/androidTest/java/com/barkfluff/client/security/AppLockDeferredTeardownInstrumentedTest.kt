package com.barkfluff.client.security

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.barkfluff.client.AppLockActivity
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.QrScannerActivity
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.editor.MediaEditorActivity
import com.barkfluff.client.editor.VideoEditorActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AppLockDeferredTeardownInstrumentedTest {
    @Test
    fun actualDeferredMediaEditorAndQrScannerCanDestroyAfterControllerUnregistersThem() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val application = context.applicationContext as BarkFluffApplication
        val global = GlobalParam(context)
        val previousBeacon = global.socketBeacon
        val previousUserId = global.userId
        val previousAccessToken = global.accessToken
        val previousRefreshToken = global.refreshToken
        var previousSettings: AppLockSettings? = null

        try {
            global.socketBeacon = "app-lock-deferred-destroy-${UUID.randomUUID()}"
            global.userId = Long.MAX_VALUE - 37
            global.accessToken = "app-lock-deferred-destroy-access-${UUID.randomUUID()}"
            global.refreshToken = "app-lock-deferred-destroy-refresh-${UUID.randomUUID()}"
            var locked = false
            instrumentation.runOnMainSync {
                previousSettings = AppLockGate.settings(context)?.second ?: AppLockSettings()
                assertTrue(AppLockGate.updateSettings(
                    context,
                    previousSettings!!.copy(enabled = true, timeout = AppLockTimeout.IMMEDIATELY),
                    authenticated = true,
                ))
                application.appLockController.onProcessStopped()
                locked = AppLockGate.isContentLocked(context)
            }
            assertTrue(locked)

            ActivityScenario.launch<MediaEditorActivity>(MediaEditorActivity.newIntent(
                context,
                emptyList(),
                Uri.parse("content://app-lock-test/image"),
                emptyList(),
                "deferred caption",
            )).use { scenario ->
                scenario.onActivity { assertTrue(AppLockGate.isDeferredCreate(it)) }
            }

            ActivityScenario.launch<QrScannerActivity>(Intent(context, QrScannerActivity::class.java)).use { scenario ->
                scenario.onActivity { assertTrue(AppLockGate.isDeferredCreate(it)) }
            }
        } finally {
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<AppLockActivity>()
                    .forEach { it.finish() }
            }
            instrumentation.runOnMainSync {
                previousSettings?.let { AppLockGate.updateSettings(context, it, authenticated = true) }
                AppLockGate.settings(context)
            }
            global.socketBeacon = previousBeacon
            global.userId = previousUserId
            global.accessToken = previousAccessToken
            global.refreshToken = previousRefreshToken
        }
    }

    @Test
    fun actualDeferredEditorsCanSaveStateBeforeTheirBindingsExist() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val application = context.applicationContext as BarkFluffApplication
        val global = GlobalParam(context)
        val previousBeacon = global.socketBeacon
        val previousUserId = global.userId
        val previousAccessToken = global.accessToken
        val previousRefreshToken = global.refreshToken
        var previousSettings: AppLockSettings? = null

        try {
            global.socketBeacon = "app-lock-deferred-save-${UUID.randomUUID()}"
            global.userId = Long.MAX_VALUE - 41
            global.accessToken = "app-lock-deferred-save-access-${UUID.randomUUID()}"
            global.refreshToken = "app-lock-deferred-save-refresh-${UUID.randomUUID()}"
            var locked = false
            instrumentation.runOnMainSync {
                previousSettings = AppLockGate.settings(context)?.second ?: AppLockSettings()
                assertTrue(AppLockGate.updateSettings(
                    context,
                    previousSettings!!.copy(enabled = true, timeout = AppLockTimeout.IMMEDIATELY),
                    authenticated = true,
                ))
                application.appLockController.onProcessStopped()
                locked = AppLockGate.isContentLocked(context)
            }
            assertTrue(locked)

            val uri = Uri.parse("content://app-lock-test/editor")
            ActivityScenario.launch<MediaEditorActivity>(MediaEditorActivity.newIntent(
                context, emptyList(), uri, emptyList(), "deferred image caption",
            )).use { scenario ->
                scenario.onActivity { assertTrue(AppLockGate.isDeferredCreate(it)) }
                scenario.recreate()
                scenario.onActivity { assertTrue(AppLockGate.isDeferredCreate(it)) }
            }
            ActivityScenario.launch<VideoEditorActivity>(VideoEditorActivity.newIntent(
                context, emptyList(), uri, emptyList(), "deferred video caption",
            )).use { scenario ->
                scenario.onActivity { assertTrue(AppLockGate.isDeferredCreate(it)) }
                scenario.recreate()
                scenario.onActivity { assertTrue(AppLockGate.isDeferredCreate(it)) }
            }
        } finally {
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<AppLockActivity>()
                    .forEach { it.finish() }
                previousSettings?.let { AppLockGate.updateSettings(context, it, authenticated = true) }
                AppLockGate.settings(context)
            }
            global.socketBeacon = previousBeacon
            global.userId = previousUserId
            global.accessToken = previousAccessToken
            global.refreshToken = previousRefreshToken
        }
    }
}
