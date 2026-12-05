package com.barkfluff.client.history

import barkfluff.messages.MessagesApiOuterClass
import barkfluff.shared.Shared
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.grpc.GrpcApiTransport
import com.barkfluff.client.grpc.RealtimeService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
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
        scope.launch {
            realtimeChatListChanges().collect { catalogChanged() }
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

    /** Изменение списка чатов (чат скрыт, приватный чат принят): каталог перечитывается координатором. */
    suspend fun catalogChanged() {
        val session = lock.withLock { active } ?: return
        session.coordinator.catalogChanged()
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
            catalog = { readHistoryCatalog { offset, size -> transport.getChatsPage(offset, size) } },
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

    /** Скрытие чата убирает его из списка; принятие приватного приглашения добавляет чат в каталог. */
    private fun realtimeChatListChanges(): Flow<Unit> = merge(
        realtime.chatHidden.map { },
        realtime.privateChatInviteResolutions.filter { it.accepted }.map { },
    )
}

private const val HISTORY_CATALOG_PAGE_SIZE = 50

/**
 * Каталог синхронизации из ListChats, страница за страницей, как в вебе: не зависит от пагинации списка чатов
 * в UI и от кеша. Ошибка страницы бросает исключение, а не даёт пустой каталог: координатор тогда не очищает историю.
 */
internal suspend fun readHistoryCatalog(
    fetchPage: suspend (offset: Int, size: Int) -> Result<GrpcApiTransport.ChatPage>,
): List<HistoryChatKey> {
    val chats = mutableListOf<GrpcApiTransport.ChatData>()
    while (true) {
        val page = fetchPage(chats.size, HISTORY_CATALOG_PAGE_SIZE).getOrThrow()
        chats += page.chats
        if (page.chats.isEmpty() || chats.size >= page.totalCount) break
    }
    return historyChatKeys(chats)
}

/**
 * Чаты каталога: обычные и принятые приватные (как в вебе). Секретные и непринятые приватные чаты в серверную
 * историю не входят. Федеративный чат с неактивным статусом сервер не отдаёт (UNAVAILABLE), поэтому в каталог не попадает.
 */
internal fun historyChatKeys(chats: List<GrpcApiTransport.ChatData>): List<HistoryChatKey> =
    chats.mapNotNull { chat ->
        val syncable = when (chat.chatType) {
            Shared.ChatType.CHAT_TYPE_REGULAR -> true
            Shared.ChatType.CHAT_TYPE_PRIVATE ->
                chat.privateInviteState == Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED
            else -> false
        } && (!chat.isFederated || chat.federatedStatus == FEDERATED_ACTIVE)
        if (syncable) HistoryChatKey(chat.id, chat.chatType) else null
    }

/** Числовое значение FEDERATED_CHAT_STATUS_ACTIVE: ChatData хранит статус как число, как и сервер в поле Chat. */
private val FEDERATED_ACTIVE = MessagesApiOuterClass.FederatedChatStatus.FEDERATED_CHAT_STATUS_ACTIVE.number
