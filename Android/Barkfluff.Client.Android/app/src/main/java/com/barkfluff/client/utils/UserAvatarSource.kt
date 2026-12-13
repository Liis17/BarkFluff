package com.barkfluff.client.utils

import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserProfile

/**
 * Источник аватара пользователя для AvatarLoader. Первым идёт id полного файла: Files выдаёт
 * временную ссылку только для записей UploadedFiles, а у превью собственной записи нет, поэтому
 * id превью по GetTempDownloadUrl не разрешается. Прямые ссылки на превью и файл — запасной путь.
 */
internal fun UserProfile.avatarSource(): String? {
    if (accountStatus != AccountStatus.ACTIVE) return null

    return profilePictureFileId.takeUnless { it.isBlank() || it.isAvatarUrl() }
        ?: profilePicturePreviewUrl.takeIf(String::isNotBlank)
        ?: profilePictureUrl.takeIf(String::isNotBlank)
        ?: profilePictureFileId.takeIf(String::isNotBlank)
        ?: profilePicturePreviewFileId.takeIf(String::isNotBlank)
}

internal fun String.isAvatarUrl(): Boolean =
    startsWith("http://", ignoreCase = true) || startsWith("https://", ignoreCase = true)
