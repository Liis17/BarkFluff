package com.barkfluff.client.utils

import java.io.File

/** A file selected for opening, bound to the endpoint, user, and authenticated session that found it. */
class AttachmentOpenFile internal constructor(
    val fileId: String,
    val file: File,
    val sessionToken: MediaSessionToken,
) {
    fun isCurrent(): Boolean = FileCache.isValidOpenFile(fileId, file, sessionToken.scopeId, sessionToken)

    companion object {
        fun capture(fileId: String, scopeId: String? = FileCache.currentScopeId()): AttachmentOpenFile? {
            val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
            val session = MediaSessionGate.capture(scope) ?: return null
            val file = FileCache.getFile(fileId, scope) ?: FileCache.getTransientFile(fileId, scope) ?: return null
            return AttachmentOpenFile(fileId, file, session).takeIf(AttachmentOpenFile::isCurrent)
        }
    }
}
