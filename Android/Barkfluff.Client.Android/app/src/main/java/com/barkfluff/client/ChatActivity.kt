package com.barkfluff.client

import com.google.android.material.datepicker.CalendarConstraints
import com.google.android.material.datepicker.MaterialDatePicker
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.AppLockDeferredIntentHost

import com.barkfluff.client.badges.PrimaryBadgeView
import barkfluff.calls.CallsApiOuterClass
import com.barkfluff.client.utils.applySpringOverscroll
import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ContentValues
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.barkfluff.client.voice.AndroidVoiceRecordingDevice
import com.barkfluff.client.voice.VoiceRecordingController
import com.barkfluff.client.voice.VoiceRecordingMode
import com.barkfluff.client.voice.VoiceRecordingState
import com.barkfluff.client.voice.VoiceDraftPreview
import com.barkfluff.client.perf.PerfTrace
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.doOnDetach
import androidx.core.view.doOnPreDraw
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.adapter.FileMediaAttachmentLoader
import com.barkfluff.client.adapter.MessageAttachmentAction
import com.barkfluff.client.adapter.OfflineAttachment
import com.barkfluff.client.adapter.MessageRowEventSink
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageRowProjector
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.adapter.ReadStatus
import com.barkfluff.client.calls.CallActivity
import com.barkfluff.client.calls.CallExtras
import com.barkfluff.client.chat.ChatScrollDecision
import com.barkfluff.client.chat.InChatSearchController
import com.barkfluff.client.chat.MessageLayoutManager
import com.barkfluff.client.chat.MessageTextSelectionController
import com.barkfluff.client.chat.isLocalSender
import com.barkfluff.client.chat.isOwnMessage
import com.barkfluff.client.chat.messageTextBlocks
import com.barkfluff.client.adapter.REPLY_QUOTE_MAX_LINES
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.drafts.FederatedFirstMessageDraftRepository
import com.barkfluff.client.drafts.FederatedFirstMessageSession
import com.barkfluff.client.drafts.ProtectedChatDraftRepository
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.AutoDownloadSettingsStore
import com.barkfluff.client.domain.media.AutoDownloadNetworkState
import com.barkfluff.client.adapter.AttachmentAutoDownloadViews
import com.barkfluff.client.data.OpenChatManager
import com.barkfluff.client.databinding.ActivityChatBinding
import com.barkfluff.client.drafts.hasFirstMessageEditDuringAckClear
import com.barkfluff.client.drafts.resolveFederatedChatIdForOpen
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.domain.gateway.CallGateway
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.domain.gateway.MessageGateway
import com.barkfluff.client.domain.gateway.StickerGateway
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.barkfluff.client.domain.gateway.UserSettingsGateway
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.model.FederatedChatStatus
import com.barkfluff.client.grpc.grpcErrorCode
import com.barkfluff.client.grpc.MediaHttpTransport
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.history.MessageHistoryHub
import com.barkfluff.client.repository.PrivateChatRepository
import com.barkfluff.client.repository.SecretChatRepository
import com.barkfluff.client.adapter.StickerPanelAdapter
import com.barkfluff.client.adapter.StickerPanelItem
import com.barkfluff.client.picker.ImagePickerBottomSheet
import com.barkfluff.client.picker.ImagePickerResult
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.FileSaveUtils
import com.barkfluff.client.utils.OfflineMediaActions
import com.barkfluff.client.utils.OfflineMediaShareFile
import com.barkfluff.client.viewer.MediaGallery
import com.barkfluff.client.utils.OfflineMediaSaveOutcome
import com.barkfluff.client.utils.ImageLoadHelper
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.utils.ImageCompressor
import com.barkfluff.client.utils.KeyboardHeightTracker
import com.barkfluff.client.utils.StickerCache
import com.barkfluff.client.stickers.StickerLinkDialog
import com.barkfluff.client.stickers.StickerPackSheet
import com.barkfluff.client.stickers.StickerPanelController
import com.barkfluff.client.stickers.StickerPanelTabs
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.notifications.NotificationCoordinator
import com.barkfluff.client.utils.MarkdownRenderer
import com.barkfluff.client.utils.MarkdownSourceMap
import com.barkfluff.client.utils.MessageItemAnimator
import com.barkfluff.client.utils.MessageTimeSpacingDecoration
import com.barkfluff.client.utils.OnlineTimeFormatter
import com.barkfluff.client.utils.accountStatusLabel
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import com.barkfluff.client.utils.applySpringPress
import com.barkfluff.client.view.MessageActionsOverlay
import com.barkfluff.client.view.MessageTextView
import com.barkfluff.client.view.M3ContextMenu
import com.google.android.material.color.MaterialColors
import com.yalantis.ucrop.UCrop
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.GridLayoutManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import coil.load
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

/**
 * Activity для отображения чата и переписки.
 * Поддерживает:
 * - Отображение сообщений с пагинацией (подгрузка по скролу)
 * - Отправку текстовых сообщений и изображений
 * - Отображение статуса онлайна собеседника
 * - Профиль чата по клику на кнопку информации
 */
@AndroidEntryPoint
class ChatActivity : AppCompatActivity(), AppLockDeferredIntentHost {
    private var messageSounds: ChatMessageSounds? = null

    private fun playMessageSound(outgoing: Boolean) {
        if (!isFinishing && lifecycle.currentState == Lifecycle.State.RESUMED) {
            messageSounds?.play(outgoing)
        }
    }

