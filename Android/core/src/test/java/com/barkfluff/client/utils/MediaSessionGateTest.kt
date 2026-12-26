package com.barkfluff.client.utils

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSessionGateTest {
    @Test
    fun closeWakesAllObserversEvenIfSameScopeReopensBeforeTheyResume() = runTest {
        val gate = ScopedMediaSessionGate()
        val token = gate.activate("user")
        val observers = List(2) {
            launch(start = CoroutineStart.UNDISPATCHED) { gate.awaitInvalidation(token) }
        }
        assertFalse(gate.close("other"))
        gate.activate("user")
        testScheduler.runCurrent()
        assertTrue(observers.all { it.isActive })

        gate.close("user")
        val replacement = requireNotNull(gate.activateAfterAuthentication("user", gate.captureActivationAttempt()))
        testScheduler.runCurrent()
        assertTrue(observers.all { it.isCompleted && !it.isCancelled })
        assertTrue(gate.isCurrent(replacement))
        gate.awaitInvalidation(token)
    }

    @Test
    fun replacementRevokesObserversWithoutCloseAndCancelledWaitersStayCancelled() = runTest {
        val gate = ScopedMediaSessionGate()
        val first = gate.activate("first")
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.awaitInvalidation(first)
            error("Cancelled observer resumed")
        }
        cancelled.cancelAndJoin()
        val switched = launch(start = CoroutineStart.UNDISPATCHED) { gate.awaitInvalidation(first) }
        val second = gate.activate("second")
        testScheduler.runCurrent()
        assertTrue(switched.isCompleted)
        val reauthenticated = launch(start = CoroutineStart.UNDISPATCHED) { gate.awaitInvalidation(second) }
        assertTrue(reauthenticated.isActive)
        gate.activateAfterAuthentication("second", gate.captureActivationAttempt())
        testScheduler.runCurrent()
        assertTrue(reauthenticated.isCompleted)
        assertTrue(cancelled.isCancelled)
    }

    @Test
    fun logoutBlocksNextBatchFileAndOnlySuccessfulSameScopeLoginReopensAccess() {
        var persistedScope: String? = null
        var closed = false
        val gate = ScopedMediaSessionGate(persistState = { scope, isClosed ->
            persistedScope = scope
            closed = isClosed
        })
        val session = gate.activate("endpoint|user-7")
        val firstSave = gate.capture("endpoint|user-7")!!
        val staleLoginAttempt = gate.captureActivationAttempt()

        assertTrue(gate.close("endpoint|user-7"))
        val nextBatchFile = gate.capture("endpoint|user-7")
        assertNull(nextBatchFile)
        assertFalse(gate.isCurrent(session))
        assertFalse(gate.isCurrent(firstSave))
        assertNull(persistedScope)
        assertTrue(closed)
        assertNull(gate.activate("endpoint|user-7", staleLoginAttempt))

        val restoreAttempt = gate.captureActivationAttempt()
        assertNull(gate.activate("endpoint|user-7", restoreAttempt))
        val relogin = gate.activateAfterAuthentication("endpoint|user-7", gate.captureActivationAttempt())
            ?: error("A new successful login should reopen media access")
        assertNotNull(relogin)
        assertTrue(gate.isCurrent(relogin))
        assertFalse(gate.isCurrent(firstSave))
        assertFalse(closed)
    }

    @Test
    fun existingCredentialsCannotReopenAfterCloseEvenWhenValidationStartsLater() {
        val scope = "endpoint|legacy-user"
        val gate = ScopedMediaSessionGate()
        val validationStartedBeforeClose = gate.captureActivationAttempt()

        assertTrue(gate.close(scope))

        val backgroundValidationStartedAfterClose = gate.captureActivationAttempt()
        assertNull(gate.activate(scope, validationStartedBeforeClose))
        assertNull(gate.activate(scope, backgroundValidationStartedAfterClose))
    }

    @Test
    fun validLegacyRestoreCanActivateUntilARealCloseOccurs() {
        val gate = ScopedMediaSessionGate()
        val restored = gate.activate("endpoint|legacy-user", gate.captureActivationAttempt())

        assertNotNull(restored)
        assertTrue(gate.close("endpoint|legacy-user"))
        assertNull(gate.activate("endpoint|legacy-user", gate.captureActivationAttempt()))
    }

    @Test
    fun closeWithoutAnActiveScopeInvalidatesPendingRestoreAndRequiresAuthentication() {
        val scope = "endpoint|user-11"
        val gate = ScopedMediaSessionGate()
        val pendingRestore = gate.captureActivationAttempt()

        assertTrue(gate.close(scope))
        assertNull(gate.activate(scope, pendingRestore))
        assertNull(gate.activate(scope, gate.captureActivationAttempt()))
        assertNotNull(gate.activateAfterAuthentication(scope, gate.captureActivationAttempt()))
    }

    @Test
    fun persistedCloseDoesNotRestoreAnOldScopeAfterProcessRestart() {
        val gate = ScopedMediaSessionGate(
            restoredScopeId = "endpoint|user-12",
            closedUntilAuthentication = true,
        )

        assertNull(gate.capture("endpoint|user-12"))
        assertNull(gate.activate("endpoint|user-12", gate.captureActivationAttempt()))
    }

    @Test
    fun successfulSameScopeReauthenticationInvalidatesOldWork() {
        val scope = "endpoint|same-user"
        val gate = ScopedMediaSessionGate()
        val oldSession = gate.activate(scope)

        val newSession = gate.activateAfterAuthentication(scope, gate.captureActivationAttempt())

        assertNotNull(newSession)
        assertFalse(gate.isCurrent(oldSession))
        assertTrue(gate.isCurrent(requireNotNull(newSession)))
    }

    @Test
    fun staleSessionCannotIssueAnotherUriGrantAfterSameScopeReauthentication() {
        val scope = "endpoint|share-user"
        val gate = ScopedMediaSessionGate()
        val oldSession = gate.activate(scope)
        gate.close(scope)
        val newSession = requireNotNull(
            gate.activateAfterAuthentication(scope, gate.captureActivationAttempt()),
        )

        assertNull(gate.withCurrent(oldSession) { "stale-uri" })
        assertEquals("new-uri", gate.withCurrent(newSession) { "new-uri" })
    }

    @Test
    fun scopesRemainIsolatedWhenAnotherScopeIsActivated() {
        val gate = ScopedMediaSessionGate()
        val first = gate.activate("endpoint-a|user-4")
        gate.activate("endpoint-b|user-4")

        assertFalse(gate.isCurrent(first))
        assertNull(gate.capture("endpoint-a|user-4"))
        assertNotNull(gate.capture("endpoint-b|user-4"))
    }

    @Test
    fun logoutDuringShareCopyPreventsPublicationAndUriGrant() {
        val gate = ScopedMediaSessionGate()
        val token = gate.activate("endpoint|user-9")
        val directory = Files.createTempDirectory("media-share-race").toFile()
        val temporary = File(directory, ".share-pending.part").apply { writeText("copy") }
        val target = File(directory, "share_ready.pdf")

        gate.close("endpoint|user-9")
        val published = gate.withCurrent(token) { temporary.renameTo(target) }
        val uriGranted = gate.withCurrent(token) { true }

        assertNull(published)
        assertNull(uriGranted)
        assertFalse(target.exists())
        assertTrue(temporary.isFile)
    }

    @Test
    fun attachmentCacheKeysIncludeEndpointAndUserScope() {
        val first = MediaSessionGate.attachmentCacheKey("endpoint-a|user-1", "reused-id")
        val second = MediaSessionGate.attachmentCacheKey("endpoint-b|user-1", "reused-id")

        assertFalse(first == second)
        assertTrue(first.endsWith(":reused-id"))
        assertTrue(second.endsWith(":reused-id"))
    }
}
