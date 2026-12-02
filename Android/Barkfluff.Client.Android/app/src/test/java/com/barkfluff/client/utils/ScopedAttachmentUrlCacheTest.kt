package com.barkfluff.client.utils

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScopedAttachmentUrlCacheTest {
    @Test
    fun matching404RefreshesTheUrlOnceForItsSession() = runTest {
        val cache = ScopedAttachmentUrlCache()
        var fetches = 0
        cache.put("attachment:scope:file", "scope", 3L, "expired", { true }) {
            fetches++
            "fresh"
        }

        assertEquals("fresh", cache.refresh("attachment:scope:file", 3L, "expired"))
        assertEquals("fresh", cache.get("attachment:scope:file", "scope", 3L))
        assertEquals("fresh", cache.refresh("attachment:scope:file", 3L, "expired"))
        assertEquals(1, fetches)
    }

    @Test
    fun late404FromPreviousSameScopeSessionCannotRefreshNewEntry() = runTest {
        val cache = ScopedAttachmentUrlCache()
        var fetches = 0
        cache.put("attachment:scope:file", "scope", 9L, "new-session-url", { true }) {
            fetches++
            "incorrect-refresh"
        }

        assertNull(cache.refresh("attachment:scope:file", 8L, "new-session-url"))
        assertEquals("new-session-url", cache.get("attachment:scope:file", "scope", 9L))
        assertEquals(0, fetches)
    }

    @Test
    fun a404ForAnotherCachedUrlDoesNotInvalidateCurrentEntry() = runTest {
        val cache = ScopedAttachmentUrlCache()
        var fetches = 0
        cache.put("attachment:scope:file", "scope", 2L, "current", { true }) {
            fetches++
            "fresh"
        }

        assertEquals("current", cache.refresh("attachment:scope:file", 2L, "unrelated"))
        assertEquals("current", cache.get("attachment:scope:file", "scope", 2L))
        assertEquals(0, fetches)
    }
}
