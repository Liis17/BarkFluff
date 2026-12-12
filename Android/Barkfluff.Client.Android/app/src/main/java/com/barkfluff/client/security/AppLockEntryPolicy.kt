package com.barkfluff.client.security

internal enum class AppLockEntryPoint {
    PROTECTED_SCREEN,
    CHAT,
    NOTIFICATION_OPEN,
    NOTIFICATION_REPLY,
    NOTIFICATION_MARK_AS_READ,
    DEEP_LINK,
    WIDGET,
    SHARE,
    PUBLIC_SCREEN,
    CALL_UI,
    CALL_ACTION,
}

internal object AppLockEntryPolicy {
    fun requiresUnlock(locked: Boolean, entryPoint: AppLockEntryPoint): Boolean = locked && when (entryPoint) {
        AppLockEntryPoint.PUBLIC_SCREEN, AppLockEntryPoint.CALL_UI, AppLockEntryPoint.CALL_ACTION -> false
        else -> true
    }
}
