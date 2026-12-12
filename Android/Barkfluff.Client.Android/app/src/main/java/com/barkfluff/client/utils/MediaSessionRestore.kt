package com.barkfluff.client.utils

/** A restored credential may activate media access only for its stored endpoint and user. */
internal fun matchesStoredMediaSession(
    expectedScopeId: String?,
    currentScopeId: String?,
    storedUserId: Long,
    responseUserId: Long,
): Boolean = expectedScopeId != null && expectedScopeId == currentScopeId &&
    storedUserId > 0L && storedUserId == responseUserId
