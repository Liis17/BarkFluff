package com.barkfluff.client

import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.search.SearchChat

/**
 * Собеседники личных чатов в порядке списка чатов: кандидаты в участники группы, которых
 * экран создания группы показывает до поиска. Группы, Избранное и закрытые аккаунты пропускаются.
 */
internal fun recentChatPeerIds(chats: List<SearchChat>, currentUserId: Long, limit: Int): List<Long> =
    chats.asSequence()
        .filter { !it.chat.isGroupChat && it.accountStatus == AccountStatus.ACTIVE }
        .map { it.otherUserId }
        .filter { it > 0L && it != currentUserId }
        .distinct()
        .take(limit)
        .toList()

/** В группу добавляются только активные аккаунты людей: ботов и самого пользователя нет в списке. */
internal fun UserProfile.canJoinGroup(currentUserId: Long): Boolean =
    !isBot && userId != currentUserId && accountStatus == AccountStatus.ACTIVE
