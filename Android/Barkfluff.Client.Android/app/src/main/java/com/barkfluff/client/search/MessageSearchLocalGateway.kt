package com.barkfluff.client.search

import android.content.Context
import android.content.SharedPreferences
import barkfluff.shared.Shared
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.foldMessageSearchCase
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.model.MessageSearchAuthor
import com.barkfluff.client.domain.model.MessageSearchCursor
import com.barkfluff.client.domain.model.MessageSearchHit
import com.barkfluff.client.domain.model.MessageSearchPage
import com.barkfluff.client.domain.model.MessageSearchQuery
import com.barkfluff.client.domain.model.SearchAttachmentPresence
import com.barkfluff.client.repository.PrivateChatRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.PriorityQueue
import javax.inject.Inject

data class LocalMessageSearchResult(
    val page: MessageSearchPage,
    val isIndexing: Boolean,
    val privateKeyEpochs: Map<String, Long> = emptyMap(),
    val messageRevision: Long = 0L,
)

interface MessageSearchLocalGateway {
    fun currentScope(): CacheScope?
    fun observeScopeChanges(): Flow<CacheScope?>
    val privateKeyChanges: Flow<Unit>
    val messageChanges: Flow<CacheScope>
    suspend fun search(scope: CacheScope, query: MessageSearchQuery): LocalMessageSearchResult
    fun isCurrent(scope: CacheScope, result: LocalMessageSearchResult): Boolean = currentScope() == scope
    fun currentResult(scope: CacheScope, result: LocalMessageSearchResult): LocalMessageSearchResult? =
        result.takeIf { isCurrent(scope, it) }
    fun isPrivateHitCurrent(scope: CacheScope, hit: MessageSearchHit): Boolean = currentScope() == scope
    suspend fun backfill(scope: CacheScope): Int
    fun release()
}

