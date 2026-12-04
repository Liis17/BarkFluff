package com.barkfluff.client.security

internal object DeferredCreateTeardown {
    fun run(
        isDeferredCreate: () -> Boolean,
        superOnDestroy: () -> Unit,
        cleanup: () -> Unit,
    ) {
        val wasDeferredCreate = isDeferredCreate()
        superOnDestroy()
        if (wasDeferredCreate) return
        cleanup()
    }
}
