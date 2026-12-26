package com.barkfluff.client.notifications

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationCardTest {
    private fun message(id: Long, chat: String = "chat") =
        RegularNotificationInput("scope", chat, id, 7, "Ada", "Room", true, id * 1000, "original")

    private fun card(id: Long = 1, chat: String = "chat") =
        NotificationCard("scope", chat).append(message(id, chat), 1, 100, true)

    @Test
    fun exactReadsCoverIdsOutsideTheBoundedHistoryAfterRestart() {
        val original = (2L..40).fold(card()) { card, id -> card.append(message(id), id, 100, false) }
        val restored = NotificationCard.restore(original.entity(), original.ids.values.toList())
        assertEquals(40, restored.incomingCount)
        assertEquals((16L..40).toList(), restored.history.map { it.input.messageId })
        val read = restored.remove(setOf(3, 40), 300)
        assertEquals(38, read.incomingCount)
        assertEquals(40L, read.cutoff)
        assertTrue(39L in read.ids)
        assertFalse(3L in read.ids)
        assertFalse(40L in read.ids)
        assertFalse(read.remove(read.ids.keys, 300).visible)
    }

    @Test
    fun lateSwipeAndOpenDoNotDropLowerIdsDeliveredAfterTap() {
        val first = card(100)
        val second = first.append(message(8), 2, 200, false)
        val updated = second.update(message(8).copy(senderName = "stale"), false)
        assertEquals(2L, updated.generation)
        assertEquals(100L, updated.cutoff)
        assertEquals(updated, updated.dismiss(0, 100, 300))
        val left = updated.dismiss(first.generation, first.cutoff, 300)
        assertEquals(setOf(8L), left.ids.keys)
        assertEquals(listOf(8L), left.history.map { it.input.messageId })
        assertEquals(left, left.dismiss(first.generation, first.cutoff, 300))
    }

    @Test
    fun editsBeforeArrivalSurviveSerializationAndOlderEnrichmentCannotUndoShorterEdit() {
        val first = message(12).copy(fileId = "old", historyRevision = 4)
        val edited = first.copy(text = "a", historyRevision = 6, editedAtMillis = 123, fileId = "new")
        val deferred = JSONObject(edited.json().toString()).input("scope", "chat")
        val accepted = first.merge(deferred, edit = true)
        assertEquals(edited, accepted)
        val stale = first.copy(editedAtMillis = 999, text = "longer but older")
        assertEquals(edited, accepted.merge(stale, edit = false))
        assertEquals(edited, accepted.merge(stale, edit = true))
        val later = edited.copy(editedAtMillis = 124, text = "")
        assertEquals(later, accepted.merge(later, edit = true))
        assertEquals(later, later.merge(edited, edit = false))
    }

    @Test
    fun hideUsesSentTimeAndGuardsExpireWithinTheSameScopeOnly() {
        val state = card().copy(hiddenAt = 10_000, expiresAt = 42)
        assertFalse(state.accepts(message(10), 41))
        assertTrue(state.accepts(message(11), 41))
        assertTrue(state.accepts(message(10), 42))
        assertFalse(state.accepts(message(11).copy(scopeId = "another"), 41))
        assertFalse(state.accepts(message(11, "another-chat"), 41))
    }

    @Test
    fun repeatedHideKeepsItsExpiryAndCanBeReappliedAfterExpiration() {
        val initial = card().append(message(3).copy(fileId = "new"), 2, 100, false)
        val hidden = initial.hideThrough(2_000, 200)
        assertEquals(setOf(3L), hidden.ids.keys)
        assertSame(initial.attachment, hidden.attachment)
        assertSame(hidden, hidden.hideThrough(2_000, 201))
        assertSame(hidden, hidden.hideThrough(1_000, hidden.expiresAt - 1))
        val expired = hidden.copy(readThrough = 7)
        assertTrue(expired.accepts(message(2), expired.expiresAt))
        val late = expired.append(message(2), 3, expired.expiresAt, false)
        val renewed = late.hideThrough(2_000, expired.expiresAt)
        assertEquals(setOf(3L), renewed.ids.keys)
        assertFalse(renewed.accepts(message(2), expired.expiresAt))
        assertTrue(renewed.accepts(message(4), expired.expiresAt))
        assertFalse(renewed.hideThrough(3_000, expired.expiresAt + 1).visible)
    }

    @Test
    fun summaryAndBadgeCountOnlyIncomingMessagesAndFollowGroupTransitions() {
        val a = card().append(message(2), 2, 200, false).reply("operation", "own", "queued", false, 300)
        val b = card(9, "other")
        assertFalse(NotificationGroup.from(emptyList()).grouped)
        assertFalse(NotificationGroup.from(listOf(a)).grouped)
        val group = NotificationGroup.from(listOf(a, b))
        assertTrue(group.grouped)
        assertEquals(3, group.count)
        assertEquals(2, group.chats)
        val own = a.remove(a.ids.keys, 500)
        assertTrue(own.visible)
        assertEquals(0, own.incomingCount)
        assertFalse(NotificationGroup.from(listOf(own, b)).grouped)
        val newer = b.append(message(10, "other"), 3, 400, false)
        assertEquals(setOf(10L), newer.dismiss(group.generation, Long.MAX_VALUE, 500).ids.keys)
    }

    @Test
    fun onlyNewMessagesCanStartAnotherFiveSecondAlertWindow() {
        val first = card()
        val silent = first.append(message(2), 2, 200, false)
        assertFalse(shouldAlert(silent.lastAlert, 5_099))
        assertTrue(shouldAlert(silent.lastAlert, 5_100))
        assertTrue(shouldAlert(NotificationCard("scope", "another").lastAlert, 200))
        val duplicate = silent.append(message(2), 3, 5_100, true)
        assertEquals(silent, duplicate)
        assertEquals(100L, duplicate.dismiss(2, 2, 300).lastAlert)
    }

    @Test
    fun realtimeBudgetIncludesActivityCheckAndQueueDelay() = runTest {
        val clock = { currentTime }
        delay(100)
        waitForRealtime(0, clock) { delay(150); true }
        assertEquals(3_000L, currentTime)
        waitForRealtime(currentTime, clock) { awaitCancellation() }
        assertEquals(4_000L, currentTime)
        waitForRealtime(currentTime, clock) { throw IllegalStateException("offline") }
        assertEquals(5_000L, currentTime)
        var displayed = false
        val timer = launch {
            waitForRealtime(currentTime, clock) { true }
            displayed = true
        }
        advanceTimeBy(1_500)
        timer.cancel()
        advanceTimeBy(2_000)
        assertFalse(displayed)
    }
}
