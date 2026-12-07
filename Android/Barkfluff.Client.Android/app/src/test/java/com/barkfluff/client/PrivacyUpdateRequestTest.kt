package com.barkfluff.client

import barkfluff.users.UsersApiOuterClass.PrivacySettings
import barkfluff.users.UsersApiOuterClass.ProfileFieldVisibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyUpdateRequestTest {

    private val base = PrivacySettings.newBuilder()
        .setSearchVisible(true)
        .setGroupInvitePermission(ProfileFieldVisibility.ALL)
        .setPrivateChatPermission(ProfileFieldVisibility.ALL)
        .setSecretChatPermission(ProfileFieldVisibility.FRIENDS)
        .build()

    @Test
    fun changedPermissionIsSentAndUnchangedPermissionsAreLeftOut() {
        val updated = base.toBuilder().setSecretChatPermission(ProfileFieldVisibility.NONE).build()

        val request = privacyUpdateRequest(base, updated)

        assertEquals(ProfileFieldVisibility.NONE, request.secretChatPermission)
        assertTrue(request.hasSecretChatPermission())
        assertFalse(request.hasGroupInvitePermission())
        assertFalse(request.hasPrivateChatPermission())
    }

    @Test
    fun ordinarySwitchDoesNotCarryAnyPermission() {
        val updated = base.toBuilder().setSearchVisible(false).build()

        val request = privacyUpdateRequest(base, updated)

        assertFalse(request.searchVisible)
        assertFalse(request.hasGroupInvitePermission())
        assertFalse(request.hasPrivateChatPermission())
        assertFalse(request.hasSecretChatPermission())
    }
}
