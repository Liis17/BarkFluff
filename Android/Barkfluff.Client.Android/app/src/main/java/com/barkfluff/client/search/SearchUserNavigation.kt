package com.barkfluff.client.search

import android.content.Context
import android.content.Intent
import com.barkfluff.client.ChatActivity
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.utils.accountStatusLabel

internal suspend fun createSearchUserChatIntent(
    context: Context,
    gateway: UserDirectoryGateway,
    user: UserProfile,
): Result<Intent> = gateway.personChatId(user.userId).map { chatId ->
    val avatarSource = if (user.accountStatus != AccountStatus.ACTIVE) null else user.profilePicturePreviewFileId
        .ifBlank { user.profilePicturePreviewUrl }
        .ifBlank { user.profilePictureFileId }
        .ifBlank { user.profilePictureUrl }
        .ifBlank { null }
    Intent(context, ChatActivity::class.java).apply {
        putExtra("chat_id", chatId)
        putExtra("chat_title", searchUserDisplayName(context, user))
        putExtra("chat_avatar_file_id", avatarSource)
        putExtra("is_group_chat", false)
        putExtra("other_user_id", user.userId)
    }
}

internal fun searchUserDisplayName(context: Context, user: UserProfile): String =
    if (user.accountStatus != AccountStatus.ACTIVE) context.accountStatusLabel(user.accountStatus)
    else "${user.firstName} ${user.lastName}".trim().ifBlank { user.username }
