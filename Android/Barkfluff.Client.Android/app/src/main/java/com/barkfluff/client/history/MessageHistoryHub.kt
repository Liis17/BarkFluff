package com.barkfluff.client.history

import barkfluff.shared.Shared
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.grpc.GrpcApiTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Один координатор синхронизации истории на активный аккаунт. Смена аккаунта останавливает прежний
 * координатор без очистки; выход вызывает [stopAndPurge] для своего аккаунта до удаления кеша.
 */
@Singleton
class MessageHistoryHub @Inject constructor(
    private val transport: GrpcApiTransport,
    private val cache: ChatCacheRepository,
    private val scope: CoroutineScope,
) {
    private val lock = Mutex()
    private var active: Pair<CacheScope, MessageHistorySyncCoordinator>? = null

    /** Следит за текущим аккаунтом и держит координатор только для него. */
    fun start() {
        scope.launch {
            cache.observeCurrentScope().distinctUntilChanged().collect { switchTo(it) }
        }
    }

    /** Координатор аккаунта или null, если аккаунт не активен. */
    suspend fun coordinatorFor(cacheScope: CacheScope): MessageHistorySyncCoordinator? =
        lock.withLock { active?.takeIf { it.first == cacheScope }?.second }

    /** Выход: останавливает синхронизацию и очищает историю только этого аккаунта. */
    suspend fun stopAndPurge(cacheScope: CacheScope) {
        lock.withLock {
            val current = active?.takeIf { it.first == cacheScope } ?: return
            active = null
            current.second.stopAndPurge()
        }
    }

    private suspend fun switchTo(next: CacheScope?) {
        lock.withLock {
            val current = active
            if (current?.first == next) return
            current?.second?.stop()
            active = null
            if (next == null) return
            active = next to createCoordinator(next).also { it.start() }
        }
    }

    private fun createCoordinator(cacheScope: CacheScope): MessageHistorySyncCoordinator {
        val store = cache.messageHistoryStore(cacheScope)
        return MessageHistorySyncCoordinator(
            engine = MessageHistorySyncEngine(store, GrpcMessageHistoryRemote(transport)),
            store = store,
            catalog = { historyChatKeys(cache.readChatList(cacheScope)?.chats.orEmpty()) },
            scope = scope,
        )
    }
}

/** Каталог синхронизации: обычные и приватные чаты. Секретные чаты в серверной истории не синхронизируются. */
internal fun historyChatKeys(chats: List<ChatSummary>): List<HistoryChatKey> =
    chats.mapNotNull { chat ->
        when (chat.chatType) {
            Shared.ChatType.CHAT_TYPE_REGULAR, Shared.ChatType.CHAT_TYPE_PRIVATE -> HistoryChatKey(chat.id, chat.chatType)
            else -> null
        }
    }
