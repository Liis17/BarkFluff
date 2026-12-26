package com.barkfluff.client.grpc

import barkfluff.updates.UpdatesApiOuterClass.MessageReadEvent
import com.barkfluff.client.data.NotificationOwner
import com.barkfluff.client.data.PushRegistration
import com.barkfluff.client.data.PushTrust
import com.barkfluff.client.data.notificationDismissal
import org.junit.Assert.*
import org.junit.Test

class NotificationRoutingTest {
    @Test fun onlyCurrentReadersOwnEventCanDismissAnExactMessage() {
        val event = MessageReadEvent.newBuilder().setChatId("chat").setMessageId(9).addNewReadBy(17).build()
        assertFalse(event.readByCurrentUser(7))
        assertTrue(event.readByCurrentUser(17))
        assertFalse(event.toBuilder().clearMessageId().build().readByCurrentUser(17))
    }

    @Test fun malformedExactListNeverFallsBackToWatermark() {
        val legacy = mapOf("message_id" to "99")
        assertEquals(setOf(99L), notificationDismissal(legacy).ids)
        assertTrue(notificationDismissal(legacy).reconcile)
        val exact = notificationDismissal(legacy + ("message_ids" to "2,9,2,23"))
        assertEquals(setOf(2L, 9L, 23L), exact.ids)
        assertFalse(exact.reconcile)
        for (invalid in listOf("", "0,-1,abc", "9223372036854775808")) {
            val result = notificationDismissal(legacy + ("message_ids" to invalid))
            assertTrue(result.ids.isEmpty())
            assertTrue(result.reconcile)
        }
    }

    @Test fun registrationIsStableUntilAccountNodeOrDeviceChanges() {
        val owner = NotificationOwner("node|7", 7, "device")
        val first = PushRegistration.bind(owner, null, null, false)
        val restored = PushRegistration.bind(owner, owner.registrationKey, first.id, false)
        assertEquals(first, restored)
        for (next in listOf(owner.copy(deviceId = "new"), owner.copy(scopeId = "other|7"),
                NotificationOwner("node|8", 8, "device"))) {
            val rotated = PushRegistration.bind(next, owner.registrationKey, first.id, false)
            assertNotEquals(first.id, rotated.id)
            assertTrue(rotated.verifyLegacy)
            assertEquals(PushTrust.REJECT, rotated.trust(mapOf("registration_id" to first.id)))
            assertEquals(PushTrust.VERIFY, rotated.trust(emptyMap()))
        }
        val afterLogout = PushRegistration.bind(owner, null, null, true)
        assertNotEquals(first.id, afterLogout.id)
        assertTrue(afterLogout.verifyLegacy)
    }

    @Test fun recipientMismatchAndPreviousRegistrationsAreRejectedEvenAfterReturningToSameUser() {
        val registration = PushRegistration(NotificationOwner("node|7", 7, "device"), "current", true)
        val target = mapOf("registration_id" to "current", "recipient_user_id" to "7")
        assertEquals(PushTrust.ACCEPT, registration.trust(target))
        assertEquals(PushTrust.REJECT, registration.trust(target + ("recipient_user_id" to "8")))
        assertEquals(PushTrust.REJECT, registration.trust(target + ("registration_id" to "old")))
        assertEquals(PushTrust.REJECT, registration.trust(mapOf("recipient_user_id" to "")))
        assertEquals(PushTrust.VERIFY, registration.trust(target - "registration_id"))
        assertEquals(PushTrust.VERIFY, registration.trust(emptyMap()))
        assertEquals(PushTrust.ACCEPT, registration.copy(verifyLegacy = false).trust(emptyMap()))
    }

    @Test fun directActionsAcceptUnsignedLegacyOnlyBeforeOwnerChange() {
        val owner = NotificationOwner("node|7", 7, "phone")
        val initial = PushRegistration.bind(owner, null, null, false)
        val next = PushRegistration.bind(owner.copy(scopeId = "next|7"), owner.registrationKey, initial.id, false)
        for (type in listOf("incoming_call", "dismiss_call", "private_chat_invite", "new_private_message", "new_secret_message")) {
            val data = mapOf("type" to type, "recipient_user_id" to "7")
            assertEquals(PushTrust.ACCEPT, initial.trust(data))
            assertEquals(PushTrust.REJECT, next.trust(data))
            assertEquals(PushTrust.REJECT, next.trust(data + ("registration_id" to initial.id)))
            assertEquals(PushTrust.ACCEPT, next.trust(data + ("registration_id" to next.id)))
        }
        assertEquals(PushTrust.VERIFY, next.trust(mapOf("type" to "new_message")))
    }

    @Test fun avatarCompletionRequiresBothOriginalScopeAndRegistration() {
        val owner = NotificationOwner("node|7", 7, "phone")
        val request = PushRegistration.bind(owner, null, null, false)
        assertTrue(request.isCurrent(owner, request.id))
        assertFalse(request.isCurrent(owner.copy(scopeId = "next|7"), request.id))
        assertFalse(request.isCurrent(owner, "after-relogin"))
        assertFalse(request.isCurrent(owner, null))
    }
}