class RoomMessageSearchLocalGateway @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cache: ChatCacheRepository,
    private val privateChats: PrivateChatRepository,
    private val applicationScope: CoroutineScope,
) : MessageSearchLocalGateway {
    private val _privateKeyChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val privateKeyChanges = _privateKeyChanges.asSharedFlow()
    override val messageChanges = cache.messageSearchMutations.mapNotNull { it?.scope }
    private val keyWatchers = mutableMapOf<String, Job>()
    private var watchedScopeId: String? = null

    override fun currentScope(): CacheScope? = CacheScope.from(GlobalParam(context))

    override fun observeScopeChanges(): Flow<CacheScope?> = callbackFlow {
        val global = GlobalParam(context)
        var previous = CacheScope.from(global)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            val current = CacheScope.from(global)
            if (current != previous) {
                previous = current
                trySend(current)
            }
        }
        global.sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { global.sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    override suspend fun search(scope: CacheScope, query: MessageSearchQuery): LocalMessageSearchResult =
        withContext(Dispatchers.Default) {
            if (currentScope() != scope) return@withContext emptyResult()
            val messageRevision = cache.messageSearchRevision(scope)
            cache.backfillSearchIndex(scope, INDEX_BATCH_SIZE)
            val isIndexing = cache.hasUnindexedSearchMessages(scope)
            // Поиск внутри чата идёт только по обычным чатам: приватные не обходим и не расшифровываем.
            val cached = if (query.chatId.isEmpty()) cache.readChatList(scope) else null
            val pageSize = query.pageSize.coerceIn(1, MAX_PAGE_SIZE)
            val candidateLimit = pageSize + 1
            val regularHits = cache.searchRegularMessages(scope, query, candidateLimit)
            val totalCount = when {
                query.chatId.isEmpty() || query.cursor != null -> null
                regularHits.size <= pageSize -> regularHits.size
                else -> cache.countRegularMessages(scope, query)
            }
            if (currentScope() != scope) return@withContext emptyResult()

            val global = GlobalParam(context)
            val privateChatsInCache = cached?.chats.orEmpty().filter {
                it.chatType == Shared.ChatType.CHAT_TYPE_PRIVATE &&
                    it.privateInviteState == Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED
            }
            watchPrivateKeys(scope, privateChatsInCache.map { it.id })
            val privateHitQueue = PriorityQueue<MessageSearchHit>(candidateLimit + 1, MESSAGE_ORDER.reversed())
            val privateKeyEpochs = mutableMapOf<String, Long>()
            var privateKeyChangedDuringScan = false
            for (chat in privateChatsInCache) {
                if (currentScope() != scope) return@withContext emptyResult()
                val epoch = privateChats.activeSearchKeyEpoch(chat.id) ?: continue
                privateKeyEpochs[chat.id] = epoch
                val display = cached?.displays?.get(chat.id)
                val title = display?.title?.takeIf(String::isNotBlank) ?: chat.title
                val otherUserId = display?.otherUserId?.takeIf { it > 0L }
                    ?: chat.memberIds.firstOrNull { it != global.userId } ?: 0L
                val peerName = title
                var beforeMessageId: Long? = null
                while (currentScope() == scope && privateChats.isSearchKeyCurrent(chat.id, epoch)) {
                    val page = cache.cachedPrivateMessagesPage(scope, chat.id, beforeMessageId, PRIVATE_SCAN_PAGE_SIZE)
                    for (message in page.messages) {
                        if (!matchesPrivateFilters(message, query)) continue
                        if (!isAfterCursor(
                                message.sentAt.seconds,
                                message.sentAt.nanos,
                                message.id,
                                chat.id,
                                isPrivate = true,
                                cursor = query.cursor,
                            )) continue
                        val plaintext = privateChats.decryptSearchMessage(chat.id, message, epoch) ?: continue
                        if (!matchesText(plaintext, query.text)) continue
                        val authorName = if (message.senderId == global.userId) currentUserName(global) else peerName
                        val hit = MessageSearchHit(
                            messageId = message.id,
                            chatId = chat.id,
                            chatTitle = title,
                            isGroupChat = chat.isGroupChat,
                            chatPictureFileId = chat.picturePreviewFileId.ifBlank { chat.pictureFileId },
                            otherUserId = otherUserId,
                            author = MessageSearchAuthor(message.senderId, name = authorName),
                            sentAtMillis = message.sentAt.seconds * 1000L + message.sentAt.nanos / 1_000_000L,
                            text = plaintext,
                            attachmentTypes = emptySet(),
                            sentAtSeconds = message.sentAt.seconds,
                            sentAtNanos = message.sentAt.nanos,
                            isPrivateChat = true,
                            privateInviteStateNumber = chat.privateInviteState.number,
                            privateInviterUserId = chat.privateInviterUserId,
                            privateKeyEpoch = epoch,
                        )
                        addCandidate(privateHitQueue, hit, candidateLimit)
                    }
                    beforeMessageId = page.nextBeforeMessageId ?: break
                }
                if (!privateChats.isSearchKeyCurrent(chat.id, epoch)) {
                    privateKeyChangedDuringScan = true
                    privateKeyEpochs.remove(chat.id)
                }
            }
            if (currentScope() != scope) return@withContext emptyResult()

            val validPrivateHits = privateHitQueue.toList().filter { hit ->
                val epoch = hit.privateKeyEpoch
                val valid = epoch != null && privateChats.isSearchKeyCurrent(hit.chatId, epoch)
                if (!valid) privateKeyChangedDuringScan = true
                valid
            }
            if (privateKeyChangedDuringScan) _privateKeyChanges.tryEmit(Unit)

            val ordered = (regularHits + validPrivateHits)
                .distinctBy { Triple(it.isPrivateChat, it.chatId, it.messageId) }
                .sortedWith(MESSAGE_ORDER)
            val hits = ordered.take(pageSize)
            val nextCursor = if (ordered.size > pageSize) hits.lastOrNull()?.let {
                MessageSearchCursor(it.sentAtSeconds, it.sentAtNanos, it.messageId, it.chatId, it.isPrivateChat)
            } else null
            LocalMessageSearchResult(MessageSearchPage(hits, nextCursor, totalCount), isIndexing, privateKeyEpochs, messageRevision)
        }

    override fun isCurrent(scope: CacheScope, result: LocalMessageSearchResult): Boolean =
        currentScope() == scope && cache.messageSearchRevision(scope) == result.messageRevision

    override fun currentResult(scope: CacheScope, result: LocalMessageSearchResult): LocalMessageSearchResult? {
        if (!isCurrent(scope, result)) return null
        var privateKeyChanged = false
        val hits = result.page.hits.filter { hit ->
            if (!hit.isPrivateChat) return@filter true
            val epoch = hit.privateKeyEpoch
            val current = epoch != null && privateChats.isSearchKeyCurrent(hit.chatId, epoch)
            if (!current) privateKeyChanged = true
            current
        }
        if (privateKeyChanged) _privateKeyChanges.tryEmit(Unit)
        return result.copy(
            page = result.page.copy(
                hits = hits,
                nextCursor = if (privateKeyChanged) null else result.page.nextCursor,
            ),
            privateKeyEpochs = result.privateKeyEpochs.filter { (chatId, epoch) ->
                privateChats.isSearchKeyCurrent(chatId, epoch)
            },
        )
    }

    override fun isPrivateHitCurrent(scope: CacheScope, hit: MessageSearchHit): Boolean =
        currentScope() == scope && hit.isPrivateChat && hit.privateKeyEpoch?.let {
            privateChats.isSearchKeyCurrent(hit.chatId, it)
        } == true

    override suspend fun backfill(scope: CacheScope): Int = cache.backfillSearchIndex(scope, INDEX_BATCH_SIZE)

    override fun release() {
        synchronized(keyWatchers) {
            keyWatchers.values.forEach(Job::cancel)
            keyWatchers.clear()
            watchedScopeId = null
        }
    }

    private fun watchPrivateKeys(scope: CacheScope, chatIds: List<String>) {
        synchronized(keyWatchers) {
            if (watchedScopeId != scope.id) {
                keyWatchers.values.forEach(Job::cancel)
                keyWatchers.clear()
                watchedScopeId = scope.id
            }
            chatIds.forEach { chatId ->
                val key = "${scope.id}|$chatId"
                if (key !in keyWatchers) {
                    keyWatchers[key] = applicationScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        var first = true
                        privateChats.observeDraftKeyEpoch(chatId).collect {
                            if (first) first = false else _privateKeyChanges.tryEmit(Unit)
                        }
                    }
                }
            }
        }
    }

    private suspend fun matchesPrivateFilters(
        message: Shared.EncryptedMessage,
        query: MessageSearchQuery,
    ): Boolean {
        if (message.isDeleted) return false
        if (query.author?.userId?.let { it > 0L && message.senderId != it } == true) return false
        if (query.author?.let { it.userId <= 0L && it.userUuid.isNotBlank() } == true) return false
        if (query.sentFromSeconds?.let { message.sentAt.seconds < it } == true) return false
        if (query.sentBeforeSeconds?.let { message.sentAt.seconds >= it } == true) return false
        if (query.attachmentPresence == SearchAttachmentPresence.With || query.attachmentTypes.isNotEmpty()) return false
        return true
    }

    private fun addCandidate(
        queue: PriorityQueue<MessageSearchHit>,
        hit: MessageSearchHit,
        limit: Int,
    ) {
        if (queue.size < limit) {
            queue.add(hit)
        } else if (MESSAGE_ORDER.compare(hit, queue.peek()) < 0) {
            queue.poll()
            queue.add(hit)
        }
    }

    private fun matchesText(text: String, query: String): Boolean =
        query.isBlank() || text.foldMessageSearchCase().contains(query.trim().foldMessageSearchCase())

    private fun currentUserName(global: GlobalParam): String =
        listOf(global.firstName, global.lastName).filter(String::isNotBlank).joinToString(" ").ifBlank { global.userName }

    private fun isAfterCursor(
        seconds: Long,
        nanos: Int,
        messageId: Long,
        chatId: String,
        isPrivate: Boolean,
        cursor: MessageSearchCursor?,
    ): Boolean {
        if (cursor == null) return true
        if (seconds != cursor.sentAtSeconds) return seconds < cursor.sentAtSeconds
        if (nanos != cursor.sentAtNanos) return nanos < cursor.sentAtNanos
        if (messageId != cursor.messageId) return messageId < cursor.messageId
        if (isPrivate != cursor.isPrivateChat) return isPrivate
        return chatId < cursor.chatId
    }

    private fun emptyResult() = LocalMessageSearchResult(MessageSearchPage(emptyList(), null), false)

    private companion object {
        const val INDEX_BATCH_SIZE = 100
        const val PRIVATE_SCAN_PAGE_SIZE = 100
        const val MAX_PAGE_SIZE = 50
        val MESSAGE_ORDER = compareByDescending<MessageSearchHit> { it.sentAtSeconds }
            .thenByDescending { it.sentAtNanos }
            .thenByDescending { it.messageId }
            .thenBy { it.isPrivateChat }
            .thenByDescending { it.chatId }
    }
}
