package com.barkfluff.client.history

import com.barkfluff.client.data.NotificationOwner
import com.barkfluff.client.data.PushRegistration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class NotificationReconciliationTest {
    private val owner = PushRegistration(NotificationOwner("node|7", 7, "device"), "first", false)

    @Test fun durableWorkRestoredAfterRestartRetriesOnlyForItsOwner() = runTest {
        var current: PushRegistration? = owner.copy()
        var attempts = 0
        val sync = NotificationReconciliation({ current }) { attempts++; false }
        assertFalse(sync.run(owner.id))
        current = owner.copy(id = "after-logout")
        assertTrue(sync.run(owner.id))
        current = null
        assertTrue(sync.run(owner.id))
        assertEquals(1, attempts)
    }

    @Test fun scheduledWorkRechecksRegistrationAfterWaitingForRealtime() = runTest {
        var current = owner
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var attempts = 0
        val sync = NotificationReconciliation({ current }) {
            attempts++
            started.complete(Unit)
            release.await()
            false
        }
        val realtime = async { sync.run() }
        started.await()
        val scheduled = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { sync.run(owner.id) }
        current = owner.copy(id = "new")
        release.complete(Unit)
        assertTrue(realtime.await())
        assertTrue(scheduled.await())
        assertEquals(1, attempts)
    }

    @Test fun stalledScanReturnsRetryWithoutHoldingMutex() = runTest {
        var online = false
        val sync = NotificationReconciliation({ owner }) {
            if (!online) awaitCancellation()
            true
        }
        assertFalse(sync.run(owner.id))
        online = true
        assertTrue(sync.run(owner.id))
    }
}
