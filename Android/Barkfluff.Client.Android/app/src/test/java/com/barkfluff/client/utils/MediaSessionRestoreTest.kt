package com.barkfluff.client.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSessionRestoreTest {
    @Test
    fun restoredIdentityMustMatchTheStoredUserAndEndpoint() {
        assertTrue(matchesStoredMediaSession("node-a|user-8", "node-a|user-8", 8L, 8L))
        assertFalse(matchesStoredMediaSession("node-a|user-8", "node-a|user-8", 8L, 9L))
        assertFalse(matchesStoredMediaSession("node-a|user-8", "node-b|user-8", 8L, 8L))
        assertFalse(matchesStoredMediaSession(null, null, 0L, 8L))
    }
}
