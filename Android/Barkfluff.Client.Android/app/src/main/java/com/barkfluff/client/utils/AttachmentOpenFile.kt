package com.barkfluff.client.utils

import java.io.File

/** A file selected for opening, bound to the endpoint, user, and authenticated session that found it. */
class AttachmentOpenFile internal constructor(
    val cacheKey: String,
    val file: File,
    val sessionToken: MediaSessionToken,
) {
    fun isCurrent(): Boolean = FileCache.isValidOpenFile(cacheKey, file, sessionToken.scopeId, sessionToken)

    companion object {
        fun capture(cacheKey: String, scopeId: String? = FileCache.currentScopeId()): AttachmentOpenFile? {
            val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
            val session = MediaSessionGate.capture(scope) ?: return null
            val file = FileCache.getFile(cacheKey, scope) ?: FileCache.getTransientFile(cacheKey, scope) ?: return null
            return AttachmentOpenFile(cacheKey, file, session).takeIf(AttachmentOpenFile::isCurrent)
        }
    }
}
