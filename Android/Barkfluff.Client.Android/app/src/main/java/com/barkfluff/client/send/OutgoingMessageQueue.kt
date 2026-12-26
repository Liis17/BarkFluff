package com.barkfluff.client.send

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Effects
import androidx.media3.transformer.Transformer
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import barkfluff.files.FilesApiOuterClass.UploadFileType
import com.barkfluff.client.R
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.OutgoingAttachmentKind
import com.barkfluff.client.cache.OutgoingAttachmentRecord
import com.barkfluff.client.cache.OutgoingFailureCategory
import com.barkfluff.client.cache.OutgoingMessageListRecord
import com.barkfluff.client.cache.OutgoingMessageRecord
import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.cache.PendingReadEnqueueResult
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.drafts.ComposerAttachmentStore
import com.barkfluff.client.grpc.TokenCoordinator
import com.barkfluff.client.grpc.TokenValidity
import com.barkfluff.client.grpc.AccountRestrictionErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode
import com.barkfluff.client.repository.ChatRepository
import com.barkfluff.client.repository.ChatRepository.UploadHttpException
import com.barkfluff.client.utils.ImageCompressor
import com.barkfluff.client.utils.ImageLoadHelper
import com.barkfluff.client.utils.VoiceWaveformCodec
import com.google.protobuf.ByteString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

typealias OperationId = String

internal fun OutgoingMessageRecord.voiceWaveforms(): Map<String, ByteString> = buildMap {
    for (attachment in attachments) {
        if (attachment.kind != OutgoingAttachmentKind.VOICE) continue
        val id = attachment.finalFileId?.takeIf(String::isNotBlank) ?: continue
        if (VoiceWaveformCodec.isValid(attachment.voiceWaveform)) put(id, attachment.voiceWaveform)
    }
}

/** UI-safe view of one durable outgoing operation. Paths point only into app-private storage. */
data class OutgoingMessageSnapshot(
    val operationId: OperationId,
    val chatId: String,
    val text: String,
    val replyToMessageId: Long,
    val createdAtMillis: Long,
    val draftGeneration: Long?,
    val state: OutgoingMessageState,
    val progress: Int,
    val previewPaths: List<String>,
    val attachments: List<OutgoingAttachmentUi>,
    val failureCategory: OutgoingFailureCategory?,
    val serverMessageId: Long
)

/** Compact, path-free model for the scope-wide outgoing screen. */
data class OutgoingMessageListItem(
    val operationId: OperationId,
    val chatId: String,
    val chatTitle: String,
    val text: String,
    val createdAtMillis: Long,
    val state: OutgoingMessageState,
    val progress: Int,
    val failureCategory: OutgoingFailureCategory?,
    val attachmentCount: Int,
    val firstAttachmentKind: OutgoingAttachmentKind?,
    val hasExistingFiles: Boolean,
)

/**
 * SQLCipher-backed source of truth for normal-chat sends. A message becomes user-visible only
 * after all input has been copied below noBackupFilesDir and its state has reached QUEUED.
 */
