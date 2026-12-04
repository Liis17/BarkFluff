package com.barkfluff.client.security

import org.junit.Test

class DeferredCreateTeardownTest {
    @Test
    fun `super destruction clearing deferred marker does not run uninitialized cleanup`() {
        var deferred = true
        lateinit var adapter: Any

        DeferredCreateTeardown.run(
            isDeferredCreate = { deferred },
            superOnDestroy = { deferred = false },
            cleanup = { adapter.hashCode() },
        )
    }
}
