package com.barkfluff.client

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barkfluff.client.utils.AudioWaveformExtractor
import com.google.protobuf.ByteString
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import barkfluff.shared.Shared
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageRowProjector
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.adapter.ReadStatus
import com.barkfluff.client.chat.ChunkChatHistory
import com.barkfluff.client.chat.ConfirmedMessageTimeline
import com.barkfluff.client.chat.MessageNavigator
import com.barkfluff.client.chat.findOutgoingEchoMatch
import com.barkfluff.client.chat.ChunkTimeoutAction
import com.barkfluff.client.chat.chunkTimeoutAction
import com.barkfluff.client.chat.isMessageShown
import com.barkfluff.client.chat.MessageTarget
import com.barkfluff.client.chat.MessageTargetMissingException
import com.barkfluff.client.chat.isLocalSender
import com.barkfluff.client.chat.withDeletedOriginals
import com.barkfluff.client.chat.isOwnMessage
import com.barkfluff.client.chat.RegularChatSession
import com.barkfluff.client.chat.messageChronologicalOrder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatReadRejected
import com.barkfluff.client.cache.OutgoingAttachmentKind
import com.barkfluff.client.cache.OutgoingMessageState
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.drafts.ChatDraftRepository
import com.barkfluff.client.drafts.ComposerAttachmentStore
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.grpc.TokenValidity
import com.barkfluff.client.domain.gateway.MessageGateway
import com.barkfluff.client.domain.gateway.PresenceGateway
import com.barkfluff.client.domain.gateway.RealtimeGateway
import com.barkfluff.client.domain.model.PinErrorException
import com.barkfluff.client.domain.model.FederatedChatStatus
import com.barkfluff.client.history.HistoryChatKey
import com.barkfluff.client.history.HistoryReplyPreviews
import com.barkfluff.client.history.HistoryTargetMissingException
import com.barkfluff.client.history.HistoryWindowSnapshot
import com.barkfluff.client.history.MessageHistoryHub
import com.barkfluff.client.history.MessageHistoryUnsupportedException
import com.barkfluff.client.send.OutgoingMessageQueue
import com.barkfluff.client.send.OutgoingMessageSnapshot
import com.barkfluff.client.send.MediaDimensions
import com.barkfluff.client.send.applyKnownOutgoingMediaDimensions
import com.barkfluff.client.send.AttachmentSpec
import com.barkfluff.client.send.SendJob
import com.barkfluff.client.notifications.NotificationCoordinator
import com.barkfluff.client.notifications.isPushPreview
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.io.File
import barkfluff.files.FilesApiOuterClass.UploadFileType
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel

/**
 * Активный ответ (reply): messageId оригинала + данные для превью-бара.
 */
data class PendingReply(
    val messageId: Long,
    val senderId: Long,
    val senderName: String?,
    val text: String,
    val attachments: List<Shared.MessageAttachment>,
    /** Процитированный фрагмент; null — ответ на сообщение целиком. */
    val quote: Shared.ReplyQuote? = null,
)

/**
 * Активное редактирование: messageId + исходный текст и file_id существующих вложений
 * (передаются в EditMessage без изменений).
 */
data class PendingEdit(
    val messageId: Long,
    val text: String,
    val fileIds: List<String>,
)

/** Metadata that is stable for the lifetime of a regular chat session. */
data class ChatSessionState(
    val chatId: String = "",
    val title: String = "",
    val avatarFileId: String? = null,
    val isGroupChat: Boolean = false,
    val isChatMuted: Boolean = false,
    val otherUserId: Long = 0L,
    val isFederated: Boolean = false,
    val remotePeerUuid: String = "",
    val remotePeerServerName: String = "",
    val federatedStatus: FederatedChatStatus = FederatedChatStatus.UNSPECIFIED,
    val pinnedCount: Int = 0,
    val pinnedPreview: String = "",
    val firstPinnedMessageId: Long = 0L,
)

/** Timeline rows are immutable projections; pagination cursors stay outside the renderer. */
data class TimelineState(
    val rows: List<MessageItem> = emptyList(),
    val isLoading: Boolean = false,
    val firstVisibleMessageId: Long = 0L,
    val lastVisibleMessageId: Long = 0L,
    val target: MessageTarget? = null,
    /** Хвост загружен и ждёт прокрутки вниз после коммита списка. */
    val scrollToLatest: Boolean = false,
    val hasConfirmedEmptyHistory: Boolean = false,
    val scrollAnchorRevision: Long = 0L,
    val opening: ChatOpening = ChatOpening.Loading(),
)

internal fun visibleConfirmedIncomingReadIds(
    visibleMessageIds: Collection<Long>,
    currentUserId: Long,
    alreadyQueuedMessageIds: Set<Long>,
    confirmedMessage: (Long) -> Shared.Message?,
): List<Long> = visibleMessageIds.asSequence()
    .filter { it > 0L }
    .distinct()
    .mapNotNull(confirmedMessage)
    .filter { message ->
        message.senderId != currentUserId &&
            !message.isPushPreview() &&
            currentUserId !in message.readByList &&
            message.id !in alreadyQueuedMessageIds
    }
    .map { it.id }
    .toList()

/** Text, reply/edit mode and accepted preview attachments survive Activity recreation. */
data class ComposerState(
    val text: String = "",
    val pendingReply: PendingReply? = null,
    val pendingEdit: PendingEdit? = null,
    val attachmentPaths: List<String> = emptyList(),
    val attachmentKinds: List<String> = emptyList(),
    val draftGeneration: Long? = null,
    val isRestoring: Boolean = false,
    val voiceSourcePath: String? = null,
    val isVoiceStaging: Boolean = false,
    val voiceWaveform: ByteString = ByteString.EMPTY,
    val isRestoringAttachments: Boolean = false,
    val isSending: Boolean = false,
)

/** Selection is a value object; the adapter never owns this set. */
data class SelectionState(
    val selectedMessageIds: Set<Long> = emptySet(),
    val isActive: Boolean = false,
) {
    val isEmpty: Boolean get() = selectedMessageIds.isEmpty()
}

/** Presence is ephemeral and is rebuilt from subscriptions after process death. */
data class PresenceState(
    val onlineUserIds: Set<Long> = emptySet(),
    val typingUserIds: Set<Long> = emptySet(),
    val lastSeenEpochMillisByUser: Map<Long, Long> = emptyMap(),
)

/**
 * Single immutable state boundary for a regular chat.
 *
 * The computed properties below preserve the old rendering call sites while callers migrate to
 * the explicit session/timeline/composer/selection/presence components.
 */
data class ChatUiState(
    val session: ChatSessionState = ChatSessionState(),
    val timeline: TimelineState = TimelineState(),
    val composer: ComposerState = ComposerState(),
    val selection: SelectionState = SelectionState(),
    val presence: PresenceState = PresenceState(),
) {
    val chatTitle: String get() = session.title
    val chatAvatarFileId: String? get() = session.avatarFileId
    val isGroupChat: Boolean get() = session.isGroupChat
    val isChatMuted: Boolean get() = session.isChatMuted
    val otherUserId: Long get() = session.otherUserId
    val items: List<MessageItem> get() = timeline.rows
    val isLoading: Boolean get() = timeline.isLoading
    val pendingReply: PendingReply? get() = composer.pendingReply
    val pendingEdit: PendingEdit? get() = composer.pendingEdit
    val pinnedCount: Int get() = session.pinnedCount
    val pinnedPreview: String get() = session.pinnedPreview
    val firstPinnedMessageId: Long get() = session.firstPinnedMessageId
}

/** Intents accepted by the regular-chat state boundary. */
sealed interface ChatIntent {
    data class Initialize(
        val chatId: String,
        val title: String,
        val avatarFileId: String?,
        val isGroupChat: Boolean,
        val otherUserId: Long,
        val supportsDrafts: Boolean,
        val targetMessageId: Long = 0L,
        val targetFromLocalCache: Boolean = false,
        val firstUnreadMessageId: Long = 0L,
        val notificationMessageId: Long = 0L,
        val isFederated: Boolean = false,
        val remotePeerUuid: String = "",
        val remotePeerServerName: String = "",
        val federatedStatus: FederatedChatStatus = FederatedChatStatus.UNSPECIFIED,
    ) : ChatIntent
    data class NavigateToMessage(
        val messageId: Long,
        val fromLocalCache: Boolean = false,
        val quote: Shared.ReplyQuote? = null,
    ) : ChatIntent
    /** Возврат к запомненной позиции; [messageId] 0 — к хвосту. [latestMessageId] нужен для хвоста из кеша. */
    data class RestorePosition(val messageId: Long, val offsetPx: Int, val latestMessageId: Long) : ChatIntent
    data object LatestNavigationHandled : ChatIntent
    data class MessageNavigationHandled(val requestId: Long) : ChatIntent
    data object Load : ChatIntent
    data object LoadUp : ChatIntent
    data object LoadDown : ChatIntent
    data object StartCatchUp : ChatIntent
    data class TextChanged(val text: String) : ChatIntent
    data class TypingChanged(val text: String) : ChatIntent
    data object StopTyping : ChatIntent
    data class Send(val text: String, val fileIds: List<String> = emptyList()) : ChatIntent
    data class SendMedia(val job: SendJob) : ChatIntent
    data class StageVoice(val file: File, val sendImmediately: Boolean = false) : ChatIntent
    data object DiscardVoice : ChatIntent
    data class StageAttachment(
        val uri: Uri,
        val kind: String,
        val fileName: String? = null,
        val mimeType: String? = null,
    ) : ChatIntent
    data class RemoveAttachment(val attachmentIndex: Int) : ChatIntent
    data class SetReply(val item: MessageItem, val quote: Shared.ReplyQuote? = null) : ChatIntent
    data object ClearReply : ChatIntent
    data class SetEdit(val item: MessageItem) : ChatIntent
    data object ClearEdit : ChatIntent
    data class SaveDraft(val text: String, val immediate: Boolean = false) : ChatIntent
    data class ToggleSelection(val messageId: Long) : ChatIntent
    data class SetSelection(val messageIds: Set<Long>) : ChatIntent
    data class SelectRange(
        val orderedMessageIds: List<Long>,
        val startMessageId: Long,
        val endMessageId: Long,
        val selected: Boolean = true,
        val baseSelection: Set<Long>? = null,
    ) : ChatIntent
    data object ClearSelection : ChatIntent
    data class TogglePin(val item: MessageItem) : ChatIntent
    data class Delete(val messageId: Long) : ChatIntent
    data class RetryOutgoing(val operationId: String) : ChatIntent
    data class CancelOutgoing(val operationId: String) : ChatIntent
    data class SetMuted(val muted: Boolean) : ChatIntent
}

/** One-shot UI effects. Delivery is buffered so a draft/recovery effect is not a lost event. */
sealed interface ChatEffect {
    data class ToastRes(val resId: Int, val formatArg: String? = null) : ChatEffect
    data class DraftRestored(val text: String) : ChatEffect
    data class AttachmentStaged(val source: Uri) : ChatEffect
    data class AttachmentStageFailed(val source: Uri) : ChatEffect
    data class SendAccepted(val text: String, val voiceOperationId: String? = null) : ChatEffect
    data object SendRejected : ChatEffect
    data object FinishActivity : ChatEffect
}

internal fun insertMessageInChronologicalOrder(
    target: MutableList<MessageItem>,
    message: Shared.Message,
    item: MessageItem,
    messageForId: (Long) -> Shared.Message?,
    startOfDay: (Long) -> Long,
    dateSeparator: (Long) -> MessageItem,
) {
    fun isConfirmed(row: MessageItem): Boolean =
        (row.type == MessageType.MESSAGE || row.type == MessageType.SYSTEM) && messageForId(row.messageId) != null

    val messageDate = startOfDay(message.sentAt.seconds * 1000)
    val laterIndex = target.indexOfFirst { row ->
        isConfirmed(row) && messageForId(row.messageId)?.let {
            messageChronologicalOrder.compare(it, message) > 0
        } == true
    }

    if (laterIndex >= 0) {
        val later = target[laterIndex]
        val laterDate = startOfDay(later.timestamp)
        val previous = target.subList(0, laterIndex).lastOrNull(::isConfirmed)
        val previousDate = previous?.let { startOfDay(it.timestamp) }
        var dateHeaderIndex: Int? = null
        if (laterDate != messageDate) {
            for (index in laterIndex - 1 downTo 0) {
                val row = target[index]
                if (isConfirmed(row) && startOfDay(row.timestamp) != laterDate) break
                if (row.type == MessageType.DATE_SEPARATOR) {
                    dateHeaderIndex = index
                    break
                }
            }
        }
        var insertIndex = dateHeaderIndex ?: laterIndex
        if (laterDate == messageDate && target.getOrNull(insertIndex - 1)?.type == MessageType.UNREAD_SEPARATOR) {
            insertIndex--
        }
        val needsDateHeader = previousDate != messageDate && laterDate != messageDate
        if (needsDateHeader) target.add(insertIndex++, dateSeparator(messageDate))
        target.add(insertIndex, item)
        return
    }

    val footerIndex = target.indexOfLast { it.type == MessageType.FOOTER }
    var insertIndex = if (footerIndex >= 0) footerIndex else target.size
    val lastItem = target.getOrNull(insertIndex - 1)
    if (lastItem != null && (lastItem.type == MessageType.MESSAGE || lastItem.type == MessageType.SYSTEM)) {
        if (startOfDay(lastItem.timestamp) != messageDate) target.add(insertIndex++, dateSeparator(messageDate))
    } else if (lastItem == null) {
        target.add(insertIndex++, dateSeparator(messageDate))
    }
    target.add(insertIndex, item)
}

/**
 * Состояние экрана чата, переживающее пересоздание Activity (recreate при смене chatId
 * очищает ViewModelStore, поэтому каждый чат получает свежий VM). Владеет списком сообщений
 * (включая разделители дат/непрочитанных и оптимистичные плейсхолдеры), пагинацией,
 * realtime-событиями, закрепами и режимами reply/edit. Process death восстанавливается
 * через SavedStateHandle (pendingReply/pendingEdit) + Room-кэш истории + черновики.
 */
