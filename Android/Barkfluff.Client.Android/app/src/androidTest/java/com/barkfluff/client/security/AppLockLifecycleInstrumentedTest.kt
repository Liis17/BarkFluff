package com.barkfluff.client.security

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AppLockLifecycleInstrumentedTest {
    @Test
    fun deferredSavedStateWithoutAnActivityKeepsOnlySafeRegistryMetadata() {
        val source = Bundle().apply {
            putString("protected-ui-text", "must-not-be-forwarded")
            putBundle("androidx.lifecycle.BundlableSavedStateRegistry.key", Bundle().apply {
                putBundle("android:support:activity-result", Bundle().apply {
                    putStringArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS", arrayListOf("editor-result"))
                    putBundle(AppLockGate.ACTIVITY_RESULT_PENDING_RESULTS_KEY, Bundle().apply {
                        putString("editor-result", "content://private/result-caption")
                    })
                })
                putString("application-provider", "must-not-be-forwarded")
            })
        }

        val safe = requireNotNull(AppLockGate.safeDeferredSavedState(source))
        val registry = requireNotNull(safe.getBundle("androidx.lifecycle.BundlableSavedStateRegistry.key"))
        assertEquals(arrayListOf("editor-result"), registry.getBundle("android:support:activity-result")
            ?.getStringArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS"))
        assertEquals(null, registry.getBundle("android:support:activity-result")
            ?.getBundle(AppLockGate.ACTIVITY_RESULT_PENDING_RESULTS_KEY))
        assertEquals(null, safe.getString("protected-ui-text"))
        assertEquals(null, registry.getString("application-provider"))
    }

    @Test
    fun activityResultPayloadIsEncryptedOutsideTheDeferredSavedStateAndRestoredForItsRegistry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val global = GlobalParam(context)
        val previousBeacon = global.socketBeacon
        val previousUserId = global.userId
        val previousAccessToken = global.accessToken
        val previousRefreshToken = global.refreshToken
        global.socketBeacon = "app-lock-result-${UUID.randomUUID()}"
        global.userId = Long.MAX_VALUE - 17
        global.accessToken = "app-lock-access-${UUID.randomUUID()}"
        global.refreshToken = "app-lock-refresh-${UUID.randomUUID()}"
        try {
            ActivityScenario.launch(AppLockProbeActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    assertTrue(AppLockGate.settings(activity) != null)
                    val store = AppLockStore(activity)
                    val keysBefore = store.secureKeys("deferred_activity_state_")
                    var createdKeys = emptySet<String>()
                    try {
                        val source = Bundle().apply {
                            putString("editor-caption", "caption survives app lock")
                            putString("editor-checkpoint", "/private/checkpoints/editor.jpg")
                            putString("newPassword", "never restore after process death")
                            putString("passphrase", "never persist")
                            putString("privateKey", "never persist")
                            putString("accessToken", "never persist")
                            putString("refreshToken", "never persist")
                            putString("challengeCode", "never persist")
                            putString("otp", "never persist")
                            putBundle(AppLockGate.SAVED_STATE_REGISTRY_KEY, Bundle().apply {
                                putString("screen-saved-state-owner", "operation-marker")
                                putString("authenticationProof", "never persist")
                                putBundle(AppLockGate.ACTIVITY_RESULT_REGISTRY_KEY, Bundle().apply {
                                    putStringArrayList("KEY_COMPONENT_ACTIVITY_REGISTERED_KEYS", arrayListOf("video-editor"))
                                    putBundle(AppLockGate.ACTIVITY_RESULT_PENDING_RESULTS_KEY, Bundle().apply {
                                        putString("video-editor", "content://private/result-caption")
                                    })
                                })
                            })
                        }
                        val safe = requireNotNull(AppLockGate.safeDeferredSavedState(activity, source))
                        val token = requireNotNull(safe.getString(AppLockGate.EXTRA_RESULT_STATE_TOKEN))
                        createdKeys = store.secureKeys("deferred_activity_state_") - keysBefore
                        assertEquals(1, createdKeys.size)
                        val registry = requireNotNull(safe.getBundle(AppLockGate.SAVED_STATE_REGISTRY_KEY)
                            ?.getBundle(AppLockGate.ACTIVITY_RESULT_REGISTRY_KEY))
                        assertEquals(null, registry.getBundle(AppLockGate.ACTIVITY_RESULT_PENDING_RESULTS_KEY))
                        assertEquals(null, safe.getString("editor-caption"))
                        assertEquals(null, safe.getString("editor-checkpoint"))

                        val reDeferred = requireNotNull(AppLockGate.safeDeferredSavedState(activity, safe))
                        assertEquals(token, reDeferred.getString(AppLockGate.EXTRA_RESULT_STATE_TOKEN))
                        assertEquals(1, store.secureKeys("deferred_activity_state_").size - keysBefore.size)
                        assertNull(reDeferred.getString("editor-caption"))

                        activity.intent.removeExtra(AppLockGate.EXTRA_RESULT_STATE_TOKEN)
                        val restored = requireNotNull(AppLockGate.restoreDeferredSavedState(activity, reDeferred))
                        assertEquals("caption survives app lock", restored.getString("editor-caption"))
                        assertEquals("/private/checkpoints/editor.jpg", restored.getString("editor-checkpoint"))
                        assertNull(restored.getString("newPassword"))
                        assertNull(restored.getString("passphrase"))
                        assertNull(restored.getString("privateKey"))
                        assertNull(restored.getString("accessToken"))
                        assertNull(restored.getString("refreshToken"))
                        assertNull(restored.getString("challengeCode"))
                        assertNull(restored.getString("otp"))
                        assertEquals("operation-marker", restored.getBundle(AppLockGate.SAVED_STATE_REGISTRY_KEY)
                            ?.getString("screen-saved-state-owner"))
                        assertNull(restored.getBundle(AppLockGate.SAVED_STATE_REGISTRY_KEY)
                            ?.getString("authenticationProof"))
                        // Activities pass this same argument to super.onCreate and then read it to
                        // initialize their own state owners. The in-place update keeps both paths aligned.
                        assertEquals("caption survives app lock", safe.getString("editor-caption"))
                        val restoredPending = restored.getBundle(AppLockGate.SAVED_STATE_REGISTRY_KEY)
                            ?.getBundle(AppLockGate.ACTIVITY_RESULT_REGISTRY_KEY)
                            ?.getBundle(AppLockGate.ACTIVITY_RESULT_PENDING_RESULTS_KEY)
                        assertEquals("content://private/result-caption", restoredPending?.getString("video-editor"))
                        assertEquals(token, activity.intent.getStringExtra(AppLockGate.EXTRA_RESULT_STATE_TOKEN))
                    } finally {
                        (store.secureKeys("deferred_activity_state_") - keysBefore).forEach(store::removeSecureValue)
                    }
                }
            }
        } finally {
            global.socketBeacon = previousBeacon
            global.userId = previousUserId
            global.accessToken = previousAccessToken
            global.refreshToken = previousRefreshToken
            AppLockGate.settings(context)
        }
    }

    @Test
    fun unlockedColdActivityDoesNotReceiveSyntheticSavedState() {
        ActivityScenario.launch(AppLockProbeActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNull(AppLockGate.restoreDeferredSavedState(activity, null))
            }
        }
    }

    @Test
    fun deferredCreateSurvivesStopDestroyAndInitializesOnControllerRecreation() {
        AppLockDeferredProbeActivity.deferCreate = true
        AppLockDeferredProbeActivity.deferredCreateCount.set(0)
        AppLockDeferredProbeActivity.fullCreateCount.set(0)
        AppLockDeferredProbeActivity.deferredCreated = CountDownLatch(1)
        AppLockDeferredProbeActivity.fullCreated = CountDownLatch(1)
        ActivityScenario.launch(AppLockDeferredProbeActivity::class.java).use { scenario ->
            await(AppLockDeferredProbeActivity.deferredCreated, "deferred Activity create")
            scenario.recreate()
            assertEquals(2, AppLockDeferredProbeActivity.deferredCreateCount.get())
            assertEquals(0, AppLockDeferredProbeActivity.fullCreateCount.get())

            AppLockDeferredProbeActivity.deferCreate = false
            scenario.onActivity { activity ->
                (activity.application as BarkFluffApplication).appLockController.recreateDeferredActivities()
            }
            await(AppLockDeferredProbeActivity.fullCreated, "protected content after authentication")
            scenario.onActivity {
                assertTrue(it.hasInitializedContent())
            }
        }
        AppLockDeferredProbeActivity.deferCreate = true
    }

    @Test
    fun lockedCoverBlocksWindowInputAndHidesProtectedAccessibilityTree() {
        AppLockProbeActivity.clickCount.set(0)
        val dialogClickCount = AtomicInteger()
        ActivityScenario.launch(AppLockProbeActivity::class.java).use { scenario ->
            lateinit var cover: AppLockWindowCover
            lateinit var dialog: AlertDialog
            var originalAccessibilityImportance = 0
            scenario.onActivity { activity ->
                val content = activity.findViewById<android.view.View>(android.R.id.content)
                originalAccessibilityImportance = content.importantForAccessibility
                dialog = AlertDialog.Builder(activity)
                    .setTitle("Sensitive dialog")
                    .setPositiveButton("Open") { _, _ -> dialogClickCount.incrementAndGet() }
                    .create()
                dialog.show()
                cover = AppLockWindowCover(activity)
                cover.show()
                assertEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                    content.importantForAccessibility)
            }

            onView(withId(android.R.id.button1)).perform(click())
            assertEquals("the attached dialog cover must block dialog actions", 0, dialogClickCount.get())
            onView(withId(AppLockProbeActivity.buttonId)).perform(click())
            assertEquals("touches must not reach the covered Activity", 0, AppLockProbeActivity.clickCount.get())

            scenario.onActivity { activity ->
                cover.hide()
                dialog.dismiss()
                assertEquals(originalAccessibilityImportance,
                    activity.findViewById<android.view.View>(android.R.id.content).importantForAccessibility)
            }
            onView(withId(AppLockProbeActivity.buttonId)).perform(click())
            assertEquals(1, AppLockProbeActivity.clickCount.get())
        }
    }

    @Test
    fun controllerTimeoutCoversTheLiveProtectedActivitySynchronously() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val global = GlobalParam(context)
        val previousBeacon = global.socketBeacon
        val previousUserId = global.userId
        val previousAccessToken = global.accessToken
        val previousRefreshToken = global.refreshToken

        ActivityScenario.launch(AppLockProbeActivity::class.java).use { scenario ->
            var scope: CacheScope? = null
            var previousSettings = AppLockSettings()
            try {
                scenario.onActivity { activity ->
                    global.socketBeacon = "app-lock-cover-${UUID.randomUUID()}"
                    global.userId = Long.MAX_VALUE - 19
                    global.accessToken = "app-lock-cover-access-${UUID.randomUUID()}"
                    global.refreshToken = "app-lock-cover-refresh-${UUID.randomUUID()}"
                    scope = requireNotNull(CacheScope.from(global))
                    previousSettings = AppLockStore(activity).settings(scope!!.id)
                    assertTrue(AppLockGate.updateSettings(
                        activity,
                        AppLockSettings(enabled = true, timeout = AppLockTimeout.IMMEDIATELY),
                        authenticated = true,
                    ))
                    (activity.application as BarkFluffApplication).appLockController.onProcessStopped()

                    assertTrue(AppLockGate.isContentLocked(activity))
                    assertEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                        activity.findViewById<android.view.View>(android.R.id.content).importantForAccessibility)
                }

                AppLockProbeActivity.clickCount.set(0)
                onView(withId(AppLockProbeActivity.buttonId)).perform(click())
                assertEquals("the controller's synchronous window cover must intercept input", 0,
                    AppLockProbeActivity.clickCount.get())
            } finally {
                scenario.onActivity { activity ->
                    scope?.let { AppLockGate.updateSettings(activity, previousSettings, authenticated = true) }
                }
                global.socketBeacon = previousBeacon
                global.userId = previousUserId
                global.accessToken = previousAccessToken
                global.refreshToken = previousRefreshToken
                AppLockGate.settings(context)
            }
        }
    }

    @Test
    fun lockedCoverKeepsDialogFragmentAndItsResultTargetAlive() {
        AppLockProbeDialogFragment.clickCount.set(0)
        ActivityScenario.launch(AppLockProbeActivity::class.java).use { scenario ->
            lateinit var cover: AppLockWindowCover
            lateinit var dialog: AppLockProbeDialogFragment
            scenario.onActivity { activity ->
                dialog = AppLockProbeDialogFragment()
                dialog.show(activity.supportFragmentManager, AppLockProbeDialogFragment.TAG)
                cover = AppLockWindowCover(activity)
                cover.show()
            }

            onView(withId(android.R.id.button1)).perform(click())
            assertEquals(0, AppLockProbeDialogFragment.clickCount.get())
            scenario.onActivity { activity ->
                assertTrue(dialog.isAdded)
                cover.hide()
            }
            onView(withId(android.R.id.button1)).perform(click())
            assertEquals(1, AppLockProbeDialogFragment.clickCount.get())
        }
    }

    @Test
    fun recreatingDeferredEditorRetainsItsResultTargetUriGrantAndCaption() {
        AppLockResultProbe.deferCreate = true
        AppLockResultProbe.creationCount.set(0)
        AppLockResultProbe.deferredCreateCount.set(0)
        AppLockResultProbe.latest = null
        AppLockResultProbe.nextCreated = CountDownLatch(1)
        AppLockResultProbe.deferredCreated = CountDownLatch(1)
        AppLockResultProbe.resultDelivered = CountDownLatch(1)
        ActivityScenario.launch(AppLockResultCallerActivity::class.java).use { caller ->
            caller.onActivity { it.launchEditor() }
            await(AppLockResultProbe.deferredCreated, "locked editor launch")
            assertEquals(0, AppLockResultProbe.creationCount.get())
            assertEquals(1, AppLockResultProbe.deferredCreateCount.get())

            AppLockResultProbe.deferredCreated = CountDownLatch(1)
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                requireNotNull(AppLockResultProbe.latest).recreate()
            }
            await(AppLockResultProbe.deferredCreated, "locked editor configuration change")
            assertEquals(0, AppLockResultProbe.creationCount.get())

            AppLockResultProbe.deferCreate = false
            val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BarkFluffApplication
            application.appLockController.recreateDeferredActivities()
            await(AppLockResultProbe.nextCreated, "editor content after unlock")
            assertEquals(1, AppLockResultProbe.creationCount.get())
            val restored = requireNotNull(AppLockResultProbe.latest)
            assertEquals("content://example.test/picked-video", restored.intent.data.toString())
            assertTrue(restored.intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals("keep this editor caption", restored.intent.getStringExtra("caption"))
            restored.finishWithResult()

            await(AppLockResultProbe.resultDelivered, "editor ActivityResult delivery")
            caller.onActivity {
                assertEquals(1, it.resultCount)
                assertEquals("editor-returned", it.receivedResult)
            }
        }
        AppLockResultProbe.deferCreate = false
    }

    @Test
    fun fragmentEditorResultSurvivesSafeDeferredRestoreUntilPickerReturns() {
        AppLockFragmentResultProbeActivity.deferNextCreate = false
        AppLockFragmentResultProbeActivity.deferredCreateCount.set(0)
        AppLockFragmentResultProbeActivity.fullCreateCount.set(0)
        AppLockFragmentResultProbeActivity.deferredCreated = CountDownLatch(1)
        AppLockFragmentResultProbeActivity.fullCreated = CountDownLatch(1)
        AppLockResultProbe.deferCreate = false
        AppLockResultProbe.creationCount.set(0)
        AppLockResultProbe.nextCreated = CountDownLatch(1)
        AppLockFragmentResultProbe.receivedUri = null
        AppLockFragmentResultProbe.receivedCaption = null
        AppLockFragmentResultProbe.receivedFlags = 0
        AppLockFragmentResultProbe.resultDelivered = CountDownLatch(1)

        ActivityScenario.launch(AppLockFragmentResultProbeActivity::class.java).use { caller ->
            caller.onActivity {
                it.openPickerResultTarget()
                it.launchEditor()
            }
            await(AppLockResultProbe.nextCreated, "fragment editor launch")

            AppLockFragmentResultProbeActivity.deferNextCreate = true
            AppLockFragmentResultProbeActivity.deferredCreated = CountDownLatch(1)
            caller.recreate()
            await(AppLockFragmentResultProbeActivity.deferredCreated, "safe deferred caller restore")

            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                requireNotNull(AppLockResultProbe.latest).finishWithResult()
            }
            assertEquals(1L, AppLockFragmentResultProbe.resultDelivered.count)

            AppLockFragmentResultProbeActivity.deferNextCreate = false
            val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BarkFluffApplication
            application.appLockController.recreateDeferredActivities()
            await(AppLockFragmentResultProbeActivity.fullCreated, "caller content after unlock")
            caller.onActivity { it.openPickerResultTarget() }
            await(AppLockFragmentResultProbe.resultDelivered, "fragment result after picker restoration")

            assertEquals("content://example.test/editor-returned", AppLockFragmentResultProbe.receivedUri)
            assertEquals("caption survives restore", AppLockFragmentResultProbe.receivedCaption)
            assertTrue(AppLockFragmentResultProbe.receivedFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        }
        AppLockFragmentResultProbeActivity.deferNextCreate = false
    }

    private fun await(latch: CountDownLatch, event: String) {
        assertTrue("timed out waiting for $event", latch.await(5, TimeUnit.SECONDS))
    }
}
