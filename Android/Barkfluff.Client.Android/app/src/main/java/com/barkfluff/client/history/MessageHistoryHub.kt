package com.barkfluff.client.history

import barkfluff.shared.Shared
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.grpc.GrpcApiTransport
import com.barkfluff.client.grpc.RealtimeService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Сессия истории активного аккаунта: координатор, кеш и сетевой адаптер, общие для всех экранов. */
class MessageHistorySession internal constructor(
    val cacheScope: CacheScope,
    val coordinator: MessageHistorySyncCoordinator,
    val store: MessageHistoryStore,
    val remote: MessageHistoryRemote,
)

/**
 * Один координатор синхронизации истории на активный аккаунт. Смена аккаунта останавливает прежний
 * координатор без очистки; выход вызывает [stopAndPurge] для своего аккаунта до удаления кеша.
 *
 * Realtime-события обычных и приватных чатов здесь превращаются в инвалидацию: кеш не получает контент
 * из live-событий, а только пересверяется от сохранённого anchor (см. [historyInvalidation]).
 */
@Singleton
class MessageHistoryHub @Inject constructor(
    private val transport: GrpcApiTransport,
    private val cache: ChatCacheRepository,
    private val realtime: RealtimeService,
    private val scope: CoroutineScope,
) {
    private val lock = Mutex()
    private var active: MessageHistorySession? = null

    /** Следит за текущим аккаунтом и держит координатор только для него; подписан на realtime. */
    fun start() {
        scope.launch {
            cache.observeCurrentScope().distinctUntilChanged().collect { switchTo(it) }
        }
        scope.launch {
            realtimeInvalidations().collect { invalidation ->
                invalidate(invalidation.chat, invalidation.revision)
            }
        }
    }

    /** Сессия аккаунта или null, если аккаунт не активен или история по нему не поддерживается. */
    suspend fun sessionFor(cacheScope: CacheScope): MessageHistorySession? =
        lock.withLock { active?.takeIf { it.cacheScope == cacheScope } }

    /**
     * Инвалидация чата активного аккаунта: отправка сообщения (ревизия неизвестна, [revision] = 0) или
     * realtime-событие с ревизией. Событие, уже отражённое в кеше, не запускает синхронизацию.
     */
    suspend fun invalidate(chat: HistoryChatKey, revision: Long = 0L) {
        val session = lock.withLock { active } ?: return
        session.coordinator.invalidateRevision(chat, revision)
    }

    /** Выход: останавливает синхронизацию и очищает историю только этого аккаунта. */
    suspend fun stopAndPurge(cacheScope: CacheScope) {
        lock.withLock {
            val current = active?.takeIf { it.cacheScope == cacheScope } ?: return
            active = null
            current.coordinator.stopAndPurge()
        }
    }

    private suspend fun switchTo(next: CacheScope?) {
        lock.withLock {
            val current = active
            if (current?.cacheScope == next) return
            current?.coordinator?.stop()
            active = null
            if (next == null) return
            active = createSession(next).also { it.coordinator.start() }
        }
    }

    private fun createSession(cacheScope: CacheScope): MessageHistorySession {
        val store = cache.messageHistoryStore(cacheScope)
        val remote = GrpcMessageHistoryRemote(transport)
        val coordinator = MessageHistorySyncCoordinator(
            engine = MessageHistorySyncEngine(store, remote),
            store = store,
            catalog = { historyChatKeys(cache.readChatList(cacheScope)?.chats.orEmpty()) },
            scope = scope,
        )
        return MessageHistorySession(cacheScope, coordinator, store, remote)
    }

    private fun realtimeInvalidations(): Flow<HistoryInvalidation> = merge(
        realtime.newMessages.map { it.historyInvalidation() },
        realtime.messageEdited.map { it.historyInvalidation() },
        realtime.messageDeleted.map { it.historyInvalidation() },
        realtime.privateMessages.map { it.historyInvalidation() },
        realtime.privateMessageEdits.map { it.historyInvalidation() },
        realtime.privateMessageDeletes.map { it.historyInvalidation() },
    )
}

/** Каталог синхронизации: обычные и приватные чаты. Секретные чаты в серверной истории не синхронизируются. */
internal fun historyChatKeys(chats: List<ChatSummary>): List<HistoryChatKey> =
    chats.mapNotNull { chat ->
        when (chat.chatType) {
            Shared.ChatType.CHAT_TYPE_REGULAR, Shared.ChatType.CHAT_TYPE_PRIVATE -> HistoryChatKey(chat.id, chat.chatType)
            else -> null
        }
    }