@HiltViewModel
class ChatViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val authGateway: AuthGateway,
    private val messageGateway: MessageGateway,
    private val realtimeService: RealtimeService,
    private val realtimeGateway: RealtimeGateway,
    private val presenceGateway: PresenceGateway,
    private val chatCacheRepository: ChatCacheRepository,
    private val chatDraftRepository: ChatDraftRepository,
    private val composerAttachmentStore: ComposerAttachmentStore,
    private val outgoingMessageQueue: OutgoingMessageQueue,
    private val messageHistoryHub: MessageHistoryHub,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    companion object {
        private const val TAG = "ChatViewModel"
        private const val PAGE_SIZE = 30
        private const val KEY_PENDING_REPLY = "pending_reply_message_id"
        private const val KEY_PENDING_REPLY_QUOTE_TEXT = "pending_reply_quote_text"
        private const val KEY_PENDING_REPLY_QUOTE_OFFSET = "pending_reply_quote_offset"
        private const val KEY_PENDING_EDIT = "pending_edit_message_id"
        private const val KEY_SELECTED_MESSAGE_IDS = "selected_message_ids"
        private const val KEY_CHAT_ID = "chat_id"
        private const val KEY_TARGET_MESSAGE = "target_message_id"
        /** Синхронизация истории по чанкам не должна держать открытие экрана дольше этого срока. */
        private const val CHUNK_SYNC_TIMEOUT_MS = 15_000L
    }

    private val _uiState = MutableStateFlow(ChatUiState())
    /** The only state surface exposed to the regular-chat Activity. */
    val state: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private val effectChannel = Channel<ChatEffect>(Channel.BUFFERED)
    val effects: Flow<ChatEffect> = effectChannel.receiveAsFlow()

    private val selectionReducer = SelectionReducer()
    private val composerReducer = ChatComposer()
    private val rowProjector = MessageRowProjector()
    private val regularChatSession = RegularChatSession(messageGateway, chatCacheRepository)
    private val networkAvailability = (appContext as BarkFluffApplication).networkAvailability
    private val hasNetwork: Boolean get() = networkAvailability.value != NetworkAvailability.NONE
    private val confirmedTimeline = ConfirmedMessageTimeline()
    private var targetFromLocalCache = false
    private val messageNavigator = MessageNavigator { id, before, after ->
        val scope = cacheScope
        if ((targetFromLocalCache || !hasNetwork) && scope != null) {
            Result.success(chatCacheRepository.cachedRegularMessageWindow(scope, chatId, id, before, after).orEmpty())
        } else if (hasNetwork) {
            messageGateway.loadMessages(chatId, fromMessageId = id, offsetBefore = before, offsetAfter = after)
        } else {
            Result.success(emptyList())
        }
    }
    private val presenceSession by lazy { ChatPresenceSession(realtimeGateway, viewModelScope) }

    // История по чанкам: null или unsupported — экран работает прежним путём целиком.
    private val chunkHistoryLock = Mutex()
    private var chunkHistory: ChunkChatHistory? = null
    private var chunkHistoryUnsupported = false
    private var chunkWindow: HistoryWindowSnapshot<Shared.Message>? = null
    private val chunkReplyPreviews = mutableMapOf<Long, Shared.ReplyInfo>()
    /** Удаления, известные экрану: позднее событие или прежнее окно чанков не вернёт их цитаты. */
    private val deletedOriginalIds = mutableSetOf<Long>()

    private fun emitEffect(effect: ChatEffect) {
        effectChannel.trySend(effect)
    }

    /** Reducer entry point for new callers. Legacy convenience methods delegate to the same path. */
    fun dispatch(intent: ChatIntent) {
        when (intent) {
            is ChatIntent.Initialize -> initialize(
                chatId = intent.chatId,
                title = intent.title,
                avatarFileId = intent.avatarFileId,
                isGroupChat = intent.isGroupChat,
                otherUserId = intent.otherUserId,
                supportsDrafts = intent.supportsDrafts,
                targetMessageId = intent.targetMessageId,
                targetFromLocalCache = intent.targetFromLocalCache,
                initialFirstUnreadMessageId = intent.firstUnreadMessageId,
                notificationMessageId = intent.notificationMessageId,
                isFederated = intent.isFederated,
                remotePeerUuid = intent.remotePeerUuid,
                remotePeerServerName = intent.remotePeerServerName,
                federatedStatus = intent.federatedStatus,
            )
            is ChatIntent.NavigateToMessage -> navigateToMessage(intent.messageId, intent.fromLocalCache, quote = intent.quote)
            is ChatIntent.RestorePosition -> {
                restoreLatestMessageId = intent.latestMessageId
                if (intent.messageId > 0L) navigateToMessage(intent.messageId, offsetPx = intent.offsetPx) else navigateToLatest()
            }
            ChatIntent.LatestNavigationHandled -> {
                setScrollToLatest(false)
                (opening as? ChatOpening.Loading)?.let { setOpening(it.atTail(serverConfirmed = false)) }
                if (opening.awaitingNotification) onStartCatchUp()
            }
            is ChatIntent.MessageNavigationHandled -> {
                val target = messageNavigator.pending
                if (target?.requestId == intent.requestId) {
                    acknowledgeMessageNavigation(intent.requestId)
                    if (opening.awaitingNotification) {
                        // Returning from search may have interrupted a reconnect.
                        if (target.offsetPx != null) onStartCatchUp()
                    } else if (opening != ChatOpening.Denied) setOpening(ChatOpening.Positioned)
                }
            }
            ChatIntent.Load -> loadMessages()
            ChatIntent.LoadUp -> loadMessagesUp()
            ChatIntent.LoadDown -> loadMessagesDown()
            ChatIntent.StartCatchUp -> onStartCatchUp()
            is ChatIntent.TextChanged -> updateComposerText(intent.text)
            is ChatIntent.TypingChanged -> presenceSession.textChanged(intent.text)
            ChatIntent.StopTyping -> presenceSession.stopTyping(sendCancel = true)
            is ChatIntent.Send -> sendMessage(intent.text, intent.fileIds)
            is ChatIntent.SendMedia -> enqueueMedia(intent.job)
            is ChatIntent.StageVoice -> stageVoice(intent)
            ChatIntent.DiscardVoice -> discardVoice()
            is ChatIntent.StageAttachment -> stageAttachment(intent)
            is ChatIntent.RemoveAttachment -> removeComposerAttachment(intent.attachmentIndex)
            is ChatIntent.SetReply -> setPendingReply(intent.item, intent.quote)
            ChatIntent.ClearReply -> clearPendingReply()
            is ChatIntent.SetEdit -> setPendingEdit(intent.item)
            ChatIntent.ClearEdit -> clearPendingEdit()
            is ChatIntent.SaveDraft -> saveDraft(intent.text, intent.immediate)
            is ChatIntent.ToggleSelection -> toggleSelection(intent.messageId)
            is ChatIntent.SetSelection -> setSelection(intent.messageIds)
            is ChatIntent.SelectRange -> selectRange(intent)
            ChatIntent.ClearSelection -> clearSelection()
            is ChatIntent.TogglePin -> togglePinForMessage(intent.item)
            is ChatIntent.Delete -> deleteMessage(intent.messageId)
            is ChatIntent.RetryOutgoing -> retryOutgoing(intent.operationId)
            is ChatIntent.CancelOutgoing -> cancelOutgoing(intent.operationId)
            is ChatIntent.SetMuted -> setChatMuted(intent.muted)
        }
    }

    private val globalParam = GlobalParam(appContext)
    private val currentUserId = globalParam.userId
    private val chatPresence = ChatPresence(currentUserId)

    private var initialized = false
    private var chatId: String = ""
    private var supportsDrafts = false
    private var cacheScope: CacheScope? = null
    private var presenceUserIds: List<Long> = emptyList()
    private var presenceStatusJob: Job? = null

    // Пагинация
    private var firstVisibleMessageId = 0L
    private var lastVisibleMessageId = 0L
    private val recoveryCursor = ChatRecoveryCursor()
    private var hasMoreMessagesUp = true
    private var hasMoreMessagesDown = true
    /** Загружено всё до последнего сообщения: низ ленты совпадает с низом чата. */
    val isLatestLoaded: Boolean get() = !hasMoreMessagesDown
    private var isLoadingMessages = false
    private var loadMessagesJob: Job? = null
    private var catchUpJob: Job? = null
    private var catchUpRequested = false
    private var preserveScrollDuringCatchUp = false
    private var initialLoadJob: Job? = null
    private var timelineLoadVersion = 0L
    private var isAnchoredTimeline = false
    private var restoreLatestMessageId = 0L
    private var firstUnreadMessageId = 0L
    private var notificationMessageId = 0L
    private val opening get() = state.value.timeline.opening
    private val openingAnchor get() = if (opening is ChatOpening.Loading) {
        openingAnchors(firstUnreadMessageId, notificationMessageId).firstOrNull() ?: 0L
    } else firstUnreadMessageId
    private val locallyQueuedReadMessageIds = mutableSetOf<Long>()

    // Черновик
    private var draftSaveJob: Job? = null
    private var draftRestored = false
    private var isRestoringDraft = false
    /** Prevents a newly-picked preview from being mistaken for the send in flight. */
    @Volatile private var sendInFlight = false
    private var composerGenerationCounter = 0L
    private var observedOutgoingOperationIds = emptySet<String>()
    private val clearedDraftOperations = mutableSetOf<String>()
    private var latestOutgoingSnapshots: List<OutgoingMessageSnapshot> = emptyList()
    private val rememberedOutgoingMediaDimensions = mutableMapOf<String, MediaDimensions>()

    // Закреплённые сообщения
    private val pinnedById = mutableMapOf<Long, Shared.PinnedMessageInfo>()
    private val pinnedSorted = mutableListOf<Shared.PinnedMessageInfo>()
    private var pinnedTotalCount = 0

    /**
     * Идемпотентная инициализация под конкретный чат. При recreate() того же чата
     * состояние уже живо и перезагрузка не выполняется.
     */
    fun initialize(
        chatId: String,
        title: String,
        avatarFileId: String?,
        isGroupChat: Boolean,
        otherUserId: Long,
        supportsDrafts: Boolean,
        targetMessageId: Long = 0L,
        targetFromLocalCache: Boolean = false,
        initialFirstUnreadMessageId: Long = 0L,
        notificationMessageId: Long = 0L,
        isFederated: Boolean = false,
        remotePeerUuid: String = "",
        remotePeerServerName: String = "",
        federatedStatus: FederatedChatStatus = FederatedChatStatus.UNSPECIFIED,
    ) {
        if (initialized) {
            if (this.chatId != chatId) {
                Log.w(TAG, "initialize: VM уже привязан к ${this.chatId}, игнорируем $chatId")
            }
            return
        }
        initialized = true
        this.chatId = chatId
        this.supportsDrafts = supportsDrafts
        this.targetFromLocalCache = targetFromLocalCache
        this.notificationMessageId = notificationMessageId
        firstUnreadMessageId = initialFirstUnreadMessageId.takeIf { it > 0L } ?: 0L
        cacheScope = CacheScope.from(globalParam)
        savedStateHandle[KEY_CHAT_ID] = chatId
        val target = (if (notificationMessageId > 0) 0L else savedStateHandle.get<Long>(KEY_TARGET_MESSAGE) ?: targetMessageId)
            .takeIf { it > 0L }?.let { messageNavigator.request(it) }
        savedStateHandle[KEY_TARGET_MESSAGE] = target?.messageId
        isAnchoredTimeline = target != null

        _uiState.value = ChatUiState(
            session = ChatSessionState(
                chatId = chatId,
                title = title,
                avatarFileId = avatarFileId,
                isGroupChat = isGroupChat,
                otherUserId = otherUserId,
                isFederated = isFederated,
                remotePeerUuid = remotePeerUuid,
                remotePeerServerName = remotePeerServerName,
                federatedStatus = federatedStatus,
            ),
            timeline = TimelineState(
                target = target,
                opening = ChatOpening.Loading(fromNotification = notificationMessageId > 0L),
            ),
            composer = ComposerState(isRestoring = supportsDrafts, isRestoringAttachments = true),
        )

        configurePresence(if (isGroupChat) emptyList() else listOf(otherUserId))
        restoreSelection()
        restoreFromSavedState()
        subscribeToRealtimeEvents()
        subscribeToOutgoingMessages()
        viewModelScope.launch {
            chatCacheRepository.removedMessages.collect { removed ->
                if (removed.scope == cacheScope && removed.chatId.equals(chatId, ignoreCase = true)) {
                    removed.messageIds?.let(::onOriginalsDeleted)
                }
            }
        }
        viewModelScope.launch {
            chatCacheRepository.chatReadOverlayEvents.collect { event ->
                if (event is ChatReadRejected &&
                    event.scopeId == cacheScope?.id && event.chatId == chatId &&
                    cacheScope == CacheScope.from(globalParam)
                ) {
                    // Permanent failures are terminal for this open timeline. Keeping these IDs
                    // in the in-memory set prevents a visible row from recreating the same work.
                    locallyQueuedReadMessageIds.addAll(event.messageIds)
                }
            }
        }
        loadChatInfoAndMessages()
        loadPinnedMessages()
        viewModelScope.launch {
            var previous = networkAvailability.value
            networkAvailability.collect { availability ->
                updateQueuedOutgoingNetworkStatus(availability)
                val restored = availability.isRestoredFrom(previous)
                previous = availability
                if (availability == NetworkAvailability.NONE) {
                    catchUpRequested = false
                    catchUpJob?.cancel()
                }
                if (restored) {
                    onStartCatchUp()
                    loadPinnedMessages()
                }
            }
        }
        viewModelScope.launch {
            realtimeService.messagesConnectionEpoch.drop(1).collect {
                onStartCatchUp()
            }
        }
        restoreDraft()
        restoreComposerAttachments()
    }

    /** Copies a picked URI before it is exposed as an accepted composer preview. */
    private fun stageVoice(intent: ChatIntent.StageVoice) {
        if (sendInFlight || state.value.composer.isVoiceStaging || state.value.composer.isRestoring || state.value.composer.isRestoringAttachments) return
        val scope = cacheScope ?: return
        val current = state.value.composer
        if (current.attachmentPaths.isNotEmpty()) return
        _uiState.value = state.value.copy(composer = current.copy(
            voiceSourcePath = intent.file.absolutePath,
            voiceWaveform = ByteString.EMPTY,
            isVoiceStaging = true,
        ))
        viewModelScope.launch {
            try {
                // Persist the reply before publishing the accepted voice preview.
                val draft = withContext(NonCancellable) {
                    val savedDraft = chatDraftRepository.edit(
                        chatId, current.text, current.pendingReply?.messageId ?: 0L, current.pendingReply?.quote,
                    )
                    // MediaRecorder's OGG granules can retain paused wall time. Repair only
                    // the new local recording, on IO, before publishing a playable preview.
                    withContext(Dispatchers.IO) { com.barkfluff.client.voice.OggOpusTimeline.normalize(intent.file) }
                    savedDraft
                }
                // Leaving the chat may interrupt decoding, but must still commit the recording.
                val waveform = try {
                    runInterruptible(Dispatchers.IO) { AudioWaveformExtractor.extractVoice(intent.file) }
                } catch (_: CancellationException) {
                    ByteString.EMPTY
                }
                val attachment = withContext(NonCancellable) {
                    composerAttachmentStore.stageFile(
                        scope, chatId, intent.file, nextComposerGeneration(),
                        OutgoingAttachmentKind.VOICE.name, "voice.ogg", "audio/ogg", waveform,
                    ).also { intent.file.delete() }
                }
                if (!isActive) return@launch
                val latest = state.value
                _uiState.value = latest.copy(composer = composerReducer.stagedAttachment(
                    latest.composer, attachment.path, attachment.kind, attachment.voiceWaveform,
                ).copy(voiceSourcePath = null, isVoiceStaging = false, draftGeneration = draft?.generation))
                if (intent.sendImmediately) sendMessage("")
            } catch (error: Exception) {
                _uiState.value = state.value.copy(composer = state.value.composer.copy(isVoiceStaging = false))
                emitEffect(ChatEffect.ToastRes(R.string.voice_draft_save_failed))
            }
        }
    }

    private fun discardVoice() {
        val composer = state.value.composer
        if (composer.isVoiceStaging || sendInFlight) return
        composer.voiceSourcePath?.let { File(it).delete() }
        _uiState.value = state.value.copy(composer = composer.copy(voiceSourcePath = null, voiceWaveform = ByteString.EMPTY))
        composer.attachmentKinds.indexOf(OutgoingAttachmentKind.VOICE.name)
            .takeIf { it >= 0 }?.let(::removeComposerAttachment)
    }

    private fun stageAttachment(intent: ChatIntent.StageAttachment) {
        val scope = cacheScope ?: run {
            emitEffect(ChatEffect.AttachmentStageFailed(intent.uri))
            emitEffect(ChatEffect.ToastRes(R.string.message_send_error, "No active chat scope"))
            return
        }
        if (sendInFlight) {
            emitEffect(ChatEffect.AttachmentStageFailed(intent.uri))
            emitEffect(ChatEffect.ToastRes(R.string.message_send_error, "Message is being queued"))
            return
        }
        // Attachment generations are local handoff generations, not just the remote draft
        // revision. Keeping them monotonic lets a later preview survive an older enqueue.
        val generation = nextComposerGeneration()
        viewModelScope.launch {
            runCatching {
                composerAttachmentStore.stageUri(
                    scope = scope,
                    chatId = chatId,
                    uri = intent.uri,
                    generation = generation,
                    kind = intent.kind,
                    fileName = intent.fileName,
                    mimeType = intent.mimeType,
                )
            }.onSuccess { attachment ->
                composerGenerationCounter = maxOf(composerGenerationCounter, attachment.generation)
                val state = _uiState.value
                _uiState.value = state.copy(
                    composer = composerReducer.stagedAttachment(
                        state.composer,
                        attachment.path,
                        attachment.kind,
                    )
                )
                emitEffect(ChatEffect.AttachmentStaged(intent.uri))
            }.onFailure { error ->
                Log.w(TAG, "Composer attachment staging failed", error)
                emitEffect(ChatEffect.AttachmentStageFailed(intent.uri))
                emitEffect(ChatEffect.ToastRes(R.string.message_send_error, error.message.orEmpty()))
            }
        }
    }

    fun removeComposerAttachment(attachmentIndex: Int) {
        if (sendInFlight || state.value.composer.isVoiceStaging || state.value.composer.isRestoring || state.value.composer.isRestoringAttachments) return
        val scope = cacheScope ?: return
        viewModelScope.launch {
            composerAttachmentStore.remove(scope, chatId, attachmentIndex)
            val state = _uiState.value
            val path = state.composer.attachmentPaths.getOrNull(attachmentIndex)
            if (path != null) {
                _uiState.value = state.copy(
                    composer = composerReducer.removeAttachment(state.composer, path)
                )
            }
        }
    }

    private fun restoreComposerAttachments() {
        val scope = cacheScope ?: run {
            _uiState.value = state.value.copy(composer = state.value.composer.copy(isRestoringAttachments = false))
            return
        }
        viewModelScope.launch {
            try {
                runCatching { composerAttachmentStore.cleanupOrphans(scope) }
                    .onFailure { Log.w(TAG, "Composer orphan cleanup failed", it) }
                val restored = composerAttachmentStore.restore(scope, chatId)
                if (restored.isEmpty()) return@launch
                composerGenerationCounter = maxOf(
                    composerGenerationCounter,
                    restored.maxOf { it.generation },
                )

                // A queue row may already own the preview when the old process died between QUEUED
                // and clearAfterEnqueue. Clear only that generation, then render any newer records.
                val handoffGeneration = restored.maxOf { it.generation }
                val handedOff = outgoingMessageQueue.hasDurableHandoff(chatId, handoffGeneration)
                val pending = if (handedOff) {
                    composerAttachmentStore.clearAfterEnqueue(scope, chatId, handoffGeneration)
                    composerAttachmentStore.restore(scope, chatId)
                } else restored
                val remaining = composerAttachmentStore.restoreVoiceWaveform(scope, chatId, pending)
                if (handedOff) {
                    val state = _uiState.value
                    _uiState.value = if (remaining.isEmpty()) {
                        state.copy(
                            composer = composerReducer.clearAfterDurableEnqueue(
                                state.composer,
                                handoffGeneration,
                            )
                        )
                    } else {
                        composerReducer.clearAfterDurableEnqueue(
                            state.composer,
                            handoffGeneration,
                            remaining,
                        ).let { next -> state.copy(composer = next) }
                    }
                    return@launch
                }

                val state = _uiState.value
                val ordered = remaining.sortedBy { it.attachmentIndex }
                // Merge with a preview that completed while restore was reading Room; never let a
                // stale restore result remove a newly accepted path.
                val currentPaths = state.composer.attachmentPaths
                val currentKinds = state.composer.attachmentKinds
                val currentEntries = currentPaths.mapIndexed { index, path ->
                    path to currentKinds.getOrNull(index).orEmpty().ifBlank { OutgoingAttachmentKind.DOCUMENT.name }
                }
                val restoredEntries = ordered.map { it.path to it.kind }
                val restoredPathSet = restoredEntries.mapTo(HashSet()) { it.first }
                val merged = restoredEntries + currentEntries.filterNot { it.first in restoredPathSet }
                _uiState.value = state.copy(
                    composer = state.composer.copy(
                        attachmentPaths = merged.map { it.first },
                        attachmentKinds = merged.map { it.second },
                        voiceWaveform = ordered.firstOrNull { it.kind == OutgoingAttachmentKind.VOICE.name }
                            ?.voiceWaveform ?: state.composer.voiceWaveform,
                        draftGeneration = state.composer.draftGeneration
                            ?: ordered.maxOfOrNull { it.generation },
                    )
                )
            } finally {
                _uiState.value = state.value.copy(composer = state.value.composer.copy(isRestoringAttachments = false))
            }

        }
    }

    private fun nextComposerGeneration(): Long {
        val next = maxOf(
            composerGenerationCounter,
            _uiState.value.composer.draftGeneration ?: 0L,
        ) + 1L
        composerGenerationCounter = next
        return next
    }

    /** Starts the chat-scoped presence subscriptions and hydrates their initial status. */
    private fun configurePresence(userIds: List<Long>) {
        if (chatId.isBlank()) return
        val normalized = userIds
            .filter { it > 0L && it != currentUserId }
            .distinct()
        if (normalized == presenceUserIds && presenceStatusJob?.isActive == true) return
        presenceUserIds = normalized
        presenceSession.start(chatId, normalized)
        presenceStatusJob?.cancel()
        if (normalized.isEmpty()) return
        presenceStatusJob = viewModelScope.launch {
            presenceGateway.status(normalized).onSuccess { statuses ->
                statuses.forEach { status ->
                    val next = chatPresence.online(
                        state = _uiState.value.presence,
                        userId = status.userId,
                        isOnline = status.isOnline,
                        lastSeenEpochMillis = status.lastSeenEpochMillis,
                    )
                    if (next != _uiState.value.presence) {
                        _uiState.value = _uiState.value.copy(presence = next)
                    }
                }
            }
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Загрузка сообщений и пагинация
    // ═══════════════════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════════════════
    // История по чанкам (обычный чат)
    // ═══════════════════════════════════════════════════════════════

    /** Подключает историю по чанкам один раз. Без сессии аккаунта или при unsupported экран остаётся на legacy-пути. */
    private suspend fun ensureChunkHistory(): ChunkChatHistory? = chunkHistoryLock.withLock {
        if (chunkHistoryUnsupported) return@withLock null
        chunkHistory?.let { return@withLock it }
        val scope = cacheScope ?: return@withLock null
        val session = messageHistoryHub.sessionFor(scope) ?: return@withLock null
        ChunkChatHistory(session, chatId, messageGateway).also { history ->
            chunkHistory = history
            viewModelScope.launch { history.committed.collect { onChunkHistoryCommitted() } }
        }
    }

    /** История по чанкам подключена и не отключена (unsupported). Окно при этом может быть ещё не показано. */
    private fun chunkHistoryEnabled(): Boolean = chunkHistory != null && !chunkHistoryUnsupported

    /** Окно показано из чанков: события и синхронизация идут через хаб, а не через legacy-список. */
    private fun chunkHistoryActive(): Boolean = chunkHistoryEnabled() && chunkWindow != null

    /** Показывает окно и запускает догрузку прочтений и превью ответов для него. */
    private fun showChunkWindow(snapshot: HistoryWindowSnapshot<Shared.Message>) {
        applyChunkWindow(snapshot)
        val history = chunkHistory ?: return
        val version = timelineLoadVersion
        viewModelScope.launch {
            // An entirely deleted page has no rows to trigger RecyclerView pagination.
            var page = snapshot
            while (page.hasOlder && page.messages.isNotEmpty() && page.messages.all { it.isDeleted }) {
                val older = history.loadOlder().getOrNull() ?: break
                if (chunkWindow !== page || timelineLoadVersion != version) return@launch
                if (older.window.firstSequence >= page.window.firstSequence) break
                applyChunkWindow(older)
                page = older
            }
            refreshChunkExtras()
        }
    }

    private fun applyChunkWindow(snapshot: HistoryWindowSnapshot<Shared.Message>) {
        chunkWindow = snapshot
        applyChunkWindowRows(snapshot)
        val removedIds = snapshot.messages.filter { it.isDeleted }.mapTo(mutableSetOf()) { it.id }
        if (removedIds.isNotEmpty()) viewModelScope.launch { notifyMessagesRemoved(removedIds) }
    }

    /** Строки окна: прочтения и превью из памяти; отметки удаления остаются в окне для пагинации. */
    private fun applyChunkWindowRows(snapshot: HistoryWindowSnapshot<Shared.Message>) {
        val history = chunkHistory ?: return
        val messages = history.withKnownReads(snapshot.messages).map { message ->
            val preview = chunkReplyPreviews[message.id]
            if (preview != null && message.replyToMessageId > 0L && !message.hasReplyTo()) {
                message.toBuilder().setReplyTo(preview).build()
            } else {
                message
            }
        }
        displayMessages(messages)
        reconcileSelection(messages.filterNot { it.isDeleted }.map { it.id }.toSet())
        val sorted = messages.sortedWith(messageChronologicalOrder)
        firstVisibleMessageId = sorted.firstOrNull()?.id ?: 0L
        lastVisibleMessageId = sorted.lastOrNull()?.id ?: 0L
        recoveryCursor.recordHistory(sorted)
        hasMoreMessagesUp = snapshot.hasOlder
        hasMoreMessagesDown = snapshot.hasNewer
        isAnchoredTimeline = snapshot.hasNewer
        if (!snapshot.hasOlder && !snapshot.hasNewer && messages.all { it.isDeleted }) {
            _uiState.value = _uiState.value.copy(timeline = _uiState.value.timeline.copy(hasConfirmedEmptyHistory = true))
        }
    }

    /** Прочтения окна и превью ответов догружаются после показа; изменение перерисовывает то же окно. */
    private suspend fun refreshChunkExtras() {
        val history = chunkHistory ?: return
        val window = chunkWindow ?: return
        val readsChanged = try {
            history.refreshReads(window.messages.map { it.id })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            handleChunkFailure(error, dropWindow = false)
            false
        }
        // Ошибка оставляет прежние превью: пустой результат не должен стирать цитаты окна.
        val previews = try {
            history.replyPreviewsFor(window.messages)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            handleChunkFailure(error, dropWindow = false)
            null
        }
        val previewsChanged = previews != null && chunkReplyPreviews.replaceChunkReplyPreviews(previews)
        if ((readsChanged || previewsChanged) && chunkWindow === window) applyChunkWindowRows(window)
        if (chunkHistoryUnsupported) loadMessages()
    }

    /** Коммит чата в кеше (синхронизация, ревалидация, очистка): окно перечитывается, позиция сохраняется. */
    private fun onChunkHistoryCommitted() {
        // Превью не сбрасываются здесь: окно перерисуется с прежними цитатами, а refreshChunkExtras
        // заменит их свежими (оригинал удалён → без текста; см. HistoryReplyPreviews по ревизии).
        if (!chunkHistoryActive() || messageNavigator.pending != null || opening is ChatOpening.Loading) return
        viewModelScope.launch {
            val history = chunkHistory ?: return@launch
            val version = timelineLoadVersion
            history.refresh().fold(
                onSuccess = { snapshot -> if (version == timelineLoadVersion) showChunkWindow(snapshot) },
                onFailure = { error -> handleChunkFailure(error) },
            )
            if (chunkHistoryUnsupported) loadMessages()
        }
    }

    /** Unsupported отключает историю по чанкам на весь экран; прочие ошибки только сообщают вызывающему, что нужен legacy-путь. */
    private fun handleChunkFailure(error: Throwable, dropWindow: Boolean = true) {
        val unsupported = error is MessageHistoryUnsupportedException
        if (dropWindow || unsupported) chunkWindow = null
        if (unsupported) {
            chunkHistoryUnsupported = true
            chunkHistory = null
        } else {
            Log.w(TAG, "История по чанкам недоступна для этого запроса", error)
        }
    }

    /**
     * Загрузка окна по чанкам. false — запрос должен пойти прежним путём (нет кеша, ошибка или unsupported).
     * Офлайн работаем только с кешем, онлайн ожидаем синхронизацию с таймаутом.
     */
    private suspend fun loadChunkWindow(version: Long, target: MessageTarget?): Boolean {
        val history = chunkHistory?.takeIf { chunkHistoryEnabled() } ?: return false
        val online = hasNetwork
        val outcome: Result<HistoryWindowSnapshot<Shared.Message>>? = when {
            target != null -> withTimeoutOrNull(CHUNK_SYNC_TIMEOUT_MS) {
                history.jumpTo(target.messageId, requireSync = online && !targetFromLocalCache)
            }
            !online -> history.cached()?.let { Result.success(it) }
            openingAnchor > 0L -> withTimeoutOrNull(CHUNK_SYNC_TIMEOUT_MS) { history.jumpTo(openingAnchor) }
            else -> withTimeoutOrNull(CHUNK_SYNC_TIMEOUT_MS) { history.open() }
        }
        // Таймаут: показанное окно остаётся, иначе запрос уходит на legacy-путь.
        if (outcome == null) return when (chunkTimeoutAction(target != null, chunkWindow != null)) {
            ChunkTimeoutAction.LOAD_LEGACY -> false
            ChunkTimeoutAction.KEEP_WINDOW -> {
                resolveOpening(version, fromCache = true)
                true
            }
            ChunkTimeoutAction.FAIL_NAVIGATION -> {
                failMessageNavigation(target!!, java.util.concurrent.TimeoutException())
                true
            }
        }
        if (!isCurrentLoad(version)) return true
        return outcome.fold(
            onSuccess = { snapshot ->
                showChunkWindow(snapshot)
                if (target == null) {
                    // Use the source of this request, even if connectivity changed while waiting.
                    resolveOpening(version, fromCache = !online)
                } else if (!isMessageShown(snapshot.messages, target.messageId)) {
                    failMessageNavigation(target, MessageTargetMissingException())
                }
                true
            },
            onFailure = { error ->
                if (rejectOpening(error)) return true
                if (error is HistoryTargetMissingException && target != null) {
                    failMessageNavigation(target, MessageTargetMissingException())
                    true
                } else {
                    handleChunkFailure(error)
                    false
                }
            },
        )
    }

    /** Синхронизация после переподключения или фокуса: окно перечитывается, позиция пользователя сохраняется. */
    private suspend fun resyncChunkWindow(): Boolean {
        val history = chunkHistory?.takeIf { chunkHistoryEnabled() } ?: return false
        val version = timelineLoadVersion
        return history.resync().fold(
            onSuccess = { snapshot ->
                if (version == timelineLoadVersion) showChunkWindow(snapshot)
                true
            },
            onFailure = { error ->
                handleChunkFailure(error)
                false
            },
        )
    }

    private suspend fun loadCachedMessages(version: Long) {
        val scope = cacheScope ?: return
        if (chunkHistoryEnabled()) {
            val cached = try {
                chunkHistory?.cached()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not read cached chunk history", error)
                null
            }
            if (cached != null && isCurrentLoad(version)) {
                // Refreshing extras on a provisional window can start a legacy reload before
                // GetChatInfo returns its unread anchor.
                if (hasNetwork && opening is ChatOpening.Loading) applyChunkWindow(cached)
                else showChunkWindow(cached)
                setLoading(false)
                return
            }
        }
        val messages = try {
            regularChatSession.cached(scope, chatId, PAGE_SIZE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not load cached chat history", error)
            return
        }
        if (messages.isEmpty() || !isCurrentLoad(version)) return

        displayMessages(messages)
        reconcileSelection(messages.map { it.id }.toSet())
        val sortedMessages = messages.sortedWith(messageChronologicalOrder)
        firstVisibleMessageId = sortedMessages.first().id
        lastVisibleMessageId = sortedMessages.last().id
        recoveryCursor.recordHistory(sortedMessages)
        hasMoreMessagesUp = messages.size >= PAGE_SIZE
        hasMoreMessagesDown = false
        setLoading(false)
    }

    private suspend fun isCurrentLoad(version: Long): Boolean =
        currentCoroutineContext().isActive && version == timelineLoadVersion &&
            cacheScope == CacheScope.from(globalParam) && opening != ChatOpening.Denied

    private fun setOpening(value: ChatOpening) {
        _uiState.value = state.value.copy(timeline = state.value.timeline.copy(opening = value))
    }

    private fun rejectOpening(error: Throwable?): Boolean {
        if (error is CancellationException) throw error
        if (opening !is ChatOpening.Loading || error?.isPermanentNotificationChatFailure() != true) return false
        setOpening(ChatOpening.Denied)
        emitEffect(ChatEffect.ToastRes(R.string.notification_chat_unavailable))
        emitEffect(ChatEffect.FinishActivity)
        return true
    }

    /** Called only after the current adapter snapshot has been laid out at the requested row. */
    fun confirmOpening(position: ChatOpening.Position) {
        if (opening === position && CacheScope.from(globalParam) == cacheScope) setOpening(ChatOpening.Positioned)
    }

    private fun skipMissingOpeningAnchor(id: Long) {
        if (id == firstUnreadMessageId) firstUnreadMessageId = 0L
        if (id == notificationMessageId) notificationMessageId = 0L
        loadMessages()
    }

    private suspend fun resolveOpening(version: Long, fromCache: Boolean) {
        val loading = opening as? ChatOpening.Loading ?: return
        if (!isCurrentLoad(version) || messageNavigator.pending != null) return
        val scope = cacheScope ?: return
        for (id in openingAnchors(firstUnreadMessageId, notificationMessageId)) {
            if (confirmedTimeline.message(id) != null) {
                setOpening(ChatOpening.Position(id))
                return
            }
            if (fromCache) {
                // The first unread can be much older than the cached tail.
                val window = try {
                    chatCacheRepository.cachedRegularMessageWindow(scope, chatId, id, 15, PAGE_SIZE)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Could not read cached opening window", error)
                    null
                }
                if (!isCurrentLoad(version)) return
                if (window != null && isMessageShown(window, id)) {
                    chunkWindow = null
                    showLatestPage(window, messageNavigator.liveTailVersion)
                    isAnchoredTimeline = true
                    hasMoreMessagesDown = true
                    setOpening(ChatOpening.Position(id))
                    return
                }
            } else {
                // A deleted anchor must not turn the surrounding page into the end of the chat.
                skipMissingOpeningAnchor(id)
                return
            }
        }
        if (lastVisibleMessageId > 0L || state.value.timeline.hasConfirmedEmptyHistory) {
            setOpening(loading.atTail(serverConfirmed = !fromCache))
        }
    }

    private fun loadChatInfoAndMessages() {
        initialLoadJob?.cancel()
        val version = timelineLoadVersion
        setLoading(true)

        initialLoadJob = viewModelScope.launch {
            if (!isCurrentLoad(version)) return@launch
            ensureChunkHistory()
            if (!isCurrentLoad(version)) return@launch
            if (messageNavigator.pending == null) loadCachedMessages(version)
            if (!isCurrentLoad(version)) return@launch
            if (targetFromLocalCache && messageNavigator.pending != null) {
                loadMessages()
                return@launch
            }
            if (!hasNetwork) {
                if (messageNavigator.pending != null) loadMessages() else {
                    resolveOpening(version, fromCache = true)
                    setLoading(false)
                }
                return@launch
            }
            try {
                val chatInfoResult = messageGateway.chatInfo(chatId)
                if (!isCurrentLoad(version) || rejectOpening(chatInfoResult.exceptionOrNull())) return@launch
                if (chatInfoResult.isSuccess) {
                    val chatInfo = chatInfoResult.getOrNull()!!
                    val state = _uiState.value
                    _uiState.value = state.copy(
                        session = state.session.copy(
                            title = if (chatInfo.title.isNotBlank()) chatInfo.title else state.chatTitle,
                            avatarFileId = if (chatInfo.pictureFileId.isNotBlank()) chatInfo.pictureFileId else state.chatAvatarFileId,
                            isGroupChat = chatInfo.isGroupChat,
                            isChatMuted = chatInfo.muted,
                            // Старые ноды не знают новые поля GetChatInfo; сохранить remote identity,
                            // полученную из списка чатов/навигации, и считать статус неизвестным.
                            isFederated = chatInfo.isFederated || state.session.isFederated,
                            remotePeerUuid = chatInfo.remotePeerUuid.ifBlank { state.session.remotePeerUuid },
                            remotePeerServerName = chatInfo.remotePeerServerName.ifBlank { state.session.remotePeerServerName },
                            federatedStatus = chatInfo.federatedStatus.takeIf {
                                it != FederatedChatStatus.UNSPECIFIED
                            } ?: state.session.federatedStatus,
                        )
                    )
                    firstUnreadMessageId = chatInfo.firstUnreadMessageId
                    globalParam.setChatMutedLocal(chatId, chatInfo.muted)
                    if (chatInfo.countUnread == 0L) notifyChatListRead(chatInfo.lastMessageId)

                    // Определяем otherUserId из участников чата (если не был передан через intent)
                    if (!chatInfo.isGroupChat && _uiState.value.otherUserId == 0L && chatInfo.memberIds.isNotEmpty()) {
                        val other = chatInfo.memberIds.firstOrNull { it != currentUserId }
                            ?: currentUserId.takeIf { com.barkfluff.client.utils.isSelfChat(chatInfo.memberIds, it) } ?: 0L
                        if (other > 0) {
                            _uiState.value = _uiState.value.copy(
                                session = _uiState.value.session.copy(otherUserId = other)
                            )
                        }
                    }

                    val trackedPresenceUsers = if (chatInfo.isGroupChat) {
                        chatInfo.memberIds
                    } else {
                        listOf(_uiState.value.otherUserId)
                    }
                    configurePresence(trackedPresenceUsers)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if (!isCurrentLoad(version) || rejectOpening(e)) return@launch
                Log.e(TAG, "Error loading chat info", e)
            }

            if (isCurrentLoad(version)) loadMessages()
        }
    }

    fun loadMessages(isRetry: Boolean = false) {
        loadMessagesJob?.cancel()
        val version = ++timelineLoadVersion
        val target = messageNavigator.pending
        val isCachedWindow = target != null && (targetFromLocalCache || !hasNetwork)
        val tailVersion = messageNavigator.liveTailVersion
        if (hasNetwork && target == null) {
            _uiState.value = _uiState.value.copy(
                timeline = _uiState.value.timeline.copy(hasConfirmedEmptyHistory = false)
            )
        }
        setLoading(true)
        loadMessagesJob = viewModelScope.launch {
            try {
                if (!isCurrentLoad(version)) return@launch
                if (chunkHistoryEnabled() && loadChunkWindow(version, target)) return@launch
                if (!isCurrentLoad(version)) return@launch
                if (!hasNetwork && target == null) {
                    if (lastVisibleMessageId == 0L) loadCachedMessages(version)
                    resolveOpening(version, fromCache = true)
                    return@launch
                }
                val targetPage = target?.let { messageNavigator.window(it) ?: return@launch }
                val result = if (target != null) {
                    targetPage!!.map { it.messages }
                } else if (openingAnchor > 0) {
                    messageGateway.loadMessages(chatId, fromMessageId = openingAnchor, offsetBefore = 15, offsetAfter = 30)
                } else {
                    messageGateway.loadMessages(chatId, fromMessageId = 0L, offsetBefore = 0, offsetAfter = 0, count = PAGE_SIZE)
                }
                if (!isCurrentLoad(version)) return@launch
                if (target == null && opening is ChatOpening.Loading && openingAnchor > 0L &&
                    result.exceptionOrNull()?.isMissingOpeningMessage() == true) {
                    skipMissingOpeningAnchor(openingAnchor)
                    return@launch
                }
                if (rejectOpening(result.exceptionOrNull())) return@launch
                if (result.isSuccess) {
                    val loadedMessages = result.getOrThrow()
                    if (target == null) {
                        _uiState.value = _uiState.value.copy(
                            timeline = _uiState.value.timeline.copy(hasConfirmedEmptyHistory = loadedMessages.isEmpty())
                        )
                    }
                    val messages = cacheScope?.takeUnless { isCachedWindow }?.let { scope ->
                        runCatching { chatCacheRepository.saveMessages(scope, chatId, loadedMessages) }
                            .onFailure { Log.w(TAG, "Не удалось сохранить сообщения в кеш", it) }
                            .getOrNull()
                    } ?: loadedMessages
                    if (!isCurrentLoad(version)) return@launch
                    displayMessages(messages)
                    reconcileSelection(messages.map { it.id }.toSet())
                    val sorted = messages.sortedWith(messageChronologicalOrder)
                    firstVisibleMessageId = sorted.firstOrNull()?.id ?: 0L
                    lastVisibleMessageId = sorted.lastOrNull()?.id ?: 0L
                    recoveryCursor.recordHistory(sorted)
                    if (target != null) {
                        isAnchoredTimeline = true
                        hasMoreMessagesUp = targetPage!!.getOrThrow().hasMoreBefore
                        hasMoreMessagesDown = targetPage.getOrThrow().hasMoreAfter || messageNavigator.hasUnloadedTailSince(tailVersion)
                    } else {
                        isAnchoredTimeline = openingAnchor > 0L || messageNavigator.hasUnloadedTailSince(tailVersion)
                        hasMoreMessagesUp = messages.size >= if (openingAnchor > 0L) 15 else PAGE_SIZE
                        hasMoreMessagesDown = isAnchoredTimeline
                        resolveOpening(version, fromCache = false)
                    }
                } else if (target != null) {
                    failMessageNavigation(target, result.exceptionOrNull())
                } else if (!isRetry) {
                    delay(300)
                    if (isCurrentLoad(version)) loadMessages(isRetry = true)
                } else {
                    resolveOpening(version, fromCache = true)
                    if (lastVisibleMessageId == 0L) emitEffect(ChatEffect.ToastRes(R.string.messages_load_failed))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!isCurrentLoad(version)) return@launch
                if (rejectOpening(error)) return@launch
                if (target != null) failMessageNavigation(target, error)
                else if (!isRetry) {
                    delay(300)
                    if (isCurrentLoad(version)) loadMessages(isRetry = true)
                } else {
                    resolveOpening(version, fromCache = true)
                    if (lastVisibleMessageId == 0L) emitEffect(ChatEffect.ToastRes(R.string.messages_load_failed))
                }
            } finally {
                if (version == timelineLoadVersion) setLoading(false)
            }
        }
    }

    private fun navigateToMessage(
        messageId: Long,
        fromLocalCache: Boolean = false,
        offsetPx: Int? = null,
        quote: Shared.ReplyQuote? = null,
    ) {
        if (messageId <= 0L) return
        targetFromLocalCache = fromLocalCache
        val target = messageNavigator.request(messageId, offsetPx, quote)
        isAnchoredTimeline = true
        savedStateHandle[KEY_TARGET_MESSAGE] = messageId
        ++timelineLoadVersion
        loadMessagesJob?.cancel()
        _uiState.value = _uiState.value.copy(timeline = _uiState.value.timeline.copy(target = target, scrollToLatest = false))
        if (_uiState.value.items.any { it.type == MessageType.MESSAGE && it.messageId == messageId }) {
            setLoading(false)
        } else loadMessages()
    }

    private fun setScrollToLatest(requested: Boolean) {
        _uiState.value = _uiState.value.copy(timeline = _uiState.value.timeline.copy(scrollToLatest = requested))
    }

    /** Показывает хвост чата вместо текущего окна. При ошибке лента остаётся на месте. */
    private fun navigateToLatest() {
        messageNavigator.pending?.let { acknowledgeMessageNavigation(it.requestId) }
        val version = ++timelineLoadVersion
        loadMessagesJob?.cancel()
        if (!hasMoreMessagesDown && _uiState.value.items.isNotEmpty()) {
            isAnchoredTimeline = false
            setLoading(false)
            setScrollToLatest(true)
            return
        }
        setLoading(true)
        loadMessagesJob = viewModelScope.launch {
            try {
                val isShown = loadLatestWindow(version)
                if (version != timelineLoadVersion) return@launch
                if (isShown) setScrollToLatest(true) else emitEffect(ChatEffect.ToastRes(R.string.messages_load_failed))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not open the latest messages", error)
                if (version == timelineLoadVersion) emitEffect(ChatEffect.ToastRes(R.string.messages_load_failed))
            } finally {
                if (version == timelineLoadVersion) setLoading(false)
            }
        }
    }

    private suspend fun loadLatestWindow(version: Long): Boolean {
        val history = chunkHistory?.takeIf { chunkHistoryEnabled() }
        if (history != null) {
            val latest = if (hasNetwork) withTimeoutOrNull(CHUNK_SYNC_TIMEOUT_MS) { history.open() } else null
            latest?.exceptionOrNull()?.let { handleChunkFailure(it, dropWindow = false) }
            val snapshot = latest?.getOrNull() ?: restoreLatestMessageId.takeIf { it > 0L && chunkHistoryEnabled() }
                ?.let { withTimeoutOrNull(CHUNK_SYNC_TIMEOUT_MS) { history.jumpTo(it, requireSync = false) }?.getOrNull() }
            if (version != timelineLoadVersion) return false
            if (snapshot != null) {
                showChunkWindow(snapshot)
                return true
            }
            if (chunkHistoryActive()) return false
        }
        val scope = cacheScope
        val tailVersion = messageNavigator.liveTailVersion
        val messages = if (hasNetwork) {
            messageGateway.loadMessages(chatId, fromMessageId = 0L, count = PAGE_SIZE).getOrThrow()
        } else {
            scope?.let { regularChatSession.cached(it, chatId, PAGE_SIZE) }.orEmpty()
        }
        if (version != timelineLoadVersion || messages.isEmpty()) return false
        showLatestPage(messages, tailVersion)
        return true
    }

    fun targetPositionIn(committedMessageIds: List<Long>, listIsCommitted: Boolean): Int? =
        messageNavigator.pending?.let { messageNavigator.position(it, committedMessageIds, listIsCommitted) }

    private fun acknowledgeMessageNavigation(requestId: Long) {
        if (!messageNavigator.acknowledge(requestId)) return
        targetFromLocalCache = false
        savedStateHandle[KEY_TARGET_MESSAGE] = null
        _uiState.value = _uiState.value.copy(timeline = _uiState.value.timeline.copy(target = null))
    }

    private fun failMessageNavigation(target: MessageTarget, error: Throwable?) {
        if (messageNavigator.pending != target) return
        ++timelineLoadVersion
        loadMessagesJob?.cancel()
        acknowledgeMessageNavigation(target.requestId)
        setLoading(false)
        val missing = error is MessageTargetMissingException ||
            io.grpc.Status.fromThrowable(error ?: MessageTargetMissingException()).code == io.grpc.Status.Code.NOT_FOUND
        if (missing && target.offsetPx != null) {
            navigateToLatest()
            return
        }
        emitEffect(ChatEffect.ToastRes(if (missing) R.string.search_message_unavailable else R.string.messages_load_failed))
        if (_uiState.value.items.isEmpty() || opening is ChatOpening.Loading) loadMessages()
    }

    fun loadMessagesUp() {
        if (isLoadingMessages || !hasMoreMessagesUp || messageNavigator.pending != null) return
        val version = timelineLoadVersion
        // Пока окно по чанкам не показано, легаси-пагинация не должна дописывать свои строки.
        if (chunkHistoryActive()) {
            val history = chunkHistory ?: return
            setLoading(true)
            loadMessagesJob = viewModelScope.launch {
                try {
                    history.loadOlder().onSuccess { snapshot -> if (version == timelineLoadVersion) showChunkWindow(snapshot) }
                        .onFailure { handleChunkFailure(it) }
                    if (chunkHistoryUnsupported) loadMessages()
                } finally {
                    if (version == timelineLoadVersion) setLoading(false)
                }
            }
            return
        }

        setLoading(true)
        Log.d(TAG, "Loading messages up from $firstVisibleMessageId")

        loadMessagesJob = viewModelScope.launch {
            try {
                val cacheOnly = !hasNetwork
                val page = regularChatSession.before(
                    cacheScope, chatId, firstVisibleMessageId, PAGE_SIZE,
                    preferCache = !isAnchoredTimeline, cacheOnly = cacheOnly,
                )
                if (version != timelineLoadVersion) return@launch
                if (page.isSuccess) {
                    val messages = page.getOrThrow().messages
                    if (messages.isNotEmpty()) {
                        prependMessages(messages)
                        val sortedMessages = messages.sortedWith(messageChronologicalOrder)
                        firstVisibleMessageId = sortedMessages.first().id
                        if (!cacheOnly) hasMoreMessagesUp = page.getOrThrow().hasMoreBefore
                    } else if (!cacheOnly) {
                        hasMoreMessagesUp = false
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading messages up", e)
            } finally {
                if (version == timelineLoadVersion) setLoading(false)
            }
        }
    }

    fun loadMessagesDown() {
        if (isLoadingMessages || !hasMoreMessagesDown || messageNavigator.pending != null) return
        val version = timelineLoadVersion
        if (chunkHistoryActive()) {
            val history = chunkHistory ?: return
            setLoading(true)
            loadMessagesJob = viewModelScope.launch {
                try {
                    history.loadNewer().onSuccess { snapshot -> if (version == timelineLoadVersion) showChunkWindow(snapshot) }
                        .onFailure { handleChunkFailure(it) }
                    if (chunkHistoryUnsupported) loadMessages()
                } finally {
                    if (version == timelineLoadVersion) setLoading(false)
                }
            }
            return
        }
        val tailVersion = messageNavigator.liveTailVersion
        val historyCursor = recoveryCursor.messageId
        val fillingRecoveryGap = !isAnchoredTimeline && historyCursor > 0L && historyCursor != lastVisibleMessageId
        val afterMessageId = if (fillingRecoveryGap) historyCursor else lastVisibleMessageId

        setLoading(true)
        Log.d(TAG, "Loading messages down from $afterMessageId")

        loadMessagesJob = viewModelScope.launch {
            try {
                val cacheOnly = !hasNetwork
                val page = regularChatSession.after(
                    cacheScope, chatId, afterMessageId, PAGE_SIZE,
                    preferCache = !isAnchoredTimeline && !fillingRecoveryGap, cacheOnly = cacheOnly,
                )
                if (version != timelineLoadVersion) return@launch
                if (page.isSuccess) {
                    val messages = page.getOrThrow().messages
                    if (messages.isNotEmpty()) {
                        appendMessages(messages)
                        if (!cacheOnly) {
                            hasMoreMessagesDown = page.getOrThrow().hasMoreAfter || messageNavigator.hasUnloadedTailSince(tailVersion)
                        }
                    } else if (!cacheOnly) {
                        hasMoreMessagesDown = messageNavigator.hasUnloadedTailSince(tailVersion)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading messages down", e)
            } finally {
                if (version == timelineLoadVersion) setLoading(false)
            }
        }
    }

    /** Список чатов не получит ReadBy, если сервер уже считал сообщения прочитанными. */
    private fun notifyChatListRead(throughMessageId: Long) {
        chatCacheRepository.notifyChatRead(chatId, throughMessageId)
    }

    /** Queues only server-confirmed incoming IDs supplied by the currently visible RecyclerView rows. */
    fun markVisibleMessagesAsRead(visibleMessageIds: Collection<Long>) {
        val scope = cacheScope ?: return
        if (visibleMessageIds.isEmpty() || CacheScope.from(globalParam) != scope ||
            !opening.canRead(messageNavigator.pending != null || state.value.timeline.scrollToLatest)) return
        val messageIds = visibleConfirmedIncomingReadIds(
            visibleMessageIds,
            currentUserId,
            locallyQueuedReadMessageIds,
            confirmedTimeline::message,
        )
        if (messageIds.isEmpty()) return
        locallyQueuedReadMessageIds.addAll(messageIds)

        viewModelScope.launch {
            try {
                if (cacheScope != scope || CacheScope.from(globalParam) != scope) {
                    locallyQueuedReadMessageIds.removeAll(messageIds.toSet())
                    return@launch
                }
                val queued = outgoingMessageQueue.enqueueChatReadMessages(chatId, messageIds, scope.id)
                if (isActive && cacheScope == scope && CacheScope.from(globalParam) == scope && queued.messageIds.isNotEmpty()) {
                    NotificationCoordinator.read(appContext, scope.id, chatId, queued.messageIds.toSet())
                }
            } catch (cancelled: CancellationException) {
                locallyQueuedReadMessageIds.removeAll(messageIds.toSet())
                throw cancelled
            } catch (error: Exception) {
                locallyQueuedReadMessageIds.removeAll(messageIds.toSet())
                Log.w(TAG, "Could not enqueue exact read receipts", error)
            }
        }
    }

    /** Queues a history probe for foreground, network restoration, or an Updates reconnect. */
    fun onStartCatchUp() {
        if (!hasNetwork) return
        if (confirmedHistoryRows(_uiState.value.items).isNotEmpty()) preserveScrollDuringCatchUp = true
        val requestedCursor = recoveryCursor.messageId
        catchUpRequested = true
        if (catchUpJob?.isActive == true) return

        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                var firstPass = true
                while (catchUpRequested) {
                    catchUpRequested = false
                    val cursorBeforeWait = if (firstPass && requestedCursor > 0L) requestedCursor else recoveryCursor.messageId
                    firstPass = false
                    val initialLoadWasActive = initialLoadJob?.isActive == true
                    if (initialLoadWasActive) initialLoadJob?.join()
                    waitForTimelineLoad()
                    if (!hasNetwork) continue

                    when (authGateway.tokenValidity()) {
                        TokenValidity.VALID -> Unit
                        TokenValidity.UNAVAILABLE -> continue
                        TokenValidity.REJECTED,
                        TokenValidity.ACCOUNT_BLOCKED,
                        TokenValidity.ACCOUNT_PENDING_DELETION -> {
                            catchUpRequested = false
                            if (hasNetwork) emitEffect(ChatEffect.FinishActivity)
                            return@launch
                        }
                    }

                    if (opening.awaitingNotification) {
                        // A cached cursor only describes the old tail. Re-fetch unread and jump
                        // to the anchor before regular incremental catch-up can take over.
                        if (messageNavigator.pending == null && cacheScope == CacheScope.from(globalParam)) {
                            loadChatInfoAndMessages()
                        }
                        continue
                    }

                    if (cursorBeforeWait <= 0L && recoveryCursor.messageId <= 0L &&
                        !_uiState.value.timeline.hasConfirmedEmptyHistory) {
                        if (messageNavigator.pending == null) {
                            loadChatInfoAndMessages()
                            initialLoadJob?.join()
                            waitForTimelineLoad()
                        }
                        if (recoveryCursor.messageId <= 0L && !_uiState.value.timeline.hasConfirmedEmptyHistory) continue
                    }

                    waitForConnection()
                    if (!hasNetwork) continue
                    waitForTimelineLoad()

                    if (chunkHistoryActive() && resyncChunkWindow()) continue
                    val version = timelineLoadVersion
                    val tailVersion = messageNavigator.liveTailVersion
                    val afterMessageId = cursorBeforeWait.takeIf { it > 0L } ?: recoveryCursor.messageId
                    val historyRows = confirmedHistoryRows(_uiState.value.items)
                    val anchorIndex = historyRows.indexOfFirst { it.messageId == afterMessageId }
                    // An older search window must page from its own end instead of joining the live tail.
                    if (messageNavigator.pending != null || isAnchoredTimeline) {
                        hasMoreMessagesDown = true
                        continue
                    }
                    val fallbackCursor = historyRows.getOrNull(anchorIndex - 1)?.messageId ?: 0L
                    Log.d(TAG, "onStartCatchUp: loading missed messages from recovery cursor=$afterMessageId")
                    setLoading(true)
                    try {
                        val result = regularChatSession.catchUpAfter(
                            scope = cacheScope,
                            chatId = chatId,
                            afterMessageId = afterMessageId,
                            pageSize = PAGE_SIZE,
                            fallbackAfterMessageId = fallbackCursor,
                        )
                        if (version != timelineLoadVersion) continue
                        if (result.isSuccess) {
                            val page = result.getOrThrow()
                            val messages = page.messages
                            if (messages.isNotEmpty()) {
                                appendMessages(messages, preserveScrollAnchor = true)
                            }
                            hasMoreMessagesDown = page.hasMoreAfter || messageNavigator.hasUnloadedTailSince(tailVersion)
                            syncRecentMessages()
                        } else {
                            Log.w(TAG, "onStartCatchUp: loading missed messages failed: ${result.exceptionOrNull()?.message}")
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(TAG, "Could not catch up chat history", error)
                    } finally {
                        if (version == timelineLoadVersion) setLoading(false)
                    }
                }
            } finally {
                if (catchUpJob === currentCoroutineContext()[Job]) {
                    preserveScrollDuringCatchUp = false
                    catchUpJob = null
                    if (catchUpRequested) onStartCatchUp()
                }
            }
        }
        catchUpJob = job
        job.start()
    }

    private suspend fun waitForTimelineLoad() {
        _uiState.first { !it.isLoading }
    }

    /**
     * Подтягивает свежее состояние уже загруженных сообщений и применяет diff:
     *  — сообщения, которых больше нет на сервере, удаляются (другое устройство удалило);
     *  — сообщения с обновлённым текстом/вложениями/isEdited обновляются.
     */
    private suspend fun syncRecentMessages() {
        val version = timelineLoadVersion
        val visibleMessages = confirmedHistoryRows(_uiState.value.items)
        if (visibleMessages.isEmpty()) return

        val earliestId = visibleMessages.first().messageId

        val result = messageGateway.loadMessages(
            chatId = chatId,
            fromMessageId = earliestId,
            offsetBefore = 0,
            offsetAfter = 50
        )
        if (version != timelineLoadVersion) return
        if (result.isFailure) {
            Log.w(TAG, "syncRecentMessages: load failed: ${result.exceptionOrNull()?.message}")
            return
        }

        val serverMessages = result.getOrNull().orEmpty()
        val serverById = serverMessages.associateBy { it.id }
        val serverIds = serverById.keys

        val checkedThrough = serverMessages.takeIf { it.size >= 50 }?.maxWithOrNull(messageChronologicalOrder)
        val deletedIds = visibleMessages.mapNotNull { row ->
            if (row.messageId in serverIds) return@mapNotNull null
            val known = confirmedTimeline.message(row.messageId) ?: return@mapNotNull null
            known.id.takeIf { checkedThrough == null || messageChronologicalOrder.compare(known, checkedThrough) <= 0 }
        }
        for (id in deletedIds) {
            Log.d(TAG, "syncRecentMessages: removing locally known but server-missing messageId=$id")
            removeMessageById(id)
        }
        if (deletedIds.isNotEmpty()) notifyMessagesRemoved(deletedIds.toSet())

        for (item in visibleMessages) {
            val server = serverById[item.messageId] ?: continue
            val serverText = server.content?.text ?: ""
            val serverEdited = server.isEdited
            val serverAttachmentIds = server.content?.attachmentsList?.map { it.id }.orEmpty()
            val localAttachmentIds = item.attachments.map { it.id }
            if (item.text != serverText || item.isEdited != serverEdited || localAttachmentIds != serverAttachmentIds ||
                item.replyQuote != visibleQuote(server)) {
                Log.d(TAG, "syncRecentMessages: applying server-side update to messageId=${item.messageId}")
                applyEditedMessage(server)
            }
        }
    }

    private suspend fun waitForConnection() {
        if (realtimeService.connectionState.value == RealtimeService.ConnectionState.CONNECTED) return
        val connected = withTimeoutOrNull(5000) {
            realtimeService.connectionState.first { it == RealtimeService.ConnectionState.CONNECTED }
        }
        if (connected == null) {
            Log.w(TAG, "waitForConnection timed out, proceeding anyway")
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Отправка и оптимистичные сообщения
    // ═══════════════════════════════════════════════════════════════

    fun sendMessage(text: String, fileIds: List<String> = emptyList()) {
        if (sendInFlight || state.value.composer.isVoiceStaging || state.value.composer.isRestoring || state.value.composer.isRestoringAttachments) return
        val messageText = text.trim()

        val edit = _uiState.value.pendingEdit
        if (edit != null) {
            sendEdit(edit.messageId, messageText)
            return
        }

        val replyId = _uiState.value.pendingReply?.messageId ?: 0L
        val replyQuote = _uiState.value.pendingReply?.quote
        val hasStagedComposerAttachments = _uiState.value.composer.attachmentPaths.isNotEmpty()
        if (messageText.isBlank() && fileIds.isEmpty() && !hasStagedComposerAttachments && replyId == 0L) return

        sendInFlight = true
        _uiState.value = state.value.copy(composer = state.value.composer.copy(isSending = true))
        viewModelScope.launch {
            try {
                val sentDraft = chatDraftRepository.edit(chatId, messageText, replyId, replyQuote)
                val draftGeneration = sentDraft?.generation
                val stagedRecords = cacheScope?.let { scope ->
                    if (draftGeneration != null) {
                        composerAttachmentStore.rebindGeneration(scope, chatId, draftGeneration)
                    } else {
                        composerAttachmentStore.restore(scope, chatId)
                    }
                }.orEmpty()
                val stagedAttachments = stagedRecords.mapNotNull(::toAttachmentSpec)
                // When a local draft is unavailable, the staged attachment generation still
                // serves as the durable handoff key. This prevents a successful enqueue from
                // leaving the same preview in the composer for a second send.
                val handoffGeneration = draftGeneration ?: stagedRecords.maxOfOrNull { it.generation }
                val operationIds = outgoingMessageQueue.enqueue(SendJob(
                    chatId = chatId,
                    chatTitle = _uiState.value.chatTitle,
                    text = messageText,
                    attachments = stagedAttachments,
                    replyId = replyId,
                    existingFileIds = fileIds,
                    draftGeneration = handoffGeneration,
                    replyQuote = replyQuote,
                ))
                val remaining = runCatching {
                    cacheScope?.let { scope -> composerAttachmentStore.restore(scope, chatId) }.orEmpty()
                        .filter { handoffGeneration == null || it.generation > handoffGeneration }
                }.getOrElse { error ->
                    // Acceptance is durable even if the preview journal cannot be read now.
                    Log.w(TAG, "Unable to reload accepted composer preview", error)
                    emptyList()
                }
                val currentState = _uiState.value
                _uiState.value = currentState.copy(
                    composer = if (remaining.isEmpty()) {
                        composerReducer.clearAfterDurableEnqueue(
                            currentState.composer,
                            handoffGeneration,
                        )
                    } else {
                        composerReducer.clearAfterDurableEnqueue(
                            currentState.composer,
                            handoffGeneration,
                            remaining,
                        )
                    }
                )
                val voiceOperationId = operationIds.singleOrNull()?.takeIf {
                    stagedAttachments.any { it.kind == OutgoingAttachmentKind.VOICE }
                }
                emitEffect(ChatEffect.SendAccepted(messageText, voiceOperationId))
            } catch (e: Exception) {
                Log.e(TAG, "Error sending message", e)
                emitEffect(ChatEffect.SendRejected)
                emitEffect(ChatEffect.ToastRes(R.string.message_send_error, e.message.orEmpty()))
            } finally {
                sendInFlight = false
                _uiState.value = state.value.copy(composer = state.value.composer.copy(isSending = false))
            }
        }
    }

    private fun toAttachmentSpec(attachment: com.barkfluff.client.cache.ComposerAttachment): AttachmentSpec.StagedFile? {
        val file = File(attachment.path)
        if (!file.isFile) return null
        val kind = runCatching { OutgoingAttachmentKind.valueOf(attachment.kind) }
            .getOrDefault(OutgoingAttachmentKind.DOCUMENT)
        val type = when (kind) {
            OutgoingAttachmentKind.RAW_IMAGE,
            OutgoingAttachmentKind.EDITED_IMAGE -> UploadFileType.MESSAGE_ATTACHMENT_IMAGE
            OutgoingAttachmentKind.VIDEO -> UploadFileType.MESSAGE_ATTACHMENT_VIDEO
            OutgoingAttachmentKind.STICKER -> UploadFileType.MESSAGE_ATTACHMENT_STICKER
            OutgoingAttachmentKind.VOICE -> UploadFileType.MESSAGE_ATTACHMENT_VOICE
            OutgoingAttachmentKind.DOCUMENT -> UploadFileType.MESSAGE_ATTACHMENT_DOCUMENT
        }
        return AttachmentSpec.StagedFile(
            file = file,
            kind = kind,
            voiceWaveform = attachment.voiceWaveform,
            uploadFileType = type,
            fileName = attachment.fileName,
            mimeType = attachment.mimeType,
            preview = kind != OutgoingAttachmentKind.DOCUMENT && kind != OutgoingAttachmentKind.STICKER,
        )
    }

    fun enqueueMedia(job: SendJob) {
        if (sendInFlight) return
        sendInFlight = true
        _uiState.value = state.value.copy(composer = state.value.composer.copy(isSending = true))
        viewModelScope.launch {
            try {
                val draft = chatDraftRepository.edit(job.chatId, job.text, job.replyId, job.replyQuote)
                outgoingMessageQueue.enqueue(job.copy(draftGeneration = draft?.generation))
                _uiState.value = _uiState.value.copy(
                    composer = composerReducer.clearAfterDurableEnqueue(
                        _uiState.value.composer,
                        draft?.generation,
                    )
                )
                emitEffect(ChatEffect.SendAccepted(job.text))
            } catch (e: Exception) {
                Log.e(TAG, "Unable to stage outgoing media", e)
                emitEffect(ChatEffect.SendRejected)
                emitEffect(ChatEffect.ToastRes(R.string.message_send_error, e.message.orEmpty()))
            } finally {
                sendInFlight = false
                _uiState.value = state.value.copy(composer = state.value.composer.copy(isSending = false))
            }
        }
    }

    fun retryOutgoing(operationId: String) = viewModelScope.launch { outgoingMessageQueue.retry(operationId) }

    fun cancelOutgoing(operationId: String) = viewModelScope.launch { outgoingMessageQueue.cancel(operationId) }

    private fun sendEdit(messageId: Long, text: String) {
        val fileIds = _uiState.value.pendingEdit?.fileIds ?: emptyList()
        if (text.isBlank() && fileIds.isEmpty()) {
            emitEffect(ChatEffect.ToastRes(R.string.message_empty))
            return
        }
        viewModelScope.launch {
            if (messageActionRequiresNetwork(networkAvailability.value)) {
                emitMessageActionNetworkRequired()
                return@launch
            }
            val result = messageGateway.editMessage(messageId, text, fileIds)
            if (result.isSuccess) {
                clearPendingEdit()
                applyEditedMessage(result.getOrNull()!!)
            } else {
                val error = result.exceptionOrNull()
                if (messageActionRequiresNetwork(networkAvailability.value, error)) {
                    emitMessageActionNetworkRequired()
                } else {
                    emitEffect(ChatEffect.ToastRes(R.string.message_edit_error, error?.message.orEmpty()))
                }
            }
        }
    }

    fun deleteMessage(messageId: Long) {
        viewModelScope.launch {
            if (messageActionRequiresNetwork(networkAvailability.value)) {
                emitMessageActionNetworkRequired()
                return@launch
            }
            val result = messageGateway.deleteMessage(messageId)
            if (result.isSuccess) {
                applyConfirmedMessageDeletion(messageId)
            } else {
                val error = result.exceptionOrNull()
                if (messageActionRequiresNetwork(networkAvailability.value, error)) {
                    emitMessageActionNetworkRequired()
                } else {
                    emitEffect(ChatEffect.ToastRes(R.string.message_delete_error, error?.message.orEmpty()))
                }
            }
        }
    }

    private fun emitMessageActionNetworkRequired() {
        emitEffect(ChatEffect.ToastRes(R.string.message_action_requires_network))
    }

    /** Удаления, найденные при синхронизации: мимо [ChatCacheRepository.deleteMessage] о них узнаёт плеер голосовых. */
    private suspend fun notifyMessagesRemoved(messageIds: Set<Long>) {
        chatCacheRepository.notifyMessagesRemoved(cacheScope ?: return, chatId, messageIds)
    }

    suspend fun applyConfirmedMessageDeletion(messageId: Long) {
        removeMessageById(messageId)
        val scope = cacheScope ?: return
        try {
            chatCacheRepository.deleteMessage(scope, chatId, messageId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not remove a deleted message from cache", error)
        }
    }

    /** Добавляет оптимистичный item (со статусом SENDING) в конец списка. Используется и
     *  пайплайном вложений (Activity создаёт MessageItem с localPreviewUris). */
    fun addOptimisticMessage(item: MessageItem) {
        val currentList = _uiState.value.items.toMutableList()
        currentList.removeAll { it.type == MessageType.UNREAD_SEPARATOR }

        val msgDate = startOfDay(item.timestamp)
        val lastItem = currentList.lastOrNull()
        if (lastItem == null || (lastItem.type != MessageType.MESSAGE && lastItem.type != MessageType.SYSTEM) || startOfDay(lastItem.timestamp) != msgDate) {
            currentList.add(MessageItem.createDateSeparator(formatDateSeparator(msgDate)))
        }
        currentList.add(item)
        submitItems(currentList)
    }

    /** Заменяет оптимистичный item (по localId) на серверный с указанным статусом. */
    private fun replaceOptimisticByLocalId(localId: String, replacement: MessageItem) {
        val currentList = _uiState.value.items.toMutableList()
        val idx = currentList.indexOfFirst { it.localId == localId }
        if (idx >= 0) {
            currentList[idx] = replacement.copy(localId = localId)
            submitItems(currentList)
        }
    }

    /** Обновляет статус оптимистичного item (SENDING→SENT/FAILED), не подменяя сам item. */
    private fun updateOptimisticStatus(localId: String, status: ReadStatus) {
        val currentList = _uiState.value.items.toMutableList()
        val idx = currentList.indexOfFirst { it.localId == localId }
        if (idx >= 0) {
            currentList[idx] = currentList[idx].copy(readStatus = status)
            submitItems(currentList)
        }
    }

    /** Сохраняет общий прогресс как внутренний маркер реконсиляции исходящей строки (0..100). */
    private fun updateOptimisticUploadProgress(localId: String, progress: Int) {
        val currentList = _uiState.value.items.toMutableList()
        val idx = currentList.indexOfFirst { it.localId == localId }
        if (idx >= 0) {
            currentList[idx] = currentList[idx].copy(uploadProgress = progress.coerceIn(0, 100))
            submitItems(currentList)
        }
    }

    /** Сбрасывает uploadProgress. Если serverMessageId != 0 — заменяет messageId оптимистичного item. */
    private fun clearOptimisticUploadProgress(localId: String, serverMessageId: Long) {
        val currentList = _uiState.value.items.toMutableList()
        val idx = currentList.indexOfFirst { it.localId == localId }
        if (idx >= 0) {
            val item = currentList[idx]
            currentList[idx] = item.copy(
                uploadProgress = null,
                messageId = if (serverMessageId != 0L) serverMessageId else item.messageId,
                readStatus = if (item.readStatus == ReadStatus.SENDING || item.readStatus == ReadStatus.FAILED) ReadStatus.SENT else item.readStatus
            )
            submitItems(currentList)
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Reply / Edit / Черновик
    // ═══════════════════════════════════════════════════════════════

    fun updateComposerText(text: String) {
        _uiState.value = _uiState.value.copy(
            composer = composerReducer.textChanged(_uiState.value.composer, text)
        )
    }

    fun setPendingReply(item: MessageItem, quote: Shared.ReplyQuote? = null) {
        val reply = PendingReply(
                    messageId = item.messageId,
                    senderId = item.senderId,
                    senderName = item.senderName,
                    text = item.text,
                    attachments = item.attachments,
                    quote = quote,
                )
        _uiState.value = _uiState.value.copy(
            composer = composerReducer.beginReply(_uiState.value.composer, reply)
        )
        savedStateHandle[KEY_PENDING_REPLY] = item.messageId
        savedStateHandle[KEY_PENDING_REPLY_QUOTE_TEXT] = quote?.text
        savedStateHandle[KEY_PENDING_REPLY_QUOTE_OFFSET] = quote?.offset
    }

    fun clearPendingReply() {
        _uiState.value = _uiState.value.copy(
            composer = composerReducer.clearReply(_uiState.value.composer)
        )
        savedStateHandle[KEY_PENDING_REPLY] = 0L
        savedStateHandle[KEY_PENDING_REPLY_QUOTE_TEXT] = null
        savedStateHandle[KEY_PENDING_REPLY_QUOTE_OFFSET] = null
    }

    /** Вместе с оригиналом исчезают цитаты в ленте и начатый ответ: отправить его уже нельзя. */
    private fun onOriginalsDeleted(messageIds: Set<Long>) {
        if (!deletedOriginalIds.addAll(messageIds)) return
        val state = _uiState.value
        val items = state.items.map { it.withDeletedOriginals(messageIds) }
        if (items != state.items) submitItems(items)

        val composer = state.composer
        if (composer.pendingReply?.messageId in messageIds && !composer.isSending && !composer.isVoiceStaging) {
            clearPendingReply()
            saveDraft(composer.text)
        }
    }

    fun setPendingEdit(item: MessageItem) {
        if (_uiState.value.pendingReply != null) {
            clearPendingReply()
        }
        val edit = PendingEdit(
                    messageId = item.messageId,
                    text = item.text,
                    fileIds = item.attachments
                        .filter { it.type != Shared.MessageAttachmentType.FORWARDED_MESSAGE }
                        .map { it.fileId }
                        .filter { it.isNotBlank() },
                )
        _uiState.value = _uiState.value.copy(
            composer = composerReducer.beginEdit(_uiState.value.composer, edit)
        )
        savedStateHandle[KEY_PENDING_EDIT] = item.messageId
    }

    fun clearPendingEdit() {
        _uiState.value = _uiState.value.copy(
            composer = composerReducer.clearEdit(_uiState.value.composer)
        )
        savedStateHandle[KEY_PENDING_EDIT] = 0L
    }

    fun toggleSelection(messageId: Long) {
        publishSelection(selectionReducer.toggle(_uiState.value.selection, messageId))
    }

    fun clearSelection() {
        publishSelection(selectionReducer.clear())
    }

    private fun setSelection(messageIds: Set<Long>) {
        publishSelection(selectionReducer.setSelection(messageIds))
    }

    private fun selectRange(intent: ChatIntent.SelectRange) {
        publishSelection(
            selectionReducer.selectRange(
                state = intent.baseSelection?.let(selectionReducer::setSelection) ?: _uiState.value.selection,
                orderedMessageIds = intent.orderedMessageIds,
                startMessageId = intent.startMessageId,
                endMessageId = intent.endMessageId,
                selected = intent.selected,
            )
        )
    }

    private fun publishSelection(selection: SelectionState) {
        val state = _uiState.value
        if (selection == state.selection) return
        _uiState.value = state.copy(selection = selection)
        savedStateHandle[KEY_SELECTED_MESSAGE_IDS] = selection.selectedMessageIds.toLongArray()
        submitItems(state.items)
    }

    private fun restoreSelection() {
        val saved = savedStateHandle.get<LongArray>(KEY_SELECTED_MESSAGE_IDS)
            ?: savedStateHandle.get<ArrayList<Long>>(KEY_SELECTED_MESSAGE_IDS)?.toLongArray()
            ?: return
        val ids = saved.filter { it > 0L }.toSet()
        if (ids.isNotEmpty()) {
            _uiState.value = _uiState.value.copy(
                selection = SelectionState(ids, isActive = true)
            )
        }
    }

    private fun reconcileSelection(availableIds: Set<Long>) {
        val state = _uiState.value
        if (!state.selection.isActive) return
        val selection = selectionReducer.removeMissing(state.selection, availableIds)
        if (selection != state.selection) {
            _uiState.value = state.copy(selection = selection)
            savedStateHandle[KEY_SELECTED_MESSAGE_IDS] = selection.selectedMessageIds.toLongArray()
            submitItems(state.items)
        }
    }

    /** Сохраняет черновик (текст ввода живёт в Activity, сюда приходит значением). */
    fun saveDraft(text: String, immediate: Boolean = false) {
        if (!supportsDrafts || isRestoringDraft || _uiState.value.pendingEdit != null) return
        updateComposerText(text)
        draftSaveJob?.cancel()
        draftSaveJob = viewModelScope.launch {
            val reply = _uiState.value.pendingReply
            chatDraftRepository.edit(chatId, text, reply?.messageId ?: 0L, reply?.quote)
            if (immediate) chatDraftRepository.flush(chatId) else {
                delay(2_000)
                chatDraftRepository.flush(chatId)
            }
        }
    }

    private fun restoreDraft() {
        if (!supportsDrafts || draftRestored) return
        draftRestored = true
        isRestoringDraft = true
        viewModelScope.launch {
            try {
                val draft = chatDraftRepository.restore(chatId) ?: return@launch
                // The journal keeps a sent draft until SENT; an outbox bubble already shows its text.
                if (outgoingMessageQueue.hasDraftHandoff(
                        chatId, draft.generation, draft.text, draft.replyToMessageId, draft.replyQuote,
                    )) {
                    return@launch
                }
                _uiState.value = _uiState.value.copy(
                    composer = _uiState.value.composer.copy(
                        text = draft.text,
                        draftGeneration = draft.generation,
                        isRestoring = true,
                    )
                )
                emitEffect(ChatEffect.DraftRestored(draft.text))
                if (draft.replyToMessageId == 0L) {
                    return@launch
                }

                val item = _uiState.value.items.firstOrNull { it.messageId == draft.replyToMessageId }
                    ?: messageGateway.loadMessages(
                        chatId = chatId,
                        fromMessageId = draft.replyToMessageId,
                        offsetBefore = 1,
                        offsetAfter = 1
                    ).getOrNull()?.firstOrNull { it.id == draft.replyToMessageId }?.let(::toMessageItem)
                if (item != null) {
                    setPendingReply(item, draft.replyQuote)
                } else if (cacheScope?.let { scope ->
                        composerAttachmentStore.restore(scope, chatId).any { it.kind == OutgoingAttachmentKind.VOICE.name }
                    } == true) {
                    // A local voice reply must retain its target while the source message is offline.
                    setPendingReply(
                        MessageItem(draft.replyToMessageId, 0L, text = "", timestamp = 0L, attachments = emptyList()),
                        draft.replyQuote,
                    )
                } else {
                    chatDraftRepository.edit(chatId, draft.text, 0L, null)
                    chatDraftRepository.flush(chatId)
                }
            } finally {
                isRestoringDraft = false
                _uiState.value = _uiState.value.copy(
                    composer = _uiState.value.composer.copy(isRestoring = false)
                )
            }
        }
    }

    /** Восстанавливает режимы reply/edit после process death по SavedStateHandle. */
    private fun restoreFromSavedState() {
        val savedReplyId = savedStateHandle.get<Long>(KEY_PENDING_REPLY) ?: 0L
        val savedQuote = savedStateHandle.get<String>(KEY_PENDING_REPLY_QUOTE_TEXT)?.let { text ->
            Shared.ReplyQuote.newBuilder().setText(text)
                .setOffset(savedStateHandle.get<Int>(KEY_PENDING_REPLY_QUOTE_OFFSET) ?: 0).build()
        }
        val savedEditId = savedStateHandle.get<Long>(KEY_PENDING_EDIT) ?: 0L
        if (savedReplyId <= 0L && savedEditId <= 0L) return

        viewModelScope.launch {
            if (savedReplyId > 0L) {
                fetchMessageItem(savedReplyId)?.let { setPendingReply(it, savedQuote) }
            }
            if (savedEditId > 0L) {
                fetchMessageItem(savedEditId)?.let { setPendingEdit(it) }
            }
        }
    }

    private suspend fun fetchMessageItem(messageId: Long): MessageItem? {
        if (messageId <= 0L) return null
        return _uiState.value.items.firstOrNull { it.messageId == messageId }
            ?: messageGateway.loadMessages(
                chatId = chatId,
                fromMessageId = messageId,
                offsetBefore = 1,
                offsetAfter = 1
            ).getOrNull()?.firstOrNull { it.id == messageId }?.let(::toMessageItem)
    }

    // ═══════════════════════════════════════════════════════════════
    // Realtime
    // ═══════════════════════════════════════════════════════════════

    private fun subscribeToRealtimeEvents() {
        viewModelScope.launch {
            realtimeGateway.newMessages.collect { event ->
                if (event.chatId == chatId) {
                    // В режиме чанков контент приходит только от пересверки: событие лишь инвалидирует кеш в MessageHistoryHub.
                    if (chunkHistoryActive()) return@collect
                    addNewMessage(withoutDeletedQuote(event.message))
                }
            }
        }

        viewModelScope.launch {
            realtimeGateway.messagesRead.collect { event ->
                if (event.chatId == chatId) {
                    updateMessageReadStatus(event.messageId, event.newReadByList)
                    chunkHistory?.takeIf { chunkHistoryActive() }?.applyLiveRead(event.messageId, event.newReadByList)
                    cacheScope?.let { scope ->
                        chatCacheRepository.updateReadBy(scope, chatId, event.messageId, event.newReadByList)
                    }
                }
            }
        }

        viewModelScope.launch {
            realtimeGateway.messageEdited.collect { event ->
                if (event.chatId.equals(chatId, ignoreCase = true)) {
                    if (chunkHistoryActive()) return@collect
                    applyEditedMessage(withoutDeletedQuote(event.message))
                }
            }
        }

        viewModelScope.launch {
            realtimeGateway.messageDeleted.collect { event ->
                if (event.chatId.equals(chatId, ignoreCase = true)) {
                    if (chunkHistoryActive()) return@collect
                    removeMessageById(event.messageId)
                }
            }
        }

        viewModelScope.launch {
            realtimeGateway.messagePinned.collect { event ->
                if (event.chatId.equals(chatId, ignoreCase = true)) {
                    onMessagePinnedRemote(event.messageId)
                }
            }
        }

        viewModelScope.launch {
            realtimeGateway.messageUnpinned.collect { event ->
                if (event.chatId.equals(chatId, ignoreCase = true)) {
                    onMessageUnpinnedRemote(event.messageId)
                }
            }
        }

        viewModelScope.launch {
            realtimeGateway.allMessagesUnpinned.collect { event ->
                if (event.chatId.equals(chatId, ignoreCase = true)) {
                    onAllMessagesUnpinnedRemote()
                }
            }
        }

        viewModelScope.launch {
            realtimeGateway.onlineStatuses.collect { event ->
                if (event.userId !in presenceUserIds) return@collect
                val next = chatPresence.online(
                    _uiState.value.presence,
                    event.userId,
                    event.status == barkfluff.onliner.OnlinerApiOuterClass.StatusTypeId.STATUS_ONLINE,
                    lastSeenEpochMillis = event.lastSeen.seconds * 1000L + event.lastSeen.nanos / 1_000_000L,
                )
                if (next != _uiState.value.presence) {
                    _uiState.value = _uiState.value.copy(presence = next)
                }
            }
        }

        viewModelScope.launch {
            realtimeGateway.typingEvents.collect { event ->
                val next = chatPresence.typing(
                    state = _uiState.value.presence,
                    chatId = chatId,
                    eventChatId = event.chatId,
                    userId = event.userId,
                    isTyping = event.action != barkfluff.onliner.OnlinerApiOuterClass.TypingAction.TYPING_ACTION_CANCELLED,
                    nowMillis = System.currentTimeMillis(),
                )
                if (next != _uiState.value.presence) {
                    _uiState.value = _uiState.value.copy(presence = next)
                }
            }
        }

        viewModelScope.launch {
            while (kotlin.coroutines.coroutineContext.isActive) {
                delay(1_000)
                val next = chatPresence.expire(_uiState.value.presence, System.currentTimeMillis())
                if (next != _uiState.value.presence) {
                    _uiState.value = _uiState.value.copy(presence = next)
                }
            }
        }
    }

    private fun subscribeToOutgoingMessages() {
        viewModelScope.launch {
            outgoingMessageQueue.observeChat(chatId).collect { snapshots ->
                latestOutgoingSnapshots = snapshots
                val newMediaDimensionFileIds = mutableSetOf<String>()
                snapshots.asSequence()
                    .flatMap { it.attachments.asSequence() }
                    .filter { !it.fileId.isNullOrBlank() && it.imageWidth > 0 && it.imageHeight > 0 }
                    .forEach { attachment ->
                        val fileId = attachment.fileId!!
                        val dimensions = MediaDimensions(attachment.imageWidth, attachment.imageHeight)
                        if (rememberedOutgoingMediaDimensions.put(fileId, dimensions) != dimensions) {
                            newMediaDimensionFileIds += fileId
                        }
                    }
                val active = snapshots.filter {
                    it.state != OutgoingMessageState.STAGING &&
                        it.state != OutgoingMessageState.CANCEL_REQUESTED &&
                        it.state != OutgoingMessageState.SENT
                }
                val activeIds = active.map { it.operationId }.toSet()
                val sentIdsAwaitingEcho = snapshots.asSequence()
                    .filter { it.state == OutgoingMessageState.SENT && it.serverMessageId > 0L }
                    .map { it.operationId }
                    .toSet()
                val retainedIds = activeIds + sentIdsAwaitingEcho
                val current = _uiState.value.items.toMutableList()
                if (newMediaDimensionFileIds.isNotEmpty()) {
                    current.indices.forEach { index ->
                        val item = current[index]
                        if (item.attachments.none { it.fileId in newMediaDimensionFileIds }) return@forEach
                        val attachments = applyKnownOutgoingMediaDimensions(
                            item.attachments,
                            rememberedOutgoingMediaDimensions,
                        )
                        if (attachments != item.attachments) current[index] = item.copy(attachments = attachments)
                    }
                }
                current.removeAll { item ->
                    item.type == MessageType.MESSAGE && item.outgoingState != null &&
                        item.localId != null && item.localId in observedOutgoingOperationIds &&
                        item.localId !in retainedIds
                }
                active.forEach { snapshot -> upsertOutgoingBubble(current, snapshot) }
                for (index in current.indices) {
                    val row = current[index]
                    if (row.isWaitingForNetwork && row.localId != null && row.localId in sentIdsAwaitingEcho) {
                        current[index] = row.copy(
                            isWaitingForNetwork = false,
                            readStatus = ReadStatus.SENT,
                            outgoingState = OutgoingMessageState.SENT,
                        )
                    }
                }
                observedOutgoingOperationIds = retainedIds
                submitItems(current)

                snapshots.filter { it.state == OutgoingMessageState.SENT && it.draftGeneration != null }
                    .filter { clearedDraftOperations.add(it.operationId) }
                    .forEach { sent ->
                        viewModelScope.launch {
                            chatDraftRepository.clearAfterSent(chatId, sent.draftGeneration!!)
                        }
                    }
                snapshots.filter { it.state == OutgoingMessageState.SENT && it.serverMessageId > 0L }
                    .forEach { sent ->
                        val scope = cacheScope ?: return@forEach
                        viewModelScope.launch {
                            // В режиме чанков отправленное сообщение появится после пересверки, а не из кеша списка.
                            if (chunkHistoryActive()) {
                                messageHistoryHub.invalidate(HistoryChatKey(chatId, Shared.ChatType.CHAT_TYPE_REGULAR))
                            } else {
                                chatCacheRepository.cachedMessage(scope, chatId, sent.serverMessageId)?.let(::addNewMessage)
                            }
                        }
                    }
            }
        }
    }

    private fun updateQueuedOutgoingNetworkStatus(availability: NetworkAvailability) {
        val waitingForNetwork = availability != NetworkAvailability.INTERNET
        var changed = false
        val current = _uiState.value.items.map { item ->
            if (item.type == MessageType.MESSAGE &&
                !item.localId.isNullOrBlank() &&
                item.outgoingState == OutgoingMessageState.QUEUED &&
                item.isWaitingForNetwork != waitingForNetwork
            ) {
                changed = true
                item.copy(isWaitingForNetwork = waitingForNetwork)
            } else {
                item
            }
        }
        if (changed) submitItems(current)
    }

    private fun upsertOutgoingBubble(target: MutableList<MessageItem>, snapshot: OutgoingMessageSnapshot) {
        val item = MessageItem(
            messageId = -10_000_000_000L - (snapshot.operationId.hashCode().toLong() and 0x7fff_ffffL),
            senderId = currentUserId,
            text = snapshot.text,
            timestamp = snapshot.createdAtMillis,
            attachments = emptyList(),
            readStatus = if (snapshot.state == OutgoingMessageState.FAILED) ReadStatus.FAILED else ReadStatus.SENDING,
            type = MessageType.MESSAGE,
            localId = snapshot.operationId,
            outgoingState = snapshot.state,
            isWaitingForNetwork = snapshot.state == OutgoingMessageState.QUEUED &&
                networkAvailability.value != NetworkAvailability.INTERNET,
            uploadProgress = snapshot.progress.takeIf { snapshot.state != OutgoingMessageState.FAILED },
            localPreviewUris = snapshot.attachments.mapNotNull { it.previewPath }
                .map { android.net.Uri.fromFile(java.io.File(it)) },
            outgoingAttachments = snapshot.attachments,
        )
        val existing = target.indexOfFirst { it.type == MessageType.MESSAGE && it.localId == snapshot.operationId }
        if (existing >= 0) {
            if (target[existing].outgoingState != null) target[existing] = item
        } else target.add(item)
    }

    // ═══════════════════════════════════════════════════════════════
    // Список сообщений (разделители, реконсиляция)
    // ═══════════════════════════════════════════════════════════════

    private fun displayMessages(messages: List<Shared.Message>) {
        confirmedTimeline.replace(messages)
        val sortedMessages = confirmedTimeline.messages()
        val messageItems = messagesWithDateSeparators(sortedMessages).toMutableList()

        // Разделитель непрочитанных вставляется здесь; Activity прокручивает к нему
        // в момент появления (детерминированно в commit-callback DiffUtil).
        if (firstUnreadMessageId > 0) {
            val unreadIndex = messageItems.indexOfFirst {
                it.type == MessageType.MESSAGE && it.messageId == firstUnreadMessageId
            }
            if (unreadIndex >= 0) {
                messageItems.add(unreadIndex, MessageItem.createUnreadSeparator(appContext.getString(R.string.unread_messages)))
            }
        }

        latestOutgoingSnapshots.filter {
            it.state != OutgoingMessageState.STAGING &&
                it.state != OutgoingMessageState.CANCEL_REQUESTED &&
                it.state != OutgoingMessageState.SENT
        }
            .forEach { snapshot -> upsertOutgoingBubble(messageItems, snapshot) }
        submitItems(messageItems)
    }

    private fun messagesWithDateSeparators(messages: List<Shared.Message>): List<MessageItem> {
        val result = mutableListOf<MessageItem>()
        var lastDate: Long = -1

        for (msg in messages) {
            val msgDate = startOfDay(msg.sentAt.seconds * 1000)

            if (msgDate != lastDate) {
                result.add(MessageItem.createDateSeparator(formatDateSeparator(msgDate)))
                lastDate = msgDate
            }

            result.add(toMessageItem(msg))
        }

        return result
    }

    private fun toMessageItem(msg: Shared.Message): MessageItem {
        val isSystem = msg.type == Shared.MessageContentType.SYSTEM
        return MessageItem(
            messageId = msg.id,
            senderId = msg.senderId,
            senderUuid = msg.senderUuid,
            text = msg.content?.text ?: "",
            timestamp = msg.sentAt.seconds * 1000,
            attachments = applyKnownOutgoingMediaDimensions(
                msg.content?.attachmentsList ?: emptyList(),
                rememberedOutgoingMediaDimensions,
            ),
            readStatus = if (!isSystem && isLocalSender(msg.senderId, currentUserId)) {
                if (msg.readByList.any { it != currentUserId }) ReadStatus.READ else ReadStatus.SENT
            } else {
                ReadStatus.NONE
            },
            type = if (isSystem) MessageType.SYSTEM else MessageType.MESSAGE,
            isEdited = msg.isEdited,
            replyTo = visibleReply(msg),
            replyQuote = visibleQuote(msg),
            clientOperationId = msg.clientOperationId.takeIf { it.isNotBlank() }
        )
    }

    private suspend fun withoutDeletedQuote(msg: Shared.Message): Shared.Message {
        val scope = cacheScope ?: return msg
        return chatCacheRepository.withoutDeletedQuote(scope, chatId, msg)
    }

    private fun visibleReply(msg: Shared.Message): Shared.ReplyInfo? = when {
        msg.replyToMessageId in deletedOriginalIds -> HistoryReplyPreviews.unavailableReply(msg.replyToMessageId)
        msg.hasReplyTo() -> msg.replyTo
        else -> null
    }

    private fun visibleQuote(msg: Shared.Message): Shared.ReplyQuote? =
        msg.replyQuote.takeIf { msg.hasReplyQuote() && msg.replyToMessageId !in deletedOriginalIds }

    private fun insertConfirmedMessage(
        target: MutableList<MessageItem>,
        message: Shared.Message,
        localId: String? = null,
    ) {
        insertMessageInChronologicalOrder(
            target = target,
            message = message,
            item = toMessageItem(message).copy(localId = localId),
            messageForId = confirmedTimeline::message,
            startOfDay = ::startOfDay,
            dateSeparator = { date -> MessageItem.createDateSeparator(formatDateSeparator(date)) },
        )
    }

    private fun isConfirmedTimelineRow(item: MessageItem): Boolean =
        (item.type == MessageType.MESSAGE || item.type == MessageType.SYSTEM) &&
            confirmedTimeline.message(item.messageId) != null

    private fun latestConfirmedMessageId(items: List<MessageItem>): Long? = items
        .asSequence()
        .filter(::isConfirmedTimelineRow)
        .mapNotNull { confirmedTimeline.message(it.messageId) }
        .maxWithOrNull(messageChronologicalOrder)
        ?.id

    private fun prependMessages(messages: List<Shared.Message>) {
        val currentList = _uiState.value.items.toMutableList()

        val existingIds = currentList
            .filter { it.type == MessageType.MESSAGE || it.type == MessageType.SYSTEM }
            .map { it.messageId }
            .toSet()
        val sortedMessages = messages.sortedWith(messageChronologicalOrder)
            .filter { it.id !in existingIds }

        recoveryCursor.recordHistory(messages)
        if (sortedMessages.isEmpty()) {
            hasMoreMessagesUp = false
            return
        }

        for (message in sortedMessages) {
            confirmedTimeline.upsert(message)
            insertConfirmedMessage(currentList, message)
        }

        submitItems(currentList)
        firstVisibleMessageId = confirmedTimeline.messages().firstOrNull()?.id ?: firstVisibleMessageId
    }

    private fun appendMessages(messages: List<Shared.Message>, preserveScrollAnchor: Boolean = false) {
        val currentList = _uiState.value.items.toMutableList()

        val existingIds = currentList
            .filter { it.type == MessageType.MESSAGE || it.type == MessageType.SYSTEM }
            .map { it.messageId }
            .toSet()
        val sortedMessages = messages.sortedWith(messageChronologicalOrder)
            .filter { it.id !in existingIds }

        if (sortedMessages.isEmpty()) {
            hasMoreMessagesDown = false
            return
        }

        for (msg in sortedMessages) {
            confirmedTimeline.upsert(msg)
            insertConfirmedMessage(currentList, msg)
        }

        submitItems(currentList, preserveScrollAnchor)
        lastVisibleMessageId = latestConfirmedMessageId(currentList) ?: lastVisibleMessageId
    }

    private fun addNewMessage(msg: Shared.Message) {
        val currentList = _uiState.value.items.toMutableList()
        val deferLiveTail = isAnchoredTimeline && (hasMoreMessagesDown || isLoadingMessages || messageNavigator.pending != null)

        // Реконсиляция своего оптимистичного сообщения. Realtime-эхо и ответ sendMessage
        // (который проставляет messageId через clearOptimisticUploadProgress) могут прийти в
        // любом порядке — поэтому ищем плейсхолдер ДО проверки дубликата:
        //  • уже усыновлённый по messageId (SENT пришёл раньше эха) — иначе дубль-чек ниже
        //    отбросил бы эхо, и плейсхолдер остался бы с пустыми вложениями (пустой bubble);
        //  • либо outgoing-строка с совпадающим текстом и количеством вложений (эхо без ID).
        // Durable outgoingAttachments сохраняет и документы/голосовые без previewPath.
        if (isLocalSender(msg.senderId, currentUserId)) {
            val optIdx = findOutgoingEchoMatch(
                rows = currentList,
                senderId = msg.senderId,
                currentUserId = currentUserId,
                messageId = msg.id,
                clientOperationId = msg.clientOperationId,
                text = msg.content?.text.orEmpty(),
                attachmentCount = msg.content?.attachmentsCount ?: 0,
            )
            if (optIdx >= 0) {
                if (deferLiveTail) {
                    messageNavigator.deferLiveMessage()
                    hasMoreMessagesDown = true
                }
                val localId = currentList[optIdx].localId
                currentList.removeAt(optIdx)
                confirmedTimeline.upsert(msg)
                insertConfirmedMessage(currentList, msg, localId)
                submitItems(currentList)
                lastVisibleMessageId = latestConfirmedMessageId(currentList) ?: msg.id
                return
            }
        }

        // Проверка дубликата
        if (currentList.any { (it.type == MessageType.MESSAGE || it.type == MessageType.SYSTEM) && it.messageId == msg.id }) {
            return
        }

        // The cached live tail can be far beyond a search window; keep its paging boundary.
        if (deferLiveTail) {
            messageNavigator.deferLiveMessage()
            hasMoreMessagesDown = true
            return
        }

        currentList.removeAll { it.type == MessageType.UNREAD_SEPARATOR }
        confirmedTimeline.upsert(msg)
        insertConfirmedMessage(currentList, msg)
        submitItems(currentList)

        lastVisibleMessageId = latestConfirmedMessageId(currentList) ?: msg.id
    }

    private fun updateMessageReadStatus(messageId: Long, newReadBy: List<Long>) {
        val currentList = _uiState.value.items.toMutableList()
        val index = currentList.indexOfFirst { it.messageId == messageId }
        if (index < 0) return

        val item = currentList[index]
        val updatedItem = item.copy(
            readStatus = if (item.isOwnMessage(currentUserId) && newReadBy.any { it != currentUserId }) {
                ReadStatus.READ
            } else {
                item.readStatus
            }
        )
        currentList[index] = updatedItem
        submitItems(currentList)
    }

    fun applyEditedMessage(msg: Shared.Message) {
        val currentList = _uiState.value.items.toMutableList()
        val index = currentList.indexOfFirst {
            it.type == MessageType.MESSAGE && it.messageId == msg.id
        }
        if (index < 0) return
        confirmedTimeline.upsert(msg)

        val old = currentList[index]
        val updated = old.copy(
            text = msg.content?.text ?: "",
            attachments = applyKnownOutgoingMediaDimensions(
                msg.content?.attachmentsList ?: emptyList(),
                rememberedOutgoingMediaDimensions,
            ),
            isEdited = msg.isEdited,
            // Оригинал могли удалить, пока экран был без сети: превью меняется вместе с цитатой.
            replyTo = visibleReply(msg) ?: old.replyTo,
            replyQuote = visibleQuote(msg),
        )
        currentList[index] = updated
        submitItems(currentList)
    }

    fun removeMessageById(messageId: Long) {
        val currentList = _uiState.value.items.toMutableList()
        val removed = currentList.removeAll {
            it.type == MessageType.MESSAGE && it.messageId == messageId
        }
        if (removed) {
            confirmedTimeline.remove(messageId)
            submitItems(currentList)
        }
        messageNavigator.pending?.takeIf { it.messageId == messageId }?.let {
            failMessageNavigation(it, MessageTargetMissingException())
        }
    }

    private fun rebuildMessagesFromList(messages: List<Shared.Message>) {
        confirmedTimeline.replace(messages)
        submitItems(messages.map { toMessageItem(it) })
    }

    /**
     * Скролл к сообщению (закрепы, search): если не загружено — подгружает окно вокруг.
     * @return true если сообщение доступно в [state] после вызова.
     */
    suspend fun ensureMessageLoaded(messageId: Long): Boolean {
        navigateToMessage(messageId)
        loadMessagesJob?.join()
        return _uiState.value.items.any { it.type == MessageType.MESSAGE && it.messageId == messageId }
    }

    // ═══════════════════════════════════════════════════════════════
    // Закреплённые сообщения
    // ═══════════════════════════════════════════════════════════════

    private fun loadPinnedMessages() {
        if (!hasNetwork) return
        viewModelScope.launch {
            val result = messageGateway.pinnedMessages(chatId)
            if (result.isSuccess) {
                val page = result.getOrNull() ?: return@launch
                val list = page.messages
                val total = page.totalCount
                pinnedById.clear()
                pinnedSorted.clear()
                pinnedById.putAll(list.associateBy { it.message.id })
                pinnedSorted.addAll(list)
                pinnedTotalCount = total
                updatePinnedState()
            }
        }
    }

    private fun onMessagePinnedRemote(messageId: Long) {
        if (pinnedById.containsKey(messageId)) return
        // Чтобы получить полный Message — перезагружаем последнюю страницу закрепов.
        viewModelScope.launch {
            val result = messageGateway.pinnedMessages(chatId)
            if (result.isSuccess) {
                val page = result.getOrNull() ?: return@launch
                val list = page.messages
                val total = page.totalCount
                pinnedById.clear()
                pinnedSorted.clear()
                pinnedById.putAll(list.associateBy { it.message.id })
                pinnedSorted.addAll(list)
                pinnedTotalCount = total
                updatePinnedState()
            }
        }
    }

    private fun onMessageUnpinnedRemote(messageId: Long) {
        val removed = pinnedById.remove(messageId) ?: return
        pinnedSorted.remove(removed)
        pinnedTotalCount = (pinnedTotalCount - 1).coerceAtLeast(0)
        updatePinnedState()
    }

    private fun onAllMessagesUnpinnedRemote() {
        pinnedById.clear()
        pinnedSorted.clear()
        pinnedTotalCount = 0
        updatePinnedState()
    }

    fun isMessagePinned(messageId: Long): Boolean = pinnedById.containsKey(messageId)

    /** Локальное обновление mute-статуса после успешного серверного вызова из Activity. */
    fun setChatMuted(muted: Boolean) {
        _uiState.value = _uiState.value.copy(
            session = _uiState.value.session.copy(isChatMuted = muted)
        )
    }

    /**
     * Кнопка «вниз»: подтягивает последние сообщения с сервера, если локальный хвост протух.
     * Вызывается из Activity параллельно с плавным скроллом (UX-тайминг остаётся в Activity).
     */
    suspend fun refreshLatestMessages(): Boolean {
        if (chunkHistoryActive()) return resyncChunkWindow()
        if (isLoadingMessages || messageNavigator.pending != null) return false
        val version = timelineLoadVersion
        val serverLastMessageId = messageGateway.chatInfo(chatId).getOrNull()?.lastMessageId ?: 0L
        if (version != timelineLoadVersion || messageNavigator.pending != null) return false
        if (serverLastMessageId <= 0L || serverLastMessageId == lastVisibleMessageId) return true
        val tailVersion = messageNavigator.liveTailVersion
        setLoading(true)
        try {
            val result = messageGateway.loadMessages(chatId, fromMessageId = 0L, count = PAGE_SIZE)
            if (version != timelineLoadVersion || messageNavigator.pending != null) return false
            if (result.isSuccess) {
                showLatestPage(result.getOrThrow(), tailVersion)
            }
            return result.isSuccess
        } finally {
            if (version == timelineLoadVersion) setLoading(false)
        }
    }

    private fun showLatestPage(messages: List<Shared.Message>, tailVersion: Long) {
        displayMessages(messages)
        val sorted = messages.sortedWith(messageChronologicalOrder)
        firstVisibleMessageId = sorted.firstOrNull()?.id ?: 0L
        lastVisibleMessageId = sorted.lastOrNull()?.id ?: 0L
        recoveryCursor.recordHistory(sorted)
        hasMoreMessagesUp = messages.size >= PAGE_SIZE
        hasMoreMessagesDown = messageNavigator.hasUnloadedTailSince(tailVersion)
        isAnchoredTimeline = hasMoreMessagesDown
    }

    fun togglePinForMessage(item: MessageItem) {
        val isPinned = pinnedById.containsKey(item.messageId)
        viewModelScope.launch {
            if (messageActionRequiresNetwork(networkAvailability.value)) {
                emitMessageActionNetworkRequired()
                return@launch
            }
            if (isPinned) {
                val result = messageGateway.unpinMessage(chatId, item.messageId)
                if (result.isFailure) {
                    if (messageActionRequiresNetwork(networkAvailability.value, result.exceptionOrNull())) {
                        emitMessageActionNetworkRequired()
                    } else {
                        emitEffect(ChatEffect.ToastRes(R.string.message_unpin_failed))
                    }
                }
            } else {
                val result = messageGateway.pinMessage(chatId, item.messageId)
                if (result.isFailure) {
                    val cause = result.exceptionOrNull()
                    when {
                        cause is PinErrorException && cause.isTooManyPinned ->
                            emitEffect(ChatEffect.ToastRes(R.string.pin_limit_reached))
                        messageActionRequiresNetwork(networkAvailability.value, cause) ->
                            emitMessageActionNetworkRequired()
                        else -> emitEffect(ChatEffect.ToastRes(R.string.message_pin_failed))
                    }
                } else {
                    val pinned = result.getOrNull() ?: return@launch
                    if (!pinnedById.containsKey(pinned.message.id)) {
                        pinnedById[pinned.message.id] = pinned
                        pinnedSorted.add(0, pinned)
                        pinnedTotalCount++
                        updatePinnedState()
                    }
                }
            }
        }
    }

    private fun updatePinnedState() {
        val first = pinnedSorted.firstOrNull()
        _uiState.value = _uiState.value.copy(
            session = _uiState.value.session.copy(
                pinnedCount = pinnedTotalCount,
                pinnedPreview = first?.message?.content?.text ?: "",
                firstPinnedMessageId = first?.message?.id ?: 0L,
            )
        )
    }

    // ═══════════════════════════════════════════════════════════════
    // Утилиты
    // ═══════════════════════════════════════════════════════════════

    private fun setLoading(loading: Boolean) {
        isLoadingMessages = loading
        _uiState.value = _uiState.value.copy(
            timeline = _uiState.value.timeline.copy(isLoading = loading)
        )
    }

    private fun submitItems(items: List<MessageItem>, preserveScrollAnchor: Boolean = false) {
        val state = _uiState.value
        val presentedItems = rowProjector.withSelection(
            rows = items,
            selectedIds = state.selection.selectedMessageIds,
            enabled = state.selection.isActive,
        )
        val messageItems = presentedItems.filter { it.type == MessageType.MESSAGE || it.type == MessageType.SYSTEM }
        _uiState.value = _uiState.value.copy(
            timeline = _uiState.value.timeline.copy(
                rows = presentedItems.toList(),
                firstVisibleMessageId = messageItems.firstOrNull()?.messageId ?: 0L,
                lastVisibleMessageId = messageItems.lastOrNull()?.messageId ?: 0L,
                scrollAnchorRevision = if ((preserveScrollAnchor || preserveScrollDuringCatchUp) &&
                    state.items != presentedItems) {
                    state.timeline.scrollAnchorRevision + 1
                } else {
                    state.timeline.scrollAnchorRevision
                },
                hasConfirmedEmptyHistory = if (messageItems.any { it.messageId > 0L }) {
                    false
                } else {
                    state.timeline.hasConfirmedEmptyHistory
                },
            )
        )
    }

    private fun startOfDay(timestampMillis: Long): Long {
        val calendar = Calendar.getInstance().apply {
            timeInMillis = timestampMillis
        }
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.timeInMillis
    }

    private fun formatDateSeparator(timestampMillis: Long): String {
        val today = startOfDay(System.currentTimeMillis())
        val yesterday = today - 24 * 60 * 60 * 1000
        val messageDate = startOfDay(timestampMillis)

        return when {
            messageDate == today -> appContext.getString(R.string.date_today)
            messageDate == yesterday -> appContext.getString(R.string.date_yesterday)
            else -> SimpleDateFormat("dd MMMM yyyy", appContext.resources.configuration.locales[0]).format(Date(timestampMillis))
        }
    }

    override fun onCleared() {
        loadMessagesJob?.cancel()
        draftSaveJob?.cancel()
        presenceStatusJob?.cancel()
        if (initialized) presenceSession.stop()
        super.onCleared()
    }
}