class OutgoingMessageQueue(
    private val context: Context,
    private val cache: ChatCacheRepository,
    private val chatRepository: ChatRepository,
    private val tokenCoordinator: TokenCoordinator,
    private val composerAttachmentStore: ComposerAttachmentStore? = null,
    private val sendMessageCall: suspend (
        String, String, List<String>, Long, String, barkfluff.shared.Shared.ReplyQuote?, Map<String, ByteString>,
    ) -> Result<barkfluff.shared.Shared.Message> = { chatId, text, fileIds, replyToMessageId, operationId, replyQuote, waveforms ->
        chatRepository.sendMessage(
            chatId, text, fileIds, replyToMessageId, clientOperationId = operationId,
            replyQuote = replyQuote, voiceWaveforms = waveforms,
        )
    },
    private val markChatReadRangeCall: suspend (String, Long) -> Result<Boolean> =
        { chatId, cutoff -> chatRepository.markChatAsReadUpTo(chatId, cutoff) },
    private val markExactReadCall: suspend (List<Long>) -> Result<Unit> =
        { ids -> chatRepository.markAsRead(ids) },
    private val notificationReplyStatusCall: ((String, String, String, String, String) -> Unit)? = null,
    private val removeNotificationReplyCall: ((String, String, String) -> Unit)? = null,
) {
    companion object {
        private const val LEASE_MILLIS = 10 * 60 * 1000L
        private const val SENT_RETENTION_MILLIS = 24 * 60 * 60 * 1000L
        private const val MAX_READ_CALLS_PER_ACTIVATION = 5
        private const val MAX_READ_BATCH_SIZE = 50
        private const val MESSAGE_NOT_FOUND_ERROR_CODE = "C0EEF1D9-BE99-4645-9EBD-95FF36A2BF45"
        private val PERMANENT_READ_ERROR_CODES = setOf(
            "604DD334-0484-4C6B-8113-354B9D2FDF2A", // NoAccessToChat
            "7506386A-8940-4F3B-87B8-315DD0A7AB08", // ChatNotFound
            "D0AC27C0-3381-401D-8EF4-E35610C372AB", // ChatTypeMismatch
            MESSAGE_NOT_FOUND_ERROR_CODE, // Invalid or missing cutoff anchor
        )
        private val drainMutex = Mutex()
        private val notificationReplyEnqueueMutex = Mutex()
        private val cancellationRequests = ConcurrentHashMap<String, Long>()
    }

    private val appContext = context.applicationContext
    private val workManager by lazy { WorkManager.getInstance(appContext) }
    private val inMemoryUploadProgress = ConcurrentHashMap<OperationId, LiveAttachmentProgress>()
    private val outgoingMediaDimensions = ConcurrentHashMap<String, MediaDimensions>()
    private val notificationReplyMutationLock = Any()

    suspend fun enqueue(request: SendJob): List<OperationId> {
        val stableOperationId = request.notificationReply?.operationId ?: return enqueueInternal(request)
        return notificationReplyEnqueueMutex.withLock {
            require(runCatching { UUID.fromString(stableOperationId).toString() == stableOperationId }.getOrDefault(false)) {
                "Invalid notification reply operation id"
            }
            val scope = requireScope()
            val reply = requireNotNull(request.notificationReply)
            require(reply.expectedScopeId == scope.id && reply.messageId > 0)
            require(request.text.isNotBlank() && request.attachments.isEmpty() &&
                request.existingFileIds.isEmpty() && request.replyId == 0L && request.draftGeneration == null)
            val existing = cache.outgoing(scope, stableOperationId)
            if (existing != null && existing.state != OutgoingMessageState.STAGING) {
                require(existing.chatId == request.chatId && existing.text == request.text &&
                    existing.replyToMessageId == 0L && existing.notificationReadMessageId == reply.messageId &&
                    existing.draftGeneration == null && existing.attachments.isEmpty())
                require(currentScopeOrNull() == scope) { "Notification belongs to a different account" }
                try {
                    wake()
                } catch (e: RuntimeException) {
                    Log.e("OutgoingMessageQueue", "Unable to schedule durable outbox: ${e::class.java.simpleName}")
                }
                listOf(stableOperationId)
            } else {
                enqueueInternal(request)
            }
        }
    }

    private suspend fun enqueueInternal(request: SendJob): List<OperationId> {
        require(request.chatId.isNotBlank()) { "Chat id is required" }
        val scope = requireScope()
        request.notificationReply?.let { reply ->
            require(reply.expectedScopeId == scope.id && reply.messageId > 0) { "Stale notification" }
            require(request.text.isNotBlank() && request.attachments.isEmpty() &&
                request.existingFileIds.isEmpty() && request.replyId == 0L && request.draftGeneration == null)
        }
        val groups = if (request.sendSeparately && request.attachments.isNotEmpty()) {
            request.attachments.mapIndexed { index, attachment ->
                SendPart(
                    text = if (index == 0) request.text else "",
                    attachments = listOf(attachment),
                    existingFileIds = if (index == 0) request.existingFileIds else emptyList()
                )
            }
        } else {
            listOf(SendPart(request.text, request.attachments, request.existingFileIds))
        }
        val batchId = if (groups.size > 1) UUID.randomUUID().toString() else null
        val operationIds = mutableListOf<OperationId>()
        try {
            groups.forEach { part ->
                operationIds += stageAndQueue(scope, request, part, batchId)
            }
        } catch (e: Throwable) {
            operationIds.forEach { cancel(it) }
            throw e
        }
        request.draftGeneration?.let { generation ->
            try {
                composerAttachmentStore?.clearAfterEnqueue(scope, request.chatId, generation)
            } catch (error: Exception) {
                // QUEUED already owns the bytes. Restore reconciles the handoff if cleanup fails.
                Log.w("OutgoingMessageQueue", "Unable to clear accepted composer preview", error)
            }
        }
        // The transaction above is acceptance. Scheduling failures cannot reject a durable send.
        try {
            wake()
        } catch (e: RuntimeException) {
            Log.e("OutgoingMessageQueue", "Unable to schedule durable outbox: ${e::class.java.simpleName}")
        }
        return operationIds
    }

    suspend fun enqueueChatReadRange(chatId: String, upToMessageId: Long, expectedScopeId: String) {
        val scope = requireScope()
        require(scope.id == expectedScopeId) { "Notification belongs to a different account" }
        cache.enqueueChatReadRange(scope, chatId, upToMessageId)
        wake()
    }

    suspend fun enqueueChatReadMessages(
        chatId: String,
        messageIds: Collection<Long>,
        expectedScopeId: String,
    ): PendingReadEnqueueResult {
        val scope = requireScope()
        require(scope.id == expectedScopeId) { "Read receipt belongs to a different account" }
        val result = cache.enqueuePendingMessageReads(scope, chatId, messageIds)
        if (currentScopeOrNull() == scope && result.messageIds.isNotEmpty()) {
            try {
                wake()
            } catch (error: RuntimeException) {
                Log.e("OutgoingMessageQueue", "Unable to schedule exact read receipts: ${error::class.java.simpleName}")
            }
        }
        return result
    }

    fun observeChat(chatId: String): Flow<List<OutgoingMessageSnapshot>> {
        val scope = currentScopeOrNull() ?: return kotlinx.coroutines.flow.flowOf(emptyList())
        return cache.observeOutgoing(scope, chatId).map { records -> records.map(::snapshotOf) }
            .flowOn(Dispatchers.IO)
    }

    fun observeAll(expectedScopeId: String): Flow<List<OutgoingMessageListItem>> {
        val scope = currentScopeOrNull()?.takeIf { it.id == expectedScopeId } ?: return flowOf(emptyList())
        return cache.observeVisibleOutgoing(scope, outgoingListStates.map(OutgoingMessageState::name)).map { rows ->
            if (currentScopeOrNull() != scope) emptyList() else rows.mapNotNull(::listItemOf)
        }
    }

    /**
     * Returns true when a durable outbox row already owns this composer generation. This closes
     * the crash window between QUEUED and clearing the preview journal.
     */
    suspend fun hasDurableHandoff(chatId: String, generation: Long): Boolean {
        val scope = currentScopeOrNull() ?: return false
        return cache.hasActiveOutgoingHandoff(scope, chatId, generation)
    }

    /**
     * True when the outbox already owns this exact draft, in any state up to SENT. Restoring it into
     * the composer would show the same text twice and allow a duplicate send.
     */
    suspend fun hasDraftHandoff(
        chatId: String,
        generation: Long,
        text: String,
        replyToMessageId: Long,
        replyQuote: barkfluff.shared.Shared.ReplyQuote?,
    ): Boolean {
        val scope = currentScopeOrNull() ?: return false
        return cache.hasOutgoingDraftHandoff(scope, chatId, generation, text, replyToMessageId, replyQuote)
    }

    suspend fun retry(operationId: OperationId, expectedScopeId: String? = null) {
        val scope = currentScopeOrNull() ?: return
        val record = cache.outgoing(scope, operationId) ?: return
        if (currentScopeOrNull() != scope) return
        if (!canApplyOutgoingMessageAction(
                OutgoingMessageAction.RETRY, record.state, expectedScopeId, scope.id
            )) return
        if (!cache.retryFailedOutgoing(scope, operationId)) return
        if (currentScopeOrNull() != scope) return
        inMemoryUploadProgress.remove(operationId)
        updateNotificationReplyStatusIfCurrent(scope, record, OutgoingMessageState.QUEUED, "queued")
        wake()
    }

    /** Cancellation is local only: a server message already committed can still reappear in history. */
    suspend fun cancel(
        operationId: OperationId,
        expectedScopeId: String? = null,
        expectedState: OutgoingMessageState? = null,
    ) {
        val scope = currentScopeOrNull() ?: return
        val record = cache.outgoing(scope, operationId) ?: return
        if (currentScopeOrNull() != scope) return
        if (expectedState != null && record.state != expectedState) return
        if (!canApplyOutgoingMessageAction(
                OutgoingMessageAction.REMOVE, record.state, expectedScopeId, scope.id
            )) return

        val removed = cache.deleteCancelableOutgoing(
            scope,
            operationId,
            expectedState?.name,
            outgoingCancelableStates.map(OutgoingMessageState::name),
        )
        if (!removed) return
        synchronized(notificationReplyMutationLock) {
            cancellationRequests[operationId] = System.currentTimeMillis()
        }
        inMemoryUploadProgress.remove(operationId)
        removeOutgoingMediaDimensions(operationId)
        operationDirectory(scope, operationId).deleteRecursively()
        if (record.notificationReadMessageId != null) {
            synchronized(notificationReplyMutationLock) {
                if (currentScopeOrNull() == scope) {
                    removeNotificationReply(scope.id, record.chatId, operationId)
                }
            }
        }
    }

    /** Called on app start and after a network becomes available. */
    fun resume() {
        wake()
    }

    /** The network returned: sends waiting out a backoff retry now instead of when it expires. */
    suspend fun retryAfterNetworkReturn() {
        val scope = currentScopeOrNull() ?: return
        cache.clearOutgoingBackoff(scope, System.currentTimeMillis())
        wake()
    }

    suspend fun cancelAllForCurrentScope() {
        val scope = currentScopeOrNull() ?: return
        inMemoryUploadProgress.clear()
        outgoingMediaDimensions.clear()
        val now = System.currentTimeMillis()
        val operationIds = cache.outgoingOperationIds(scope)
        synchronized(notificationReplyMutationLock) {
            operationIds.forEach { operationId ->
                cancellationRequests[operationId] = now
            }
        }
        workManager.cancelAllWorkByTag(workTag(scope))
        cache.clearOutgoing(scope)
        scopeDirectory(scope).deleteRecursively()
    }

    suspend fun cancelPendingOutgoing() {
        val scope = currentScopeOrNull() ?: return
        inMemoryUploadProgress.clear()
        outgoingMediaDimensions.clear()
        val operationIds = cache.outgoingOperationIds(scope)
        val records = operationIds.mapNotNull { cache.outgoing(scope, it) }
        val now = System.currentTimeMillis()
        synchronized(notificationReplyMutationLock) {
            operationIds.forEach { operationId ->
                cancellationRequests[operationId] = now
            }
        }
        workManager.cancelAllWorkByTag(workTag(scope)).await()
        cache.clearOutgoingKeepReads(scope)
        val remainingOperationIds = cache.outgoingOperationIds(scope).toSet()
        for (record in records) {
            if (record.state != OutgoingMessageState.SENT) {
                operationDirectory(scope, record.operationId).deleteRecursively()
            }
            if (record.notificationReadMessageId == null) continue
            if (record.operationId in remainingOperationIds) {
                // WorkManager can stop the worker after it commits SENT but before it updates the card.
                updateNotificationReplyStatusIfCurrent(
                    scope, record, OutgoingMessageState.SENT, "sent", onlyIfPresent = true,
                )
            } else if (record.state != OutgoingMessageState.SENT) {
                synchronized(notificationReplyMutationLock) {
                    if (currentScopeOrNull() == scope) {
                        removeNotificationReply(scope.id, record.chatId, record.operationId)
                    }
                }
            }
        }
        scheduleNext(scope)
    }

    /** Worker seam. It drains at most two different chat heads at one time. */
    suspend fun processReady(onForeground: suspend (OutgoingMessageSnapshot) -> Unit = {}) {
        drainMutex.withLock {
            val scope = currentScopeOrNull() ?: return
            try {
                val now = System.currentTimeMillis()
                cache.discardStagingOutgoing(scope)
                cleanupOrphanDirectories(scope)
                cancellationRequests.forEach { (operationId, requestedAt) ->
                    if (requestedAt < now - 60_000L) cancellationRequests.remove(operationId, requestedAt)
                }
                cache.recoverExpiredOutgoingLeases(scope, now)
                cache.oldSentOutgoing(scope, now - SENT_RETENTION_MILLIS).forEach { record ->
                    cache.deleteOutgoing(scope, record.operationId)
                    removeOutgoingMediaDimensions(record.operationId)
                    operationDirectory(scope, record.operationId).deleteRecursively()
                }

                val ready = cache.readyOutgoing(scope, now, limit = 2)
                coroutineScope {
                    val sends = async { ready.map { record -> async { process(scope, record, onForeground) } }.awaitAll() }
                    val readRanges = drainPendingChatReadRanges(scope, now)
                    drainPendingReads(scope, now, MAX_READ_CALLS_PER_ACTIVATION - readRanges)
                    sends.await()
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable) {
                    if (currentScopeOrNull() == scope) scheduleNext(scope)
                }
            }
        }
    }

    /** A read failure only updates its own journal; it never re-enters the send state machine. */
    internal suspend fun drainPendingReads(
        scope: CacheScope,
        nowMillis: Long,
        maxCalls: Int = MAX_READ_CALLS_PER_ACTIVATION,
        markRead: suspend (List<Long>) -> Result<Unit> = { ids -> markExactReadCall(ids) }
    ): Int {
        var calls = 0
        val ready = cache.readyPendingReads(scope, nowMillis, limit = MAX_READ_BATCH_SIZE)
            .distinctBy { it.messageId }
        val batches = ready.groupBy { it.chatId }.values.map { it.take(MAX_READ_BATCH_SIZE) }
        for (batch in batches) {
            if (calls >= maxCalls || currentScopeOrNull() != scope) return calls
            try {
                val authorized = try {
                    tokenCoordinator.ensureValid()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    retryExactReadBatch(scope, batch)
                    return calls
                }
                if (!authorized) {
                    retryExactReadBatch(scope, batch)
                    return calls
                }
                if (currentScopeOrNull() != scope) return calls
                val chatId = batch.firstOrNull()?.chatId ?: continue
                val currentBatch = cache.readyPendingReadsForBatch(
                    scope,
                    chatId,
                    batch.map { it.messageId },
                    nowMillis,
                )
                if (currentScopeOrNull() != scope) return calls
                if (currentBatch.isEmpty()) continue
                calls++
                markRead(currentBatch.map { it.messageId }).getOrThrow()
                if (currentScopeOrNull() != scope) return calls
                currentBatch.forEach { read -> cache.acknowledgePendingMessageRead(scope, read.messageId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (currentScopeOrNull() != scope) return calls
                if (e.isPermanentReadFailure()) {
                    val currentBatch = cache.readyPendingReadsForBatch(
                        scope,
                        batch.first().chatId,
                        batch.map { it.messageId },
                        Long.MAX_VALUE,
                    )
                    currentBatch.forEach { read -> cache.rejectPendingMessageRead(scope, read.messageId) }
                } else {
                    retryExactReadBatch(scope, batch)
                }
            }
        }
        return calls
    }

    private suspend fun retryExactReadBatch(
        scope: CacheScope,
        rows: List<com.barkfluff.client.cache.PendingMessageReadEntity>,
    ) {
        if (currentScopeOrNull() != scope) return
        rows.forEach { read ->
            val attempt = read.attemptCount + 1
            cache.retryPendingRead(
                scope,
                read.messageId,
                attempt,
                System.currentTimeMillis() + OutgoingRetryPolicy.delayForAttempt(attempt),
            )
        }
    }

    /** Range reads and legacy pagination share a five-RPC/page budget for each worker run. */
    internal suspend fun drainPendingChatReadRanges(
        scope: CacheScope,
        nowMillis: Long,
        maxCalls: Int = MAX_READ_CALLS_PER_ACTIVATION,
        markRange: suspend (String, Long) -> Result<Boolean> = { chatId, cutoff ->
            if (tokenCoordinator.ensureValid() && currentScopeOrNull() == scope) markChatReadRangeCall(chatId, cutoff)
            else Result.failure(IllegalStateException("Read authorization unavailable"))
        },
        getChatInfo: suspend (String) -> Result<ChatRepository.ChatInfo> = { chatId ->
            if (tokenCoordinator.ensureValid() && currentScopeOrNull() == scope) chatRepository.getChatInfo(chatId)
            else Result.failure<ChatRepository.ChatInfo>(IllegalStateException("Read authorization unavailable"))
        },
        loadPage: suspend (String, Long) -> Result<List<barkfluff.shared.Shared.Message>> = { chatId, cursor ->
            if (tokenCoordinator.ensureValid() && currentScopeOrNull() == scope) {
                chatRepository.loadMessages(
                    chatId,
                    fromMessageId = cursor,
                    offsetBefore = if (cursor > 0) 50 else 0,
                    count = 50,
                )
            } else Result.failure(IllegalStateException("Read authorization unavailable"))
        },
        markExact: suspend (List<Long>) -> Result<Unit> = { ids ->
            if (tokenCoordinator.ensureValid() && currentScopeOrNull() == scope) markExactReadCall(ids)
            else Result.failure(IllegalStateException("Read authorization unavailable"))
        },
    ): Int {
        var calls = 0
        val callLimit = maxCalls.coerceAtLeast(0)
        val ranges = cache.readyPendingChatReadRanges(scope, nowMillis)
        for (range in ranges) {
            if (calls >= callLimit || currentScopeOrNull() != scope) return calls
            var progress = false
            try {
                if (!range.legacyFallback) {
                    val response = markRange(range.chatId, range.upToMessageId)
                    calls++
                    val rangeError = response.exceptionOrNull()
                    if (rangeError != null) {
                        if (!rangeError.isUnimplementedRpc()) throw rangeError
                        cache.useLegacyReadRangeFallback(scope, range.chatId, range.upToMessageId)
                        progress = true
                        // The range RPC is absent on this server. Continue through the legacy path.
                    } else if (!response.getOrThrow()) {
                        cache.completePendingChatReadRange(scope, range.chatId, range.upToMessageId)
                        continue
                    } else {
                        progress = true
                        while (calls < callLimit) {
                            if (currentScopeOrNull() != scope) return calls
                            val next = markRange(range.chatId, range.upToMessageId)
                            calls++
                            if (!next.getOrThrow()) {
                                cache.completePendingChatReadRange(scope, range.chatId, range.upToMessageId)
                                break
                            }
                            progress = true
                        }
                        continue
                    }
                }

                if (calls >= callLimit) continue
                val info = getChatInfo(range.chatId).getOrThrow()
                calls++
                val firstUnread = info.firstUnreadMessageId
                if (firstUnread <= 0 || firstUnread > range.upToMessageId) {
                    cache.completePendingChatReadRange(scope, range.chatId, range.upToMessageId)
                    continue
                }

                var cursor = range.cursorBeforeMessageId
                val visited = mutableSetOf(cursor)
                while (calls < callLimit) {
                    if (currentScopeOrNull() != scope) return calls
                    val pageResult = loadPage(range.chatId, cursor)
                    calls++
                    val pageError = pageResult.exceptionOrNull()
                    if (pageError != null) {
                        if (cursor > 0 && pageError.isDeletedMessageCursor()) {
                            cache.updatePendingChatReadRangeCursor(scope, range.chatId, range.upToMessageId, 0)
                            val attempt = range.attemptCount + 1
                            cache.retryPendingChatReadRange(
                                scope, range.chatId, range.upToMessageId, attempt,
                                System.currentTimeMillis() + OutgoingRetryPolicy.delayForAttempt(attempt),
                            )
                            progress = true
                            break
                        }
                        throw pageError
                    }
                    val page = pageResult.getOrThrow()
                    if (page.isEmpty()) {
                        cache.completePendingChatReadRange(scope, range.chatId, range.upToMessageId)
                        break
                    }

                    val ordered = page.sortedWith(
                        compareBy<barkfluff.shared.Shared.Message> { it.sentAt.seconds }
                            .thenBy { it.sentAt.nanos }
                            .thenBy { it.id },
                    )
                    val eligibleIds = ordered.asSequence()
                        .map { it.id }
                        .filter { it in firstUnread..range.upToMessageId && (cursor == 0L || it != cursor) }
                        .distinct()
                        .toList()
                    if (eligibleIds.isNotEmpty()) {
                        if (calls >= callLimit) break
                        markExact(eligibleIds).getOrThrow()
                        calls++
                    }

                    val exhausted = if (cursor == 0L) ordered.size < 50 else ordered.size < 51
                    if (exhausted) {
                        cache.completePendingChatReadRange(scope, range.chatId, range.upToMessageId)
                        break
                    }
                    val nextCursor = ordered.first().id
                    if (nextCursor <= 0 || nextCursor == cursor || !visited.add(nextCursor)) {
                        throw IllegalStateException("Legacy read pagination made no cursor progress")
                    }
                    cache.updatePendingChatReadRangeCursor(scope, range.chatId, range.upToMessageId, nextCursor)
                    cursor = nextCursor
                    progress = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (currentScopeOrNull() != scope) return calls
                if (e.isPermanentReadFailure()) {
                    cache.completePendingChatReadRange(scope, range.chatId, range.upToMessageId)
                    progress = true
                    Log.w("OutgoingMessageQueue", "Chat read range rejected permanently: ${safeDetail(e)}")
                } else {
                    val attempt = range.attemptCount + 1
                    cache.retryPendingChatReadRange(
                        scope, range.chatId, range.upToMessageId, attempt,
                        System.currentTimeMillis() + OutgoingRetryPolicy.delayForAttempt(attempt),
                    )
                    Log.w("OutgoingMessageQueue", "Chat read range deferred: ${safeDetail(e)}")
                }
            }
            if (progress && calls >= callLimit) return calls
        }
        return calls
    }

    private fun Throwable.isUnimplementedRpc(): Boolean = generateSequence(this) { it.cause }.any { error ->
        (error is StatusException && error.status.code == Status.Code.UNIMPLEMENTED) ||
            (error is StatusRuntimeException && error.status.code == Status.Code.UNIMPLEMENTED)
    }

    private fun Throwable.isDeletedMessageCursor(): Boolean {
        return errorCode() == MESSAGE_NOT_FOUND_ERROR_CODE
    }

    private fun Throwable.isPermanentReadFailure(): Boolean {
        if (errorCode()?.let { it in PERMANENT_READ_ERROR_CODES } == true) return true
        return generateSequence(this) { it.cause }.any { error ->
            val status = when (error) {
                is StatusException -> error.status
                is StatusRuntimeException -> error.status
                else -> null
            } ?: return@any false
            status.code in setOf(Status.Code.INVALID_ARGUMENT, Status.Code.NOT_FOUND, Status.Code.PERMISSION_DENIED) ||
                (status.code == Status.Code.UNAUTHENTICATED && classifyPermanent(error) == OutgoingFailureCategory.AUTH_REQUIRED)
        }
    }

    private fun Throwable.errorCode(): String? {
        val key = Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER)
        return generateSequence(this) { it.cause }.firstNotNullOfOrNull { error ->
            when (error) {
                is StatusException -> error.trailers?.get(key)
                is StatusRuntimeException -> error.trailers?.get(key)
                else -> null
            }
        }
    }

    private suspend fun stageAndQueue(
        scope: CacheScope,
        request: SendJob,
        part: SendPart,
        batchId: String?
    ): OperationId {
        val operationId = request.notificationReply?.operationId ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val staging = OutgoingMessageRecord(
            operationId = operationId,
            batchId = batchId,
            chatId = request.chatId,
            chatTitle = request.chatTitle,
            text = part.text,
            replyToMessageId = request.replyId,
            draftGeneration = request.draftGeneration,
            sendAsFile = request.sendAsFile,
            existingFileIds = part.existingFileIds,
            createdAtMillis = now,
            state = OutgoingMessageState.STAGING,
            progress = 0,
            attemptCount = 0,
            nextAttemptAtMillis = 0,
            failureCategory = null,
            failureDetail = null,
            leaseOwner = null,
            leaseExpiresAtMillis = 0,
            serverMessageId = 0,
            serverMessagePayload = null,
            attachments = emptyList(),
            replyQuote = request.replyQuote,
        )
        cache.saveOutgoing(scope, staging)
        val directory = operationDirectory(scope, operationId).apply { mkdirs() }
        return try {
            val attachments = withContext(Dispatchers.IO) {
                part.attachments.mapIndexed { index, spec ->
                    stageAttachment(directory, index, spec, request.sendAsFile).also { attachment ->
                        rememberOutgoingMediaDimensions(operationId, attachment)
                    }
                }
            }
            val queued = staging.copy(
                state = OutgoingMessageState.QUEUED,
                attachments = attachments,
                notificationReadMessageId = request.notificationReply?.messageId,
            )
            cache.saveOutgoing(scope, queued,
                expectedScopeId = request.notificationReply?.expectedScopeId)
            request.notificationReply?.let {
                // The durable outgoing row is authoritative. A notification may have been
                // swiped while staging, so a failed visual refresh must not delete the reply.
                runCatching {
                    updateNotificationReplyStatusIfCurrent(
                        scope, queued, OutgoingMessageState.QUEUED, "queued",
                    )
                }
            }
            operationId
        } catch (e: Throwable) {
            removeOutgoingMediaDimensions(operationId)
            cache.deleteOutgoing(scope, operationId)
            directory.deleteRecursively()
            throw e
        }
    }

    private suspend fun process(
        scope: CacheScope,
        initial: OutgoingMessageRecord,
        onForeground: suspend (OutgoingMessageSnapshot) -> Unit
    ) {
        var record = cache.outgoing(scope, initial.operationId) ?: return
        val leaseOwner = UUID.randomUUID().toString()
        fun leased(state: OutgoingMessageState) = record.copy(
            state = state,
            leaseOwner = leaseOwner,
            leaseExpiresAtMillis = System.currentTimeMillis() + LEASE_MILLIS
        )
        try {
            ensureNotCancelled(record.operationId)
            record = leased(OutgoingMessageState.PREPARING)
            if (!cache.updateOutgoingIfActive(scope, record)) return
            onForeground(snapshotOf(record))

            when (tokenCoordinator.validity()) {
                TokenValidity.VALID -> Unit
                TokenValidity.REJECTED,
                TokenValidity.ACCOUNT_BLOCKED,
                TokenValidity.ACCOUNT_PENDING_DELETION ->
                    throw PermanentOutgoingException(OutgoingFailureCategory.AUTH_REQUIRED, "Token refresh rejected")
                // Identity is often unreachable right after the network returns; that must not end the send.
                TokenValidity.UNAVAILABLE -> throw RetryOutgoingException(0L)
            }

            for (index in record.attachments.indices) {
                ensureNotCancelled(record.operationId)
                record = cache.outgoing(scope, record.operationId) ?: return
                var attachment = record.attachments[index]
                if (!attachment.finalFileId.isNullOrBlank()) continue
                val prepared = prepareAttachment(record, attachment)
                if (prepared != attachment) {
                    attachment = prepared
                    record = record.withAttachment(index, attachment)
                    if (!cache.updateOutgoingIfActive(scope, record)) return
                }

                record = leased(OutgoingMessageState.UPLOADING).withAttachment(index, attachment)
                if (!cache.updateOutgoingIfActive(scope, record)) return
                onForeground(snapshotOf(record))
                val file = File(attachment.preparedPath ?: attachment.sourcePath)
                if (!file.isFile) {
                    throw PermanentOutgoingException(OutgoingFailureCategory.SOURCE_UNAVAILABLE, "Staged attachment is missing")
                }
                val type = UploadFileType.forNumber(attachment.uploadFileTypeNumber)
                    ?: UploadFileType.MESSAGE_ATTACHMENT_DOCUMENT
                val uploadUrl = chatRepository.getUploadUrl(type, attachment.uploadOperationId).getOrElse { throw it }
                val status = chatRepository.getUploadStatus(
                    uploadUrl = uploadUrl.url,
                    shouldCancel = { cancellationRequests.containsKey(record.operationId) }
                ).getOrElse { throw it }
                val completedId = status?.takeIf {
                    it.state.equals("completed", ignoreCase = true) || it.state.equals("complete", ignoreCase = true)
                }?.fileId?.takeIf(String::isNotBlank)
                if (completedId == null && status?.state.equals("processing", ignoreCase = true)) {
                    throw RetryOutgoingException((status?.retryAfterSeconds ?: 0) * 1_000L)
                }
                var lastPersistedProgress = -1
                val finalId = completedId ?: chatRepository.uploadFile(
                    file = file,
                    fileType = type,
                    fileName = attachment.fileName,
                    mimeType = attachment.mimeType,
                    clientOperationId = attachment.uploadOperationId,
                    shouldCancel = { cancellationRequests.containsKey(record.operationId) },
                    uploadTarget = uploadUrl,
                    onProgress = { attachmentProgress ->
                        val rounded = attachmentProgress.coerceIn(0, 100) / 5 * 5
                        inMemoryUploadProgress[record.operationId] = LiveAttachmentProgress(
                            attachment.attachmentIndex,
                            rounded,
                        )
                        if (rounded != lastPersistedProgress) {
                            lastPersistedProgress = rounded
                            // HttpURLConnection invokes this callback synchronously. Persisting only
                            // 5%-steps keeps the progress recoverable after process death without a
                            // storm of SQL writes or keeping media bytes in memory.
                            runBlocking {
                                cache.outgoing(scope, record.operationId)?.let { active ->
                                    cache.updateOutgoingIfActive(
                                        scope,
                                        active.copy(progress = uploadingProgress(active, rounded)),
                                    )
                                }
                            }
                        }
                    }
                ).getOrElse { throw it }
                // Отправленный файл сразу становится кешем этого fileId: после подтверждения
                // сообщение не скачивает его с сервера заново.
                runCatching {
                    ImageLoadHelper.seedSentAttachment(
                        appContext, finalId, file,
                        isVideo = attachment.kind == OutgoingAttachmentKind.VIDEO,
                        decodePreview = attachment.kind == OutgoingAttachmentKind.VIDEO ||
                            type == UploadFileType.MESSAGE_ATTACHMENT_IMAGE,
                        scopeId = scope.id,
                    )
                }.onFailure { if (it is CancellationException) throw it }
                attachment = attachment.copy(
                    reservedFileId = uploadUrl.fileId,
                    finalFileId = finalId
                )
                record = (cache.outgoing(scope, record.operationId) ?: return).withAttachment(index, attachment)
                    .copy(progress = completedProgress(record.withAttachment(index, attachment)))
                if (!cache.updateOutgoingIfActive(scope, record)) return
                inMemoryUploadProgress.remove(record.operationId)
            }

            ensureNotCancelled(record.operationId)
            if (currentScopeOrNull() != scope) return
            record = cache.outgoing(scope, record.operationId) ?: return
            record = leased(OutgoingMessageState.SENDING).copy(progress = 100)
            if (!cache.markOutgoingSending(scope, record)) return
            inMemoryUploadProgress.remove(record.operationId)
            onForeground(snapshotOf(record))
            ensureNotCancelled(record.operationId)
            if (currentScopeOrNull() != scope) return
            val fileIds = record.existingFileIds + record.attachments.sortedBy { it.attachmentIndex }
                .mapNotNull { it.finalFileId?.takeIf(String::isNotBlank) }
            val sent = sendMessageCall(
                record.chatId,
                record.text,
                fileIds,
                record.replyToMessageId,
                record.operationId,
                record.replyQuote,
                record.voiceWaveforms(),
            ).getOrElse { throw it }
            if (cancellationRequests.containsKey(record.operationId) || currentScopeOrNull() != scope) return
            if (!cache.completeOutgoingSend(
                    scope, record.operationId, leaseOwner, record.leaseExpiresAtMillis, sent,
                )) return
            record = record.copy(
                state = OutgoingMessageState.SENT,
                serverMessageId = sent.id,
                serverMessagePayload = sent.toByteArray(),
                leaseOwner = null,
                leaseExpiresAtMillis = 0,
                failureCategory = null,
                failureDetail = null
            )
            updateNotificationReplyStatusIfCurrent(scope, record, OutgoingMessageState.SENT, "sent")
            operationDirectory(scope, record.operationId).deleteRecursively()
        } catch (e: CancellationException) {
            inMemoryUploadProgress.remove(initial.operationId)
            if (cancellationRequests.containsKey(initial.operationId) || currentScopeOrNull() != scope) return
            throw e
        } catch (e: Throwable) {
            inMemoryUploadProgress.remove(initial.operationId)
            if (cancellationRequests.containsKey(initial.operationId) || currentScopeOrNull() != scope) return
            val latest = cache.outgoing(scope, initial.operationId) ?: return
            val permanent = classifyPermanent(e)
            if (permanent != null) {
                Log.w("OutgoingMessageQueue", "Outgoing send failed permanently: $permanent, ${safeDetail(e)}")
                val updated = cache.updateOutgoingIfActive(scope, latest.copy(
                    state = OutgoingMessageState.FAILED,
                    failureCategory = permanent,
                    failureDetail = if (e.grpcErrorCode().equals(AccountRestrictionErrorCodes.USER_UNAVAILABLE, ignoreCase = true)) {
                        appContext.getString(R.string.account_user_unavailable)
                    } else {
                        safeDetail(e)
                    },
                    leaseOwner = null,
                    leaseExpiresAtMillis = 0
                ))
                if (updated) {
                    updateNotificationReplyStatusIfCurrent(
                        scope, latest, OutgoingMessageState.FAILED, "failed",
                    )
                }
            } else {
                val attempt = latest.attemptCount + 1
                val retryAfter = (e as? RetryOutgoingException)?.minimumDelayMillis ?: 0L
                val updated = cache.updateOutgoingIfActive(scope, latest.copy(
                    state = OutgoingMessageState.QUEUED,
                    attemptCount = attempt,
                    nextAttemptAtMillis = System.currentTimeMillis() + maxOf(
                        OutgoingRetryPolicy.delayForAttempt(attempt),
                        retryAfter
                    ),
                    failureCategory = OutgoingFailureCategory.NETWORK,
                    failureDetail = safeDetail(e),
                    leaseOwner = null,
                    leaseExpiresAtMillis = 0
                ))
                if (updated) {
                    updateNotificationReplyStatusIfCurrent(
                        scope, latest, OutgoingMessageState.QUEUED, "queued",
                    )
                }
            }
        }
    }

    private suspend fun prepareAttachment(
        record: OutgoingMessageRecord,
        attachment: OutgoingAttachmentRecord
    ): OutgoingAttachmentRecord {
        if (!attachment.preparedPath.isNullOrBlank()) return attachment
        val source = File(attachment.sourcePath)
        if (!source.isFile) throw PermanentOutgoingException(OutgoingFailureCategory.SOURCE_UNAVAILABLE, "Staged attachment is missing")
        if ((attachment.kind == OutgoingAttachmentKind.RAW_IMAGE || attachment.kind == OutgoingAttachmentKind.EDITED_IMAGE) &&
            !record.sendAsFile &&
            attachment.uploadFileTypeNumber == UploadFileType.MESSAGE_ATTACHMENT_IMAGE.number
        ) {
            val output = File(source.parentFile, "prepared_${attachment.attachmentIndex}.jpg")
            val compressed = withContext(Dispatchers.IO) {
                ImageCompressor.compressImage(Uri.fromFile(source), appContext).getOrElse {
                    throw PermanentOutgoingException(OutgoingFailureCategory.UNKNOWN, "Image preparation failed")
                }
            }
            ensureNotCancelled(record.operationId)
            output.outputStream().use { it.write(compressed) }
            return attachment.copy(
                preparedPath = output.absolutePath,
                fileName = "image.jpg",
                mimeType = "image/jpeg"
            )
        }
        if (attachment.kind != OutgoingAttachmentKind.VIDEO ||
            (attachment.trimStartMs <= 0 && attachment.trimEndMs <= 0 && !attachment.compressTo480p)
        ) {
            return attachment.copy(preparedPath = source.absolutePath)
        }
        val output = File(source.parentFile, "prepared_${attachment.attachmentIndex}.mp4")
        if (!transformVideo(source, attachment, output, record.operationId)) {
            throw PermanentOutgoingException(OutgoingFailureCategory.UNKNOWN, "Video preparation failed")
        }
        return attachment.copy(
            preparedPath = output.absolutePath,
            fileName = attachment.fileName?.let { it.substringBeforeLast('.', it) + ".mp4" } ?: "video.mp4",
            mimeType = "video/mp4"
        )
    }

    private suspend fun transformVideo(
        source: File,
        attachment: OutgoingAttachmentRecord,
        output: File,
        operationId: String
    ): Boolean = suspendCancellableCoroutine { continuation ->
        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.fromFile(source))
        if (attachment.trimStartMs > 0 || attachment.trimEndMs > 0) {
            val clip = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(attachment.trimStartMs.coerceAtLeast(0))
            if (attachment.trimEndMs > 0) clip.setEndPositionMs(attachment.trimEndMs)
            clip.setStartsAtKeyFrame(false)
            mediaItemBuilder.setClippingConfiguration(clip.build())
        }
        val editedBuilder = EditedMediaItem.Builder(mediaItemBuilder.build())
        if (attachment.compressTo480p) {
            editedBuilder.setEffects(Effects(emptyList(), listOf(Presentation.createForHeight(480))))
        }
        val transformer = Transformer.Builder(appContext).build()
        val watcher = CoroutineScope(Dispatchers.Default).launch {
            while (continuation.isActive) {
                delay(200)
                if (cancellationRequests.containsKey(operationId)) {
                    transformer.cancel()
                    continuation.cancel(CancellationException("Outgoing video preparation was cancelled"))
                }
            }
        }
        transformer.addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                watcher.cancel()
                if (continuation.isActive) continuation.resume(true)
            }

            override fun onError(
                composition: Composition,
                exportResult: ExportResult,
                exportException: ExportException
            ) {
                watcher.cancel()
                output.delete()
                if (continuation.isActive) continuation.resume(false)
            }
        })
        continuation.invokeOnCancellation {
            watcher.cancel()
            transformer.cancel()
            output.delete()
        }
        try {
            transformer.start(editedBuilder.build(), output.absolutePath)
        } catch (error: Throwable) {
            watcher.cancel()
            output.delete()
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }

    private fun stageAttachment(
        directory: File,
        index: Int,
        spec: AttachmentSpec,
        sendAsFile: Boolean
    ): OutgoingAttachmentRecord {
        val staged = when (spec) {
            is AttachmentSpec.RawImage -> {
                val mime = appContext.contentResolver.getType(spec.uri)
                val name = displayName(spec.uri) ?: "image_$index"
                val file = File(directory, "source_$index${extension(name, mime)}")
                copyUri(spec.uri, file)
                val type = rawImageUploadType(mime, sendAsFile, spec.webpAsPhoto)
                StagedAttachmentInput(OutgoingAttachmentKind.RAW_IMAGE, file, name, mime, type, 0L, -1L, false)
            }
            is AttachmentSpec.EditedImage -> {
                val file = File(directory, "source_$index.jpg")
                file.outputStream().use { it.write(spec.bytes) }
                StagedAttachmentInput(
                    OutgoingAttachmentKind.EDITED_IMAGE, file, "image.jpg", "image/jpeg",
                    if (sendAsFile) UploadFileType.MESSAGE_ATTACHMENT_DOCUMENT else UploadFileType.MESSAGE_ATTACHMENT_IMAGE,
                    0L, -1L, false
                )
            }
            is AttachmentSpec.Video -> {
                val mime = appContext.contentResolver.getType(spec.spec.uri) ?: "video/mp4"
                val name = displayName(spec.spec.uri) ?: "video.mp4"
                val file = File(directory, "source_$index${extension(name, mime)}")
                copyUri(spec.spec.uri, file)
                StagedAttachmentInput(
                    OutgoingAttachmentKind.VIDEO, file, name, mime,
                    if (sendAsFile) UploadFileType.MESSAGE_ATTACHMENT_DOCUMENT else UploadFileType.MESSAGE_ATTACHMENT_VIDEO,
                    spec.spec.trimStartMs, spec.spec.trimEndMs, spec.spec.compressTo480p
                )
            }
            is AttachmentSpec.Document -> {
                val mime = appContext.contentResolver.getType(spec.uri) ?: "application/octet-stream"
                val name = displayName(spec.uri) ?: "file"
                val file = File(directory, "source_$index${extension(name, mime)}")
                copyUri(spec.uri, file)
                StagedAttachmentInput(OutgoingAttachmentKind.DOCUMENT, file, name, mime, UploadFileType.MESSAGE_ATTACHMENT_DOCUMENT, 0L, -1L, false)
            }
            is AttachmentSpec.Sticker -> {
                val file = File(directory, "source_$index.webp")
                file.outputStream().use { it.write(spec.bytes) }
                StagedAttachmentInput(OutgoingAttachmentKind.STICKER, file, "sticker.webp", "image/webp", UploadFileType.MESSAGE_ATTACHMENT_STICKER, 0L, -1L, false)
            }
            is AttachmentSpec.Voice -> {
                val file = File(directory, "source_$index.ogg")
                spec.file.inputStream().use { input -> file.outputStream().use { input.copyTo(it) } }
                StagedAttachmentInput(OutgoingAttachmentKind.VOICE, file, "voice.ogg", "audio/ogg", UploadFileType.MESSAGE_ATTACHMENT_VOICE, 0L, -1L, false)
            }
            is AttachmentSpec.StagedFile -> {
                require(spec.file.isFile) { "Staged composer attachment is missing" }
                val file = File(directory, "source_$index${extension(spec.fileName, spec.mimeType)}")
                spec.file.inputStream().use { input -> file.outputStream().use { input.copyTo(it) } }
                StagedAttachmentInput(
                    kind = spec.kind,
                    source = file,
                    fileName = spec.fileName,
                    mime = spec.mimeType,
                    type = spec.uploadFileType,
                    trimStart = 0L,
                    trimEnd = -1L,
                    compress = false,
                    preview = spec.preview,
                )
            }
        }
        val kind = staged.kind
        val source = staged.source
        val fileName = staged.fileName
        val mime = staged.mime
        val type = staged.type
        val trimStart = staged.trimStart
        val trimEnd = staged.trimEnd
        val compress = staged.compress
        return OutgoingAttachmentRecord(
            attachmentIndex = index,
            kind = kind,
            uploadFileTypeNumber = type.number,
            sourcePath = source.absolutePath,
            preparedPath = null,
            previewPath = if (staged.preview) source.absolutePath else null,
            fileName = fileName,
            mimeType = mime,
            uploadOperationId = UUID.randomUUID().toString(),
            reservedFileId = null,
            finalFileId = null,
            trimStartMs = trimStart,
            trimEndMs = trimEnd,
            voiceWaveform = (spec as? AttachmentSpec.StagedFile)?.voiceWaveform ?: ByteString.EMPTY,
            compressTo480p = compress
        )
    }

    private fun copyUri(uri: Uri, destination: File) {
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open attachment")
        input.use { source -> destination.outputStream().use(source::copyTo) }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    private fun extension(name: String?, mime: String?): String {
        val suffix = name?.substringAfterLast('.', "")?.takeIf { it.isNotBlank() }
        if (suffix != null) return ".${suffix.take(12)}"
        return when {
            mime?.startsWith("image/") == true -> ".jpg"
            mime?.startsWith("video/") == true -> ".mp4"
            else -> ""
        }
    }

    private suspend fun scheduleNext(scope: CacheScope) {
        val next = listOfNotNull(
            cache.nextOutgoingAttempt(scope),
            cache.nextPendingReadAttempt(scope),
            cache.nextPendingChatReadRangeAttempt(scope),
        )
            .minOrNull() ?: return
        val delay = (next - System.currentTimeMillis()).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<OutgoingMessageWorker>()
            .setConstraints(networkConstraints())
            .setInitialDelay(delay, java.util.concurrent.TimeUnit.MILLISECONDS)
            .addTag(workTag(scope))
            .build()
        workManager.enqueueUniqueWork(retryWorkName(scope), ExistingWorkPolicy.REPLACE, request)
    }

    private fun wake() {
        val scope = currentScopeOrNull() ?: return
        val request = OneTimeWorkRequestBuilder<OutgoingMessageWorker>()
            .setConstraints(networkConstraints())
            .addTag(workTag(scope))
            .build()
        // Appending preserves one follow-up when enqueue races a running worker; KEEP drops it.
        workManager.enqueueUniqueWork(nowWorkName(scope), ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    private fun networkConstraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    private suspend fun cleanupOrphanDirectories(scope: CacheScope) {
        val known = cache.outgoingOperationIds(scope)
        scopeDirectory(scope).listFiles()?.filter(File::isDirectory)?.forEach { directory ->
            if (directory.name !in known) directory.deleteRecursively()
        }
    }

    private fun snapshotOf(record: OutgoingMessageRecord) = OutgoingMessageSnapshot(
        operationId = record.operationId,
        chatId = record.chatId,
        text = record.text,
        replyToMessageId = record.replyToMessageId,
        createdAtMillis = record.createdAtMillis,
        draftGeneration = record.draftGeneration,
        state = record.state,
        progress = record.progress,
        previewPaths = record.attachments.sortedBy { it.attachmentIndex }.mapNotNull { it.previewPath },
        attachments = outgoingAttachmentUi(record),
        failureCategory = record.failureCategory,
        serverMessageId = record.serverMessageId
    )

    private fun outgoingAttachmentUi(record: OutgoingMessageRecord): List<OutgoingAttachmentUi> {
        val recordsByIndex = record.attachments.associateBy { it.attachmentIndex }
        return buildOutgoingAttachmentUi(record, inMemoryUploadProgress[record.operationId]).map { ui ->
            val attachment = recordsByIndex[ui.index] ?: return@map ui
            val dimensions = rememberOutgoingMediaDimensions(record.operationId, attachment)
            ui.copy(
                fileId = attachment.finalFileId,
                imageWidth = dimensions.width,
                imageHeight = dimensions.height,
            )
        }
    }

    private fun rememberOutgoingMediaDimensions(
        operationId: OperationId,
        attachment: OutgoingAttachmentRecord,
    ): MediaDimensions {
        val key = "$operationId:${attachment.attachmentIndex}:${attachment.sourcePath}"
        return outgoingMediaDimensions.computeIfAbsent(key) {
            MediaDimensionsReader.read(attachment.sourcePath, attachment.kind)
        }
    }

    private fun removeOutgoingMediaDimensions(operationId: OperationId) {
        outgoingMediaDimensions.keys.removeIf { it.startsWith("$operationId:") }
    }

    private fun listItemOf(record: OutgoingMessageListRecord): OutgoingMessageListItem? {
        val state = runCatching { OutgoingMessageState.valueOf(record.state) }.getOrNull()
            ?.takeIf { it in outgoingListStates } ?: return null
        return OutgoingMessageListItem(
            operationId = record.operationId,
            chatId = record.chatId,
            chatTitle = record.chatTitle,
            text = record.text,
            createdAtMillis = record.createdAtMillis,
            state = state,
            progress = record.progress.coerceIn(0, 100),
            failureCategory = record.failureCategory?.let { name ->
                runCatching { OutgoingFailureCategory.valueOf(name) }.getOrNull()
            },
            attachmentCount = record.attachmentCount,
            firstAttachmentKind = record.firstAttachmentKind?.let { name ->
                runCatching { OutgoingAttachmentKind.valueOf(name) }.getOrNull()
            },
            hasExistingFiles = record.existingFileIds.split('\u001f').any(String::isNotBlank),
        )
    }

    private fun completedProgress(record: OutgoingMessageRecord): Int = when {
        record.attachments.isEmpty() -> 100
        else -> ((record.attachments.count { !it.finalFileId.isNullOrBlank() }.toDouble() / record.attachments.size) * 100).roundToInt()
    }

    private fun uploadingProgress(record: OutgoingMessageRecord, attachmentPercent: Int): Int {
        if (record.attachments.isEmpty()) return attachmentPercent
        val done = record.attachments.count { !it.finalFileId.isNullOrBlank() }
        return (((done * 100) + attachmentPercent).toDouble() / record.attachments.size)
            .roundToInt().coerceIn(0, 99)
    }

    private fun OutgoingMessageRecord.withAttachment(index: Int, replacement: OutgoingAttachmentRecord) = copy(
        attachments = attachments.mapIndexed { attachmentIndex, attachment ->
            if (attachmentIndex == index) replacement else attachment
        }
    )

    private fun classifyPermanent(error: Throwable): OutgoingFailureCategory? {
        if (error is PermanentOutgoingException) return error.category
        permanentOutgoingFailureCategory(error.grpcErrorCode())?.let { return it }
        val httpCode = (error as? UploadHttpException)?.statusCode
        if (httpCode != null) return when (httpCode) {
            408, 409, 429 -> null
            401 -> OutgoingFailureCategory.AUTH_REQUIRED
            403 -> OutgoingFailureCategory.ACCESS
            in 400..499 -> OutgoingFailureCategory.VALIDATION
            else -> null
        }
        val message = error.message.orEmpty().lowercase()
        return when {
            "unauthenticated" in message || "unauthorized" in message -> OutgoingFailureCategory.AUTH_REQUIRED
            "permission" in message || "forbidden" in message -> OutgoingFailureCategory.ACCESS
            "invalid" in message || "validation" in message -> OutgoingFailureCategory.VALIDATION
            else -> null
        }
    }

    private fun safeDetail(error: Throwable): String = error::class.java.simpleName.take(120)

    private suspend fun updateNotificationReplyStatusIfCurrent(
        scope: CacheScope,
        record: OutgoingMessageRecord,
        expectedState: OutgoingMessageState,
        status: String,
        onlyIfPresent: Boolean = false,
    ) {
        if (record.notificationReadMessageId == null || currentScopeOrNull() != scope) return
        val current = cache.outgoing(scope, record.operationId) ?: return
        if (current.state != expectedState || currentScopeOrNull() != scope) return
        synchronized(notificationReplyMutationLock) {
            if (currentScopeOrNull() != scope) return
            if (expectedState != OutgoingMessageState.SENT && cancellationRequests.containsKey(record.operationId)) return
            updateNotificationReplyStatus(scope.id, record.chatId, record.operationId, record.text, status, onlyIfPresent)
        }
    }

    private fun updateNotificationReplyStatus(
        scopeId: String,
        chatId: String,
        operationId: String,
        text: String,
        status: String,
        onlyIfPresent: Boolean,
    ) {
        val callback = notificationReplyStatusCall
        if (callback != null) {
            callback(scopeId, chatId, operationId, text, status)
        } else {
            NotificationHelper.updateNotificationReplyStatus(
                appContext, scopeId, chatId, operationId, text, status, onlyIfPresent,
            )
        }
    }

    private fun removeNotificationReply(scopeId: String, chatId: String, operationId: String) {
        val callback = removeNotificationReplyCall
        if (callback != null) {
            callback(scopeId, chatId, operationId)
        } else {
            NotificationHelper.removeNotificationReply(appContext, scopeId, chatId, operationId)
        }
    }

    private fun ensureNotCancelled(operationId: String) {
        if (cancellationRequests.containsKey(operationId)) {
            throw CancellationException("Outgoing operation was cancelled")
        }
    }

    private fun currentScopeOrNull() = CacheScope.from(GlobalParam(appContext))
    private fun requireScope() = requireNotNull(currentScopeOrNull()) { "No active server/account scope" }
    private fun scopeDirectory(scope: CacheScope) = File(appContext.noBackupFilesDir, "outgoing/${sha256(scope.id)}")
    private fun operationDirectory(scope: CacheScope, operationId: String) = File(scopeDirectory(scope), operationId)
    private fun nowWorkName(scope: CacheScope) = "outgoing-now-${sha256(scope.id)}"
    private fun retryWorkName(scope: CacheScope) = "outgoing-retry-${sha256(scope.id)}"
    private fun workTag(scope: CacheScope) = "outgoing-${sha256(scope.id)}"
    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private data class SendPart(
        val text: String,
        val attachments: List<AttachmentSpec>,
        val existingFileIds: List<String>
    )

    private data class StagedAttachmentInput(
        val kind: OutgoingAttachmentKind,
        val source: File,
        val fileName: String?,
        val mime: String?,
        val type: UploadFileType,
        val trimStart: Long,
        val trimEnd: Long,
        val compress: Boolean,
        val preview: Boolean = kind == OutgoingAttachmentKind.RAW_IMAGE ||
            kind == OutgoingAttachmentKind.EDITED_IMAGE || kind == OutgoingAttachmentKind.VIDEO
    )

    private class PermanentOutgoingException(
        val category: OutgoingFailureCategory,
        message: String
    ) : IllegalStateException(message)

    private class RetryOutgoingException(val minimumDelayMillis: Long) : IllegalStateException("Outgoing upload is still processing")
}

internal fun rawImageUploadType(mime: String?, sendAsFile: Boolean, webpAsPhoto: Boolean): UploadFileType = when {
    sendAsFile -> UploadFileType.MESSAGE_ATTACHMENT_DOCUMENT
    mime == "image/webp" && !webpAsPhoto -> UploadFileType.MESSAGE_ATTACHMENT_STICKER
    mime?.startsWith("video/") == true -> UploadFileType.MESSAGE_ATTACHMENT_VIDEO
    else -> UploadFileType.MESSAGE_ATTACHMENT_IMAGE
}
