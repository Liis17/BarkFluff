package com.barkfluff.client

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.barkfluff.client.data.GlobalParam
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class OutgoingMessagesActivityScopeTest {
    @Test
    fun activeScreenFinishesWhenAccountScopeChangesWithoutRoomEmission() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val preferences = GlobalParam(context)
        val previousNode = preferences.socketBeacon
        val previousUserId = preferences.userId
        preferences.socketBeacon = "outgoing-screen-${UUID.randomUUID()}"
        preferences.userId = Long.MAX_VALUE - 17

        var scenario: ActivityScenario<OutgoingMessagesActivity>? = null
        var activity: OutgoingMessagesActivity? = null
        try {
            val activeScenario = ActivityScenario.launch(OutgoingMessagesActivity::class.java)
            scenario = activeScenario
            activeScenario.onActivity {
                activity = it
                assertFalse(it.isFinishing)
            }

            preferences.userId += 1
            instrumentation.waitForIdleSync()

            assertTrue(activity!!.isFinishing)
        } finally {
            scenario?.close()
            preferences.socketBeacon = previousNode
            preferences.userId = previousUserId
        }
    }
}