    private fun setupMessageSounds(chatKind: Int) {
        messageSounds = ChatMessageSounds(this)
        if (chatKind == KIND_SECRET || isFederatedFirstMessage) return
        val events = ChatSoundEvents(chatId, currentUserId, ::playMessageSound)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (chatKind == KIND_PRIVATE) {
                    realtimeService.privateMessages.collect { event ->
                        events.onMessage(event.chatId, event.message.id, event.message.senderId)
                    }
                } else {
                    realtimeService.newMessages.collect { event ->
                        events.onMessage(event.chatId, event.message)
                    }
                }
            }
        }
    }


    @javax.inject.Inject lateinit var audioPlayback: com.barkfluff.client.audio.AudioPlayback
    @javax.inject.Inject lateinit var voiceCallEvents: com.barkfluff.client.calls.CallEventsService
    private lateinit var binding: ActivityChatBinding
    private val viewModel: ChatViewModel by viewModels()
    private val messageSearch: com.barkfluff.client.search.MessageSearchViewModel by viewModels()
    private var submittedItemsVersion = 0L
    private var committedItemsVersion = 0L
    private var committedRows: List<MessageItem> = emptyList()
    private val visibilityOwner = Any()
    private var registeredVisible = false
    private var replacingChat = false
    private var visibilityCheckPending = false
    private var pendingPosition: ChatOpening.Position? = null
    private var committedScrollAnchorRevision = 0L
    private var chatOpenTracePending = false
    private var chatOpenTraceEnded = false
    private var scrollToBottomJob: Job? = null
    private var messageFlashAnimator: ValueAnimator? = null

    // Поиск внутри чата
    private val isChatSearchOpen: Boolean
        get() = isRegularChat && messageSearch.uiState.value.chatId.isNotEmpty()
    private lateinit var chatSearchController: InChatSearchController
    private lateinit var chatSearchBackCallback: OnBackPressedCallback
    private var isReturnToQuoteHiddenBySearch = false
    /** Возврат к прежней позиции ждёт, пока скрытие клавиатуры не изменит отступ ленты. */
    private var pendingSearchReturn: ChatIntent.RestorePosition? = null
    private var renderedOfflineBanner: ChatOfflineBannerPresentation? = null
    private var renderedEmptyChat: ChatEmptyPresentation? = null

    private lateinit var globalParam: GlobalParam
    @Inject lateinit var realtimeService: RealtimeService
    @Inject lateinit var privateChatRepository: PrivateChatRepository
    @Inject lateinit var messageHistoryHub: MessageHistoryHub
    @Inject lateinit var secretChatRepository: SecretChatRepository
    @Inject lateinit var chatCacheRepository: ChatCacheRepository
    @Inject lateinit var federatedFirstMessageDraftRepository: FederatedFirstMessageDraftRepository
    @Inject lateinit var protectedChatDraftRepository: ProtectedChatDraftRepository

    @Inject lateinit var messageGateway: MessageGateway
    @Inject lateinit var chatDirectoryGateway: ChatDirectoryGateway
    @Inject lateinit var callGateway: CallGateway
    @Inject lateinit var fileMediaGateway: FileMediaGateway
    @Inject lateinit var autoDownloadSettings: AutoDownloadSettingsStore
    @Inject lateinit var autoDownloadNetwork: AutoDownloadNetworkState
    @Inject lateinit var mediaHttpTransport: MediaHttpTransport
    @Inject lateinit var stickerGateway: StickerGateway
    @Inject lateinit var userProfileGateway: UserProfileGateway
    @Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @Inject lateinit var userSettingsGateway: UserSettingsGateway
    private lateinit var messageAdapter: MessageAdapter
    private val messageRowProjector = MessageRowProjector()

    // Кэш рендера из ChatViewModel.state: шапка/звонки/меню читают эти значения синхронно.
    private var chatId: String = ""
    private var chatTitle: String = ""
    private var isChatMuted: Boolean = false
    private var chatAvatarFileId: String? = null
    private var isGroupChat: Boolean = false
    private var isRegularChat: Boolean = false
    private var regularChatInitialized: Boolean = false
    private var regularChatStarted: Boolean = false
    private var otherUserId: Long = 0L
    private var peerAccountStatus: AccountStatus = AccountStatus.ACTIVE
    private var peerIsBot: Boolean = false
    private var peerStatusLookupUserId: Long = 0L
    private var currentUserId: Long = 0L
    private var supportsDrafts: Boolean = false
    private var chatBackgroundLoadVersion = 0
    private var isFederatedFirstMessage = false
    private var isFederatedChat = false
    private var federatedPeerUuid = ""
    private var federatedPeerServerName = ""
    private var federatedScope: CacheScope? = null
    private var federatedFirstMessageSession: FederatedFirstMessageSession? = null
    private var firstMessageSendJob: Job? = null
    private var suppressFirstMessageSave = false
    private var firstMessageOperationId = ""
    private var firstMessageEditVersion = 0L

    // Кэш информации об участниках группы для рендера аватарок/имён чужих сообщений: senderId -> (имя, URL/fileId аватара)
    private val groupMemberInfoCache = HashMap<Long, Pair<String?, String?>>()

    // Индикатор набора текста ("печатает...") — подписка и heartbeat принадлежат ViewModel.
    private var suppressTypingInput = false
    private var renderedTypingUserIds: Set<Long> = emptySet()
    private val textSelection = MessageTextSelectionController(canQuote = ::canQuote) { messageId, quote ->
        viewModel.state.value.items.firstOrNull { it.messageId == messageId }?.let { setPendingReply(it, quote) }
    }
    private var selectionGestureController: MessageSelectionTouchController? = null
    /** Где палец последний раз коснулся списка сообщений — меню действий открывается над этой точкой. */
    private var lastMessageTouch: android.graphics.Point? = null
    private var renderedSelectionCount = -1
    private val pendingTypingNameFetches = mutableSetOf<Long>()
    private var lastStatusText: CharSequence? = null
    private var lastIndicatorVisible = false

    // Сжатие шапки при прокрутке в историю сообщений
    private var headerCompact = false

    // Морфинг кнопки отправки (круг с микрофоном ↔ pill со стрелкой)
    private val sendButtonBackground = android.graphics.drawable.GradientDrawable().apply {
        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
    }
    private var sendButtonMorphAnimator: ValueAnimator? = null
    private var sendButtonWide: Boolean? = null

    // Вставленные из буфера обмена изображения
    private val pendingPastedImages = mutableListOf<Uri>()
    private val pendingStickerUris = mutableListOf<Uri>()
    private val pendingDocumentUris = mutableListOf<Uri>()
    private var pendingAttachmentsAwaitingOutbox = false
    private var quickMediaPicker: QuickMediaPicker? = null
    private val pendingCropQueue = ArrayDeque<Uri>()

    // Голосовые сообщения
    private var sendButtonVoiceMode = false
    private val voiceRecording: VoiceRecordingController by lazy {
        VoiceRecordingController(AndroidVoiceRecordingDevice(applicationContext) {
            voiceRecording.cancel()
            audioPlayback.setRecordingActive(false)
            Toast.makeText(this, R.string.voice_record_start_failed, Toast.LENGTH_SHORT).show()
        }, SystemClock::elapsedRealtime)
    }
    private var voiceDownRawX = 0f
    private var voiceDownRawY = 0f
    private var voicePreview: VoiceDraftPreview? = null
    private var voiceTimerJob: Job? = null
    private var voiceDotAnimator: ValueAnimator? = null

    // Программное изменение поля ввода не должно триггерить сохранение черновика
    private var suppressDraftSave = false

    // Inline стикер-панель
    private enum class InputPanelState { NONE, KEYBOARD, STICKER_PANEL }
    private var inputPanelState = InputPanelState.NONE
    private var lastKnownKeyboardHeight = 0
    private var isTransitioningToStickers = false
    /** Раздел, к которому прокрутила лента после тапа по вкладке; подсветка не следует за лентой до ручной прокрутки. */
    private var stickerTabScrollTarget: String? = null
    private lateinit var stickerPanelAdapter: StickerPanelAdapter
    private lateinit var stickerPanelController: StickerPanelController
    private lateinit var stickerPanelTabs: StickerPanelTabs

    // Callback назад — включён только когда стикер-панель или оверлей открыты
    private lateinit var backCallback: OnBackPressedCallback

    // Оверлей меню действий над сообщением (Telegram-стиль)
    private lateinit var messageActionsOverlay: MessageActionsOverlay

    private val pasteUCropLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val croppedUri = UCrop.getOutput(result.data!!)
            if (croppedUri != null) {
                pendingPastedImages.add(croppedUri)
                viewModel.dispatch(
                    ChatIntent.StageAttachment(
                        uri = croppedUri,
                        kind = com.barkfluff.client.cache.OutgoingAttachmentKind.RAW_IMAGE.name,
                        fileName = "pasted_image.jpg",
                        mimeType = "image/jpeg",
                    )
                )
                updateAttachmentPreview()
            }
        }
        processNextCropFromQueue()
    }

    private val recordAudioPermissionLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val messageRes = if (granted) {
            R.string.voice_record_permission_granted
        } else {
            R.string.voice_record_permission_denied
        }
        Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val STICKER_PACK_TAG = StickerPackSheet.TAG
        private const val TAG = "ChatActivity"
        private const val IMAGE_PICKER_TAG = "ImagePickerBottomSheet"
        private const val EXTRA_CHAT_ID = "chat_id"
        private const val EXTRA_OPENING_HANDLED = "chat_opening_handled"
        private const val EXTRA_REPLACEMENT_ENTRY = "chat_replacement_entry"
        private const val KEY_OPENING = "chat_opening"
        private const val EXTRA_CHAT_TITLE = "chat_title"
        private const val EXTRA_CHAT_AVATAR_FILE_ID = "chat_avatar_file_id"
        private const val EXTRA_IS_GROUP_CHAT = "is_group_chat"
        private const val EXTRA_OTHER_USER_ID = "other_user_id"
        private const val EXTRA_ACCOUNT_STATUS = "account_status"
        private const val EXTRA_CHAT_KIND = "chat_kind"
        private const val EXTRA_INVITE_STATE = "invite_state"
        private const val EXTRA_INVITER_USER_ID = "inviter_user_id"
        private const val EXTRA_FEDERATED_FIRST_MESSAGE = "federated_first_message"
        private const val EXTRA_FEDERATED_PEER_UUID = "federated_peer_uuid"
        private const val EXTRA_FEDERATED_PEER_SERVER = "federated_peer_server"
        private const val EXTRA_FEDERATED_SCOPE_ID = "federated_scope_id"
        private const val EXTRA_FEDERATED_DEVICE_ID = "federated_device_id"
        private const val EXTRA_IS_FEDERATED = "is_federated"
        private const val EXTRA_INITIAL_MESSAGE = "initial_message"
        private const val EXTRA_INITIAL_MESSAGE_SENDER_ID = "initial_message_sender_id"
        const val EXTRA_TARGET_MESSAGE_ID = "target_message_id"
        const val EXTRA_TARGET_FROM_LOCAL_CACHE = "target_from_local_cache"
        const val EXTRA_PRIVATE_SEARCH_SCOPE_ID = "private_search_scope_id"
        const val EXTRA_PRIVATE_SEARCH_KEY_EPOCH = "private_search_key_epoch"
        /** Метка ClipData — техническая, пользователю не показывается. */
        private const val CLIP_LABEL = "BarkFluff message"
        private const val CLIP_LABEL_MULTIPLE = "BarkFluff messages"
        private const val LOAD_MESSAGES_DELAY_MS = 500L
        private const val AUTO_SCROLL_FRAME_MS = 16L
        private const val VOICE_DOT_BLINK_DURATION_MS = 700L
        private const val VOICE_TIMER_TICK_MS = 200L
        private const val SEND_BUTTON_MORPH_DURATION_MS = 300L
        private const val SEND_BUTTON_NARROW_DP = 52f
        private const val SEND_BUTTON_WIDE_DP = 68f
        private const val SEND_BUTTON_NARROW_CORNER_DP = 26f
        private const val SEND_BUTTON_WIDE_CORNER_DP = 18f
        private const val HEADER_SHADOW_DURATION_MS = 250L
        private const val HEADER_SHADOW_ELEVATION_DP = 4f
        /** Минимальный шаг прокрутки, меняющий состояние шапки. */
        private const val HEADER_SCROLL_THRESHOLD_DP = 6

        // Тип чата, отображаемого в этом Activity.
        const val KIND_REGULAR = 0
        const val KIND_PRIVATE = 1
        const val KIND_SECRET = 2
        private const val CHAT_MENU_MUTE = 1
        private const val CHAT_MENU_PRIVATE_CHAT = 2
        private const val CHAT_MENU_SECRET_CHAT = 3
        private const val CHAT_MENU_DATE = 4
        private const val CHAT_MENU_SEARCH = 5
        private const val CHAT_MENU_COLORS = 6
        private const val AUTHORS_TIMEOUT_MS = 3_000L

        internal fun canReuseChatEntry(current: Intent, incoming: Intent, scope: String?): Boolean {
            val chatId = incoming.getStringExtra(EXTRA_CHAT_ID)
            return !chatId.isNullOrBlank() && current.getStringExtra(EXTRA_CHAT_ID) == chatId &&
                !scope.isNullOrBlank() && current.getStringExtra(NotificationHelper.EXTRA_SCOPE_ID) == scope &&
                incoming.getStringExtra(NotificationHelper.EXTRA_SCOPE_ID) == scope &&
                current.getIntExtra(EXTRA_CHAT_KIND, KIND_REGULAR) == KIND_REGULAR &&
                pendingNotificationMessageId(
                    current.getStringExtra(NotificationHelper.EXTRA_EVENT_ID),
                    current.getBooleanExtra(EXTRA_OPENING_HANDLED, false),
                ) == 0L
        }

        fun voiceMessageIntent(context: Context, chatId: String, title: String, messageId: Long,
            isGroupChat: Boolean = false, otherUserId: Long = 0L): Intent =
            Intent(context, ChatActivity::class.java).apply {
                putExtra(EXTRA_CHAT_ID, chatId)
                putExtra(EXTRA_CHAT_TITLE, title)
                putExtra(EXTRA_TARGET_MESSAGE_ID, messageId)
                putExtra(EXTRA_IS_GROUP_CHAT, isGroupChat)
                putExtra(EXTRA_OTHER_USER_ID, otherUserId)
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }

        /** Intent для приватного E2E-чата в общем ChatActivity. inviteState<0 = определить из ListChats. */
        fun privateChatIntent(
            context: Context,
            chatId: String,
            title: String,
            inviteState: Int = -1,
            inviterUserId: Long = 0L,
            otherUserId: Long = 0L,
            accountStatus: AccountStatus = AccountStatus.ACTIVE,
            targetMessageId: Long = 0L,
            privateSearchScopeId: String? = null,
            privateSearchKeyEpoch: Long? = null,
        ): Intent = Intent(context, ChatActivity::class.java).apply {
            putExtra(EXTRA_CHAT_KIND, KIND_PRIVATE)
            putExtra(EXTRA_CHAT_ID, chatId)
            putExtra(EXTRA_CHAT_TITLE, title)
            putExtra(EXTRA_INVITE_STATE, inviteState)
            putExtra(EXTRA_INVITER_USER_ID, inviterUserId)
            putExtra(EXTRA_OTHER_USER_ID, otherUserId)
            putExtra(EXTRA_ACCOUNT_STATUS, accountStatus.ordinal)
            if (targetMessageId > 0L) putExtra(EXTRA_TARGET_MESSAGE_ID, targetMessageId)
            privateSearchScopeId?.let { putExtra(EXTRA_PRIVATE_SEARCH_SCOPE_ID, it) }
            privateSearchKeyEpoch?.let { putExtra(EXTRA_PRIVATE_SEARCH_KEY_EPOCH, it) }
        }

        /** Intent для секретного E2E-чата в общем ChatActivity. */
        fun secretChatIntent(
            context: Context,
            secretChatId: String,
            initialMessage: String? = null,
            initialMessageSenderUserId: Long? = null,
        ): Intent = Intent(context, ChatActivity::class.java).apply {
            putExtra(EXTRA_CHAT_KIND, KIND_SECRET)
            putExtra(EXTRA_CHAT_ID, secretChatId)
            putExtra(EXTRA_INITIAL_MESSAGE, initialMessage)
            initialMessageSenderUserId?.let { putExtra(EXTRA_INITIAL_MESSAGE_SENDER_ID, it) }
        }

        internal fun federatedChatIntent(
            context: Context,
            chatId: String,
            title: String,
            peerUuid: String,
            serverName: String,
            scopeId: String,
            deviceId: String,
            avatarUrl: String = "",
        ): Intent = Intent(context, ChatActivity::class.java).apply {
            if (chatId.isNotBlank()) putExtra(EXTRA_CHAT_ID, chatId)
            putExtra(EXTRA_CHAT_TITLE, title)
            putExtra(EXTRA_CHAT_AVATAR_FILE_ID, avatarUrl.takeIf { it.startsWith("https://") })
            putExtra(EXTRA_IS_GROUP_CHAT, false)
            putExtra(EXTRA_OTHER_USER_ID, 0L)
            putExtra(EXTRA_IS_FEDERATED, true)
            putExtra(EXTRA_FEDERATED_FIRST_MESSAGE, chatId.isBlank())
            putExtra(EXTRA_FEDERATED_PEER_UUID, peerUuid)
            putExtra(EXTRA_FEDERATED_PEER_SERVER, serverName)
            putExtra(EXTRA_FEDERATED_SCOPE_ID, scopeId)
            putExtra(EXTRA_FEDERATED_DEVICE_ID, deviceId)
        }

        internal suspend fun federatedChatIntentForOpen(
            context: Context,
            drafts: FederatedFirstMessageDraftRepository,
            chatId: String,
            title: String,
            peerUuid: String,
            serverName: String,
            session: FederatedFirstMessageSession,
            avatarUrl: String = "",
        ): Intent? {
            if (!drafts.isCurrent(session) || CacheScope.from(GlobalParam(context)) != session.cacheScope) return null
            val firstMessage = if (chatId.isNotBlank() && peerUuid.isNotBlank()) {
                drafts.load(session, peerUuid)
            } else {
                null
            }
            if (!drafts.isCurrent(session) || CacheScope.from(GlobalParam(context)) != session.cacheScope) return null
            // The chat may already exist even if this device never received the first send's ACK.
            val chatIdToOpen = resolveFederatedChatIdForOpen(chatId, firstMessage)
            return federatedChatIntent(
                context,
                chatIdToOpen,
                title,
                peerUuid,
                serverName,
                session.cacheScope.id,
                session.deviceId,
                avatarUrl,
            )
        }
    }

    private fun captureOpening(intent: Intent) {
        if (intent.getIntExtra(EXTRA_CHAT_KIND, KIND_REGULAR) != KIND_REGULAR ||
            intent.getBooleanExtra(EXTRA_FEDERATED_FIRST_MESSAGE, false)) return
        val id = intent.getStringExtra(EXTRA_CHAT_ID)?.takeIf(String::isNotBlank) ?: return
        val scope = CacheScope.from(GlobalParam(this))?.id ?: return
        if (!intent.hasExtra(NotificationHelper.EXTRA_SCOPE_ID)) intent.putExtra(NotificationHelper.EXTRA_SCOPE_ID, scope)
        if (intent.getStringExtra(NotificationHelper.EXTRA_SCOPE_ID) != scope ||
            intent.hasExtra(NotificationHelper.EXTRA_CARD_GENERATION)) return
        intent.putExtra(NotificationHelper.EXTRA_CARD_GENERATION, NotificationCoordinator.generation(applicationContext, scope, id))
        intent.putExtra(NotificationHelper.EXTRA_RECEIVED_CUTOFF, Long.MAX_VALUE)
    }

    override fun onNewIntent(intent: Intent) {
        val scope = CacheScope.from(GlobalParam(this))?.id
        val expectedScope = intent.getStringExtra(NotificationHelper.EXTRA_SCOPE_ID)
        if (expectedScope != null && expectedScope != scope) return
        captureOpening(intent)
        val newChatId = intent.getStringExtra(EXTRA_CHAT_ID)
        val regular = intent.getIntExtra(EXTRA_CHAT_KIND, KIND_REGULAR) == KIND_REGULAR
        val target = intent.getLongExtra(EXTRA_TARGET_MESSAGE_ID, 0L)
        val fromLocalCache = intent.getBooleanExtra(EXTRA_TARGET_FROM_LOCAL_CACHE, false)
        val replaceEntry = regular && (target <= 0L || federatedScope?.id != scope ||
            (regularChatInitialized && viewModel.state.value.timeline.opening.awaitingNotification) ||
            !canReuseChatEntry(getIntent(), intent, scope))

        // AppLockController installs the deferred intent before dispatching it again after unlock.
        val entry = if (regular && !replaceEntry && newChatId == chatId && isRegularChat) {
            getIntent()
                .putExtra(EXTRA_TARGET_MESSAGE_ID, target)
                .putExtra(EXTRA_TARGET_FROM_LOCAL_CACHE, fromLocalCache)
        } else intent
        if (AppLockGate.deferNewIntent(this, entry)) {
            entry.putExtra(EXTRA_REPLACEMENT_ENTRY, true)
            replacingChat = true
            hideChat()
            return
        }
        super.onNewIntent(intent)
        intent.removeExtra(EXTRA_REPLACEMENT_ENTRY)
        replacingChat = false
        if (!newChatId.isNullOrBlank() && (newChatId != chatId || regular != isRegularChat || replaceEntry)) {
            // A new entry, even into the same chat, needs its own load, adapter and receipt gate.
            replacingChat = true
            hideChat()
            intent.putExtra(EXTRA_REPLACEMENT_ENTRY, true)
            setIntent(intent)
            viewModelStore.clear()
            recreate()
        } else if (newChatId == chatId && regular && target > 0L) {
            viewModel.dispatch(ChatIntent.NavigateToMessage(target, fromLocalCache))
        }
    }

    override fun dispatchDeferredAppLockIntent(intent: Intent) = onNewIntent(intent)

    override fun onCreate(savedInstanceState: Bundle?) {
        if (AppLockGate.shouldDeferCreate(this)) {
            captureOpening(intent)
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        val restoredState = AppLockGate.restoreDeferredSavedState(this, savedInstanceState)
        val opening = restoredState?.getBundle(KEY_OPENING)
        if (opening != null && opening.getString(EXTRA_CHAT_ID) == intent.getStringExtra(EXTRA_CHAT_ID) &&
            !intent.getBooleanExtra(EXTRA_REPLACEMENT_ENTRY, false)) {
            intent.putExtras(opening)
        }
        intent.removeExtra(EXTRA_REPLACEMENT_ENTRY)
        captureOpening(intent)
        super.onCreate(restoredState)
        supportFragmentManager.setFragmentResultListener(
            ImagePickerBottomSheet.RESULT_REQUEST_KEY,
            this,
        ) { _, result ->
            handleSelectedImages(ImagePickerBottomSheet.resultFromBundle(result))
        }
        chatOpenTracePending = intent.getBooleanExtra(PerfTrace.EXTRA_CHAT_OPEN, false)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)
        messageActionsOverlay = MessageActionsOverlay(binding.chatRootLayout)

        globalParam = GlobalParam(this)
        isFederatedFirstMessage = intent.getBooleanExtra(EXTRA_FEDERATED_FIRST_MESSAGE, false)
        isFederatedChat = intent.getBooleanExtra(EXTRA_IS_FEDERATED, false)
        federatedPeerUuid = intent.getStringExtra(EXTRA_FEDERATED_PEER_UUID).orEmpty()
        federatedPeerServerName = intent.getStringExtra(EXTRA_FEDERATED_PEER_SERVER).orEmpty()
        val notificationScope = intent.getStringExtra(NotificationHelper.EXTRA_SCOPE_ID)
        if (notificationScope != null && notificationScope != CacheScope.from(globalParam)?.id) {
            finish()
            return
        }
        val expectedScopeId = intent.getStringExtra(EXTRA_FEDERATED_SCOPE_ID)
        federatedScope = expectedScopeId?.takeIf { it.isNotBlank() }?.let(::CacheScope)
            ?: CacheScope.from(globalParam)
        if (expectedScopeId != null && CacheScope.from(globalParam)?.id != expectedScopeId) {
            finish()
            return
        }

        chatId = intent.getStringExtra(EXTRA_CHAT_ID).orEmpty()
        if (chatId.isBlank() && !isFederatedFirstMessage) {
            finish()
            return
        }
        if (isFederatedFirstMessage && (
                !isFederatedChat || federatedScope == null || federatedPeerUuid.isBlank() ||
                    runCatching { java.util.UUID.fromString(federatedPeerUuid) }.isFailure
                )) {
            finish()
            return
        }
        if (isFederatedChat) {
            val expectedDeviceId = intent.getStringExtra(EXTRA_FEDERATED_DEVICE_ID).orEmpty()
            federatedFirstMessageSession = federatedScope?.let(federatedFirstMessageDraftRepository::captureSession)
            if (expectedScopeId.isNullOrBlank() || expectedDeviceId.isBlank()
                || federatedFirstMessageSession?.deviceId != expectedDeviceId) {
                finish()
                return
            }
        }
        chatTitle = intent.getStringExtra(EXTRA_CHAT_TITLE) ?: ""
        chatAvatarFileId = intent.getStringExtra(EXTRA_CHAT_AVATAR_FILE_ID)
        isGroupChat = intent.getBooleanExtra(EXTRA_IS_GROUP_CHAT, false)
        otherUserId = intent.getLongExtra(EXTRA_OTHER_USER_ID, 0L)
        peerAccountStatus = AccountStatus.fromStoredNumber(
            intent.getIntExtra(EXTRA_ACCOUNT_STATUS, AccountStatus.ACTIVE.ordinal)
        )
        currentUserId = globalParam.userId

        // E2E-чаты (приватный/секретный) рендерятся в облегчённом shell того же Activity.
        val chatKind = intent.getIntExtra(EXTRA_CHAT_KIND, KIND_REGULAR)
        setupMessageSounds(chatKind)
        if (chatKind != KIND_REGULAR) {
            setupE2eShell(chatKind)
            return
        }

        if (isFederatedFirstMessage) {
            setupWindowInsets()
            setupToolbar()
            setupMessagesRecyclerView()
            setupFederatedFirstMessage()
            return
        }
        isRegularChat = true
        supportsDrafts = true

        Log.d(TAG, "ChatActivity created: chatId=$chatId, title=$chatTitle, isGroupChat=$isGroupChat, otherUserId=$otherUserId")

        setupWindowInsets()
        setupToolbar()
        setupMessagesRecyclerView()
        setupMessageInput()
        setupChatSearch()
        setupStickerPanel()
        setupKeyboardTracking()
        setupChatBackground()
        setupPinnedBar()
        if (peerAccountStatus != AccountStatus.ACTIVE) applyRestrictedPeer()
        viewModel.dispatch(ChatIntent.Initialize(
            chatId = chatId,
            title = chatTitle,
            avatarFileId = chatAvatarFileId,
            isGroupChat = isGroupChat,
            otherUserId = otherUserId,
            supportsDrafts = supportsDrafts,
            targetMessageId = intent.getLongExtra(EXTRA_TARGET_MESSAGE_ID, 0L),
            targetFromLocalCache = intent.getBooleanExtra(EXTRA_TARGET_FROM_LOCAL_CACHE, false),
            firstUnreadMessageId = intent.getLongExtra("first_unread_message_id", 0L),
            notificationMessageId = pendingNotificationMessageId(
                intent.getStringExtra(NotificationHelper.EXTRA_EVENT_ID),
                intent.getBooleanExtra(EXTRA_OPENING_HANDLED, false),
            ),
            isFederated = isFederatedChat,
            remotePeerUuid = federatedPeerUuid,
            remotePeerServerName = federatedPeerServerName,
        ))
        regularChatInitialized = true
        observeViewModel()
    }

    private fun setupFederatedFirstMessage() {
        val session = federatedFirstMessageSession ?: return
        val scope = session.cacheScope
        binding.chatInfoCard.isClickable = false
        binding.btnMore.visibility = View.GONE
        binding.btnAudioCall.visibility = View.GONE
        binding.onlineIndicator.visibility = View.GONE
        binding.onlineStatusTextView.text = getString(R.string.federated_status_unknown)
        binding.onlineStatusTextView.visibility = View.VISIBLE
        binding.attachButton.visibility = View.GONE
        binding.stickerButton.visibility = View.GONE
        binding.voiceRecordBar.visibility = View.GONE
        binding.attachmentPreviewBar.visibility = View.GONE
        binding.replyPreviewBar.visibility = View.GONE
        binding.editPreviewBar.visibility = View.GONE
        binding.sendButton.setOnTouchListener(null)
        binding.sendButton.setImageResource(R.drawable.icon_send_plane)
        binding.sendButton.contentDescription = getString(R.string.cd_send)
        binding.messageEditText.hint = getString(R.string.federated_first_message_hint)
        // Room owns the first message and its operation ID, including across recreate().
        binding.messageEditText.isSaveFromParentEnabled = false
        binding.messageEditText.isEnabled = false
        binding.sendButton.isEnabled = false
        binding.sendButton.setOnClickListener { sendFederatedFirstMessage() }
        binding.messageEditText.setOnEditorActionListener { _, _, _ ->
            sendFederatedFirstMessage()
            true
        }
        binding.messageEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (suppressFirstMessageSave) return
                firstMessageEditVersion++
                val text = s?.toString().orEmpty()
                lifecycleScope.launch {
                    val record = federatedFirstMessageDraftRepository.saveText(
                        session,
                        federatedPeerUuid,
                        text,
                    ) ?: return@launch
                    if (!federatedFirstMessageDraftRepository.isCurrent(session)) return@launch
                    firstMessageOperationId = record.clientOperationId
                    binding.onlineStatusTextView.text = when {
                        record.rejected -> getString(R.string.federated_first_message_rejected)
                        record.accepted -> getString(R.string.federated_first_message_accepted)
                        else -> getString(R.string.federated_status_unknown)
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        val currentScopeId = CacheScope.from(globalParam)?.id
        if (currentScopeId != scope.id) {
            finish()
            return
        }
        lifecycleScope.launch {
            val saved = federatedFirstMessageDraftRepository.load(session, federatedPeerUuid)
            if (isFinishing || !federatedFirstMessageDraftRepository.isCurrent(session)) return@launch
            if (saved != null) {
                firstMessageOperationId = saved.clientOperationId
                suppressFirstMessageSave = true
                binding.messageEditText.setText(saved.text)
                binding.messageEditText.setSelection(binding.messageEditText.text?.length ?: 0)
                suppressFirstMessageSave = false
                binding.onlineStatusTextView.text = when {
                    saved.rejected -> getString(R.string.federated_first_message_rejected)
                    saved.accepted -> getString(R.string.federated_first_message_accepted)
                    else -> getString(R.string.federated_status_unknown)
                }
                if (saved.accepted) resolveAcceptedFederatedFirstMessage(saved.clientOperationId, saved.chatId)
            }
            binding.messageEditText.isEnabled = true
            binding.sendButton.isEnabled = true
        }
    }

    private fun sendFederatedFirstMessage() {
        if (!binding.sendButton.isEnabled || firstMessageSendJob?.isActive == true) return
        val text = binding.messageEditText.text?.toString().orEmpty()
        if (text.isBlank()) return
        val session = federatedFirstMessageSession ?: return
        if (!federatedFirstMessageDraftRepository.isCurrent(session)) {
            finish()
            return
        }
        firstMessageSendJob = lifecycleScope.launch {
            val record = federatedFirstMessageDraftRepository.prepareSend(session, federatedPeerUuid, text)
                ?: return@launch

            firstMessageOperationId = record.clientOperationId
            if (record.text.isBlank()) return@launch
            if (!federatedFirstMessageDraftRepository.isCurrent(session)) {
                finish()
                return@launch
            }
            binding.sendButton.isEnabled = false
            try {
                if (record.accepted) {
                    resolveAcceptedFederatedFirstMessage(record.clientOperationId, record.chatId)
                    return@launch
                }

                val result = messageGateway.sendFirstFederatedMessage(
                    userUuid = federatedPeerUuid,
                    text = record.text,
                    clientOperationId = record.clientOperationId,
                )
                val receipt = result.getOrNull()
                if (receipt == null) {
                    val error = result.exceptionOrNull()
                    if (error?.grpcErrorCode() == "FederatedDmRejected") {
                        federatedFirstMessageDraftRepository.markRejected(
                            session,
                            federatedPeerUuid,
                            record.clientOperationId,
                        )
                        if (!federatedFirstMessageDraftRepository.isCurrent(session)) return@launch
                        binding.onlineStatusTextView.text = getString(R.string.federated_first_message_rejected)
                        Toast.makeText(this@ChatActivity, R.string.federated_first_message_rejected, Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(
                            this@ChatActivity,
                            getString(R.string.message_send_error, error?.message.orEmpty()),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    return@launch
                }

                val acceptedCurrentOperation = federatedFirstMessageDraftRepository.markAccepted(
                    session,
                    federatedPeerUuid,
                    record.clientOperationId,
                    receipt.chatId,
                )
                if (!acceptedCurrentOperation) return@launch
                if (!federatedFirstMessageDraftRepository.isCurrent(session)) return@launch
                playMessageSound(outgoing = true)
                binding.onlineStatusTextView.text = getString(R.string.federated_first_message_accepted)
                Toast.makeText(this@ChatActivity, R.string.federated_first_message_accepted, Toast.LENGTH_SHORT).show()
                resolveAcceptedFederatedFirstMessage(record.clientOperationId, receipt.chatId)
            } finally {
                binding.sendButton.isEnabled = true
            }
        }
    }

    private suspend fun resolveAcceptedFederatedFirstMessage(operationId: String, responseChatId: String) {
        val session = federatedFirstMessageSession ?: return
        if (!federatedFirstMessageDraftRepository.isCurrent(session)) return
        val chatId = responseChatId.ifBlank {
            userDirectoryGateway.personChatId(federatedPeerUuid).getOrNull().orEmpty()
        }
        if (!federatedFirstMessageDraftRepository.isCurrent(session)) return
        if (chatId.isBlank()) {
            binding.onlineStatusTextView.text = getString(R.string.federated_first_message_accepted)
            Toast.makeText(this@ChatActivity, R.string.federated_first_message_accepted_waiting, Toast.LENGTH_LONG).show()
            return
        }

        val editVersionBeforeClear = firstMessageEditVersion
        val cleared = federatedFirstMessageDraftRepository.clearAcceptedOperation(
            session,
            federatedPeerUuid,
            operationId,
        )
        if (!cleared || isFinishing || !federatedFirstMessageDraftRepository.isCurrent(session)) return
        if (hasFirstMessageEditDuringAckClear(editVersionBeforeClear, firstMessageEditVersion)) {
            // A text edit queued behind the delete may have created a new operation while Room
            // was suspended. Read through the same writer and keep this composer open for it.
            val editVersionBeforeLoad = firstMessageEditVersion
            val latest = federatedFirstMessageDraftRepository.load(session, federatedPeerUuid)
            if (!federatedFirstMessageDraftRepository.isCurrent(session)
                || hasFirstMessageEditDuringAckClear(editVersionBeforeLoad, firstMessageEditVersion)) return
            if (latest != null) {
                firstMessageOperationId = latest.clientOperationId
                if (binding.messageEditText.text?.toString() != latest.text) {
                    suppressFirstMessageSave = true
                    binding.messageEditText.setText(latest.text)
                    binding.messageEditText.setSelection(binding.messageEditText.text?.length ?: 0)
                    suppressFirstMessageSave = false
                }
                binding.onlineStatusTextView.text = when {
                    latest.rejected -> getString(R.string.federated_first_message_rejected)
                    latest.accepted -> getString(R.string.federated_first_message_accepted)
                    else -> getString(R.string.federated_status_unknown)
                }
            }
            return
        }
        setIntent(
            federatedChatIntent(
                context = this@ChatActivity,
                chatId = chatId,
                title = chatTitle,
                peerUuid = federatedPeerUuid,
                serverName = federatedPeerServerName,
                scopeId = session.cacheScope.id,
                deviceId = session.deviceId,
                avatarUrl = chatAvatarFileId.orEmpty(),
            )
        )
        viewModelStore.clear()
        recreate()
    }

    /**
     * Рендер состояния ChatViewModel: список сообщений, шапка, закрепы, режимы reply/edit,
     * прогресс загрузки. Список подаётся в MessageAdapter через DiffUtil; появление
     * разделителя непрочитанных или рост хвоста своими сообщениями управляет прокруткой.
     */
    private fun observeViewModel() {
        lifecycleScope.launch {
            chatCacheRepository.removedMessages.collect { removed ->
                if (removed.scope == federatedScope && removed.chatId.equals(chatId, ignoreCase = true)) {
                    textSelection.onMessagesRemoved(removed.messageIds)
                }
            }
        }
        lifecycleScope.launch {
            var previousItems: List<MessageItem> = emptyList()
            var previousState: ChatUiState? = null
            var previousTitle: String? = null
            var previousAvatarFileId: String? = null
            var previousPinnedCount = -1
            var previousPinnedPreview: String? = null
            var previousComposerAttachments: List<String> = emptyList()
            var previousPresence: PresenceState? = null
            var observedOnlineUserId = 0L
            viewModel.state.collect { state ->
                renderChatOfflinePresentation(
                    state,
                    (application as BarkFluffApplication).networkAvailability.value,
                )
                if (state.timeline.target != null || state.timeline.scrollToLatest) {
                    scrollToBottomJob?.cancel()
                    binding.messagesRecyclerView.stopScroll()
                }
                // Кэш значений для синхронных читателей (шапка, звонки, меню, forward)
                chatTitle = state.chatTitle
                chatAvatarFileId = state.chatAvatarFileId
                isGroupChat = state.isGroupChat
                isChatMuted = state.isChatMuted
                otherUserId = state.otherUserId
                isFederatedChat = state.session.isFederated
                federatedPeerUuid = state.session.remotePeerUuid.ifBlank { federatedPeerUuid }
                federatedPeerServerName = state.session.remotePeerServerName.ifBlank { federatedPeerServerName }
                if (!state.session.isFederated && !state.isGroupChat && state.otherUserId > 0L) {
                    resolvePeerAccountStatus(state.otherUserId)
                }

                if (isSavedMessages) {
                    binding.chatNameTextView.setText(R.string.saved_messages_title)
                    if (!renderedSavedMessages) loadChatAvatar()
                    renderedSavedMessages = true
                    binding.onlineStatusTextView.visibility = View.GONE
                }

                if (previousPresence != state.presence) {
                    renderPresenceState(state.presence)
                }

                if (state.presence.typingUserIds != renderedTypingUserIds) {
                    renderedTypingUserIds = state.presence.typingUserIds
                    renderTypingIndicator(renderedTypingUserIds)
                }

                val displayTitle = when {
                    isSavedMessages -> getString(R.string.saved_messages_title)
                    !state.isGroupChat && peerAccountStatus != AccountStatus.ACTIVE -> accountStatusLabel(peerAccountStatus)
                    else -> state.chatTitle.ifBlank { getString(R.string.chat_default_title) }
                }
                chatTitle = displayTitle
                chatAvatarFileId = if (!state.isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) {
                    null
                } else {
                    state.chatAvatarFileId
                }
                if (previousTitle != displayTitle) {
                    previousTitle = displayTitle
                    binding.chatNameTextView.text = displayTitle
                }
                bindHeaderBadge()
                if (previousAvatarFileId != chatAvatarFileId) {
                    previousAvatarFileId = chatAvatarFileId
                    loadChatAvatar()
                }

                // otherUserId выяснился из chatInfo — подписываемся на онлайн-статус
                if (state.session.isFederated) {
                    binding.chatInfoCard.setOnClickListener(null)
                    binding.chatInfoCard.isClickable = false
                    binding.btnAudioCall.visibility = View.GONE
                    binding.onlineStatusTextView.text = getString(
                        when (state.session.federatedStatus) {
                            FederatedChatStatus.ACTIVE -> R.string.federated_status_active
                            FederatedChatStatus.REJECTED -> R.string.federated_status_rejected
                            FederatedChatStatus.UNSPECIFIED -> R.string.federated_status_unknown
                        }
                    )
                    binding.onlineStatusTextView.visibility = View.VISIBLE
                    binding.onlineIndicator.visibility = View.GONE
                } else if (!state.isGroupChat && state.otherUserId > 0 && state.otherUserId != observedOnlineUserId) {
                    observedOnlineUserId = state.otherUserId
                    binding.onlineStatusTextView.visibility =
                        if (peerAccountStatus == AccountStatus.ACTIVE) View.VISIBLE else View.GONE
                }

                // Сообщения
                val wasAtBottom = isRecyclerViewAtBottom()

                if (state.items != previousItems) {
                    textSelection.onMessagesChanged(state.items)
                    // Решение принимается против закоммиченного снимка адаптера до submit:
                    // submitList может проглотить промежуточный commit-callback, а рост
                    // числа строк (препенд истории, структурные строки) — не добавление в хвост.
                    val decision = ChatScrollDecision.decide(
                        committed = messageAdapter.currentList,
                        next = state.items,
                        currentUserId = currentUserId,
                        wasAtBottom = wasAtBottom,
                        preserveScrollAnchor = messageAdapter.currentList.isNotEmpty() &&
                            state.timeline.scrollAnchorRevision != committedScrollAnchorRevision,
                    )
                    val oldTail = messageAdapter.currentList.lastOrNull { it.type == MessageType.MESSAGE && it.messageId > 0 }?.messageId
                    val version = ++submittedItemsVersion
                    messageAdapter.submitList(messageRowProjector.project(state.items)) {
                        if (version != submittedItemsVersion) return@submitList
                        if (chatOpenTracePending && !chatOpenTraceEnded && messageAdapter.currentList.isNotEmpty()) {
                            PerfTrace.endChatOpen()
                            chatOpenTraceEnded = true
                        }
                        committedItemsVersion = version
                        committedRows = state.items
                        audioPlayback.updateQueue(chatId) { messageAdapter.voiceTracks(this@ChatActivity) }
                        pendingIncoming = decision.pendingIncoming(
                            messageAdapter.currentList, oldTail, currentUserId, pendingIncoming.keys,
                            state.timeline.scrollAnchorRevision != committedScrollAnchorRevision,
                        )
                        committedScrollAnchorRevision = state.timeline.scrollAnchorRevision
                        if (applyMessageNavigation(listIsCommitted = true)) {
                            // A target has priority while its window is loading or committing.
                        } else if (applyLatestNavigation(listIsCommitted = true)) {
                            // The restored tail is already scrolled to the end.
                        } else if (applyOpeningPosition()) {
                            // An opening owns the viewport until its final layout.
                        } else if (decision.unreadAppeared) {
                            val idx = messageAdapter.currentList.indexOfFirst { it.type == MessageType.UNREAD_SEPARATOR }
                            if (idx >= 0) {
                                (binding.messagesRecyclerView.layoutManager as LinearLayoutManager)
                                    .scrollToPositionWithOffset(idx, 0)
                            }
                        } else if (decision.scrollToBottom) {
                            val lastIdx = messageAdapter.itemCount - 1
                            if (lastIdx >= 0) binding.messagesRecyclerView.scrollToPosition(lastIdx)
                        }
                        updateScrollToBottomButton()
                        scheduleVisibilityCheck()
                    }
                    previousItems = state.items
                } else {
                    val listIsCommitted = committedItemsVersion == submittedItemsVersion
                    if (!applyMessageNavigation(listIsCommitted) && !applyLatestNavigation(listIsCommitted) &&
                        listIsCommitted && previousState?.timeline?.opening != state.timeline.opening) {
                        applyOpeningPosition()
                        scheduleVisibilityCheck()
                    }
                    updateScrollToBottomButton()
                }


                // Reply / Edit
                if (previousState?.selection != state.selection) {
                    renderSelectionState(previousState?.selection, state.selection, animate = previousState != null)
                }
                if (previousState?.pendingReply != state.pendingReply) {
                    quickMediaPicker?.cancel()
                    renderPendingReply(state.pendingReply)
                }
                if (previousState?.pendingEdit != state.pendingEdit) {
                    renderPendingEdit(previousState?.pendingEdit, state.pendingEdit)
                }
                if (previousComposerAttachments != state.composer.attachmentPaths ||
                    previousState?.composer?.voiceSourcePath != state.composer.voiceSourcePath ||
                    previousState?.composer?.voiceWaveform != state.composer.voiceWaveform ||
                    previousState?.composer?.isVoiceStaging != state.composer.isVoiceStaging ||
                    previousState?.composer?.isSending != state.composer.isSending ||
                    previousState?.composer?.isRestoring != state.composer.isRestoring ||
                    previousState?.composer?.isRestoringAttachments != state.composer.isRestoringAttachments) {
                    previousComposerAttachments = state.composer.attachmentPaths
                    updateAttachmentPreview()
                }

                // Закрепы
                if (previousPinnedCount != state.pinnedCount || previousPinnedPreview != state.pinnedPreview) {
                    previousPinnedCount = state.pinnedCount
                    previousPinnedPreview = state.pinnedPreview
                    updatePinnedBar(state.pinnedCount, state.pinnedPreview)
                }

                previousState = state
                previousPresence = state.presence
            }
        }

        lifecycleScope.launch {
            viewModel.effects.collect { event ->
                when (event) {
                    is ChatEffect.ToastRes -> {
                        val text = if (event.formatArg != null) {
                            getString(event.resId, event.formatArg)
                        } else {
                            getString(event.resId)
                        }
                        Toast.makeText(this@ChatActivity, text, Toast.LENGTH_SHORT).show()
                    }
                    is ChatEffect.DraftRestored -> {
                        suppressDraftSave = true
                        suppressTypingInput = true
                        binding.messageEditText.setText(event.text)
                        suppressTypingInput = false
                        suppressDraftSave = false
                        updateSendButtonMode()
                    }
                    is ChatEffect.AttachmentStaged -> {
                        pendingPastedImages.remove(event.source)
                        pendingStickerUris.remove(event.source)
                        pendingDocumentUris.remove(event.source)
                        updateAttachmentPreview()
                    }
                    is ChatEffect.AttachmentStageFailed -> {
                        pendingPastedImages.remove(event.source)
                        pendingStickerUris.remove(event.source)
                        pendingDocumentUris.remove(event.source)
                        updateAttachmentPreview()
                    }
                    is ChatEffect.SendAccepted -> {
                        event.voiceOperationId?.let { operationId ->
                            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                                messageAdapter.revealVoice(binding.messagesRecyclerView, operationId)
                            }
                        }
                        if (pendingAttachmentsAwaitingOutbox) {
                            pendingAttachmentsAwaitingOutbox = false
                            pendingPastedImages.clear()
                            pendingStickerUris.clear()
                            pendingDocumentUris.clear()
                            updateAttachmentPreview()
                        }
                        if (binding.messageEditText.text?.toString()?.trim() == event.text.trim()) {
                            suppressDraftSave = true
                            binding.messageEditText.text?.clear()
                            suppressDraftSave = false
                            clearPendingReply(saveDraft = false)
                            updateSendButtonMode()
                        }
                    }
                    ChatEffect.SendRejected -> {
                        pendingAttachmentsAwaitingOutbox = false
                    }
                    ChatEffect.FinishActivity -> finish()
                }
            }
        }
    }

    private fun renderPendingReply(reply: PendingReply?) {
        if (reply == null) {
            binding.replyPreviewBar.visibility = View.GONE
        } else {
            val author = reply.senderName?.takeIf { it.isNotBlank() }
                ?: if (isLocalSender(reply.senderId, currentUserId)) getString(R.string.current_user) else getString(R.string.message_placeholder)
            val preview = when {
                reply.quote != null -> MarkdownRenderer.quoteText(reply.quote.text)
                reply.text.isNotBlank() -> reply.text
                else -> buildAttachmentSummary(reply.attachments)
            }
            binding.replyPreviewAuthorText.text = getString(R.string.reply_to_author, author)
            binding.replyPreviewContentText.maxLines = if (reply.quote == null) 1 else REPLY_QUOTE_MAX_LINES
            binding.replyPreviewContentText.text = preview
            binding.replyPreviewBar.visibility = View.VISIBLE
        }
        refreshComposerVisibility()
        updateSendButtonMode()
    }

    private fun renderPendingEdit(previous: PendingEdit?, current: PendingEdit?) {
        if (current != null) {
            binding.editPreviewContentText.text =
                if (current.text.isNotBlank()) current.text else buildAttachmentSummaryFromIds(current)
            binding.editPreviewBar.visibility = View.VISIBLE
            // Синхронизируем поле ввода с редактируемым текстом (и при restore после process death)
            suppressDraftSave = true
            suppressTypingInput = true
            binding.messageEditText.setText(current.text)
            suppressTypingInput = false
            suppressDraftSave = false
            binding.messageEditText.setSelection(binding.messageEditText.text?.length ?: 0)
            if (!isChatSearchOpen) {
                binding.messageEditText.requestFocus()
                WindowInsetsControllerCompat(window, binding.chatRootLayout).show(WindowInsetsCompat.Type.ime())
            }
        } else {
            binding.editPreviewBar.visibility = View.GONE
            if (previous != null) {
                // Правка отправлена — очищаем поле ввода (паритет со старым sendEdit)
                suppressDraftSave = true
                binding.messageEditText.text?.clear()
                suppressDraftSave = false
            }
        }
        refreshComposerVisibility()
        updateSendButtonMode()
    }

    /** Краткое описание вложений для edit-превью, когда fileIds есть, а attachments нет. */
    private fun buildAttachmentSummaryFromIds(edit: PendingEdit): String {
        return if (edit.fileIds.isEmpty()) "" else getString(R.string.attachment_preview)
    }

    /**
     * Облегчённый setup для E2E-чатов (приватный/секретный) в общем shell ChatActivity.
     * Переиспользует layout/шапку/MessageAdapter обычного чата, но только текст: прячет
     * вложения/стикеры/голос/меню/звонок/закреплённые и не поднимает подписки обычного чата.
     * Логика загрузки/отправки/realtime делегируется контроллеру по типу чата.
     */
    private fun setupE2eShell(chatKind: Int) {
        setupWindowInsets()

        // Шапка: только «назад» + имя/аватар-плейсхолдер.
        binding.btnBack.setOnClickListener { finish() }
        binding.btnMore.visibility = View.GONE
        binding.btnAudioCall.visibility = View.GONE
        binding.pinnedMessageBar.visibility = View.GONE
        binding.onlineStatusTextView.visibility = View.GONE
        binding.chatInfoCard.isClickable = false
        binding.chatNameTextView.text = chatTitle
        binding.chatAvatarPlaceholder.text = chatTitle.trim().firstOrNull()?.uppercase() ?: "?"

        // Ввод: только текст.
        binding.messageEditText.isSaveEnabled = false
        binding.attachButton.visibility = View.GONE
        binding.stickerButton.visibility = View.GONE
        binding.stickerPanelContainer.visibility = View.GONE

        // Адаптер без вложений и меню действий (все callback'и — дефолтные no-op).
        val e2eAdapter = MessageAdapter(
            playback = audioPlayback,
            playbackChatId = chatId,
            playbackChatTitle = chatTitle,
            playbackOtherUserId = otherUserId,
            currentUserId = currentUserId,
            isGroupChat = false,
            messageCornerRadiusDp = globalParam.chatMessageCornerRadius,
            stickerSizeDp = globalParam.chatStickerSizeDp,
            appearance = currentAppearance(),
            allowOfflineActions = false,
        )
        messageAdapter = e2eAdapter
        binding.messagesRecyclerView.apply {
            layoutManager = LinearLayoutManager(this@ChatActivity).apply { stackFromEnd = true }
            adapter = e2eAdapter
            itemAnimator = MessageItemAnimator()
        }

        when (chatKind) {
            KIND_PRIVATE -> {
                val inviteState = intent.getIntExtra(EXTRA_INVITE_STATE, -1)
                val inviterUserId = intent.getLongExtra(EXTRA_INVITER_USER_ID, 0L)
                if (inviterUserId > 0L) otherUserId = inviterUserId
                if (otherUserId > 0L) {
                    resolvePeerAccountStatus(otherUserId)
                } else {
                    lifecycleScope.launch {
                        val peerId = chatDirectoryGateway.chat(chatId).getOrNull()?.memberIds
                            ?.firstOrNull { it != currentUserId } ?: 0L
                        if (peerId > 0L) {
                            otherUserId = peerId
                            resolvePeerAccountStatus(peerId)
                        }
                    }
                }
                PrivateChatController(
                    activity = this,
                    binding = binding,
                    adapter = e2eAdapter,
                    repo = privateChatRepository,
                    chatCacheRepository = chatCacheRepository,
                    protectedChatDraftRepository = protectedChatDraftRepository,
                    realtimeService = realtimeService,
                    globalParam = globalParam,
                    chatId = chatId,
                    chatDirectoryGateway = chatDirectoryGateway,
                    messageHistoryHub = messageHistoryHub,
                )
                    .start(
                        inviteState,
                        inviterUserId,
                        intent.getLongExtra(EXTRA_TARGET_MESSAGE_ID, 0L),
                        intent.getStringExtra(EXTRA_PRIVATE_SEARCH_SCOPE_ID),
                        intent.takeIf { it.hasExtra(EXTRA_PRIVATE_SEARCH_KEY_EPOCH) }
                            ?.getLongExtra(EXTRA_PRIVATE_SEARCH_KEY_EPOCH, 0L),
                    )
            }
            KIND_SECRET -> lifecycleScope.launch {
                val chat = try {
                    withContext(Dispatchers.IO) { secretChatRepository.getChat(chatId) }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Secret chat state unavailable", e)
                    null
                }
                if (chat == null) {
                    Toast.makeText(this@ChatActivity, R.string.secret_chat_not_found, Toast.LENGTH_LONG).show()
                    finish()
                    return@launch
                }
                otherUserId = chat.peerUserId
                resolvePeerAccountStatus(otherUserId)
                binding.chatNameTextView.text = getString(R.string.secret_chat_title, chat.peerUserId)
                binding.chatAvatarPlaceholder.text = "🔒"
                SecretChatController(
                    activity = this@ChatActivity,
                    binding = binding,
                    adapter = e2eAdapter,
                    repo = secretChatRepository,
                    chatCacheRepository = chatCacheRepository,
                    protectedChatDraftRepository = protectedChatDraftRepository,
                    realtimeService = realtimeService,
                    globalParam = globalParam,
                    chat = chat,
                    playMessageSound = ::playMessageSound,
                )
                    .start()
            }
        }

        if (peerAccountStatus != AccountStatus.ACTIVE) applyRestrictedPeer()

        NotificationHelper.dismissForChat(applicationContext, chatId)
    }

    // targetSdk 35+ форсирует edge-to-edge, fitsSystemWindows="true" в XML больше не работает —
    // системные бары вручную резервируем через insets, чтобы верхняя/нижняя панели и
    // recyclerview не оказывались под статус-баром / жестовой навигацией.
    private fun setupWindowInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.isNavigationBarContrastEnforced = false
        binding.messagesRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    WindowInsetsControllerCompat(window, recyclerView).hide(WindowInsetsCompat.Type.ime())
                }
            }
        })

        val surface = getColor(R.color.profile_settings_background)
        binding.chatStatusScrim.background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(surface, androidx.core.graphics.ColorUtils.setAlphaComponent(surface, 190), surface and 0x00FFFFFF)
        )
        val headerBasePaddingTop = binding.chatHeaderBar.paddingTop
        val selectionBasePaddingTop = binding.selectionToolbar.paddingTop
        val searchBasePaddingTop = binding.chatSearchTop.root.paddingTop
        val searchBasePaddingBottom = binding.chatSearchBottom.root.paddingBottom

        val sendBaseMargin = (binding.sendButton.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val inputBaseMargin = (binding.inputBar.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val recyclerBasePaddingTop = binding.messagesRecyclerView.paddingTop
        val recyclerBasePaddingBottom = binding.messagesRecyclerView.paddingBottom
        // Базовая высота полосы ввода. При многострочном тексте inputBar становится выше,
        // поэтому нижний отступ ленты пересчитывается по фактической высоте контейнера.
        val inputRowBandBasePx = binding.inputRowBottom.layoutParams.height
        var lastBottomInset = 0

        fun updateRecyclerBottomPadding() {
            val inputContentHeight = maxOf(
                binding.inputBar.height + inputBaseMargin,
                binding.sendButton.height + sendBaseMargin
            )
            val inputRowBandPx = maxOf(inputRowBandBasePx, inputContentHeight)
            val recycler = binding.messagesRecyclerView
            val previewHeight = if (binding.inputBar.visibility == View.GONE) 0 else
                (binding.inputRowBarrier.top - binding.composerTop.top).coerceAtLeast(0)
            val newBottom = recyclerBasePaddingBottom + inputRowBandPx + previewHeight + lastBottomInset
            val delta = newBottom - recycler.paddingBottom
            if (delta == 0) return
            // Смена нижнего отступа (клавиатура, многострочный ввод) сама не удерживает сообщения
            // над композером: запоминаем расстояние от нижней видимой строки до края контента
            // и восстанавливаем его после раскладки. У самого низа просто докручиваем до конца.
            val wasAtBottom = !recycler.canScrollVertically(1)
            val layoutManager = recycler.layoutManager as? LinearLayoutManager
            val anchorPosition = layoutManager?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
            val gapBefore = layoutManager?.findViewByPosition(anchorPosition)
                ?.let { recycler.height - recycler.paddingBottom - it.bottom }
            recycler.updatePadding(bottom = newBottom)
            recycler.doOnNextLayout {
                if (wasAtBottom) {
                    if (delta > 0) recycler.scrollBy(0, Int.MAX_VALUE / 2)
                } else if (gapBefore != null) {
                    val anchor = layoutManager?.findViewByPosition(anchorPosition) ?: return@doOnNextLayout
                    val gapAfter = recycler.height - recycler.paddingBottom - anchor.bottom
                    recycler.scrollBy(0, gapBefore - gapAfter)
                }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.chatRootLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val panel = binding.stickerPanelContainer
            val stickers = panel.visibility == View.VISIBLE
            val bottomInset = if (stickers) 0 else maxOf(bars.bottom, ime.bottom)
            if (stickers) {
                val available = binding.chatRootLayout.height - bars.top - ime.bottom - inputRowBandBasePx
                val desired = lastKnownKeyboardHeight.takeIf { it > 0 } ?: (resources.displayMetrics.heightPixels * 0.4).toInt()
                panel.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    bottomMargin = ime.bottom
                    height = if (available > 0) minOf(desired, available) else desired
                }
                panel.updatePadding(bottom = if (ime.bottom == 0) bars.bottom else 0)
            }
            lastBottomInset = if (stickers) panel.layoutParams.height + ime.bottom else bottomInset

            binding.chatStatusScrim.updateLayoutParams { height = bars.top + bars.top / 3 }
            binding.chatStatusScrim.visibility = if (bars.top > 0) View.VISIBLE else View.GONE
            binding.chatHeaderBar.updatePadding(top = headerBasePaddingTop + bars.top)
            // Панель режима выделения подменяет шапку и должна так же не залезать под статус-бар.
            binding.selectionToolbar.updatePadding(top = selectionBasePaddingTop + bars.top)
            binding.chatSearchTop.root.updatePadding(top = searchBasePaddingTop + bars.top)
            binding.chatSearchBottom.root.updatePadding(bottom = searchBasePaddingBottom + maxOf(bars.bottom, ime.bottom))
            // Recyclerview остаётся edge-to-edge снизу — фон/обои ленты уходят под панель
            // ввода и жестовую навигацию, а контент просто не долистывается ниже paddingBottom.
            // Верхний отступ здесь не трогаем: его ведёт слушатель шапки ниже, а сброс на каждом
            // проходе insets заставлял ленту прыгать на высоту шапки и терять позицию.
            updateRecyclerBottomPadding()

            binding.sendButton.updateLayoutParams<ViewGroup.MarginLayoutParams> { bottomMargin = sendBaseMargin + bottomInset }
            binding.inputBar.updateLayoutParams<ViewGroup.MarginLayoutParams> { bottomMargin = inputBaseMargin + bottomInset }
            if (ime.bottom == 0) completeSearchReturn()

            insets
        }

        // Обе границы превью известны после раскладки всех дочерних элементов чата.
        binding.chatRootLayout.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateRecyclerBottomPadding()
        }

        // Лента edge-to-edge уходит под шапку и статус-бар: верхний отступ ленты
        // следует за текущей высотой шапки
        // (инсеты статус-бара, сжатие шапки в компакт-режиме при прокрутке).
        fun updateTimelinePadding() {
            val headerBottom = binding.chatHeaderBar.bottom
            val bannerHeight = if (binding.offlineBanner.visibility == View.VISIBLE) binding.offlineBanner.height else 0
            binding.messagesRecyclerView.updatePadding(top = recyclerBasePaddingTop + headerBottom + bannerHeight)
        }
        val updateOnLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateTimelinePadding() }
        binding.chatHeaderBar.addOnLayoutChangeListener(updateOnLayout)
        binding.offlineBanner.addOnLayoutChangeListener(updateOnLayout)
        lifecycleScope.launch {
            (application as BarkFluffApplication).networkAvailability.collect { availability ->
                binding.offlineBanner.visibility =
                    if (availability == NetworkAvailability.INTERNET) View.GONE else View.VISIBLE
                if (availability == NetworkAvailability.LOCAL) {
                    binding.offlineBanner.setText(R.string.chat_local_network_status)
                } else if (availability == NetworkAvailability.NONE && !isRegularChat) {
                    binding.offlineBanner.setText(R.string.chats_sync_offline)
                }
                if (isRegularChat && regularChatInitialized) {
                    renderChatOfflinePresentation(viewModel.state.value, availability)
                }
                updateTimelinePadding()
            }
        }
    }

    private fun renderChatOfflinePresentation(state: ChatUiState, availability: NetworkAvailability) {
        val hasMessageRows = state.items.any { it.type == MessageType.MESSAGE || it.type == MessageType.SYSTEM }
        val hasSavedMessages = state.items.any {
            (it.type == MessageType.MESSAGE || it.type == MessageType.SYSTEM) && it.messageId > 0L
        }
        val banner = chatOfflineBannerPresentation(availability, hasSavedMessages)
        if (banner != renderedOfflineBanner) {
            renderedOfflineBanner = banner
            binding.offlineBanner.visibility = if (banner == ChatOfflineBannerPresentation.HIDDEN) View.GONE else View.VISIBLE
            when (banner) {
                ChatOfflineBannerPresentation.HIDDEN -> Unit
                ChatOfflineBannerPresentation.NO_NETWORK -> binding.offlineBanner.setText(R.string.chat_offline_no_network)
                ChatOfflineBannerPresentation.SAVED_MESSAGES -> binding.offlineBanner.setText(R.string.chat_offline_saved_messages)
                ChatOfflineBannerPresentation.LOCAL_NETWORK -> binding.offlineBanner.setText(R.string.chat_local_network_status)
            }
        }

        val empty = chatEmptyPresentation(
            availability = availability,
            isLoading = state.isLoading,
            hasVisibleMessages = hasMessageRows,
            hasConfirmedEmptyHistory = state.timeline.hasConfirmedEmptyHistory,
        )
        if (empty != renderedEmptyChat) {
            renderedEmptyChat = empty
            binding.emptyMessagesText.visibility = if (empty == ChatEmptyPresentation.HIDDEN) View.GONE else View.VISIBLE
            when (empty) {
                ChatEmptyPresentation.HIDDEN -> Unit
                ChatEmptyPresentation.EMPTY_HISTORY -> binding.emptyMessagesText.setText(R.string.messages_empty)
                ChatEmptyPresentation.NO_LOCAL_MESSAGES -> binding.emptyMessagesText.setText(R.string.chat_offline_no_saved_messages)
                ChatEmptyPresentation.LOCAL_NO_MESSAGES -> binding.emptyMessagesText.setText(R.string.chat_local_no_saved_messages)
            }
        }
    }

    /**
     * При прокрутке **вверх** (в историю) под шапкой чата появляется тень;
     * имя и строка статуса (онлайн/был(а)) не меняются.
     */
    private fun updateHeaderCompact(dy: Int) {
        val threshold = HEADER_SCROLL_THRESHOLD_DP * resources.displayMetrics.density
        when {
            dy < -threshold -> setHeaderCompact(true)
            dy > threshold -> setHeaderCompact(false)
        }
    }

    private fun setHeaderCompact(compact: Boolean) {
        if (headerCompact == compact) return
        headerCompact = compact
        val density = resources.displayMetrics.density
        binding.chatHeaderBar.animate()
            .translationZ(if (compact) HEADER_SHADOW_ELEVATION_DP * density else 0f)
            .setDuration(HEADER_SHADOW_DURATION_MS)
            .start()
    }

    private fun setupToolbar() {
        binding.chatNameTextView.text = if (isSavedMessages) getString(R.string.saved_messages_title) else chatTitle.ifBlank { getString(R.string.chat_default_title) }
        bindHeaderBadge()
        if (isFederatedChat) binding.btnAudioCall.visibility = View.GONE

        // Показываем статус онлайна только для личных чатов
        if (!isGroupChat && otherUserId > 0) {
            binding.onlineStatusTextView.text = getString(R.string.chat_status_loading)
            // Загрузка статуса онлайна будет в loadChatInfo()
        } else {
            binding.onlineStatusTextView.visibility = View.GONE
        }

        // Загрузка аватара чата
        loadChatAvatar()

        // Кнопка назад
        binding.btnBack.setOnClickListener {
            finish()
        }

        // Кнопка меню (три точки) — контекстное меню чата
        binding.btnMore.setOnClickListener { showChatMenu(it) }

        binding.btnAudioCall.applySpringPress()
        binding.btnAudioCall.setOnClickListener { startCall(video = false) }

        // Панель режима выделения сообщений
        binding.btnExitSelection.setOnClickListener { exitSelectionMode() }
        binding.btnSelectionCopy.setOnClickListener { copySelectedMessages() }
        binding.btnSelectionForward.setOnClickListener { forwardSelectedMessages() }
        binding.btnSelectionDelete.setOnClickListener { confirmAndDeleteSelected() }

        // Клик на карточку с информацией о чате (аватар + имя):
        // для групп — управление группой, для ЛС — профиль пользователя.
        binding.chatInfoCard.setOnClickListener {
            if (isGroupChat) {
                startActivity(
                    GroupInfoActivity.createIntent(
                        this,
                        chatId = chatId,
                        chatTitle = chatTitle,
                        chatAvatarFileId = chatAvatarFileId
                    )
                )
            } else {
                startActivity(
                    UserProfileActivity.createIntent(
                        this,
                        chatId = chatId,
                        otherUserId = otherUserId,
                        isGroupChat = isGroupChat,
                        chatTitle = chatTitle,
                        chatAvatarFileId = chatAvatarFileId
                    )
                )
            }
        }
    }


    private fun startCall(video: Boolean) {
        if (!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) {
            Toast.makeText(this, R.string.account_restricted_chat_read_only, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val mediaType = if (video) {
                CallsApiOuterClass.CallMediaType.CALL_MEDIA_VIDEO
            } else {
                CallsApiOuterClass.CallMediaType.CALL_MEDIA_AUDIO
            }

            val result = if (isGroupChat) {
                callGateway.initiateGroup(chatId, mediaType)
            } else {
                if (otherUserId <= 0L) {
                    Toast.makeText(this@ChatActivity, R.string.chat_call_user_missing, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                callGateway.initiateDirect(otherUserId, mediaType)
            }

            result.onSuccess { response ->
                voiceCallEvents.trackCall(response.callId)
                startActivity(Intent(this@ChatActivity, CallActivity::class.java).apply {
                    putExtra(CallExtras.EXTRA_CALL_ID, response.callId)
                    putExtra(CallExtras.EXTRA_CALLER_NAME, chatTitle)
                    putExtra(CallExtras.EXTRA_CHAT_ID, chatId)
                    putExtra(CallExtras.EXTRA_MEDIA_TYPE, if (video) "video" else "audio")
                    putExtra(CallExtras.EXTRA_LIVEKIT_URL, response.livekitUrl.ifBlank { globalParam.livekitUrl })
                    putExtra(CallExtras.EXTRA_ACCESS_TOKEN, response.accessToken)
                })
            }.onFailure { error ->
                Log.e(TAG, "Failed to start call", error)
                if (exitToLoginIfAccountRestricted(error)) return@onFailure
                Toast.makeText(
                    this@ChatActivity,
                    accountRestrictionRpcMessage(error) ?: getString(R.string.call_start_failed),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private var renderedSavedMessages = false

    private var headerBadgeUserId: Long? = null

    /** Основной бейдж собеседника в шапке; для групп, «Избранного» и ограниченных аккаунтов скрыт. */
    private fun bindHeaderBadge() {
        val userId = otherUserId.takeIf {
            !isGroupChat && !isSavedMessages && peerAccountStatus == AccountStatus.ACTIVE
        } ?: 0L
        if (headerBadgeUserId == userId) return
        headerBadgeUserId = userId
        PrimaryBadgeView.bind(binding.chatPrimaryBadge, userId)
    }

    private val isSavedMessages: Boolean
        get() = !isGroupChat && intent.getIntExtra(EXTRA_CHAT_KIND, KIND_REGULAR) == KIND_REGULAR && otherUserId > 0 && otherUserId == currentUserId

    private fun loadChatAvatar() {
        val shape = AppearanceStore(this).style.avatar
        shape.bind(binding.chatAvatar, binding.chatAvatarPlaceholder)
        if (isSavedMessages) {
            com.barkfluff.client.utils.showSavedMessagesAvatar(binding.chatAvatar, binding.chatAvatarPlaceholder)
            return
        } else if (peerAccountStatus != AccountStatus.ACTIVE) {
            AvatarLoader.showPlaceholder(binding.chatAvatarPlaceholder, accountStatusLabel(peerAccountStatus), otherUserId)
            binding.chatAvatar.visibility = View.GONE
        } else if (!chatAvatarFileId.isNullOrBlank()) {
            val fileId = chatAvatarFileId!!
            AvatarLoader.loadByFileId(
                imageView = binding.chatAvatar,
                placeholderView = binding.chatAvatarPlaceholder,
                fileId = fileId,
                displayName = chatTitle,
                userId = chatId.hashCode().toLong(),
                circleCrop = shape == AvatarShape.CIRCLE,
                size = 80
            ) {
                fileMediaGateway.downloadUrl(fileId).getOrNull()
            }
        } else {
            AvatarLoader.showPlaceholder(binding.chatAvatarPlaceholder, chatTitle, chatId.hashCode().toLong())
            binding.chatAvatar.visibility = View.GONE
        }
    }

    private fun resolvePeerAccountStatus(userId: Long) {
        if (userId <= 0L || peerStatusLookupUserId == userId) return
        peerStatusLookupUserId = userId
        lifecycleScope.launch {
            val user = userProfileGateway.user(userId).getOrNull() ?: return@launch
            if (otherUserId != userId) return@launch
            val wasRestricted = peerAccountStatus != AccountStatus.ACTIVE
            peerAccountStatus = user.accountStatus
            peerIsBot = user.isBot
            if (peerAccountStatus != AccountStatus.ACTIVE) {
                applyRestrictedPeer()
            } else if (wasRestricted) {
                clearRestrictedPeer(user)
            }
        }
    }

    private var restrictedPeerVisibility: List<Pair<View, Int>>? = null

    private fun applyRestrictedPeer() {
        if (restrictedPeerVisibility == null) {
            restrictedPeerVisibility = listOf(
                binding.onlineStatusTextView,
                binding.onlineIndicator,
                binding.btnAudioCall,
                binding.inputBar,
                binding.sendButton,
                binding.voiceRecordBar,
                binding.attachmentPreviewBar,
                binding.replyPreviewBar,
                binding.editPreviewBar,
                binding.stickerPanelContainer,
                binding.e2eInviteContainer,
                binding.readOnlyNotice,
            ).map { it to it.visibility }
        }
        chatTitle = accountStatusLabel(peerAccountStatus)
        chatAvatarFileId = null
        binding.chatNameTextView.text = chatTitle
        bindHeaderBadge()
        binding.chatAvatarPlaceholder.text = chatTitle.trim().firstOrNull()?.uppercase() ?: "?"
        loadChatAvatar()
        binding.onlineStatusTextView.visibility = View.GONE
        binding.onlineIndicator.visibility = View.GONE
        binding.btnAudioCall.visibility = View.GONE
        binding.inputBar.visibility = View.GONE
        binding.sendButton.visibility = View.GONE
        binding.voiceRecordBar.visibility = View.GONE
        binding.attachmentPreviewBar.visibility = View.GONE
        binding.replyPreviewBar.visibility = View.GONE
        binding.editPreviewBar.visibility = View.GONE
        binding.stickerPanelContainer.visibility = View.GONE
        binding.e2eInviteContainer.visibility = View.GONE
        binding.readOnlyNotice.visibility = View.VISIBLE
        refreshComposerVisibility()
        WindowInsetsControllerCompat(window, binding.chatRootLayout).hide(WindowInsetsCompat.Type.ime())
    }

    private fun clearRestrictedPeer(user: UserProfile) {
        val displayName = "${user.firstName} ${user.lastName}".trim().ifBlank { user.username }
        chatTitle = if (intent.getIntExtra(EXTRA_CHAT_KIND, KIND_REGULAR) == KIND_SECRET) {
            getString(R.string.secret_chat_title, user.userId)
        } else {
            displayName
        }
        chatAvatarFileId = user.profilePicturePreviewFileId.ifBlank { user.profilePictureFileId }.ifBlank { null }
        binding.chatNameTextView.text = chatTitle
        loadChatAvatar()
        restrictedPeerVisibility?.forEach { (view, visibility) -> view.visibility = visibility }
        restrictedPeerVisibility = null
        refreshComposerVisibility()
        if (intent.getIntExtra(EXTRA_CHAT_KIND, KIND_REGULAR) == KIND_REGULAR && !isGroupChat) {
            renderPresenceState(viewModel.state.value.presence)
        }
    }

    /**
     * Загружает и отображает фон чата из кэша или по URL.
     * На API 31+ применяет RenderEffect blur, на старых — ScriptIntrinsicBlur (RenderScript).
     */
    private fun applyDimOverlay() {
        val pct = globalParam.chatBackgroundDim
        if (pct == 0) {
            binding.chatDimOverlay.visibility = View.GONE
        } else {
            val alpha = (pct / 100f * 255).toInt().coerceIn(0, 255)
            // Используем цвет фона окна из темы (светлый/тёмный в зависимости от темы)
            val typedValue = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.colorBackground, typedValue, true)
            val bgColor = typedValue.data
            val dimColor = android.graphics.Color.argb(
                alpha,
                android.graphics.Color.red(bgColor),
                android.graphics.Color.green(bgColor),
                android.graphics.Color.blue(bgColor)
            )
            binding.chatDimOverlay.setBackgroundColor(dimColor)
            binding.chatDimOverlay.visibility = View.VISIBLE
        }
    }

    private fun setupChatBackground() {
        val loadVersion = ++chatBackgroundLoadVersion
        val fileId = globalParam.chatBackgroundFileIdFor(chatId)
        if (fileId.isBlank()) {
            binding.chatDimOverlay.visibility = View.GONE
            binding.chatBackgroundImage.visibility = View.GONE
            return
        }

        applyDimOverlay()
        binding.chatBackgroundImage.visibility = View.VISIBLE
        val crop = globalParam.chatBackgroundCrop(fileId)
        binding.chatBackgroundImage.crop = crop
        val applyBlur = globalParam.chatBackgroundBlur
        val mediaScopeId = FileCache.currentScopeId()
        val writeToken = FileCache.captureWriteToken(fileId, mediaScopeId)

        lifecycleScope.launch {
            // Сначала пробуем из дискового кэша
            val cachedFile = withContext(Dispatchers.IO) { FileCache.getFile(fileId, mediaScopeId) }
            if (cachedFile != null && cachedFile.exists()) {
                if (loadVersion == chatBackgroundLoadVersion) {
                    applyBackgroundFromFile(cachedFile, applyBlur, loadVersion)
                }
                return@launch
            }
            // Иначе скачиваем через Files API
            val url = withContext(Dispatchers.IO) {
                fileMediaGateway.downloadUrl(fileId).getOrNull()
            } ?: return@launch

            if (loadVersion != chatBackgroundLoadVersion) return@launch
            if (mediaScopeId == null || FileCache.currentScopeId() != mediaScopeId) return@launch

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                // API 31+: загружаем через Coil, blur через RenderEffect
                binding.chatBackgroundImage.load(url, AvatarLoader.getImageLoader(this@ChatActivity)) {
                    crossfade(true)
                    listener(onSuccess = { _, _ ->
                        if (loadVersion == chatBackgroundLoadVersion) {
                            applyRenderEffectBlur(applyBlur)
                        }
                    })
                }
            } else {
                // API 26–30: загружаем Bitmap, blur через ScriptIntrinsicBlur
                val bitmap = withContext(Dispatchers.IO) {
                    loadBitmapFromUrl(url)
                }
                if (bitmap != null && loadVersion == chatBackgroundLoadVersion) {
                    val finalBitmap = if (applyBlur) blurBitmapLegacy(bitmap) else bitmap
                    binding.chatBackgroundImage.setImageBitmap(finalBitmap)
                }
            }

            // Кешируем в дисковый кэш приложения
            withContext(Dispatchers.IO) {
                try {
                    if (FileCache.currentScopeId() != mediaScopeId) return@withContext
                    val connection = mediaHttpTransport.openConnection(url)
                    try {
                        connection.connect()
                        connection.inputStream.use { input ->
                            FileCache.saveFile(fileId, input, scopeId = mediaScopeId, writeToken = writeToken)
                        }
                    } finally {
                        connection.disconnect()
                    }
                } catch (_: Exception) { }
            }
        }
    }

    private fun applyBackgroundFromFile(file: java.io.File, applyBlur: Boolean, loadVersion: Int) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            binding.chatBackgroundImage.load(file, AvatarLoader.getImageLoader(this)) {
                crossfade(false)
                listener(onSuccess = { _, _ ->
                    if (loadVersion == chatBackgroundLoadVersion) {
                        applyRenderEffectBlur(applyBlur)
                    }
                })
            }
        } else {
            lifecycleScope.launch {
                val bitmap = withContext(Dispatchers.IO) {
                    android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                } ?: return@launch
                if (loadVersion != chatBackgroundLoadVersion) return@launch
                val finalBitmap = if (applyBlur) blurBitmapLegacy(bitmap) else bitmap
                binding.chatBackgroundImage.setImageBitmap(finalBitmap)
            }
        }
    }

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
    private fun applyRenderEffectBlur(applyBlur: Boolean) {
        binding.chatBackgroundImage.setRenderEffect(
            if (applyBlur) android.graphics.RenderEffect.createBlurEffect(
                20f, 20f, android.graphics.Shader.TileMode.CLAMP
            ) else null
        )
    }

    private fun loadBitmapFromUrl(url: String): android.graphics.Bitmap? {
        return try {
            val conn = mediaHttpTransport.openConnection(url)
            conn.connect()
            val bmp = android.graphics.BitmapFactory.decodeStream(conn.inputStream)
            conn.disconnect()
            bmp
        } catch (_: Exception) { null }
    }

    @Suppress("DEPRECATION")
    private fun blurBitmapLegacy(src: android.graphics.Bitmap): android.graphics.Bitmap {
        return try {
            val rs = android.renderscript.RenderScript.create(this)
            val input = android.renderscript.Allocation.createFromBitmap(rs, src)
            val output = android.renderscript.Allocation.createTyped(rs, input.type)
            val script = android.renderscript.ScriptIntrinsicBlur.create(rs, input.element)
            script.setRadius(20f)
            script.setInput(input)
            script.forEach(output)
            val blurred = src.copy(src.config ?: android.graphics.Bitmap.Config.ARGB_8888, true)
            output.copyTo(blurred)
            rs.destroy()
            blurred
        } catch (_: Exception) { src }
    }

    private fun setupMessagesRecyclerView() {
        binding.messagesRecyclerView.applySpringOverscroll()
        val attachmentLoader = FileMediaAttachmentLoader(fileMediaGateway)
        messageAdapter = MessageAdapter(
            playback = audioPlayback,
            playbackChatId = chatId,
            playbackChatTitle = chatTitle,
            playbackOtherUserId = otherUserId,
            currentUserId = currentUserId,
            isGroupChat = isGroupChat,
            attachmentLoader = attachmentLoader,
            autoDownloadViews = AttachmentAutoDownloadViews(attachmentLoader, this, autoDownloadSettings, autoDownloadNetwork),
            queueVoices = true,
            inlineTextSelection = true,
            messageCornerRadiusDp = globalParam.chatMessageCornerRadius,
            stickerSizeDp = globalParam.chatStickerSizeDp,
            appearance = currentAppearance(),
            eventSink = object : MessageRowEventSink {
                override fun onMessageTextAttached(item: MessageItem, row: View) {
                    textSelection.onRowAttached(item, row)
                }

                override fun onMessageActionRequested(bubble: View, item: MessageItem) {
                    handleMessageTap(bubble, item)
                }

                override fun onReplyQuoteClick(
                    originalMessageId: Long,
                    quote: barkfluff.shared.Shared.ReplyQuote?,
                ) {
                    scrollToAndHighlightMessage(originalMessageId, quote)
                }

                override fun onSelectionToggle(messageId: Long) {
                    toggleSelection(messageId)
                }

                override fun isSelectionActive(): Boolean = viewModel.state.value.selection.isActive

                override fun onStickerPackRequested(fileId: String): Boolean {
                    if (viewModel.state.value.selection.isActive) return false
                    openStickerPack(StickerPackSheet.Source.FILE, fileId)
                    return true
                }

                override fun onCancelOutgoing(operationId: String) {
                    viewModel.dispatch(ChatIntent.CancelOutgoing(operationId))
                }

                override fun senderInfo(senderId: Long): Pair<String?, String?>? =
                    groupMemberInfoCache[senderId]

                override fun onAttachmentAction(action: MessageAttachmentAction) {
                    handleAttachmentAction(action)
                }
            }
        )

        if (isGroupChat) {
            loadGroupMemberInfo()
        }

        binding.messagesRecyclerView.apply {
            layoutManager = MessageLayoutManager(this@ChatActivity).apply {
                stackFromEnd = true // Прокрутка к концу списка
            }
            adapter = messageAdapter
            itemAnimator = MessageItemAnimator()
            val selectionTouchController = MessageSelectionTouchController()
            selectionGestureController = selectionTouchController
            addOnItemTouchListener(selectionTouchController)
            addOnItemTouchListener(textSelection)
            addItemDecoration(
                MessageTimeSpacingDecoration(
                    smallSpacingPx = (2 * resources.displayMetrics.density).toInt(),  // 2dp
                    largeSpacingPx = (10 * resources.displayMetrics.density).toInt()  // 10dp
                )
            )

            messageSwipe = com.barkfluff.client.adapter.ReplySwipeCallback(
                this,
                actionsFor = { item ->
                    if (gesturesBlocked()) emptyList()
                    else gestures.swipeActions(item, currentUserId, canEditByGesture())
                },
                execute = ::performMessageGesture,
            ).also { addOnItemTouchListener(it) }

            // Обработчик скролла для пагинации и кнопки "вниз"
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    super.onScrolled(recyclerView, dx, dy)

                    if (!regularChatInitialized || replacingChat ||
                        viewModel.state.value.timeline.opening != ChatOpening.Positioned) return
                    val layoutManager = layoutManager as LinearLayoutManager
                    val firstVisibleItem = layoutManager.findFirstVisibleItemPosition()
                    val lastVisibleItem = layoutManager.findLastVisibleItemPosition()
                    val totalItemCount = layoutManager.itemCount

                    // Подгрузка вверх (история)
                    if (firstVisibleItem < 10) {
                        viewModel.dispatch(ChatIntent.LoadUp)
                    }

                    // Подгрузка вниз (новые сообщения)
                    if (lastVisibleItem >= totalItemCount - 10) {
                        viewModel.dispatch(ChatIntent.LoadDown)
                    }

                    // Показ/скрытие кнопки прокрутки вниз
                    updateScrollToBottomButton()

                    // Шапка сжимается при уходе в историю сообщений
                    updateHeaderCompact(dy)
                    scheduleVisibilityCheck()
                }
            })
        }

        // Обработчик клика на кнопку прокрутки вниз
        binding.scrollToBottomButton.setOnClickListener {
            binding.returnToQuote.visibility = View.GONE
            scrollToLatestMessages()
        }
    }

    private fun applyOpeningPosition(): Boolean {
        val opening = viewModel.state.value.timeline.opening
        if (opening !is ChatOpening.Position) return opening != ChatOpening.Positioned
        val recycler = binding.messagesRecyclerView
        val rows = messageAdapter.currentList
        recycler.stopScroll()
        pendingPosition = opening
        if (opening.messageId == 0L) {
            if (rows.isNotEmpty()) recycler.scrollToPosition(rows.lastIndex)
        } else {
            val index = rows.indexOfFirst { it.messageId == opening.messageId }
            if (index >= 0) {
                val separator = rows.getOrNull(index - 1)?.type == MessageType.UNREAD_SEPARATOR
                (recycler.layoutManager as LinearLayoutManager)
                    .scrollToPositionWithOffset(if (separator) index - 1 else index, 0)
            }
        }
        return true
    }

    private fun hideChat() {
        registeredVisible = false
        OpenChatManager.closeChat(visibilityOwner)
    }

    private fun scheduleVisibilityCheck() {
        if (!::binding.isInitialized || !::messageAdapter.isInitialized || isFederatedFirstMessage ||
            replacingChat || visibilityCheckPending || isFinishing || isDestroyed) return
        val recycler = binding.messagesRecyclerView
        visibilityCheckPending = true
        recycler.doOnPreDraw {
            visibilityCheckPending = false
            updateVisibleChat()
        }
        recycler.invalidate()
    }

    /** Both adapter commits and scrolls use the same post-layout visibility check. */
    private fun updateVisibleChat() {
        val scope = federatedScope ?: return
        val recycler = binding.messagesRecyclerView
        if (replacingChat || isFinishing || isDestroyed || !hasWindowFocus() ||
            lifecycle.currentState != Lifecycle.State.RESUMED || !recycler.isShown ||
            !chatScreenAvailable(applicationContext, scope)) {
            hideChat()
            return
        }
        if (isRegularChat) {
            if (!regularChatInitialized) return
            val timeline = viewModel.state.value.timeline
            val listCommitted = committedItemsVersion == submittedItemsVersion &&
                !recycler.hasPendingAdapterUpdates() && timeline.rows == committedRows
            if (timeline.target != null || timeline.scrollToLatest) return
            val position = timeline.opening as? ChatOpening.Position
            if (position != null && pendingPosition === position) {
                val manager = recycler.layoutManager as LinearLayoutManager
                val visible = if (position.messageId == 0L) {
                    manager.findLastVisibleItemPosition() >= 0 && !recycler.canScrollVertically(1)
                } else {
                    val index = messageAdapter.currentList.indexOfFirst { it.messageId == position.messageId }
                    index >= 0 && index in manager.findFirstVisibleItemPosition()..manager.findLastVisibleItemPosition()
                }
                if (position.afterLayout(visible, timeline.hasConfirmedEmptyHistory, listCommitted) == ChatOpening.Positioned) {
                    viewModel.confirmOpening(position)
                    pendingPosition = null
                }
            }
            if (!listCommitted || viewModel.state.value.timeline.opening != ChatOpening.Positioned) return
        }
        if (!registeredVisible) {
            val app = applicationContext
            OpenChatManager.setOpenChat(visibilityOwner, chatId) { chatScreenAvailable(app, scope) }
            registeredVisible = true
            if (isRegularChat && !intent.getBooleanExtra(EXTRA_OPENING_HANDLED, false)) {
                val generation = intent.getLongExtra(NotificationHelper.EXTRA_CARD_GENERATION, 0L)
                val cutoff = intent.getLongExtra(NotificationHelper.EXTRA_RECEIVED_CUTOFF, 0L)
                NotificationCoordinator.opened(app, scope.id, chatId, generation, cutoff)
                intent.putExtra(EXTRA_OPENING_HANDLED, true)
            }
        }
        if (!isRegularChat) return
        val messageIds = recycler.visibleChatMessageIds(viewModel.state.value.timeline.opening) { position ->
            messageAdapter.currentList.getOrNull(position)
                ?.takeIf { it.type == MessageType.MESSAGE || it.type == MessageType.SYSTEM }
                ?.messageId
        }
        viewModel.markVisibleMessagesAsRead(messageIds)
    }

    /** Executes system-facing attachment actions outside the stateless message adapter. */
    private fun handleAttachmentAction(action: MessageAttachmentAction) {
        when (action) {
            is MessageAttachmentAction.OpenMedia -> MediaViewerActivity.openFromCell(
                this, mediaViewerLauncher, MediaGallery.fromRows(messageAdapter.currentList, action.anchor, action.clicked),
                action.thumbnail,
            )
            is MessageAttachmentAction.OpenDocument -> openDocumentAttachment(action)
            is MessageAttachmentAction.Save -> {
                lifecycleScope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        FileSaveUtils.saveToDownloads(this@ChatActivity, action.cachedFile, action.fileName)
                    }
                    Toast.makeText(
                        this@ChatActivity,
                        if (saved) R.string.file_saved_to_downloads else R.string.file_save_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            is MessageAttachmentAction.SaveOffline -> saveAttachmentsOffline(action.attachments)
            is MessageAttachmentAction.RemoveOffline -> removeOfflineAttachments(action.fileIds)
            is MessageAttachmentAction.ToastRes -> {
                val text = action.formatArg?.let { getString(action.resId, it) } ?: getString(action.resId)
                Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveAttachmentsOffline(attachments: List<OfflineAttachment>) {
        val scopeId = CacheScope.from(GlobalParam(this))?.id ?: run {
            Toast.makeText(this, R.string.offline_media_save_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val sessionToken = MediaSessionGate.capture(scopeId) ?: run {
            Toast.makeText(this, R.string.offline_media_save_failed, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val outcomes = attachments.map { attachment ->
                OfflineMediaActions.save(
                    this@ChatActivity,
                    fileMediaGateway,
                    scopeId,
                    attachment.fileId,
                    attachment.fileName,
                    sessionToken,
                )
            }
            val result = when {
                outcomes.any { it == OfflineMediaSaveOutcome.LIMIT_EXCEEDED } -> R.string.offline_media_limit_reached
                outcomes.any { it == OfflineMediaSaveOutcome.NOT_AVAILABLE || it == OfflineMediaSaveOutcome.SCOPE_CHANGED } -> R.string.offline_media_save_failed
                else -> R.string.offline_media_saved
            }
            messageAdapter.recheckAttachments(attachments.mapTo(mutableSetOf()) { it.fileId })
            Toast.makeText(this@ChatActivity, result, Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeOfflineAttachments(fileIds: List<String>) {
        val scopeId = CacheScope.from(GlobalParam(this))?.id ?: return
        lifecycleScope.launch {
            val removed = OfflineMediaActions.remove(scopeId, fileIds)
            messageAdapter.recheckAttachments(fileIds.toSet())
            Toast.makeText(
                this@ChatActivity,
                if (removed) R.string.offline_media_removed else R.string.offline_media_save_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun openDocumentAttachment(action: MessageAttachmentAction.OpenDocument) {
        val mimeType = FileSaveUtils.getMimeType(action.fileName)
        try {
            when (val gallery = MediaGallery.fromDocument(action.attachment, mimeType)) {
                null -> {
                    val scopeId = action.openFile.sessionToken.scopeId
                    val sessionToken = action.openFile.sessionToken
                    lifecycleScope.launch {
                        try {
                            val shareFile = OfflineMediaShareFile.providerFile(
                                this@ChatActivity, action.openFile.file, action.attachment.fileId, action.fileName, scopeId, sessionToken,
                            )
                            OfflineMediaShareFile.withCurrent(this@ChatActivity, shareFile) { uri ->
                                startActivity(
                                    Intent.createChooser(
                                        Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(uri, mimeType)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        },
                                        getString(R.string.open_with),
                                    )
                                )
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Toast.makeText(this@ChatActivity, R.string.file_open_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                else -> if (action.openFile.isCurrent()) startActivity(MediaViewerActivity.createIntent(this, gallery))
            }
        } catch (_: Exception) {
            Toast.makeText(this, R.string.file_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Загружает имена и аватары участников группы в кэш, после чего обновляет список
     * сообщений, чтобы у чужих сообщений отрисовались мини-аватарки.
     */
    private fun loadGroupMemberInfo() {
        lifecycleScope.launch {
            val members = chatDirectoryGateway.members(chatId).getOrNull() ?: return@launch

            for (member in members) {
                if (member.userId == currentUserId) continue
                val user = userProfileGateway.user(member.userId).getOrNull()
                val restricted = user?.accountStatus?.let { it != AccountStatus.ACTIVE } == true
                val name = if (restricted) {
                    accountStatusLabel(user!!.accountStatus)
                } else {
                    "${user?.firstName ?: member.firstName} ${user?.lastName ?: member.lastName}".trim()
                }.ifBlank {
                    getString(R.string.group_member_id, member.userId)
                }
                val avatarSource = user?.takeUnless { restricted }?.let(::avatarSourceFor)
                groupMemberInfoCache[member.userId] = name to avatarSource
            }

            // Изменились только имя и мини-аватар отправителя — полный ребинд не нужен.
            messageAdapter.notifyItemRangeChanged(
                0,
                messageAdapter.itemCount,
                MessageAdapter.PAYLOAD_SENDER_INFO
            )
        }
    }

    /**
     * Перерисовывает индикатор "печатает..." в onlineStatusTextView поверх онлайн-статуса.
     * Если никто не печатает — восстанавливает предыдущее содержимое (статус онлайна / скрытие для группы).
     */
    private fun renderTypingIndicator(userIds: Set<Long> = renderedTypingUserIds) {
        if ((!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) || isSavedMessages) {
            binding.onlineStatusTextView.visibility = View.GONE
            return
        }
        if (userIds.isEmpty()) {
            if (isGroupChat) {
                binding.onlineStatusTextView.visibility = View.GONE
            } else {
                binding.onlineStatusTextView.text = lastStatusText ?: ""
            }
            return
        }

        if (!isGroupChat) {
            binding.onlineStatusTextView.text = getString(R.string.typing_indicator)
            return
        }

        binding.onlineStatusTextView.visibility = View.VISIBLE
        val names = mutableListOf<String>()
        for (userId in userIds) {
            val fullName = groupMemberInfoCache[userId]?.first
            if (fullName != null) {
                names.add(fullName.substringBefore(' '))
            } else {
                loadMissingTypingMemberName(userId)
            }
        }

        binding.onlineStatusTextView.text = if (names.isEmpty()) {
            getString(R.string.typing_indicator)
        } else {
            resources.getQuantityString(
                R.plurals.typing_indicator_named,
                userIds.size,
                names.take(3).joinToString(", ")
            )
        }
    }

    /**
     * Асинхронно подгружает имя/аватар участника группы (для индикатора набора текста),
     * тем же способом, что и loadGroupMemberInfo — через getUserData.
     */
    private fun loadMissingTypingMemberName(userId: Long) {
        if (!pendingTypingNameFetches.add(userId)) return
        lifecycleScope.launch {
            try {
                val user = userProfileGateway.user(userId).getOrNull()
                if (user != null) {
                    val name = if (user.accountStatus != AccountStatus.ACTIVE) {
                        accountStatusLabel(user.accountStatus)
                    } else {
                        "${user.firstName} ${user.lastName}".trim()
                    }.ifBlank {
                        getString(R.string.group_member_id, userId)
                    }
                    groupMemberInfoCache[userId] = name to
                        if (user.accountStatus == AccountStatus.ACTIVE) avatarSourceFor(user) else null
                }
            } finally {
                pendingTypingNameFetches.remove(userId)
            }
            renderTypingIndicator(renderedTypingUserIds)
        }
    }

    private fun avatarSourceFor(user: UserProfile): String? {
        return user.profilePicturePreviewUrl
            .ifBlank { user.profilePictureUrl }
            .ifBlank { user.profilePicturePreviewFileId }
            .ifBlank { user.profilePictureFileId }
            .ifBlank { null }
    }

    /**
     * Запускает быстрый плавный скролл вниз для визуальной динамики, параллельно делает запрос
     * на сервер. Через 300 мс — рывок к самому низу (с подгрузкой новых сообщений если нужно).
     * Если расстояние до конца > 500px: рывок на 120dp выше финала → плавное торможение по кривой.
     */
    private fun scrollToLatestMessages() {
        if (viewModel.state.value.isLoading || viewModel.state.value.timeline.target != null) return
        scrollToBottomJob?.cancel()
        scrollToBottomJob = lifecycleScope.launch {
            val lm = binding.messagesRecyclerView.layoutManager as? LinearLayoutManager

            // Сразу запускаем быстрый плавный скролл (скорость в 3x быстрее стандартной)
            if (lm != null) {
                val fastScroller = object : LinearSmoothScroller(this@ChatActivity) {
                    override fun calculateSpeedPerPixel(displayMetrics: android.util.DisplayMetrics): Float {
                        return 25f / 3f / displayMetrics.densityDpi
                    }
                }
                fastScroller.targetPosition = messageAdapter.itemCount - 1
                lm.startSmoothScroll(fastScroller)
            }

            // Ждём 300 мс — за это время список успевает «полететь» вниз,
            // параллельно VM подтягивает актуальное состояние с сервера.
            delay(300)

            try {
                // Рывок в конец с эффектом плавного торможения если расстояние большое
                if (viewModel.refreshLatestMessages()) snapToBottom()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e(TAG, "Error scrolling to latest messages", e)
                binding.messagesRecyclerView.scrollToPosition(messageAdapter.itemCount - 1)
            }
        }
    }

    /**
     * Рывок в самый низ списка.
     * Если расстояние до конца > 500px: моментально перепрыгивает на 120dp выше финала,
     * затем доезжает последние 120dp с плавным торможением по кривой DecelerateInterpolator.
     * Иначе — просто мгновенный scrollToPosition.
     */
    private fun snapToBottom() {
        val rv = binding.messagesRecyclerView
        val lm = rv.layoutManager as? LinearLayoutManager ?: run {
            rv.scrollToPosition(messageAdapter.itemCount - 1)
            return
        }

        // Считаем текущее расстояние до конца контента через публичные методы RecyclerView
        val totalHeight = rv.computeVerticalScrollRange()
        val currentOffset = rv.computeVerticalScrollOffset()
        val visibleHeight = rv.height
        val distanceToEnd = totalHeight - currentOffset - visibleHeight

        val density = resources.displayMetrics.density
        val overshootPx = (120 * density).toInt() // 120dp → px

        if (distanceToEnd > 500) {
            // Мгновенно прыгаем на 120dp выше финала, потом плавно тормозим до конца
            val jumpTarget = (totalHeight - visibleHeight - overshootPx).coerceAtLeast(currentOffset)
            rv.stopScroll()
            rv.scrollBy(0, jumpTarget - currentOffset)

            // Вычисляем скорость в момент рывка (та же что и у fastScroller: 25/3 ms/px)
            // Длина оставшегося пути = overshootPx, начальная скорость из этой же формулы
            val durationMs = (overshootPx * (25f / 3f)).toLong().coerceAtLeast(80L)

            ValueAnimator.ofInt(0, overshootPx).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator(2f)
                var lastValue = 0
                addUpdateListener { anim ->
                    val value = anim.animatedValue as Int
                    val delta = value - lastValue
                    lastValue = value
                    rv.scrollBy(0, delta)
                }
                start()
            }
        } else {
            // Расстояние маленькое — просто мгновенный переход
            rv.stopScroll()
            rv.scrollToPosition(messageAdapter.itemCount - 1)
        }
    }

    private var pendingIncoming = mutableMapOf<Long, Int>()

    private fun updateScrollToBottomButton() {
        val adapter = binding.messagesRecyclerView.adapter ?: return

        if (adapter.itemCount == 0) {
            binding.newMessageCount.visibility = View.GONE
            binding.scrollToBottomButton.visibility = View.GONE
            return
        }

        // Показываем кнопку если можно прокрутить вниз (не в самом низу)
        val canScrollDown = binding.messagesRecyclerView.canScrollVertically(1)
        if (!binding.messagesRecyclerView.hasPendingAdapterUpdates()) {
            val last = (binding.messagesRecyclerView.layoutManager as? LinearLayoutManager)?.findLastVisibleItemPosition() ?: -1
            pendingIncoming.values.removeAll { it <= last }
        }
        val count = pendingIncoming.size
        binding.newMessageCount.visibility = if (canScrollDown && count > 0) View.VISIBLE else View.GONE
        if (count > 0) binding.newMessageCount.text = if (count > 99) "99+" else count.toString()
        binding.scrollToBottomButton.visibility = if (canScrollDown) View.VISIBLE else View.GONE
    }

    private fun setupMessageInput() {
        binding.sendButton.background = sendButtonBackground
        applySendButtonShape(canSend = false, animate = false)
        binding.sendButton.applySpringPress()
        binding.sendButton.setOnClickListener {
            when {
                hasPendingAttachments() ->
                    sendMessageWithPendingAttachments()
                else ->
                    sendMessage()
            }
        }
        binding.sendButton.setOnTouchListener { _, event ->
            handleVoiceButtonTouch(event)
        }

        binding.messageEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                viewModel.dispatch(ChatIntent.TextChanged(s?.toString().orEmpty()))
                updateSendButtonMode()
                onTypingInput(s)
                scheduleDraftSave()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.messageEditText.setOnEditorActionListener { _, _, _ ->
            when {
                hasPendingAttachments() ->
                    sendMessageWithPendingAttachments()
                else ->
                    sendMessage()
            }
            true
        }

        binding.attachButton.setOnClickListener {
            pickImages()
        }

        binding.stickerButton.setOnClickListener {
            showStickerPicker()
        }
        quickMediaPicker = QuickMediaPicker(
            host = findViewById(android.R.id.content),
            scope = lifecycleScope,
            userId = currentUserId,
            canSend = ::canSendQuickMedia,
            stickerUrl = { fileMediaGateway.downloadUrl(it).getOrNull() },
            send = { item ->
                val job = item.job(chatId, chatTitle, viewModel.state.value.pendingReply)
                viewModel.dispatch(ChatIntent.SendMedia(job))
                if (item is QuickMedia.Sticker) StickerCache.addRecentSticker(currentUserId, item.info.id)
            },
        ).apply {
            bind(binding.attachButton, photos = true)
            bind(binding.stickerButton, photos = false)
        }

        // При клике на поле ввода — закрыть стикер-панель и показать клавиатуру
        binding.messageEditText.setOnClickListener {
            if (inputPanelState == InputPanelState.STICKER_PANEL) {
                hideStickerPanel()
                WindowInsetsControllerCompat(window, binding.chatRootLayout).show(WindowInsetsCompat.Type.ime())
            }
        }
        // Фокус в поле ввода при открытой панели (клавиатура уже видна от поля поиска): onClick на первом
        // тапе неактивного EditText не приходит, поэтому панель закрывает фокус, а не тап.
        binding.messageEditText.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && inputPanelState == InputPanelState.STICKER_PANEL) {
                hideStickerPanel()
                inputPanelState = InputPanelState.KEYBOARD
            }
        }

        binding.clearAttachmentsButton.setOnClickListener {
            pendingPastedImages.clear()
            pendingStickerUris.clear()
            pendingDocumentUris.clear()
            viewModel.state.value.composer.attachmentPaths.indices
                .reversed()
                .forEach { viewModel.dispatch(ChatIntent.RemoveAttachment(it)) }
            updateAttachmentPreview()
        }

        binding.clearReplyButton.setOnClickListener {
            clearPendingReply()
        }

        binding.clearEditButton.setOnClickListener {
            clearPendingEdit()
        }

        setupVoiceUi()
        updateSendButtonMode()

        // Обработка вставки изображений из буфера обмена
        ViewCompat.setOnReceiveContentListener(
            binding.messageEditText,
            arrayOf("image/*")
        ) { _, payload ->
            val split = payload.partition { it.uri != null }
            val uriContent = split.first
            if (uriContent != null) {
                val clip = uriContent.clip
                val desc = clip.description
                Log.d(TAG, "onReceiveContent: itemCount=${clip.itemCount}, mimeTypeCount=${desc?.mimeTypeCount}")
                if (desc != null) {
                    for (m in 0 until desc.mimeTypeCount) {
                        Log.d(TAG, "onReceiveContent: clipMime[$m]=${desc.getMimeType(m)}")
                    }
                }
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uri ->
                        val resolverMime = contentResolver.getType(uri)
                        Log.d(TAG, "onReceiveContent: uriScheme=${uri.scheme}, resolverMime=$resolverMime")
                        if (isStickerContent(uri, desc, i)) {
                            Log.d(TAG, "onReceiveContent: detected sticker → skip cropper")
                            pendingStickerUris.add(uri)
                            viewModel.dispatch(
                                ChatIntent.StageAttachment(
                                    uri = uri,
                                    kind = com.barkfluff.client.cache.OutgoingAttachmentKind.STICKER.name,
                                    fileName = "sticker.webp",
                                    mimeType = "image/webp",
                                )
                            )
                            updateAttachmentPreview()
                        } else {
                            Log.d(TAG, "onReceiveContent: not WebP → cropper")
                            pendingCropQueue.addLast(uri)
                        }
                    }
                }
                processNextCropFromQueue()
            }
            split.second
        }
    }

    private fun hasPendingAttachments(): Boolean =
        pendingDocumentUris.isNotEmpty() || pendingPastedImages.isNotEmpty() ||
            pendingStickerUris.isNotEmpty() || viewModel.state.value.composer.attachmentPaths.isNotEmpty() ||
            viewModel.state.value.composer.voiceSourcePath != null

    private fun shouldShowVoiceButton(): Boolean {
        val text = binding.messageEditText.text?.toString().orEmpty()
        val state = viewModel.state.value
        return text.isBlank() &&
            !hasPendingAttachments() &&
            state.composer.voiceSourcePath == null &&
            !state.composer.isVoiceStaging && !state.composer.isSending && !state.composer.isRestoring && !state.composer.isRestoringAttachments &&
            state.pendingEdit == null
    }

    private fun updateSendButtonMode() {
        if (voiceRecording.state.value.isActive) return

        val composer = viewModel.state.value.composer
        binding.sendButton.isEnabled = !composer.isVoiceStaging && !composer.isSending && !composer.isRestoring && !composer.isRestoringAttachments
        sendButtonVoiceMode = shouldShowVoiceButton()
        binding.sendButton.setImageResource(
            if (sendButtonVoiceMode) R.drawable.icon_voice else R.drawable.icon_send_plane
        )
        binding.sendButton.contentDescription = getString(
            if (sendButtonVoiceMode) R.string.cd_record_voice else R.string.cd_send
        )
        ViewCompat.replaceAccessibilityAction(binding.sendButton,
            AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
            getString(if (sendButtonVoiceMode) R.string.voice_record_start_locked else R.string.cd_send),
        ) { _, _ ->
            if (shouldShowVoiceButton()) {
                if (hasRecordAudioPermission()) startVoiceRecording(locked = true)
                else recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else if (!voiceRecording.state.value.isActive) binding.sendButton.performClick()
            true
        }
        binding.sendButton.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        applySendButtonShape(canSend = !sendButtonVoiceMode)
        tintSendButton(
            if (sendButtonVoiceMode) {
                com.google.android.material.R.attr.colorOnPrimaryContainer
            } else {
                com.google.android.material.R.attr.colorOnPrimary
            }
        )
    }

    /**
     * Морфинг кнопки отправки: пустой ввод — круг 52dp в тоне primaryContainer,
     * есть что отправить — компактная pill 68dp в primary.
     */
    private fun applySendButtonShape(canSend: Boolean, animate: Boolean = true) {
        // Форма меняется только на переходе — иначе анимация перезапускалась бы на каждый символ
        if (sendButtonWide == canSend) return
        sendButtonWide = canSend
        val density = resources.displayMetrics.density
        val targetWidth = ((if (canSend) SEND_BUTTON_WIDE_DP else SEND_BUTTON_NARROW_DP) * density).toInt()
        val targetRadius = (if (canSend) SEND_BUTTON_WIDE_CORNER_DP else SEND_BUTTON_NARROW_CORNER_DP) * density
        val targetColor = MaterialColors.getColor(
            binding.sendButton,
            if (canSend) {
                androidx.appcompat.R.attr.colorPrimary
            } else {
                com.google.android.material.R.attr.colorPrimaryContainer
            }
        )

        sendButtonBackground.setColor(targetColor)
        if (!animate) {
            sendButtonBackground.cornerRadius = targetRadius
            binding.sendButton.updateLayoutParams { width = targetWidth }
            return
        }

        sendButtonMorphAnimator?.cancel()
        val startWidth = binding.sendButton.width.takeIf { it > 0 } ?: targetWidth
        val startRadius = sendButtonBackground.cornerRadius
        sendButtonMorphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SEND_BUTTON_MORPH_DURATION_MS
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animator ->
                val fraction = animator.animatedFraction
                sendButtonBackground.cornerRadius = startRadius + (targetRadius - startRadius) * fraction
                binding.sendButton.updateLayoutParams {
                    width = (startWidth + (targetWidth - startWidth) * fraction).toInt()
                }
            }
            start()
        }
    }

    private fun tintSendButton(attr: Int) {
        val color = MaterialColors.getColor(binding.sendButton, attr)
        binding.sendButton.imageTintList = ColorStateList.valueOf(color)
    }

    /**
     * Реагирует на ввод текста — запускает/останавливает heartbeat отправки статуса набора текста.
     */
    private fun onTypingInput(s: CharSequence?) {
        if (suppressTypingInput) return
        viewModel.dispatch(ChatIntent.TypingChanged(s?.toString().orEmpty()))
    }

    private fun stopTypingHeartbeat(sendCancel: Boolean) {
        if (sendCancel) viewModel.dispatch(ChatIntent.StopTyping)
    }

    private fun setupVoiceUi() {
        voicePreview = VoiceDraftPreview(binding.voiceDraft, lifecycleScope, audioPlayback,
            onSend = { sendVoiceDraft() },
            onDiscard = { viewModel.dispatch(ChatIntent.DiscardVoice) },
        )
        binding.voiceRecordDelete.setOnClickListener { voiceRecording.cancel() }
        binding.voiceRecordStop.setOnClickListener { finishVoiceForPreview() }
        binding.voiceRecordPause.setOnClickListener {
            runCatching {
                if (voiceRecording.state.value.mode == VoiceRecordingMode.PAUSED) voiceRecording.resume()
                else voiceRecording.pause()
            }.onFailure {
                voiceRecording.cancel()
                Toast.makeText(this, R.string.voice_record_start_failed, Toast.LENGTH_SHORT).show()
            }
        }
        lifecycleScope.launch {
            voiceCallEvents.currentCall.collect { call ->
                if (call != null && !call.isTerminal) {
                    voiceRecording.cancel()
                    voicePreview?.pause()
                }
            }
        }
        lifecycleScope.launch {
            voiceRecording.state.collect { renderVoiceRecording(it) }
        }
    }

    private fun handleVoiceButtonTouch(event: MotionEvent): Boolean {
        if (!sendButtonVoiceMode && !voiceRecording.state.value.isActive) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (voiceRecording.state.value.isActive) return true
                if (!shouldShowVoiceButton()) return false
                if (!hasRecordAudioPermission()) {
                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    return true
                }
                voiceDownRawX = event.rawX
                voiceDownRawY = event.rawY
                startVoiceRecording()
            }
            MotionEvent.ACTION_MOVE -> {
                val before = voiceRecording.state.value
                val density = resources.displayMetrics.density
                voiceRecording.drag((event.rawX - voiceDownRawX) / density, (event.rawY - voiceDownRawY) / density)
                val after = voiceRecording.state.value
                if (before.mode != after.mode || before.cancelPending != after.cancelPending) {
                    binding.sendButton.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                }
            }
            MotionEvent.ACTION_UP -> {
                val before = voiceRecording.state.value
                if (before.mode == VoiceRecordingMode.HOLDING) {
                    runCatching { voiceRecording.release() }.onSuccess { clip ->
                        if (clip != null) viewModel.dispatch(ChatIntent.StageVoice(clip.file, sendImmediately = true))
                        else if (!before.cancelPending) Toast.makeText(this, R.string.voice_record_too_short, Toast.LENGTH_SHORT).show()
                    }.onFailure { Toast.makeText(this, R.string.voice_record_start_failed, Toast.LENGTH_SHORT).show() }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (voiceRecording.state.value.mode == VoiceRecordingMode.HOLDING) voiceRecording.cancel()
            }
        }
        return true
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startVoiceRecording(locked: Boolean = false) {
        if (!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) return
        if (!audioPlayback.playbackAllowed) return
        voicePreview?.pause()
        audioPlayback.pause()
        WindowInsetsControllerCompat(window, binding.root).hide(WindowInsetsCompat.Type.ime())
        runCatching { voiceRecording.start(locked) }.onSuccess {
            voiceTimerJob?.cancel()
            voiceTimerJob = lifecycleScope.launch {
                while (isActive && voiceRecording.state.value.isActive) {
                    voiceRecording.refreshDuration()
                    delay(VOICE_TIMER_TICK_MS)
                }
            }
        }.onFailure {
            Toast.makeText(this, R.string.voice_record_start_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun finishVoiceForPreview() {
        runCatching { voiceRecording.stop() }.onSuccess { clip ->
            if (clip != null) viewModel.dispatch(ChatIntent.StageVoice(clip.file))
            else Toast.makeText(this, R.string.voice_record_too_short, Toast.LENGTH_SHORT).show()
        }.onFailure { Toast.makeText(this, R.string.voice_record_start_failed, Toast.LENGTH_SHORT).show() }
    }

    private fun renderVoiceRecording(state: VoiceRecordingState) {
        audioPlayback.setRecordingActive(state.isActive)
        binding.sendButton.importantForAccessibility = if (state.isActive) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_YES
        binding.inputBar.visibility = if (state.isActive) View.INVISIBLE else View.VISIBLE
        binding.voiceRecordBar.visibility = if (state.isActive) View.VISIBLE else View.GONE
        val locked = state.mode == VoiceRecordingMode.LOCKED || state.mode == VoiceRecordingMode.PAUSED
        binding.voiceRecordDelete.visibility = if (locked) View.VISIBLE else View.GONE
        binding.voiceRecordPause.visibility = if (locked) View.VISIBLE else View.GONE
        binding.voiceRecordStop.visibility = if (locked) View.VISIBLE else View.GONE
        binding.voiceRecordHint.visibility = if (locked) View.GONE else View.VISIBLE
        binding.voiceRecordTimer.text = getString(R.string.voice_record_timer_format,
            state.durationMillis / 60_000L, state.durationMillis / 1_000L % 60)
        binding.voiceRecordHint.setText(if (state.cancelPending) R.string.voice_record_release_to_cancel else R.string.voice_record_gesture_hint)
        binding.voiceRecordPause.setImageResource(if (state.mode == VoiceRecordingMode.PAUSED)
            R.drawable.icon_play else R.drawable.icon_pause)
        binding.voiceRecordPause.contentDescription = getString(if (state.mode == VoiceRecordingMode.PAUSED)
            R.string.voice_record_resume else R.string.voice_record_pause)
        ViewCompat.setStateDescription(binding.voiceRecordBar, getString(if (state.mode == VoiceRecordingMode.PAUSED)
            R.string.voice_record_paused else if (locked) R.string.voice_record_locked else R.string.cd_record_voice))
        binding.clearReplyButton.isEnabled = !state.isActive
        if (state.isActive) {
            binding.sendButton.setImageResource(if (locked) R.drawable.ic_voice_lock else R.drawable.icon_voice)
            tintSendButton(if (state.cancelPending) androidx.appcompat.R.attr.colorError else com.google.android.material.R.attr.colorOnPrimaryContainer)
        } else {
            voiceTimerJob?.cancel()
            updateSendButtonMode()
        }
        if (state.isActive && state.mode != VoiceRecordingMode.PAUSED && voiceDotAnimator == null) {
            voiceDotAnimator = ValueAnimator.ofFloat(1f, 0.25f).apply {
                duration = VOICE_DOT_BLINK_DURATION_MS
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { binding.voiceRecordDot.alpha = it.animatedValue as Float }
                start()
            }
        } else if (!state.isActive || state.mode == VoiceRecordingMode.PAUSED) {
            voiceDotAnimator?.cancel()
            voiceDotAnimator = null
            binding.voiceRecordDot.alpha = 1f
        }
        refreshComposerVisibility()
    }

    private fun sendVoiceDraft() {
        if (!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) {
            Toast.makeText(this, R.string.account_restricted_chat_read_only, Toast.LENGTH_SHORT).show()
            return
        }
        val composer = viewModel.state.value.composer
        if (composer.isSending || composer.isVoiceStaging || composer.isRestoring || composer.isRestoringAttachments) return
        val source = composer.voiceSourcePath
        if (source != null) viewModel.dispatch(ChatIntent.StageVoice(File(source), sendImmediately = true))
        else viewModel.dispatch(ChatIntent.Send(binding.messageEditText.text?.toString().orEmpty()))
    }

    private fun canSendQuickMedia(): Boolean {
        val state = viewModel.state.value
        return regularChatInitialized && !replacingChat && currentUserId == globalParam.userId && canQuote() &&
            !isChatSearchOpen && !state.selection.isActive && state.composer.allowsQuickMedia() &&
            binding.messageEditText.text.isNullOrEmpty() && !pendingAttachmentsAwaitingOutbox &&
            !hasPendingAttachments() && pendingCropQueue.isEmpty()
    }

    private fun pickImages() {
        if (!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) return
        val imagePicker = ImagePickerBottomSheet.newInstance()
        imagePicker.show(supportFragmentManager, IMAGE_PICKER_TAG)
    }

    private fun setupKeyboardTracking() {
        lastKnownKeyboardHeight = KeyboardHeightTracker.getLastKnownHeight(this)

        KeyboardHeightTracker(binding.chatRootLayout, this) { height, isVisible ->
            if (isVisible) {
                lastKnownKeyboardHeight = height
                // Клавиатура поля поиска не относится к композеру.
                if (binding.chatSearchTop.chatSearchInput.hasFocus()) return@KeyboardHeightTracker
                if (isTransitioningToStickers) {
                    // Клавиатура ещё не закрылась, ждём
                    return@KeyboardHeightTracker
                }
                if (inputPanelState == InputPanelState.STICKER_PANEL) {
                    // Клавиатуру открыло поле поиска панели: панель остаётся на месте.
                    if (binding.stickerSearchInput.hasFocus()) return@KeyboardHeightTracker
                    hideStickerPanel()
                }
                inputPanelState = InputPanelState.KEYBOARD
            } else {
                if (isTransitioningToStickers) {
                    isTransitioningToStickers = false
                    showStickerPanelView()
                } else if (inputPanelState == InputPanelState.KEYBOARD) {
                    inputPanelState = InputPanelState.NONE
                    backCallback.isEnabled = false
                }
            }
        }
    }

    private fun setupStickerPanel() {
        stickerPanelAdapter = StickerPanelAdapter(
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onStickerClick = ::sendStickerFromPanel,
            onStickerLongPress = { sticker -> showStickerPreview(sticker) },
            onSectionOpen = { packId -> openStickerPack(StickerPackSheet.Source.ID, packId) },
            onAddByLink = ::showAddStickerByLinkDialog,
            onRetry = { stickerPanelController.retry() },
        )

        stickerPanelTabs = StickerPanelTabs(
            body = binding.stickerPanelBody,
            main = binding.stickerPanelMain,
            tabsView = binding.stickerTabsRecyclerView,
            getFileUrl = { fileId -> fileMediaGateway.downloadUrl(fileId).getOrNull() },
            onTabClick = ::scrollStickerFeedToSection,
            onAddByLink = ::showAddStickerByLinkDialog,
        )

        stickerPanelController = StickerPanelController(
            scope = lifecycleScope,
            gateway = stickerGateway,
            loadCache = StickerCache::loadPacks,
            saveCache = StickerCache::savePacks,
            clearCache = StickerCache::clearPacks,
            recentStickerIds = { StickerCache.recentStickerIds(globalParam.userId) },
            recentTitle = getString(R.string.sticker_recent),
            render = { items ->
                stickerPanelAdapter.submitList(items)
                stickerPanelTabs.submit(items.filterIsInstance<StickerPanelItem.SectionHeader>())
            },
        )

        binding.stickerSearchInput.doAfterTextChanged { text ->
            // Новый запрос перестраивает ленту: прошлая цель прокрутки больше не актуальна.
            stickerTabScrollTarget = null
            stickerPanelController.setQuery(text?.toString().orEmpty())
        }

        // Результат окна набора: стикер уходит в чат.
        supportFragmentManager.setFragmentResultListener(StickerPackSheet.RESULT_KEY, this) { _, result ->
            result.getByteArray(StickerPackSheet.RESULT_STICKER)?.let { bytes ->
                sendStickerFromPanel(barkfluff.files.FilesApiOuterClass.StickerInfo.parseFrom(bytes))
            }
        }
        // Изменение списка добавленных наборов: панель перечитывает их. Отдельный ключ, чтобы не терять сигнал при отправке стикера.
        supportFragmentManager.setFragmentResultListener(StickerPackSheet.PACKS_CHANGED_KEY, this) { _, _ ->
            stickerPanelController.onPacksChanged()
        }

        binding.stickerPreviewOverlay.setOnClickListener {
            hideStickerPreview()
        }

        val gridLayoutManager = GridLayoutManager(this, 4)
        gridLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return when (stickerPanelAdapter.getItemViewType(position)) {
                    StickerPanelAdapter.VIEW_TYPE_STICKER -> 1
                    else -> 4 // Заголовки разделов, пустое состояние, статусы — на всю ширину
                }
            }
        }

        binding.stickerPanelRecyclerView.apply {
            layoutManager = gridLayoutManager
            adapter = stickerPanelAdapter
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(outRect: android.graphics.Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                    val position = parent.getChildAdapterPosition(view)
                    if (position <= 0) return
                    val item = stickerPanelAdapter.currentList.getOrNull(position) ?: return
                    if (item is StickerPanelItem.SectionHeader) {
                        outRect.top = (15 * resources.displayMetrics.density).toInt()
                    }
                }
            })
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) stickerTabScrollTarget = null
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val visibleSection = sectionIdAt(gridLayoutManager.findFirstVisibleItemPosition())
                    val target = stickerTabScrollTarget
                    if (target != null) {
                        // Лента ещё едет к разделу, выбранному вкладкой: подсветку не трогаем.
                        if (visibleSection != target) return
                        stickerTabScrollTarget = null
                    }
                    stickerPanelTabs.setActive(visibleSection)
                }
            })
        }

        // Back press закрывает стикер-панель или оверлей предпросмотра.
        // Callback включён только когда есть что закрывать — иначе система
        // обрабатывает жест сама и показывает predictive back анимацию.
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                when {
                    viewModel.state.value.selection.isActive -> exitSelectionMode()
                    messageActionsOverlay.isShowing -> messageActionsOverlay.dismiss()
                    binding.stickerPreviewOverlay.visibility == View.VISIBLE -> hideStickerPreview()
                    inputPanelState == InputPanelState.STICKER_PANEL -> hideStickerPanel()
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
        onBackPressedDispatcher.addCallback(this, textSelection.backCallback)
    }

    /** Раздел ленты, которому принадлежит позиция (заголовок или стикер); для подсветки вкладок. */
    private fun sectionIdAt(position: Int): String? {
        if (position == RecyclerView.NO_POSITION) return null
        val items = stickerPanelAdapter.currentList
        for (index in minOf(position, items.lastIndex) downTo 0) {
            when (val item = items[index]) {
                is StickerPanelItem.SectionHeader -> return item.sectionId
                is StickerPanelItem.Sticker -> return item.sectionId
                else -> Unit
            }
        }
        return null
    }

    private fun scrollStickerFeedToSection(sectionId: String) {
        val index = stickerPanelAdapter.currentList.indexOfFirst {
            it is StickerPanelItem.SectionHeader && it.sectionId == sectionId
        }
        if (index < 0) return
        stickerTabScrollTarget = sectionId
        (binding.stickerPanelRecyclerView.layoutManager as GridLayoutManager).scrollToPositionWithOffset(index, 0)
        stickerPanelTabs.setActive(sectionId)
    }

    private fun sendStickerFromPanel(sticker: barkfluff.files.FilesApiOuterClass.StickerInfo) {
        StickerCache.addRecentSticker(globalParam.userId, sticker.id)
        sendStickerMessage(sticker)
    }

    private fun openStickerPack(source: StickerPackSheet.Source, value: String) {
        if (supportFragmentManager.findFragmentByTag(STICKER_PACK_TAG) != null) return
        StickerPackSheet.newInstance(source, value, allowSend = true).show(supportFragmentManager, STICKER_PACK_TAG)
    }

    private fun showAddStickerByLinkDialog() {
        StickerLinkDialog.show(this) { shortName ->
            openStickerPack(StickerPackSheet.Source.SHORT_NAME, shortName)
        }
    }

    private fun showStickerPicker() {
        if (!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) return
        if (inputPanelState == InputPanelState.STICKER_PANEL) {
            hideStickerPanel()
            return
        }

        if (inputPanelState == InputPanelState.KEYBOARD) {
            isTransitioningToStickers = true
            WindowInsetsControllerCompat(window, binding.chatRootLayout).hide(WindowInsetsCompat.Type.ime())
        } else {
            showStickerPanelView()
        }
    }

    private fun showStickerPanelView() {
        binding.stickerPanelContainer.visibility = View.VISIBLE
        stickerPanelTabs.applyLayout(globalParam.stickerTabsLayout)
        binding.stickerSearchBar.setExpanded(true, false)
        binding.stickerSearchInput.setText("")
        stickerTabScrollTarget = null
        ViewCompat.requestApplyInsets(binding.chatRootLayout)
        inputPanelState = InputPanelState.STICKER_PANEL
        backCallback.isEnabled = true

        stickerPanelController.open()
    }

    private fun hideStickerPanel() {
        if (binding.stickerSearchInput.hasFocus()) {
            binding.stickerSearchInput.clearFocus()
            WindowInsetsControllerCompat(window, binding.chatRootLayout).hide(WindowInsetsCompat.Type.ime())
        }
        binding.stickerPanelContainer.visibility = View.GONE
        ViewCompat.requestApplyInsets(binding.chatRootLayout)
        inputPanelState = InputPanelState.NONE
        backCallback.isEnabled = binding.stickerPreviewOverlay.visibility == View.VISIBLE
    }

    private fun showStickerPreview(sticker: barkfluff.files.FilesApiOuterClass.StickerInfo) {
        val fileId = sticker.fileId
        if (fileId.isBlank()) return
        val scopeId = FileCache.currentScopeId() ?: return
        val sessionToken = MediaSessionGate.capture(scopeId) ?: return
        binding.stickerPreviewOverlay.visibility = View.VISIBLE
        backCallback.isEnabled = true
        val imageView = binding.stickerPreviewImage
        imageView.setImageDrawable(null)
        lifecycleScope.launch {
            val url = try {
                withContext(Dispatchers.IO) {
                    fileMediaGateway.downloadUrl(fileId).getOrNull()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading sticker preview url", e)
                null
            }
            if (url.isNullOrBlank() || !MediaSessionGate.isCurrent(sessionToken)) return@launch
            ImageLoadHelper.loadByFileId(
                imageView, fileId, { url }, expectedSessionToken = sessionToken,
            )
        }
    }

    private fun hideStickerPreview() {
        binding.stickerPreviewOverlay.visibility = View.GONE
        binding.stickerPreviewImage.setImageDrawable(null)
        backCallback.isEnabled = inputPanelState == InputPanelState.STICKER_PANEL
    }

    private fun sendStickerMessage(sticker: barkfluff.files.FilesApiOuterClass.StickerInfo) {
        lifecycleScope.launch {
            try {
                val fileId = sticker.fileId
                if (fileId.isBlank()) {
                    Toast.makeText(this@ChatActivity, R.string.sticker_file_missing, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                sendMessage(text = "", fileIds = listOf(fileId))
            } catch (e: Exception) {
                Log.e(TAG, "Error sending sticker", e)
                Toast.makeText(this@ChatActivity, R.string.sticker_send_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleSelectedImages(result: ImagePickerResult) {
        Log.d(TAG, "handleSelectedImages: uris.size=${result.uris.size}, sendAsFile=${result.sendAsFile}, sendSeparately=${result.sendSeparately}, captionLength=${result.captionText.length}, isDocuments=${result.isDocuments}, fromCamera=${result.fromCamera}")

        val uris = result.uris
        if (uris.isEmpty()) return

        // Документы проходят durable staging; preview появится только после AttachmentStaged.
        if (result.isDocuments) {
            uris.take(ImagePickerBottomSheet.MAX_SELECTION).forEach { uri ->
                pendingDocumentUris.add(uri)
                val (fileName, mimeType) = getDocumentInfo(uri)
                viewModel.dispatch(
                    ChatIntent.StageAttachment(
                        uri = uri,
                        kind = com.barkfluff.client.cache.OutgoingAttachmentKind.DOCUMENT.name,
                        fileName = fileName,
                        mimeType = mimeType,
                    )
                )
            }
            updateAttachmentPreview()
            com.barkfluff.client.editor.MediaEditCache.clearAll()
            com.barkfluff.client.editor.VideoEditCache.clearAll()
            return
        }

        // Фото с камеры также принимаются только после durable staging.
        if (result.fromCamera) {
            uris.take(ImagePickerBottomSheet.MAX_SELECTION).forEach { uri ->
                pendingPastedImages.add(uri)
                viewModel.dispatch(
                    ChatIntent.StageAttachment(
                        uri = uri,
                        kind = com.barkfluff.client.cache.OutgoingAttachmentKind.RAW_IMAGE.name,
                        fileName = "camera_image.jpg",
                        mimeType = contentResolver.getType(uri) ?: "image/jpeg",
                    )
                )
            }
            updateAttachmentPreview()
            com.barkfluff.client.editor.MediaEditCache.clearAll()
            com.barkfluff.client.editor.VideoEditCache.clearAll()
            return
        }

        // Обычный выбор фото/видео — формируем SendJob и кидаем в foreground-сервис
        val selectedUris = uris.take(ImagePickerBottomSheet.MAX_SELECTION)

        val attachments = mutableListOf<com.barkfluff.client.send.AttachmentSpec>()
        for (uri in selectedUris) {
            val mimeType = contentResolver.getType(uri)
            val isVideo = mimeType?.startsWith("video/") == true

            attachments += when {
                isVideo -> {
                    val spec = com.barkfluff.client.editor.VideoEditCache.get(uri)
                        ?: com.barkfluff.client.editor.EditedVideoSpec(uri = uri)
                    com.barkfluff.client.send.AttachmentSpec.Video(spec)
                }
                com.barkfluff.client.editor.MediaEditCache.has(uri) -> {
                    val edited = com.barkfluff.client.editor.MediaEditCache.get(uri)!!
                    com.barkfluff.client.send.AttachmentSpec.EditedImage(
                        originalUri = uri,
                        bytes = edited.bytes
                    )
                }
                else -> com.barkfluff.client.send.AttachmentSpec.RawImage(uri)
            }
        }

        viewModel.dispatch(ChatIntent.SendMedia(com.barkfluff.client.send.SendJob(
            chatId = chatId,
            chatTitle = chatTitle,
            text = result.captionText,
            attachments = attachments,
            replyId = viewModel.state.value.pendingReply?.messageId ?: 0L,
            sendSeparately = result.sendSeparately,
            sendAsFile = result.sendAsFile,
            replyQuote = viewModel.state.value.pendingReply?.quote,
        )))
        com.barkfluff.client.editor.MediaEditCache.clearAll()
        com.barkfluff.client.editor.VideoEditCache.clearAll()
    }

    private fun isStickerContent(uri: Uri, clipDescription: android.content.ClipDescription?, index: Int): Boolean {
        // 1. MIME-тип image/webp — однозначно стикер
        val resolverMime = contentResolver.getType(uri)
        if (resolverMime == "image/webp") return true

        if (clipDescription != null && index < clipDescription.mimeTypeCount) {
            val clipMime = clipDescription.getMimeType(index)
            if (clipMime == "image/webp") return true
        }

        val path = uri.path ?: uri.toString()
        if (path.endsWith(".webp", ignoreCase = true)) return true

        // 2. Стикер от клавиатуры (Gboard и др.) — URI содержит /sticker/ в пути
        //    и приходит от inputmethod file provider
        val authority = uri.authority ?: ""
        if (authority.contains("inputmethod") && path.contains("/sticker/", ignoreCase = true)) return true

        return false
    }

    /**
     * Возвращает (displayName, mimeType) для документа по URI.
     * displayName ищется через OpenableColumns.DISPLAY_NAME, mimeType — через ContentResolver.getType().
     * Если ничего не нашлось — возвращается (null, null).
     */
    private fun getDocumentInfo(uri: Uri): Pair<String?, String?> {
        var name: String? = null
        try {
            contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && cursor.moveToFirst()) {
                    name = cursor.getString(nameIndex)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error querying document info", e)
        }
        if (name.isNullOrBlank()) {
            // fallback на последний сегмент пути
            name = uri.lastPathSegment?.substringAfterLast('/')
        }
        val mime = contentResolver.getType(uri)
        return name to mime
    }

    private fun processNextCropFromQueue() {
        val next = pendingCropQueue.removeFirstOrNull() ?: return
        openPasteCropper(next)
    }

    private fun openPasteCropper(sourceUri: Uri) {
        val destinationUri = Uri.fromFile(
            File(cacheDir, "paste_crop_${System.currentTimeMillis()}.jpg")
        )
        val options = UCrop.Options().apply {
            setCompressionFormat(android.graphics.Bitmap.CompressFormat.JPEG)
            setCompressionQuality(95)
            setFreeStyleCropEnabled(true)
            setToolbarColor(getColor(android.R.color.white))
            setStatusBarColor(getColor(android.R.color.black))
            setActiveControlsWidgetColor(getColor(android.R.color.black))
        }
        pasteUCropLauncher.launch(
            UCrop.of(sourceUri, destinationUri).withOptions(options).getIntent(this)
        )
    }

    private fun updateAttachmentPreview() {
        val composer = viewModel.state.value.composer
        // Pending URI lists are only staging work; accepted previews come from Room-backed paths.
        val voiceIndex = composer.attachmentKinds.indexOf(com.barkfluff.client.cache.OutgoingAttachmentKind.VOICE.name)
        val voicePath = composer.voiceSourcePath ?: composer.attachmentPaths.getOrNull(voiceIndex)
        binding.clearReplyButton.isEnabled = !voiceRecording.state.value.isActive && !composer.isVoiceStaging && !composer.isSending
        voicePreview?.bind(
            voicePath,
            composer.isVoiceStaging || composer.isSending || composer.isRestoring || composer.isRestoringAttachments,
            composer.isVoiceStaging,
            composer.voiceWaveform,
        )
        binding.attachmentSummaryRow.visibility = if (voicePath == null) View.VISIBLE else View.GONE
        binding.attachButton.isEnabled = voicePath == null && !composer.isVoiceStaging && !composer.isSending
        binding.stickerButton.isEnabled = binding.attachButton.isEnabled
        if (!binding.attachButton.isEnabled) quickMediaPicker?.cancel()
        val paths = if (voicePath == null) composer.attachmentPaths else emptyList()
        val tiles = binding.attachmentTiles
        if (tiles.tag != paths) {
            tiles.tag = paths
            tiles.removeAllViews()
            binding.attachmentStrip.visibility = if (paths.isEmpty()) View.GONE else View.VISIBLE
            paths.forEachIndexed { index, path ->
                val tile = android.widget.FrameLayout(this)
                val preview = android.widget.ImageView(this)
                if (composer.attachmentKinds.getOrNull(index) == com.barkfluff.client.cache.OutgoingAttachmentKind.DOCUMENT.name) {
                    preview.setImageResource(R.drawable.icon_attach_file)
                    preview.scaleType = android.widget.ImageView.ScaleType.CENTER
                } else {
                    preview.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    preview.load(File(path), AvatarLoader.getImageLoader(this)) {
                        error(R.drawable.icon_attach_file)
                    }
                }
                tile.addView(preview, dp(76), dp(76))
                val remove = android.widget.ImageButton(this).apply {
                    setImageResource(R.drawable.icon_close)
                    setBackgroundColor(android.graphics.Color.argb(180, 0, 0, 0))
                    setColorFilter(android.graphics.Color.WHITE)
                    contentDescription = getString(R.string.msg_action_delete) + " " + (index + 1)
                    setOnClickListener {
                        if (viewModel.state.value.composer.attachmentPaths == paths && tiles.tag == paths) {
                            viewModel.dispatch(ChatIntent.RemoveAttachment(index))
                        }
                    }
                }
                tile.addView(remove, android.widget.FrameLayout.LayoutParams(dp(48), dp(48), android.view.Gravity.END))
                tiles.addView(tile, dp(80), dp(76))
            }
        }
        val filesCount = composer.attachmentKinds.count {
            it == com.barkfluff.client.cache.OutgoingAttachmentKind.DOCUMENT.name
        }
        val photosCount = composer.attachmentPaths.size - filesCount

        if (photosCount == 0 && filesCount == 0 && voicePath == null) {
            binding.attachmentPreviewBar.visibility = View.GONE
        } else {
            binding.attachmentPreviewBar.visibility = View.VISIBLE
            binding.attachmentCountText.text = when {
                photosCount > 0 && filesCount > 0 ->
                    getString(R.string.attached_mixed_count, photosCount, filesCount)
                filesCount > 0 ->
                    getString(R.string.attached_files_count, filesCount)
                else ->
                    getString(R.string.attached_photos_count, photosCount)
            }
        }
        refreshComposerVisibility()
        updateSendButtonMode()
    }

    private fun sendMessageWithPendingAttachments() {
        if (!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) {
            Toast.makeText(this, R.string.account_restricted_chat_read_only, Toast.LENGTH_SHORT).show()
            return
        }
        if (pendingAttachmentsAwaitingOutbox) return
        if (viewModel.state.value.composer.voiceSourcePath != null) { sendVoiceDraft(); return }
        // The ViewModel copies sources asynchronously. Wait until all source URIs have either
        // produced an AttachmentStaged effect or a failure effect before enqueueing.
        if (pendingPastedImages.isNotEmpty() || pendingStickerUris.isNotEmpty() || pendingDocumentUris.isNotEmpty()) {
            return
        }
        val text = binding.messageEditText.text.toString().trim()
        if (viewModel.state.value.composer.attachmentPaths.isNotEmpty()) {
            pendingAttachmentsAwaitingOutbox = true
            viewModel.dispatch(ChatIntent.Send(text))
        } else {
            Toast.makeText(this@ChatActivity, R.string.files_upload_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendMessage(text: String = binding.messageEditText.text.toString(), fileIds: List<String> = emptyList()) {
        if (!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) {
            Toast.makeText(this, R.string.account_restricted_chat_read_only, Toast.LENGTH_SHORT).show()
            return
        }
        val messageText = text.trim()
        val state = viewModel.state.value

        // Если активен режим редактирования — редактируем существующее сообщение.
        // fileIds игнорируем (вложения не меняются), VM использует сохранённые fileIds.
        if (state.pendingEdit != null) {
            viewModel.dispatch(ChatIntent.Send(messageText))
            return
        }

        // Reply без текста и без файлов — отправляем сам факт пересылки
        if (messageText.isBlank() && fileIds.isEmpty() && state.pendingReply == null) return

        viewModel.dispatch(ChatIntent.Send(messageText, fileIds))
    }

    // ─── Reply / Forward UX ────────────────────────────────────────────────────

    private fun isReplyBlocked(): Boolean {
        val composer = viewModel.state.value.composer
        return voiceRecording.state.value.isActive || composer.isVoiceStaging || composer.isSending
    }

    private fun canQuote(): Boolean =
        !isReplyBlocked() && (isGroupChat || peerAccountStatus == AccountStatus.ACTIVE)

    private fun setPendingReply(item: MessageItem, quote: barkfluff.shared.Shared.ReplyQuote? = null) {
        if (isReplyBlocked()) return
        closeChatSearch(restorePosition = false)
        viewModel.dispatch(ChatIntent.SetReply(item, quote))
        binding.messageEditText.requestFocus()
        scheduleDraftSave()
    }

    private fun clearPendingReply(saveDraft: Boolean = true) {
        viewModel.dispatch(ChatIntent.ClearReply)
        if (saveDraft) scheduleDraftSave()
    }

    private fun scheduleDraftSave(immediate: Boolean = false) {
        if (!supportsDrafts || suppressDraftSave) return
        viewModel.dispatch(ChatIntent.SaveDraft(binding.messageEditText.text?.toString().orEmpty(), immediate))
    }

    // ─── Edit / Delete UX ─────────────────────────────────────────────────────

    private fun setPendingEdit(item: MessageItem) {
        // Edit и reply — взаимоисключающие режимы (VM чистит reply сам).
        // Поле ввода синхронизирует renderPendingEdit по смене состояния.
        closeChatSearch(restorePosition = false)
        viewModel.dispatch(ChatIntent.SetEdit(item))
    }

    private fun clearPendingEdit() {
        viewModel.dispatch(ChatIntent.ClearEdit)
        suppressDraftSave = true
        binding.messageEditText.text?.clear()
        suppressDraftSave = false
        updateSendButtonMode()
    }

    private fun confirmAndDelete(item: MessageItem) {
        if (!hasNetworkForMessageAction()) return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_message_title)
            .setMessage(R.string.delete_message_message)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                viewModel.dispatch(ChatIntent.Delete(item.messageId))
            }
            .show()
    }

    private fun hasNetworkForMessageAction(): Boolean {
        val availability = (application as BarkFluffApplication).networkAvailability.value
        if (!messageActionRequiresNetwork(availability)) return true
        showMessageActionNetworkRequired()
        return false
    }

    private fun showMessageActionNetworkRequired() {
        Toast.makeText(this, R.string.message_action_requires_network, Toast.LENGTH_SHORT).show()
    }

    /** Краткое описание вложений для reply preview (когда текста нет). */
    private fun buildAttachmentSummary(attachments: List<barkfluff.shared.Shared.MessageAttachment>): String {
        if (attachments.isEmpty()) return ""
        val photos = attachments.count {
            it.type == barkfluff.shared.Shared.MessageAttachmentType.IMAGE ||
            it.type == barkfluff.shared.Shared.MessageAttachmentType.GIF
        }
        val videos = attachments.count { it.type == barkfluff.shared.Shared.MessageAttachmentType.VIDEO }
        val docs = attachments.count { it.type == barkfluff.shared.Shared.MessageAttachmentType.DOCUMENT }
        val audios = attachments.count {
            it.type == barkfluff.shared.Shared.MessageAttachmentType.AUDIO ||
            it.type == barkfluff.shared.Shared.MessageAttachmentType.VOICE
        }
        val stickers = attachments.count { it.type == barkfluff.shared.Shared.MessageAttachmentType.STICKER }
        return when {
            photos > 0 -> getString(
                R.string.chat_attachment_photo_summary,
                resources.getQuantityString(R.plurals.photos_count, photos, photos)
            )
            videos > 0 -> getString(
                R.string.chat_attachment_video_summary,
                resources.getQuantityString(R.plurals.videos_count, videos, videos)
            )
            audios > 0 -> getString(R.string.chat_attachment_audio_summary, audios)
            docs > 0 -> getString(
                R.string.chat_attachment_file_summary,
                resources.getQuantityString(R.plurals.files_count, docs, docs)
            )
            stickers > 0 -> getString(R.string.chat_attachment_sticker_summary)
            else -> ""
        }
    }

    /**
     * Скролл к сообщению с указанным ID и кратковременная подсветка [quote] или всего bubble.
     * Если сообщение не загружено в адаптер — показываем Toast.
     */
    private fun scrollToAndHighlightMessage(messageId: Long, quote: barkfluff.shared.Shared.ReplyQuote? = null) {
        if (messageId <= 0L) return
        val lm = binding.messagesRecyclerView.layoutManager as? LinearLayoutManager ?: return
        val rows = messageAdapter.currentList
        val start = lm.findFirstVisibleItemPosition()
        val end = lm.findLastVisibleItemPosition()
        val anchor = (start..end).firstOrNull { index ->
            rows.getOrNull(index)?.let { it.type == MessageType.MESSAGE && it.messageId > 0 } == true
        }
        if (anchor != null && !isChatSearchOpen) {
            val id = rows[anchor].messageId
            val offset = (lm.findViewByPosition(anchor)?.top ?: 0) - binding.messagesRecyclerView.paddingTop
            binding.returnToQuote.visibility = View.VISIBLE
            binding.returnToQuote.setOnClickListener {
                binding.returnToQuote.visibility = View.GONE
                val index = messageAdapter.currentList.indexOfFirst { it.messageId == id }
                if (index >= 0) lm.scrollToPositionWithOffset(index, offset) else scrollToMessageId(id)
            }
        }
        scrollToMessageId(messageId, quote)
    }

    private fun highlightMessageAt(position: Int, quote: barkfluff.shared.Shared.ReplyQuote?) {
        val rv = binding.messagesRecyclerView
        val holder = rv.findViewHolderForAdapterPosition(position)
        val bubble = holder?.itemView?.findViewById<View>(R.id.messageCard) ?: holder?.itemView ?: return

        val tv = android.util.TypedValue()
        theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, tv, true)
        val baseColor = tv.data
        val startAlpha = 90  // ~35%
        val startColor = (baseColor and 0x00FFFFFF) or (startAlpha shl 24)
        val endColor = baseColor and 0x00FFFFFF  // alpha 0

        // Прежняя вспышка возвращает пузырю исходный foreground, поэтому завершаем её до чтения.
        messageFlashAnimator?.cancel()
        val originalForeground = bubble.foreground
        val fragment = quote?.let { findQuote(bubble, messageAdapter.currentList[position].text, it) }
        val fragmentText = fragment?.first?.content()
        val animator = ValueAnimator.ofArgb(startColor, endColor).apply {
            duration = 1500
            addUpdateListener { va ->
                val color = va.animatedValue as Int
                if (fragment != null) {
                    // Перепривязка без отсоединения строки может сменить текст посреди вспышки.
                    if (fragment.first.content() == fragmentText) fragment.first.highlight(fragment.second, color)
                } else {
                    bubble.foreground = android.graphics.drawable.ColorDrawable(color)
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    fragment?.first?.clearHighlight()
                    bubble.foreground = originalForeground
                }
            })
        }
        messageFlashAnimator = animator
        animator.start()
        // Переиспользованная строка не должна донести подсветку до другого сообщения.
        bubble.doOnDetach { animator.cancel() }
        if (fragment != null) bubble.post { if (fragment.first.isAttachedToWindow) fragment.first.reveal(fragment.second) }
    }

    /** Место цитаты в пузыре; null, если текст изменился и подсветить можно только всё сообщение. */
    private fun findQuote(
        bubble: View,
        source: String,
        quote: barkfluff.shared.Shared.ReplyQuote,
    ): Pair<MessageTextView, IntRange>? {
        val map = MarkdownSourceMap(source)
        val range = map.locate(quote) ?: return null
        val view = messageTextBlocks(bubble).elementAtOrNull(range.blockIndex) ?: return null
        if (view.content() != map.blockTexts[range.blockIndex]) return null
        return view to (range.start until range.end)
    }

    private var gestures = MessageGestures()
    private var messageSwipe: com.barkfluff.client.adapter.ReplySwipeCallback? = null
    private var pendingMenu: Runnable? = null
    private var previousTap: MessageTap? = null

    private fun gesturesBlocked() = textSelection.isActive || viewModel.state.value.selection.isActive ||
        messageActionsOverlay.isShowing || supportFragmentManager.isStateSaved

    private fun canEditByGesture(): Boolean =
        isRegularChat && regularChatInitialized && !replacingChat && !isFinishing &&
            (isGroupChat || peerAccountStatus == AccountStatus.ACTIVE) &&
            !messageActionRequiresNetwork((application as BarkFluffApplication).networkAvailability.value) &&
            binding.messageEditText.isEnabled && binding.messageEditText.text.isNullOrEmpty() &&
            !hasPendingAttachments() && !pendingAttachmentsAwaitingOutbox &&
            !voiceRecording.state.value.isActive && viewModel.state.value.composer.allowsGestureEdit()

    private fun performMessageGesture(item: MessageItem, action: MessageGesture) {
        if (gesturesBlocked() || !action.available(item, currentUserId)) return
        when (action) {
            MessageGesture.REPLY -> setPendingReply(item)
            MessageGesture.COPY -> copyMessageText(item)
            MessageGesture.EDIT -> if (canEditByGesture()) setPendingEdit(item)
            MessageGesture.FORWARD -> forwardMessage(item)
        }
    }

    private fun forwardMessage(item: MessageItem) {
        // Если сообщение само является пересланным — пересылаем оригиналы, а не snapshot.
        // Пересланных может быть несколько, поэтому берём все, а не первый: иначе
        // пересылка пачки потеряла бы всё, кроме одного сообщения.
        val sourceIds = item.attachments
            .filter { it.type == barkfluff.shared.Shared.MessageAttachmentType.FORWARDED_MESSAGE && it.hasForwardedMessage() }
            .sortedBy { it.forwardedMessage.order }
            .map { it.forwardedMessage.originalMessageId }
            .filter { it > 0 }
            .ifEmpty { listOf(item.messageId) }
        com.barkfluff.client.dialog.ForwardChatPickerBottomSheet
            .newInstance(sourceIds.toLongArray())
            .show(supportFragmentManager, "forward_picker")
    }

    private fun cancelPendingMenu() {
        pendingMenu?.let { binding.messagesRecyclerView.removeCallbacks(it) }
        pendingMenu = null
    }

    private fun handleMessageTap(bubble: View, item: MessageItem) {
        cancelPendingMenu()
        val previous = previousTap
        previousTap = null
        val action = gestures.doubleTap(item, currentUserId, canEditByGesture())
        val point = messageTouchPoint(bubble)
        if (action == null || point == null || gesturesBlocked() ||
            getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
        ) {
            showMessageActionMenu(bubble, item)
            return
        }
        val recycler = binding.messagesRecyclerView
        fun current(): MessageItem? {
            val row = recycler.findContainingItemView(bubble) ?: return null
            return messageAdapter.getMessageAt(recycler.getChildAdapterPosition(row))
                ?.takeIf { it.messageId == item.messageId }
        }
        val tap = MessageTap(item.messageId, point.x, point.y, android.os.SystemClock.uptimeMillis())
        val timeout = ViewConfiguration.getDoubleTapTimeout().toLong()
        if (previous != null && tap.matches(previous, timeout, ViewConfiguration.get(this).scaledDoubleTapSlop)) {
            current()?.let { performMessageGesture(it, action) }
            return
        }
        previousTap = tap
        pendingMenu = Runnable {
            pendingMenu = null
            previousTap = null
            if (!gesturesBlocked() && recycler.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                current()?.let { showMessageActionMenu(bubble, it) }
            }
        }.also { recycler.postDelayed(it, timeout) }
    }

    /** Идентификаторы пунктов оверлея действий — только для маршрутизации внутри showMessageActionMenu. */
    private object MessageActionId {
        const val REPLY = 1
        const val COPY_TEXT = 2
        const val COPY_IMAGE = 3
        const val SAVE_IMAGES = 4
        const val SAVE_DOCS = 5
        const val EDIT = 6
        const val DELETE = 7
        const val FORWARD = 8
        const val PIN = 9
        const val COPY_MARKDOWN = 10
        const val PROPERTIES = 11
        const val SELECT = 12
        const val OUTGOING_RETRY = 13
        const val OUTGOING_CANCEL = 14
        const val SAVE_AUDIO = 15
        const val REMOVE_AUDIO_CACHE = 16
        const val SAVE_OFFLINE = 17
        const val REMOVE_OFFLINE = 18
        const val SELECT_TEXT = 19
    }

    private fun showMessageActionMenu(bubble: View, item: MessageItem) {
        val outgoingState = item.outgoingState
        if (outgoingState != null) {
            val actions = buildList {
                if (outgoingState == com.barkfluff.client.cache.OutgoingMessageState.FAILED) {
                    add(MessageActionsOverlay.Action(
                        MessageActionId.OUTGOING_RETRY,
                        R.drawable.icon_refresh,
                        getString(R.string.search_retry)
                    ))
                }
                add(MessageActionsOverlay.Action(
                    MessageActionId.OUTGOING_CANCEL,
                    R.drawable.icon_close,
                    getString(R.string.btn_cancel),
                    danger = outgoingState == com.barkfluff.client.cache.OutgoingMessageState.FAILED
                ))
            }
            messageActionsOverlay.show(
                bubble = bubble,
                actions = actions,
                alignEnd = true,
                touchPoint = messageTouchPoint(bubble),
                onDismiss = { backCallback.isEnabled = binding.stickerPreviewOverlay.visibility == View.VISIBLE || inputPanelState == InputPanelState.STICKER_PANEL }
            ) { actionId ->
                item.localId?.let { operationId ->
                    when (actionId) {
                        MessageActionId.OUTGOING_RETRY -> viewModel.dispatch(ChatIntent.RetryOutgoing(operationId))
                        MessageActionId.OUTGOING_CANCEL -> viewModel.dispatch(ChatIntent.CancelOutgoing(operationId))
                    }
                }
            }
            backCallback.isEnabled = true
            return
        }
        val isOwnMessage = item.isOwnMessage(currentUserId)
        val imageAtts = item.attachments.filter {
            it.type == barkfluff.shared.Shared.MessageAttachmentType.IMAGE ||
            it.type == barkfluff.shared.Shared.MessageAttachmentType.GIF
        }
        val docAtts = item.attachments.filter {
            it.type == barkfluff.shared.Shared.MessageAttachmentType.DOCUMENT
        }
        val audioAtts = item.attachments.filter {
            it.type == barkfluff.shared.Shared.MessageAttachmentType.VOICE ||
            it.type == barkfluff.shared.Shared.MessageAttachmentType.AUDIO
        }
        val cachedAudioAtts = audioAtts.filter { messageAdapter.isAttachmentCached(it.fileId) }
        val offlineAttachments = item.attachments.filter { attachment ->
            attachment.type in setOf(
                barkfluff.shared.Shared.MessageAttachmentType.IMAGE,
                barkfluff.shared.Shared.MessageAttachmentType.GIF,
                barkfluff.shared.Shared.MessageAttachmentType.VIDEO,
                barkfluff.shared.Shared.MessageAttachmentType.AUDIO,
                barkfluff.shared.Shared.MessageAttachmentType.VOICE,
                barkfluff.shared.Shared.MessageAttachmentType.DOCUMENT,
            )
        }.distinctBy { it.fileId }
        val unsavedOfflineAttachments = offlineAttachments.filterNot { FileCache.isOfflineSaved(it.fileId) }
        val savedOfflineAttachments = offlineAttachments.filter { FileCache.isOfflineSaved(it.fileId) }
        val hasText = item.text.isNotBlank()
        val touchPoint = messageTouchPoint(bubble)
        val target = if (hasText) textSelection.target(bubble, item, touchPoint) else null
        val isPinned = viewModel.isMessagePinned(item.messageId)

        // Частые действия — иконками на панели под списком, остальные — списком.
        val barActions = buildList {
            add(MessageActionsOverlay.Action(MessageActionId.REPLY, R.drawable.icon_reply, getString(R.string.msg_action_reply)))
            if (hasText) {
                if (target != null) {
                    add(MessageActionsOverlay.Action(MessageActionId.SELECT_TEXT, R.drawable.icon_copy_plain, getString(R.string.select_message_text)))
                }
                add(MessageActionsOverlay.Action(MessageActionId.COPY_TEXT, R.drawable.icon_copy_plain, getString(R.string.msg_action_copy_text)))
            }
            if (imageAtts.size == 1) {
                add(MessageActionsOverlay.Action(MessageActionId.COPY_IMAGE, R.drawable.icon_copy_image, getString(R.string.msg_action_copy_image)))
            }
            if (isOwnMessage) {
                add(MessageActionsOverlay.Action(MessageActionId.EDIT, R.drawable.icon_edit, getString(R.string.msg_action_edit)))
            }
            add(MessageActionsOverlay.Action(MessageActionId.PROPERTIES, R.drawable.icon_properties, getString(R.string.msg_action_properties)))
        }
        val actions = buildList {
            if (hasText) {
                add(MessageActionsOverlay.Action(MessageActionId.COPY_MARKDOWN, R.drawable.icon_copy_markdown, getString(R.string.msg_action_copy_markdown)))
            }
            if (imageAtts.isNotEmpty()) {
                add(MessageActionsOverlay.Action(
                    MessageActionId.SAVE_IMAGES, R.drawable.icon_save_image,
                    getString(if (imageAtts.size == 1) R.string.message_save_image else R.string.message_save_images),
                ))
            }
            if (docAtts.isNotEmpty()) {
                add(MessageActionsOverlay.Action(MessageActionId.SAVE_DOCS, R.drawable.icon_download, getString(R.string.msg_action_save_to_downloads)))
            }
            if (audioAtts.isNotEmpty()) {
                add(MessageActionsOverlay.Action(MessageActionId.SAVE_AUDIO, R.drawable.icon_save, getString(R.string.audio_save)))
            }
            if (unsavedOfflineAttachments.isNotEmpty()) {
                add(MessageActionsOverlay.Action(MessageActionId.SAVE_OFFLINE, R.drawable.icon_save, getString(R.string.offline_media_save)))
            }
            if (savedOfflineAttachments.isNotEmpty()) {
                add(MessageActionsOverlay.Action(MessageActionId.REMOVE_OFFLINE, R.drawable.icon_delete, getString(R.string.offline_media_remove), danger = true))
            }
            if (cachedAudioAtts.isNotEmpty()) {
                add(MessageActionsOverlay.Action(
                    MessageActionId.REMOVE_AUDIO_CACHE, R.drawable.icon_delete, getString(R.string.file_remove_from_cache),
                ))
            }
            add(MessageActionsOverlay.Action(MessageActionId.FORWARD, R.drawable.icon_forward, getString(R.string.msg_action_forward)))
            add(MessageActionsOverlay.Action(
                MessageActionId.PIN,
                if (isPinned) R.drawable.icon_unpin else R.drawable.icon_pin,
                getString(if (isPinned) R.string.message_unpin else R.string.message_pin)
            ))
            add(MessageActionsOverlay.Action(MessageActionId.SELECT, R.drawable.icon_select, getString(R.string.msg_action_select)))
            if (isOwnMessage) {
                add(MessageActionsOverlay.Action(MessageActionId.DELETE, R.drawable.icon_delete, getString(R.string.msg_action_delete), danger = true))
            }
        }

        // Без анимаций onDismiss опережает обработчик пункта, с анимацией окно ещё держит фокус.
        var menuClosed = false
        var selectAfterDismiss = false
        fun startTextSelection() {
            if (target == null || isDestroyed || viewModel.state.value.selection.isActive) return
            if (viewModel.state.value.items.none { it.messageId == item.messageId && it.text == item.text }) return
            val position = messageAdapter.currentList.indexOfFirst { it.messageId == item.messageId }
            val row = binding.messagesRecyclerView.findViewHolderForAdapterPosition(position)?.itemView ?: return
            textSelection.start(target, row)
        }
        messageActionsOverlay.show(
            bubble = bubble,
            actions = actions,
            alignEnd = isOwnMessage,
            barActions = barActions,
            touchPoint = touchPoint,
            onDismiss = {
                menuClosed = true
                if (selectAfterDismiss) startTextSelection()
                // Закрытие анимированное (~180мс) — за это время действие могло уже включить
                // режим выделения (SELECT), который сам управляет backCallback. Не перетираем.
                if (!viewModel.state.value.selection.isActive) {
                    backCallback.isEnabled = binding.stickerPreviewOverlay.visibility == View.VISIBLE ||
                        inputPanelState == InputPanelState.STICKER_PANEL
                }
            }
        ) { actionId ->
            when (actionId) {
                MessageActionId.REPLY -> setPendingReply(item)
                MessageActionId.SELECT_TEXT -> {
                    if (menuClosed) startTextSelection() else selectAfterDismiss = true
                }
                MessageActionId.COPY_TEXT -> copyMessageText(item)
                MessageActionId.COPY_MARKDOWN -> copyMessageMarkdown(item)
                MessageActionId.COPY_IMAGE -> copyMessageImage(imageAtts.first())
                MessageActionId.SAVE_IMAGES -> saveMessageImages(imageAtts)
                MessageActionId.SAVE_DOCS -> saveMessageDocuments(docAtts)
                MessageActionId.SAVE_AUDIO -> saveMessageDocuments(audioAtts.map { att ->
                    if (att.fileName.isNotBlank()) att else att.toBuilder().setFileName(
                        if (att.type == barkfluff.shared.Shared.MessageAttachmentType.VOICE) "voice_${att.fileId.take(8)}.ogg"
                        else "audio_${att.fileId.take(8)}"
                    ).build()
                })
                MessageActionId.SAVE_OFFLINE -> saveAttachmentsOffline(unsavedOfflineAttachments.map {
                    OfflineAttachment(it.fileId, it.fileName)
                })
                MessageActionId.REMOVE_OFFLINE -> removeOfflineAttachments(savedOfflineAttachments.map { it.fileId })
                MessageActionId.REMOVE_AUDIO_CACHE -> {
                    cachedAudioAtts.forEach { att ->
                        messageAdapter.removeCachedAudio(
                            att.fileId,
                            att.type == barkfluff.shared.Shared.MessageAttachmentType.VOICE,
                            binding.messagesRecyclerView.findViewWithTag(att.fileId),
                        )
                    }
                    Toast.makeText(this, R.string.audio_removed_from_cache, Toast.LENGTH_SHORT).show()
                }
                MessageActionId.EDIT -> setPendingEdit(item)
                MessageActionId.DELETE -> confirmAndDelete(item)
                MessageActionId.FORWARD -> forwardMessage(item)
                MessageActionId.PIN -> viewModel.dispatch(ChatIntent.TogglePin(item))
                MessageActionId.PROPERTIES -> showMessageProperties(item)
                MessageActionId.SELECT -> enterSelectionMode(item)
            }
        }
        backCallback.isEnabled = true
    }

    /**
     * Точка последнего касания списка (экранные координаты), если она внутри строки этого сообщения.
     * Иначе (клавиатура, accessibility) меню позиционируется по пузырю.
     */
    private fun messageTouchPoint(bubble: View): android.graphics.Point? {
        val point = lastMessageTouch ?: return null
        val row = binding.messagesRecyclerView.findContainingItemView(bubble) ?: return null
        val location = IntArray(2).also(row::getLocationOnScreen)
        val inside = point.x in location[0]..(location[0] + row.width) && point.y in location[1]..(location[1] + row.height)
        return point.takeIf { inside }
    }

    private fun copyMessageText(item: MessageItem) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, MarkdownRenderer.strip(item.text)))
        Toast.makeText(this, R.string.message_text_copied, Toast.LENGTH_SHORT).show()
    }

    private fun copyMessageMarkdown(item: MessageItem) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, item.text))
        Toast.makeText(this, R.string.message_text_copied, Toast.LENGTH_SHORT).show()
    }

    private fun showMessageProperties(item: MessageItem) {
        val isOwnMessage = item.isOwnMessage(currentUserId)
        val senderLabel = if (isOwnMessage) getString(R.string.current_user) else (item.senderName ?: chatTitle)
        val sentAt = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).format(Date(item.timestamp))

        val lines = buildList {
            add(getString(R.string.msg_properties_id, item.messageId))
            add(getString(R.string.msg_properties_sender, senderLabel))
            add(getString(R.string.msg_properties_sent_at, sentAt))
            add(getString(if (item.isEdited) R.string.msg_properties_edited_yes else R.string.msg_properties_edited_no))
            if (isOwnMessage) {
                add(getString(if (item.readStatus == ReadStatus.READ) R.string.msg_properties_read_yes else R.string.msg_properties_read_no))
            }
            add("")
            if (item.attachments.isEmpty()) {
                add(getString(R.string.msg_properties_no_attachments))
            } else {
                add(getString(R.string.msg_properties_attachments_header))
                item.attachments.forEach { att ->
                    add("• ${att.type.name} — ${att.fileName.ifBlank { att.fileId }}")
                }
            }
        }

        val propertiesText = lines.joinToString("\n")
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.msg_action_properties)
            .setMessage(propertiesText)
            .setPositiveButton(R.string.btn_close, null)
            .show()
    }

    private fun enterSelectionMode(item: MessageItem) {
        viewModel.dispatch(ChatIntent.ClearSelection)
        viewModel.dispatch(ChatIntent.ToggleSelection(item.messageId))
    }

    private fun exitSelectionMode() {
        viewModel.dispatch(ChatIntent.ClearSelection)
    }

    private fun toggleSelection(messageId: Long) {
        if (!viewModel.state.value.selection.isActive) return
        viewModel.dispatch(ChatIntent.ToggleSelection(messageId))
    }

    private fun renderSelectionState(previous: SelectionState?, current: SelectionState, animate: Boolean) {
        if (current.isActive) textSelection.clear()
        if (previous == null || previous.isActive != current.isActive) {
            if (current.isActive) showSelectionToolbar(animate) else hideSelectionToolbar(animate)
        }
        if (previous == null || previous.selectedMessageIds != current.selectedMessageIds) {
            updateSelectionToolbar(current.selectedMessageIds.size, animate = animate && previous != null)
        }
        if (::backCallback.isInitialized) {
            backCallback.isEnabled = current.isActive || messageActionsOverlay.isShowing ||
                binding.stickerPreviewOverlay.visibility == View.VISIBLE ||
                inputPanelState == InputPanelState.STICKER_PANEL
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showSelectionToolbar(animate: Boolean) {
        // INVISIBLE, не GONE: другие панели привязаны к высоте шапки и должны остаться на месте.
        binding.chatHeaderBar.visibility = View.INVISIBLE
        binding.chatSearchTop.root.visibility = View.GONE
        val toolbar = binding.selectionToolbar
        toolbar.animate().cancel()
        toolbar.visibility = View.VISIBLE
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            toolbar.alpha = 1f
            toolbar.translationY = 0f
            return
        }
        toolbar.alpha = 0f
        toolbar.translationY = -dp(10).toFloat()
        toolbar.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(190L)
            .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
            .start()
    }

    private fun hideSelectionToolbar(animate: Boolean) {
        val toolbar = binding.selectionToolbar
        toolbar.animate().cancel()
        binding.chatHeaderBar.animate().cancel()
        refreshHeaderVisibility()
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            toolbar.visibility = View.GONE
            toolbar.alpha = 1f
            toolbar.translationY = 0f
            binding.chatHeaderBar.alpha = 1f
            binding.chatHeaderBar.translationY = 0f
            renderedSelectionCount = -1
            return
        }
        binding.chatHeaderBar.alpha = 0f
        binding.chatHeaderBar.translationY = -dp(6).toFloat()
        binding.chatHeaderBar.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(170L)
            .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
            .start()
        toolbar.animate()
            .alpha(0f)
            .translationY(-dp(8).toFloat())
            .setDuration(140L)
            .withEndAction {
                toolbar.visibility = View.GONE
                toolbar.alpha = 1f
                toolbar.translationY = 0f
                renderedSelectionCount = -1
            }
            .start()
    }

    private fun updateSelectionToolbar(count: Int, animate: Boolean) {
        if (count == renderedSelectionCount && binding.selectionCountText.text.isNotEmpty()) return
        renderedSelectionCount = count
        val text = getString(R.string.create_group_members_count, count)
        val counter = binding.selectionCountText
        counter.animate().cancel()
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            counter.text = text
            counter.alpha = 1f
            counter.translationY = 0f
            return
        }
        counter.animate()
            .alpha(0f)
            .translationY(-dp(4).toFloat())
            .setDuration(80L)
            .withEndAction {
                counter.text = text
                counter.translationY = dp(4).toFloat()
                counter.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(120L)
                    .setInterpolator(PathInterpolator(0.2f, 0f, 0f, 1f))
                    .start()
            }
            .start()
    }

    private fun beginLongPressSelection(messageId: Long) {
        val selection = viewModel.state.value.selection
        if (!selection.isActive || messageId !in selection.selectedMessageIds) {
            viewModel.dispatch(ChatIntent.ToggleSelection(messageId))
        }
    }

    private inner class MessageSelectionTouchController : RecyclerView.OnItemTouchListener {
        private val recycler = binding.messagesRecyclerView
        private val touchSlop = ViewConfiguration.get(recycler.context).scaledTouchSlop.toFloat()
        private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        private var tracking = false
        private var capturedSelectionTap = false
        private var longPressTriggered = false
        private var moved = false
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var candidateMessageId = 0L
        private var rangeAnchorId = 0L
        private var lastRangeMessageId = 0L
        private var rangeSelect = true
        private var autoScrollScheduled = false
        private var selectionBeforeGesture: Set<Long> = emptySet()
        private var downX = 0f
        private var downY = 0f
        private var pointerX = 0f
        private var pointerY = 0f

        private val longPressRunnable = Runnable {
            if (!tracking || moved || candidateMessageId <= 0L) return@Runnable
            longPressTriggered = true
            rangeAnchorId = candidateMessageId
            beginLongPressSelection(candidateMessageId)
            rangeSelect = candidateMessageId in viewModel.state.value.selection.selectedMessageIds
            lastRangeMessageId = candidateMessageId
            recycler.requestDisallowInterceptTouchEvent(false)
            val position = messageAdapter.currentList.indexOfFirst { it.messageId == candidateMessageId }
            recycler.findViewHolderForAdapterPosition(position)?.itemView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                ?: recycler.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            scheduleAutoScroll()
        }

        private val autoScrollRunnable = object : Runnable {
            override fun run() {
                autoScrollScheduled = false
                if (!tracking || !longPressTriggered) return
                val viewportTop = recycler.paddingTop.toFloat()
                val viewportBottom = (recycler.height - recycler.paddingBottom).toFloat()
                val edgeSize = dp(64).toFloat()
                val maxSpeed = dp(8).coerceAtLeast(1)
                val dy = when {
                    pointerY < viewportTop + edgeSize -> {
                        val fraction = ((viewportTop + edgeSize - pointerY) / edgeSize).coerceIn(0f, 1f)
                        -(maxSpeed * fraction).toInt().coerceAtLeast(1)
                    }
                    pointerY > viewportBottom - edgeSize -> {
                        val fraction = ((pointerY - (viewportBottom - edgeSize)) / edgeSize).coerceIn(0f, 1f)
                        (maxSpeed * fraction).toInt().coerceAtLeast(1)
                    }
                    else -> 0
                }
                if (dy == 0) return
                recycler.scrollBy(0, dy)
                applyRangeAtPointer()
                scheduleAutoScroll()
            }
        }

        override fun onInterceptTouchEvent(rv: RecyclerView, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (textSelection.isActive) return false
                    if (pendingMenu == null) previousTap = null
                    cancelPendingMenu()
                    lastMessageTouch = android.graphics.Point(event.rawX.toInt(), event.rawY.toInt())
                    startTracking(event)
                    return capturedSelectionTap
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tracking) return false
                    updatePointer(event) ?: return longPressTriggered || capturedSelectionTap
                    if (!longPressTriggered && distanceFromDown() > touchSlop) {
                        moved = true
                        recycler.removeCallbacks(longPressRunnable)
                    }
                    return longPressTriggered || capturedSelectionTap
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    recycler.removeCallbacks(longPressRunnable)
                    if (longPressTriggered || capturedSelectionTap) return true
                    finishTracking()
                }
            }
            return longPressTriggered || capturedSelectionTap
        }

        override fun onTouchEvent(rv: RecyclerView, event: MotionEvent) {
            if (!tracking) return
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val previousY = pointerY
                    if (updatePointer(event) == null) return
                    if (longPressTriggered) {
                        applyRangeAtPointer()
                        scheduleAutoScroll()
                    } else if (capturedSelectionTap) {
                        if (distanceFromDown() > touchSlop) {
                            moved = true
                            recycler.removeCallbacks(longPressRunnable)
                            recycler.scrollBy(0, (previousY - pointerY).toInt())
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    updatePointer(event)
                    recycler.removeCallbacks(longPressRunnable)
                    stopAutoScroll()
                    when {
                        longPressTriggered -> applyRangeAtPointer()
                        capturedSelectionTap && !moved && candidateMessageId > 0L -> toggleSelection(candidateMessageId)
                    }
                    finishTracking()
                }
                MotionEvent.ACTION_CANCEL -> {
                    recycler.removeCallbacks(longPressRunnable)
                    stopAutoScroll()
                    if (longPressTriggered) {
                        viewModel.dispatch(ChatIntent.SetSelection(selectionBeforeGesture))
                    }
                    finishTracking()
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == activePointerId) switchActivePointer(event)
                }
            }
        }

        override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
            if (disallowIntercept && tracking && !capturedSelectionTap && !longPressTriggered) {
                recycler.removeCallbacks(longPressRunnable)
            }
        }

        fun dispose() {
            recycler.removeCallbacks(longPressRunnable)
            stopAutoScroll()
            finishTracking()
        }

        private fun startTracking(event: MotionEvent) {
            finishTracking()
            activePointerId = event.getPointerId(0)
            downX = event.x
            downY = event.y
            pointerX = downX
            pointerY = downY
            candidateMessageId = messageIdUnderPointer(pointerX, pointerY)
            selectionBeforeGesture = viewModel.state.value.selection.selectedMessageIds.toSet()
            capturedSelectionTap = viewModel.state.value.selection.isActive && candidateMessageId > 0L
            tracking = candidateMessageId > 0L
            if (tracking) recycler.postDelayed(longPressRunnable, longPressTimeout)
        }

        private fun updatePointer(event: MotionEvent): Int? {
            val index = event.findPointerIndex(activePointerId)
            if (index < 0) return null
            pointerX = event.getX(index)
            pointerY = event.getY(index)
            return index
        }

        private fun distanceFromDown(): Float {
            val dx = pointerX - downX
            val dy = pointerY - downY
            return kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        }

        private fun messageIdUnderPointer(x: Float, y: Float): Long {
            val child = recycler.findChildViewUnder(x, y) ?: return 0L
            val position = recycler.getChildAdapterPosition(child)
            val item = messageAdapter.currentList.getOrNull(position) ?: return 0L
            return item.messageId.takeIf { item.type == MessageType.MESSAGE && it > 0L } ?: 0L
        }

        private fun nearestMessageIdAtPointer(x: Float, y: Float): Long {
            val directId = messageIdUnderPointer(x, y)
            if (directId > 0L) return directId
            val layoutManager = recycler.layoutManager as? LinearLayoutManager ?: return 0L
            val first = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
            val last = layoutManager.findLastVisibleItemPosition().coerceAtLeast(first)
            var nearestId = 0L
            var nearestDistance = Float.MAX_VALUE
            for (position in first..last) {
                val item = messageAdapter.getMessageAt(position) ?: continue
                if (item.messageId <= 0L) continue
                val row = layoutManager.findViewByPosition(position) ?: continue
                val distance = when {
                    y < row.top -> row.top - y
                    y > row.bottom -> y - row.bottom
                    else -> 0f
                }
                if (distance < nearestDistance) {
                    nearestId = item.messageId
                    nearestDistance = distance
                }
            }
            return nearestId
        }

        private fun applyRangeAtPointer() {
            if (rangeAnchorId <= 0L) return
            val targetId = nearestMessageIdAtPointer(pointerX, pointerY)
            if (targetId <= 0L || targetId == lastRangeMessageId) return
            val orderedIds = messageAdapter.currentList.asSequence()
                .filter { it.type == MessageType.MESSAGE && it.messageId > 0L }
                .map { it.messageId }
                .toList()
            if (rangeAnchorId !in orderedIds || targetId !in orderedIds) return
            viewModel.dispatch(ChatIntent.SelectRange(
                orderedMessageIds = orderedIds,
                startMessageId = rangeAnchorId,
                endMessageId = targetId,
                selected = rangeSelect,
                baseSelection = selectionBeforeGesture,
            ))
            lastRangeMessageId = targetId
        }

        private fun scheduleAutoScroll() {
            val nearEdge = pointerY < recycler.paddingTop + dp(64) ||
                pointerY > recycler.height - recycler.paddingBottom - dp(64)
            if (!nearEdge) {
                stopAutoScroll()
            } else if (!autoScrollScheduled) {
                autoScrollScheduled = true
                recycler.postDelayed(autoScrollRunnable, AUTO_SCROLL_FRAME_MS)
            }
        }

        private fun stopAutoScroll() {
            recycler.removeCallbacks(autoScrollRunnable)
            autoScrollScheduled = false
        }

        private fun switchActivePointer(event: MotionEvent) {
            val replacement = if (event.actionIndex == 0) 1 else 0
            if (replacement >= event.pointerCount) {
                if (longPressTriggered) {
                    viewModel.dispatch(ChatIntent.SetSelection(selectionBeforeGesture))
                }
                finishTracking()
                return
            }
            activePointerId = event.getPointerId(replacement)
            downX = event.getX(replacement)
            downY = event.getY(replacement)
            pointerX = downX
            pointerY = downY
        }

        private fun finishTracking() {
            recycler.removeCallbacks(longPressRunnable)
            stopAutoScroll()
            tracking = false
            capturedSelectionTap = false
            longPressTriggered = false
            moved = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            candidateMessageId = 0L
            rangeAnchorId = 0L
            lastRangeMessageId = 0L
        }
    }

    /** Сообщения из выбранных ID в порядке их следования в текущем списке чата. */
    private fun selectedMessagesInOrder(): List<MessageItem> =
        messageAdapter.currentList.filter {
            it.type == MessageType.MESSAGE &&
                it.messageId in viewModel.state.value.selection.selectedMessageIds
        }

    private fun copySelectedMessages() {
        val texts = selectedMessagesInOrder().map { MarkdownRenderer.strip(it.text) }.filter { it.isNotBlank() }
        exitSelectionMode()
        if (texts.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL_MULTIPLE, texts.joinToString("\n\n")))
        Toast.makeText(this, R.string.message_text_copied, Toast.LENGTH_SHORT).show()
    }

    private fun forwardSelectedMessages() {
        val ids = selectedMessagesInOrder().map { it.messageId }
        exitSelectionMode()
        if (ids.isEmpty()) return
        com.barkfluff.client.dialog.ForwardChatPickerBottomSheet
            .newInstance(ids.toLongArray())
            .show(supportFragmentManager, "forward_picker")
    }

    private fun confirmAndDeleteSelected() {
        val selectedIds = viewModel.state.value.selection.selectedMessageIds
        val ownIds = selectedMessagesInOrder().filter { it.isOwnMessage(currentUserId) }.map { it.messageId }
        if (ownIds.isEmpty()) {
            exitSelectionMode()
            return
        }
        if (!hasNetworkForMessageAction()) return
        val networkAvailability = (application as BarkFluffApplication).networkAvailability
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_message_title)
            .setMessage(R.string.delete_message_message)
            .setNegativeButton(R.string.btn_cancel) { _, _ -> exitSelectionMode() }
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                lifecycleScope.launch {
                    if (!hasNetworkForMessageAction()) return@launch
                    exitSelectionMode()
                    var failed = 0
                    var networkInterrupted = false
                    val deletedIds = mutableSetOf<Long>()
                    for (id in ownIds) {
                        if (messageActionRequiresNetwork(networkAvailability.value)) {
                            networkInterrupted = true
                            break
                        }
                        val result = messageGateway.deleteMessage(id)
                        if (result.isSuccess) {
                            viewModel.applyConfirmedMessageDeletion(id)
                            deletedIds += id
                        } else if (messageActionRequiresNetwork(networkAvailability.value, result.exceptionOrNull())) {
                            networkInterrupted = true
                            break
                        } else {
                            failed++
                        }
                    }
                    if (networkInterrupted) {
                        showMessageActionNetworkRequired()
                        if (!viewModel.state.value.selection.isActive) {
                            viewModel.dispatch(ChatIntent.SetSelection(selectedIds - deletedIds))
                        }
                    }
                    if (failed > 0) {
                        Toast.makeText(
                            this@ChatActivity,
                            getString(R.string.message_delete_batch_failed, failed),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .setOnCancelListener { exitSelectionMode() }
            .show()
    }

    private fun copyMessageImage(att: barkfluff.shared.Shared.MessageAttachment) {
        lifecycleScope.launch {
            val scopeId = FileCache.currentScopeId() ?: return@launch
            val sessionToken = OfflineMediaShareFile.captureSession(scopeId) ?: return@launch
            try {
                val srcFile = withContext(Dispatchers.IO) {
                    FileCache.getFile(att.fileId, scopeId) ?: fileMediaGateway.download(att.fileId)
                } ?: run {
                    Toast.makeText(this@ChatActivity, R.string.message_image_download_failed, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val ext = att.fileName.substringAfterLast('.', "").lowercase()
                    .takeIf { it.matches(Regex("[A-Za-z0-9]{1,10}")) }.orEmpty()
                val resolvedMime = if (ext.isBlank()) "" else FileSaveUtils.getMimeType("dummy.$ext")
                val mime = if (resolvedMime.startsWith("image/")) resolvedMime else "image/jpeg"
                val shareFile = OfflineMediaShareFile.providerFile(
                    this@ChatActivity, srcFile, att.fileId, att.fileName,
                    scopeId, sessionToken, forceCopy = true,
                )
                OfflineMediaShareFile.withCurrent(this@ChatActivity, shareFile) { uri ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = ClipData(
                        ClipDescription("BarkFluff image", arrayOf(mime)),
                        ClipData.Item(uri)
                    )
                    cm.setPrimaryClip(clip)
                    Toast.makeText(this@ChatActivity, R.string.message_image_copied, Toast.LENGTH_SHORT).show()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Toast.makeText(this@ChatActivity, R.string.message_copy_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveMessageImages(images: List<barkfluff.shared.Shared.MessageAttachment>) {
        if (images.isEmpty()) return
        Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            var saved = 0
            for (att in images) {
                val name = att.fileName.ifBlank { "image_${att.fileId.take(8)}.jpg" }
                val file = FileCache.getFile(att.fileId) ?: fileMediaGateway.download(att.fileId)
                if (file != null) {
                    val ok = withContext(Dispatchers.IO) {
                        FileSaveUtils.saveImageToGallery(this@ChatActivity, file, name)
                    }
                    if (ok) saved++
                }
            }
            Toast.makeText(
                this@ChatActivity,
                if (saved > 0) getString(R.string.saved_to_gallery, saved) else getString(R.string.save_failed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun saveMessageDocuments(docs: List<barkfluff.shared.Shared.MessageAttachment>) {
        if (docs.isEmpty()) return
        Toast.makeText(this, R.string.saving, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            var saved = 0
            for (att in docs) {
                val name = att.fileName.ifBlank { "file_${att.fileId.take(8)}" }
                val file = FileCache.getFile(att.fileId) ?: fileMediaGateway.download(att.fileId)
                if (file != null) {
                    val ok = withContext(Dispatchers.IO) {
                        FileSaveUtils.saveToDownloads(this@ChatActivity, file, name)
                    }
                    if (ok) saved++
                }
            }
            Toast.makeText(
                this@ChatActivity,
                if (saved > 0) getString(R.string.saved_to_downloads, saved) else getString(R.string.save_failed),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun showHistoryDates() {
        val zone = java.time.ZoneId.systemDefault()
        val dates = sortedMapOf<Long, Long>()
        for (row in messageAdapter.currentList) {
            if (row.type != MessageType.MESSAGE || row.messageId <= 0) continue
            // MaterialDatePicker represents local calendar days as midnight UTC.
            val day = java.time.Instant.ofEpochMilli(row.timestamp).atZone(zone).toLocalDate()
            dates.putIfAbsent(day.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli(), row.messageId)
        }
        if (dates.isEmpty()) return
        val constraints = CalendarConstraints.Builder()
            .setStart(dates.firstKey())
            .setEnd(dates.lastKey())
            .setOpenAt(dates.lastKey())
            .setValidator(LoadedDays(dates.keys.toLongArray()))
            .build()
        val picker = MaterialDatePicker.Builder.datePicker()
            .setTitleText(R.string.chat_history_dates)
            .setCalendarConstraints(constraints)
            .build()
        picker.addOnPositiveButtonClickListener { day ->
            dates[day]?.let { scrollToAndHighlightMessage(it) }
        }
        picker.show(supportFragmentManager, "historyDates")
    }

    private fun currentAppearance(): ChatAppearance {
        val store = AppearanceStore(this)
        return if (isRegularChat) store.forChat(CacheScope.from(globalParam)?.id, chatId) else store.style
    }

    private fun chooseChatColors() {
        val scope = CacheScope.from(globalParam)?.id ?: return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.appearance_colors)
            .setSingleChoiceItems(R.array.appearance_palettes, messageAdapter.appearance.palette.ordinal) { dialog, index ->
                val palette = ChatPalette.entries[index]
                AppearanceStore(this).setPalette(scope, chatId, palette)
                messageAdapter.appearance = messageAdapter.appearance.copy(palette = palette)
                messageAdapter.notifyItemRangeChanged(0, messageAdapter.itemCount)
                dialog.dismiss()
            }.show()
    }

    private fun showChatMenu(anchor: View) {
        val muteTitle = if (isChatMuted) getString(R.string.chat_menu_unmute) else getString(R.string.chat_menu_mute)
        val items = buildList {
            if (!voiceRecording.state.value.isActive) {
                add(M3ContextMenu.Item(CHAT_MENU_SEARCH, getString(R.string.search_title), R.drawable.icon_search))
            }
            add(M3ContextMenu.Item(
                id = CHAT_MENU_MUTE,
                title = muteTitle,
                icon = if (isChatMuted) R.drawable.icon_notifications else R.drawable.icon_mute_chat,
            ))
            if (isRegularChat && chatId.isNotBlank() && CacheScope.from(globalParam) != null) {
                add(M3ContextMenu.Item(CHAT_MENU_COLORS, getString(R.string.appearance_colors), R.drawable.icon_personalization))
            }
            if (messageAdapter.currentList.any { it.type == MessageType.DATE_SEPARATOR }) {
                add(M3ContextMenu.Item(CHAT_MENU_DATE, getString(R.string.chat_history_dates), R.drawable.icon_history))
            }
            if (canStartEncryptedChat()) {
                add(M3ContextMenu.Item(CHAT_MENU_PRIVATE_CHAT, getString(R.string.create_chat_private), R.drawable.ic_key))
                if (globalParam.secretChatsEnabled) {
                    add(M3ContextMenu.Item(CHAT_MENU_SECRET_CHAT, getString(R.string.create_chat_secret), R.drawable.icon_security))
                }
            }
        }
        M3ContextMenu.show(
            anchor = anchor,
            items = items,
            alignEnd = true,
            onItemSelected = { item ->
                when (item.id) {
                    CHAT_MENU_SEARCH -> openChatSearch()
                    CHAT_MENU_COLORS -> chooseChatColors()
                    CHAT_MENU_MUTE -> toggleChatMute()
                    CHAT_MENU_DATE -> showHistoryDates()
                    CHAT_MENU_PRIVATE_CHAT -> NewEncryptedChatActivity.start(this, NewPrivateChatActivity::class.java, otherUserId)
                    CHAT_MENU_SECRET_CHAT -> NewEncryptedChatActivity.start(this, NewSecretChatActivity::class.java, otherUserId)
                }
            },
        )
    }

    /** Только обычный личный чат: не группа, не «Избранное», не бот и не ограниченный аккаунт. */
    private fun canStartEncryptedChat(): Boolean =
        intent.getIntExtra(EXTRA_CHAT_KIND, KIND_REGULAR) == KIND_REGULAR &&
            !isGroupChat && !isSavedMessages &&
            NewEncryptedChatActivity.canStartWith(otherUserId, peerIsBot, peerAccountStatus == AccountStatus.ACTIVE)

    private fun toggleChatMute() {
        val newMuted = !viewModel.state.value.isChatMuted
        lifecycleScope.launch {
            val result = userSettingsGateway.setChatMuted(chatId, newMuted)
            if (result.isSuccess) {
                viewModel.dispatch(ChatIntent.SetMuted(newMuted))
                isChatMuted = newMuted
                globalParam.setChatMutedLocal(chatId, newMuted)
                val msg = if (newMuted) getString(R.string.chat_muted) else getString(R.string.chat_unmuted)
                android.widget.Toast.makeText(this@ChatActivity, msg, android.widget.Toast.LENGTH_SHORT).show()
            } else {
                android.widget.Toast.makeText(this@ChatActivity, getString(R.string.chat_mute_error), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Записывает онлайн-статус, не давая индикатору набора текста быть перезаписанным:
     * пока хотя бы один собеседник печатает — onlineStatusTextView остаётся отведён под typing-текст.
     */
    private fun applyOnlineStatus(text: CharSequence, indicatorVisible: Boolean) {
        lastStatusText = text
        lastIndicatorVisible = indicatorVisible
        binding.onlineIndicator.visibility = if (indicatorVisible) View.VISIBLE else View.GONE
        if (renderedTypingUserIds.isEmpty()) {
            binding.onlineStatusTextView.text = text
        }
    }

    /** Renders the immutable presence snapshot; subscriptions and polling stay in ChatViewModel. */
    private fun renderPresenceState(presence: PresenceState) {
        if (!isGroupChat && peerAccountStatus != AccountStatus.ACTIVE) {
            binding.onlineStatusTextView.visibility = View.GONE
            binding.onlineIndicator.visibility = View.GONE
            return
        }
        if (isGroupChat || isSavedMessages) {
            if (presence.typingUserIds.isEmpty()) {
                binding.onlineStatusTextView.visibility = View.GONE
            }
            return
        }
        val isOnline = otherUserId > 0L && otherUserId in presence.onlineUserIds
        val statusText = if (isOnline) {
            getString(R.string.profile_online)
        } else {
            val lastSeen = presence.lastSeenEpochMillisByUser[otherUserId]
            if (lastSeen != null && lastSeen > 0L) {
                OnlineTimeFormatter.formatLastSeen(this, lastSeen)
            } else {
                getString(R.string.status_recently_seen)
            }
        }
        applyOnlineStatus(statusText, isOnline)
    }

    /**
     * Возвращает true если RecyclerView прокручен до самого низа
     * (последнее сообщение полностью видно или мы у нижней границы).
     */
    private fun isRecyclerViewAtBottom(): Boolean {
        val layoutManager = binding.messagesRecyclerView.layoutManager as? LinearLayoutManager ?: return true
        val lastVisible = layoutManager.findLastCompletelyVisibleItemPosition()
        val total = layoutManager.itemCount
        return total == 0 || lastVisible >= total - 1
    }

    // ═══════════════════════════════════════════════════════════════
    // Закреплённые сообщения
    // ═══════════════════════════════════════════════════════════════

    private fun setupPinnedBar() {
        binding.pinnedMessageBar.setOnClickListener {
            val first = viewModel.state.value.firstPinnedMessageId
            if (first > 0L) scrollToMessageId(first)
        }
        binding.pinnedListButton.setOnClickListener {
            val intent = Intent(this, PinnedMessagesActivity::class.java)
                .putExtra(PinnedMessagesActivity.EXTRA_CHAT_ID, chatId)
                .putExtra(EXTRA_CHAT_TITLE, chatTitle)
                .putExtra(EXTRA_IS_GROUP_CHAT, isGroupChat)
                .putExtra(EXTRA_OTHER_USER_ID, otherUserId)
            pinnedListLauncher.launch(intent)
        }
    }

    private val pinnedListLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val targetId = result.data?.getLongExtra(PinnedMessagesActivity.RESULT_SCROLL_TO_MESSAGE_ID, 0L) ?: 0L
            if (targetId > 0L) scrollToMessageId(targetId)
        }
    }

    private val mediaViewerLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        MediaViewerActivity.messageIdFrom(result)?.let { scrollToMessageId(it) }
    }

    private fun updatePinnedBar(pinnedCount: Int, pinnedPreview: String) {
        if (pinnedCount <= 0) {
            binding.pinnedMessageBar.visibility = View.GONE
            return
        }
        binding.pinnedMessageBar.visibility = View.VISIBLE
        binding.pinnedTitle.text = if (pinnedCount > 1) {
            getString(R.string.pinned_message_count, pinnedCount)
        } else {
            getString(R.string.pinned_message)
        }
        binding.pinnedPreview.text = if (pinnedPreview.isBlank()) getString(R.string.attachment_preview) else pinnedPreview
    }

    private fun scrollToMessageId(messageId: Long, quote: barkfluff.shared.Shared.ReplyQuote? = null) {
        viewModel.dispatch(ChatIntent.NavigateToMessage(messageId, quote = quote))
    }

    /** Returns true while navigation owns scrolling, including a pending adapter diff. */
    private fun applyMessageNavigation(listIsCommitted: Boolean): Boolean {
        val target = viewModel.state.value.timeline.target ?: return false
        val index = viewModel.targetPositionIn(messageAdapter.currentList.map { it.messageId }, listIsCommitted) ?: return true
        val recycler = binding.messagesRecyclerView
        val version = committedItemsVersion
        recycler.stopScroll()
        (recycler.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, target.offsetPx ?: (recycler.height / 3))
        recycler.doOnNextLayout {
            if (version != committedItemsVersion || committedItemsVersion != submittedItemsVersion || viewModel.state.value.timeline.target != target) return@doOnNextLayout
            val position = messageAdapter.currentList.indexOfFirst { it.type == MessageType.MESSAGE && it.messageId == target.messageId }
            if (position >= 0) {
                if (target.offsetPx == null) highlightMessageAt(position, target.quote)
                viewModel.dispatch(ChatIntent.MessageNavigationHandled(target.requestId))
                scheduleVisibilityCheck()
                intent.removeExtra(EXTRA_TARGET_MESSAGE_ID)
            }
        }
        return true
    }

    /** Прокручивает к хвосту, который запросил возврат из поиска. */
    private fun applyLatestNavigation(listIsCommitted: Boolean): Boolean {
        if (!viewModel.state.value.timeline.scrollToLatest) return false
        if (!listIsCommitted) return true
        val last = messageAdapter.itemCount - 1
        if (last >= 0) {
            binding.messagesRecyclerView.stopScroll()
            binding.messagesRecyclerView.scrollToPosition(last)
        }
        viewModel.dispatch(ChatIntent.LatestNavigationHandled)
        return true
    }

    // ─── Поиск внутри чата ────────────────────────────────────────────────────

    private fun setupChatSearch() {
        chatSearchBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = closeChatSearch(restorePosition = true)
        }
        // Раньше callback выделения и панелей: они закрываются первыми.
        onBackPressedDispatcher.addCallback(this, chatSearchBackCallback)
        messageSearch.restoreChat(chatId)
        chatSearchController = InChatSearchController(
            activity = this,
            top = binding.chatSearchTop,
            bottom = binding.chatSearchBottom,
            search = messageSearch,
            loadAuthors = ::loadSearchAuthors,
            onClose = { closeChatSearch(restorePosition = true) },
        )
        lifecycleScope.launch { messageSearch.uiState.collect { renderChatSearch() } }
        lifecycleScope.launch {
            messageSearch.chatTargets.collect {
                viewModel.dispatch(ChatIntent.NavigateToMessage(it.messageId, it.fromLocalCache))
            }
        }
    }

    private fun openChatSearch() {
        if (isChatSearchOpen || voiceRecording.state.value.isActive) return
        val origin = captureSearchOrigin()
        pendingSearchReturn = null
        exitSelectionMode()
        isTransitioningToStickers = false
        if (inputPanelState == InputPanelState.STICKER_PANEL) hideStickerPanel()
        scrollToBottomJob?.cancel()
        binding.messagesRecyclerView.stopScroll()
        isReturnToQuoteHiddenBySearch = binding.returnToQuote.visibility == View.VISIBLE
        messageSearch.openChat(chatId, origin)
        renderChatSearch()
        chatSearchController.focusInput()
    }

    private fun closeChatSearch(restorePosition: Boolean) {
        if (!isChatSearchOpen) return
        val origin = messageSearch.closeChat()
        renderChatSearch()
        val isKeyboardVisible =
            ViewCompat.getRootWindowInsets(binding.chatRootLayout)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (!restorePosition) {
            // Открытая клавиатура переходит к композеру без нового события трекера.
            if (isKeyboardVisible) inputPanelState = InputPanelState.KEYBOARD
            return
        }
        if (isReturnToQuoteHiddenBySearch) binding.returnToQuote.visibility = View.VISIBLE
        pendingSearchReturn = ChatIntent.RestorePosition(origin.messageId, origin.offsetPx, origin.latestMessageId)
        if (isKeyboardVisible) {
            WindowInsetsControllerCompat(window, binding.chatRootLayout).hide(WindowInsetsCompat.Type.ime())
        } else completeSearchReturn()
    }

    private fun completeSearchReturn() {
        val position = pendingSearchReturn ?: return
        pendingSearchReturn = null
        val recycler = binding.messagesRecyclerView
        // Сначала лента пересчитывает нижний отступ и только затем встаёт на прежнее место.
        recycler.requestLayout()
        recycler.doOnNextLayout { recycler.post { viewModel.dispatch(position) } }
    }

    private fun captureSearchOrigin(): com.barkfluff.client.search.ChatSearchOrigin {
        val recycler = binding.messagesRecyclerView
        val layoutManager = recycler.layoutManager as LinearLayoutManager
        val rows = messageAdapter.currentList
        fun isConfirmed(item: MessageItem) = item.type == MessageType.MESSAGE && item.messageId > 0L
        val latest = com.barkfluff.client.search.ChatSearchOrigin(
            latestMessageId = rows.lastOrNull(::isConfirmed)?.messageId ?: 0L,
        )
        if (!recycler.canScrollVertically(1) && viewModel.isLatestLoaded) return latest
        val anchor = (layoutManager.findFirstVisibleItemPosition()..layoutManager.findLastVisibleItemPosition())
            .firstOrNull { rows.getOrNull(it)?.let(::isConfirmed) == true } ?: return latest
        return latest.copy(
            messageId = rows[anchor].messageId,
            // С учётом отступов ItemDecoration: от этой границы отсчитывает scrollToPositionWithOffset.
            offsetPx = (layoutManager.findViewByPosition(anchor)?.let(layoutManager::getDecoratedTop) ?: 0) - recycler.paddingTop,
        )
    }

    private fun renderChatSearch() {
        val isOpen = isChatSearchOpen
        val state = messageSearch.uiState.value
        chatSearchBackCallback.isEnabled = isOpen
        messageAdapter.searchQuery = if (isOpen) state.query.trim() else ""
        refreshHeaderVisibility()
        refreshComposerVisibility()
        binding.chatSearchBottom.root.visibility = if (isOpen) View.VISIBLE else View.GONE
        if (isOpen) {
            binding.returnToQuote.visibility = View.GONE
            chatSearchController.render(state, isGroupChat)
        }
    }

    private fun refreshHeaderVisibility() {
        val isSelecting = viewModel.state.value.selection.isActive
        // INVISIBLE, не GONE: к высоте шапки привязаны другие панели.
        binding.chatHeaderBar.visibility = if (isSelecting || isChatSearchOpen) View.INVISIBLE else View.VISIBLE
        binding.chatSearchTop.root.visibility = if (isChatSearchOpen && !isSelecting) View.VISIBLE else View.GONE
    }

    /** Видимость композера обычного чата по текущему состоянию: поиск и ограниченный аккаунт важнее остального. */
    private fun refreshComposerVisibility() {
        if (!isRegularChat) return
        fun visibleIf(condition: Boolean) = if (condition) View.VISIBLE else View.GONE
        val state = viewModel.state.value
        val isRestricted = !isGroupChat && peerAccountStatus != AccountStatus.ACTIVE
        val isRecording = voiceRecording.state.value.isActive
        val isSearching = isChatSearchOpen
        val canCompose = !isRestricted && !isSearching
        binding.inputBar.visibility = when {
            isRestricted -> View.GONE
            isSearching || isRecording -> View.INVISIBLE
            else -> View.VISIBLE
        }
        binding.sendButton.visibility = when {
            isRestricted -> View.GONE
            isSearching -> View.INVISIBLE
            else -> View.VISIBLE
        }
        binding.voiceRecordBar.visibility = visibleIf(canCompose && isRecording)
        binding.replyPreviewBar.visibility = visibleIf(canCompose && state.pendingReply != null)
        binding.editPreviewBar.visibility = visibleIf(canCompose && state.pendingEdit != null)
        binding.attachmentPreviewBar.visibility = visibleIf(canCompose &&
            (state.composer.attachmentPaths.isNotEmpty() || state.composer.voiceSourcePath != null))
        binding.readOnlyNotice.visibility = visibleIf(isRestricted && !isSearching)
    }

    private suspend fun loadSearchAuthors(): List<com.barkfluff.client.domain.model.MessageSearchAuthor> {
        val me = com.barkfluff.client.domain.model.MessageSearchAuthor(
            userId = currentUserId,
            name = getString(R.string.search_author_me),
        )
        val isOnline = (application as BarkFluffApplication).networkAvailability.value != NetworkAvailability.NONE
        val members = if (!isOnline) null else kotlinx.coroutines.withTimeoutOrNull(AUTHORS_TIMEOUT_MS) {
            chatDirectoryGateway.members(chatId).getOrNull()
        }
        val others = members?.map {
            com.barkfluff.client.domain.model.MessageSearchAuthor(
                it.userId, it.userUuid,
                groupMemberInfoCache[it.userId]?.first?.takeIf { _ -> it.userId > 0L } ?: "${it.firstName} ${it.lastName}".trim(),
            )
        } ?: messageAdapter.currentList
            .filter { it.type == MessageType.MESSAGE && it.messageId > 0L && (it.senderId > 0L || it.senderUuid.isNotBlank()) }
            .map {
                com.barkfluff.client.domain.model.MessageSearchAuthor(
                    it.senderId, it.senderUuid,
                    groupMemberInfoCache[it.senderId]?.first?.takeIf { _ -> it.senderId > 0L } ?: it.senderName.orEmpty(),
                )
            }
        return (listOf(me) + others).distinctBy { it.key }
    }

    override fun onStart() {
        super.onStart()
        if (AppLockGate.isDeferredCreate(this)) return
        if (federatedScope != null && CacheScope.from(GlobalParam(this)) != federatedScope) {
            finish()
            return
        }
        voicePreview?.resumeUpdates()
        // При возврате из фона — подгружаем пропущенное и синхронизируем edit/delete
        // (токен, ожидание переподключения стримов и догрузка — в ChatViewModel).
        if (regularChatInitialized) {
            if (regularChatStarted) viewModel.dispatch(ChatIntent.StartCatchUp)
            regularChatStarted = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        if (federatedScope != null && CacheScope.from(GlobalParam(this)) != federatedScope) {
            finish()
            return
        }
        if (isFederatedFirstMessage) return
        gestures = MessageGestures.load(this)
        setupChatBackground()
        refreshChatBackgroundSettings()
        if (::messageAdapter.isInitialized) {
            val radius = globalParam.chatMessageCornerRadius
            val stickerSize = globalParam.chatStickerSizeDp
            val style = currentAppearance()
            if (!messageAdapter.appearance.sameMessageStyle(style) || messageAdapter.messageCornerRadiusDp != radius ||
                messageAdapter.stickerSizeDp != stickerSize) {
                if (isRegularChat && messageAdapter.appearance.avatar != style.avatar) loadChatAvatar()
                messageAdapter.appearance = style
                messageAdapter.messageCornerRadiusDp = radius
                messageAdapter.stickerSizeDp = stickerSize
                messageAdapter.notifyItemRangeChanged(0, messageAdapter.itemCount)
            } else {
                // AttachmentAutoDownloadViews rechecks visible files on RESUMED.
                messageAdapter.retryPendingStickers()
                if (isGroupChat) {
                    messageAdapter.notifyItemRangeChanged(0, messageAdapter.itemCount, MessageAdapter.PAYLOAD_SENDER_INFO)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (isRegularChat && !replacingChat && !AppLockGate.isDeferredCreate(this)) {
            // The app-lock saved-state callback must see the opening before it snapshots the bundle.
            outState.putBundle(KEY_OPENING, Bundle().apply {
                putString(EXTRA_CHAT_ID, chatId)
                putBoolean(EXTRA_OPENING_HANDLED, intent.getBooleanExtra(EXTRA_OPENING_HANDLED, false))
                putString(NotificationHelper.EXTRA_SCOPE_ID, intent.getStringExtra(NotificationHelper.EXTRA_SCOPE_ID))
                putLong(NotificationHelper.EXTRA_CARD_GENERATION, intent.getLongExtra(NotificationHelper.EXTRA_CARD_GENERATION, 0L))
                putLong(NotificationHelper.EXTRA_RECEIVED_CUTOFF, intent.getLongExtra(NotificationHelper.EXTRA_RECEIVED_CUTOFF, 0L))
                putString(NotificationHelper.EXTRA_EVENT_ID, intent.getStringExtra(NotificationHelper.EXTRA_EVENT_ID))
            })
        }
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) quickMediaPicker?.cancel()
        if (hasFocus) scheduleVisibilityCheck() else hideChat()
    }

    override fun onPause() {
        quickMediaPicker?.cancel()
        messageSwipe?.cancel()
        cancelPendingMenu()
        previousTap = null
        hideChat()
        super.onPause()
    }

    override fun onPostResume() {
        super.onPostResume()
        scheduleVisibilityCheck()
        if (AppLockGate.isDeferredCreate(this) || !::binding.isInitialized || !isRegularChat) return
        if (AppLockGate.hasPendingPickerResult(this) && !supportFragmentManager.isStateSaved &&
            supportFragmentManager.findFragmentByTag(IMAGE_PICKER_TAG) == null) {
            pickImages()
        }
    }

    private fun refreshChatBackgroundSettings() {
        if (isFederatedFirstMessage) return
        if ((application as BarkFluffApplication).networkAvailability.value == NetworkAvailability.NONE) return
        lifecycleScope.launch {
            userSettingsGateway.syncedChatBackgrounds().onSuccess { settings ->
                globalParam.applyChatBackgroundSettings(
                    settings.globalChatBackgroundFileId,
                    settings.chatBackgroundFileIds
                )
                setupChatBackground()
            }
        }
    }

    override fun onStop() {
        if (AppLockGate.isDeferredCreate(this)) {
            super.onStop()
            return
        }
        if (!isFederatedFirstMessage) {
            scheduleDraftSave(immediate = true)
            voiceRecording.cancel()
            audioPlayback.setRecordingActive(false)
            voicePreview?.pause()
            stopTypingHeartbeat(sendCancel = true)
        }
        if (messageActionsOverlay.isShowing) messageActionsOverlay.dismiss(animate = false)
        super.onStop()
    }

    override fun onDestroy() {
        hideChat()
        messageSounds?.release()
        messageSounds = null
        if (AppLockGate.isDeferredCreate(this)) {
            super.onDestroy()
            return
        }
        if (chatOpenTracePending && !chatOpenTraceEnded) {
            PerfTrace.endChatOpen()
            chatOpenTraceEnded = true
        }
        selectionGestureController?.let { controller ->
            binding.messagesRecyclerView.removeOnItemTouchListener(controller)
            controller.dispose()
        }
        selectionGestureController = null
        binding.messagesRecyclerView.removeOnItemTouchListener(textSelection)
        textSelection.clear()
        binding.messagesRecyclerView.adapter = null
        super.onDestroy()
        if (!isFederatedFirstMessage) {
            stopTypingHeartbeat(sendCancel = true)
        }
        sendButtonMorphAnimator?.cancel()
        voiceTimerJob?.cancel()
        voiceDotAnimator?.cancel()
        voicePreview?.release()
    }
}


/** The caller checks window and RecyclerView visibility before inspecting individual rows. */
internal fun RecyclerView.visibleChatMessageIds(opening: ChatOpening, messageIdAt: (Int) -> Long?): List<Long> {
    val manager = layoutManager as? LinearLayoutManager ?: return emptyList()
    return visibleMessageIdsWithinViewport(
        opening.canRead(navigationPending = false),
        manager.findFirstVisibleItemPosition(),
        manager.findLastVisibleItemPosition(),
    ) { position ->
        val child = manager.findViewByPosition(position) ?: return@visibleMessageIdsWithinViewport null
        if (child.visibility != View.VISIBLE || child.bottom <= paddingTop ||
            child.top >= height - paddingBottom) return@visibleMessageIdsWithinViewport null
        messageIdAt(position)
    }
}

private fun chatScreenAvailable(context: Context, scope: CacheScope): Boolean =
    context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
        context.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false &&
        CacheScope.from(GlobalParam(context)) == scope && !AppLockGate.isContentLocked(context)
