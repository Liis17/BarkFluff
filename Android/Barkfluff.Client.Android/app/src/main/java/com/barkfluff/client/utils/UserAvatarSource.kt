package com.barkfluff.client.utils

import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserProfile

internal fun UserProfile.avatarSource(): String? {
    if (accountStatus != AccountStatus.ACTIVE) return null

    return profilePicturePreviewFileId.takeUnless { it.isBlank() || it.isAvatarUrl() }
        ?: profilePicturePreviewUrl.takeIf(String::isNotBlank)
        ?: profilePictureFileId.takeUnless { it.isBlank() || it.isAvatarUrl() }
        ?: profilePictureUrl.takeIf(String::isNotBlank)
        ?: profilePicturePreviewFileId.takeIf(String::isNotBlank)
        ?: profilePictureFileId.takeIf(String::isNotBlank)
}

internal fun String.isAvatarUrl(): Boolean =
    startsWith("http://", ignoreCase = true) || startsWith("https://", ignoreCase = true)
