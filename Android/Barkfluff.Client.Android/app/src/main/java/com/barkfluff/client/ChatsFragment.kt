package com.barkfluff.client

import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.graphics.Rect
import android.util.Log
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.ImageViewCompat
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.fragment.app.Fragment
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.barkfluff.client.adapter.ChatAdapter
import com.barkfluff.client.adapter.SecretChatListRow
import com.barkfluff.client.adapter.SecretChatRowKind
import com.barkfluff.client.adapter.ChatSkeletonAdapter
import com.barkfluff.client.adapter.FolderTabsAdapter
import com.barkfluff.client.chatlist.ArchivePullGesture
import com.barkfluff.client.chatlist.ChatListActions
import com.barkfluff.client.chatlist.ChatRowGestures
import com.barkfluff.client.chatlist.FolderUnderlineDecoration
import com.barkfluff.client.chatlist.chatUnreadBadgeCount
import com.barkfluff.client.chatlist.CHAT_SWIPE_EDGE_FRACTION
import com.barkfluff.client.chatlist.isArchiveRowExpanded
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.bft.BftProxyManager
import com.barkfluff.client.bft.BftProxyStatus
import com.barkfluff.client.bft.BftProxyViewState
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.databinding.FragmentChatsBinding
import com.barkfluff.client.databinding.PageChatListBinding
import com.barkfluff.client.utils.applySpringOverscroll
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.AccountStatus
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.drafts.FederatedFirstMessageDraftRepository
import com.barkfluff.client.perf.PerfTrace
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.accountRestrictionSessionMessage
import com.barkfluff.client.grpc.TokenValidity
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@AndroidEntryPoint
class ChatsFragment : Fragment() {

    private var _binding: FragmentChatsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: ChatsViewModel by viewModels()

    private lateinit var globalParam: GlobalParam
    @javax.inject.Inject
    lateinit var fileMediaGateway: FileMediaGateway
    @javax.inject.Inject
    lateinit var federatedFirstMessageDraftRepository: FederatedFirstMessageDraftRepository
    private lateinit var chatListActions: ChatListActions
    private val archiveLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val chatId = result.data?.getStringExtra(ArchiveActivity.EXTRA_OPEN_CHAT_ID) ?: return@registerForActivityResult
        viewModel.chatById(chatId)?.let { onChatClicked(it) }
    }
    private lateinit var foldersAdapter: FolderTabsAdapter
    private lateinit var skeletonAdapter: ChatSkeletonAdapter
    private lateinit var chatPagesAdapter: RecyclerView.Adapter<ChatPageHolder>
    /** Страницы списка по порядку ViewPager2: null — «Все», далее папки. */
    private var pageKeys: List<String?> = listOf(null)
    /** Адаптер чатов каждой страницы: список папки хранится отдельно, пока страница не показана. */
    private val pageAdapters = mutableMapOf<String?, ChatAdapter>()
    private val submittedPages = mutableMapOf<String?, List<ChatAdapter.ChatDisplayItem>>()
    private val pagePool = RecyclerView.RecycledViewPool()
    private var skeletonShown = true
    private var subtitleHideJob: Job? = null
    private var federatedChatOpenJob: Job? = null
    private var lastHeaderSubtitle: String? = null
    private var bftProxyState: BftProxyViewState? = null
    private var titleAnimationGeneration = 0
    private var initialScrollPending = true

    // Сворачивание шапки по направлению прокрутки
    private var headerCollapsed = false
    private var headerExpandedHeight = 0
    private var headerAnimator: ValueAnimator? = null
    private var searchAnimator: ValueAnimator? = null

    // Строка «Архив»: высоту ведёт вытягивание жестом, доводка после отпускания — пружиной
    private var archiveRowPx = 0f
    private var archiveRowFullCachePx = 0f
    private var archiveAnimator: SpringAnimation? = null

    private val foldersSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        // По возвращении из настроек папок — перезагрузить
        viewModel.loadChats()
    }

    companion object {
        private const val TAG = "ChatsFragment"
        private const val TITLE_FADE_OUT_DURATION_MS = 90L
        private const val TITLE_FADE_IN_DURATION_MS = 160L
        private const val HEADER_COLLAPSE_DURATION_MS = 360L
        private const val SEARCH_RESIZE_DURATION_MS = 300L
        private const val SEARCH_HEIGHT_EXPANDED_DP = 52
        private const val SEARCH_HEIGHT_COLLAPSED_DP = 48
        /** Порог прокрутки, ниже которого шапка не сворачивается (как в макете). */
        private const val HEADER_COLLAPSE_TRIGGER_DP = 20
        /** Минимальный шаг прокрутки, меняющий состояние шапки. */
        private const val HEADER_SCROLL_THRESHOLD_DP = 6
        /** Предел системного жеста «назад» по вертикали на каждый край, dp: больше система не отдаст приложению. */
        private const val SYSTEM_GESTURE_EXCLUSION_DP = 200
        const val MAIN_UNREAD_RESULT_KEY = "main_chats_unread"
        const val MAIN_UNREAD_COUNT = "count"
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentChatsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        globalParam = GlobalParam(requireContext())
        initialScrollPending = true

        binding.userAvatarButton.setOnClickListener {
            startActivity(UserProfileActivity.createIntent(
                context = requireContext(),
                chatId = "",
                otherUserId = globalParam.userId,
                isGroupChat = false,
                chatTitle = "${globalParam.firstName} ${globalParam.lastName}".trim(),
                chatAvatarFileId = globalParam.pictureFileId.ifBlank { globalParam.picturePreviewFileId }.ifBlank { null },
            ))
        }
        val proxyManager = BftProxyManager.get(requireContext().applicationContext)
        bftProxyState = proxyManager.state.value
        binding.proxyButton.setOnClickListener {
            startActivity(Intent(requireContext(), ProxySettingsActivity::class.java))
        }
        setupToolbar()
        renderProxyState(proxyManager.state.value)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                proxyManager.state.collect { state -> renderProxyState(state) }
            }
        }
        setupChatList()
        setupFolderTabs()
        setupSearchButton()
        miniPlayerHost.attachSlot(requireActivity(), binding.chatsMiniPlayerSlot)
        miniPlayerHost.setSlotActive(requireActivity(), binding.chatsMiniPlayerSlot, !isHidden)
        showSkeleton()

        loadUserAvatar()
        observeViewModel()
        viewModel.initialize()
    }

    /**
     * Рендер состояния ChatsViewModel: список чатов, папки, сабтитул шапки, скелетон/empty-state.
     */
    private fun observeViewModel() {
        val app = requireActivity().application as BarkFluffApplication
        viewLifecycleOwner.lifecycleScope.launch {
            app.networkAvailability.collect { updateOfflineBanner() }
        }
        val outgoingScopeId = CacheScope.from(globalParam)?.id
        if (outgoingScopeId == null) {
            binding.outgoingMessagesButton.visibility = View.GONE
        } else {
            viewLifecycleOwner.lifecycleScope.launch {
                combine(
                    app.networkAvailability,
                    viewModel.uiState,
                    app.outgoingMessageQueue.observeAll(outgoingScopeId),
                ) { networkAvailability, state, outgoing ->
                    val failures = outgoing.filter { it.state == com.barkfluff.client.cache.OutgoingMessageState.FAILED }
                        .mapTo(mutableSetOf()) { it.chatId }
                    failures to shouldShowOutgoingMessagesButton(
                        networkAvailability = networkAvailability,
                        syncStatus = state.syncStatus,
                        outgoingCount = outgoing.size,
                        hasFailures = failures.isNotEmpty(),
                    )
                }.distinctUntilChanged().collect { (failures, visible) ->
                    if (failedChatIds != failures) {
                        failedChatIds = failures
                        if (!skeletonShown) renderChatPages(viewModel.uiState.value)
                    }
                    binding.outgoingMessagesButton.visibility = if (visible) View.VISIBLE else View.GONE
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            var previousState: ChatsUiState? = null
            viewModel.uiState.collect { state ->
                val prev = previousState

                val loading = !state.contentAvailable && state.syncStatus != ChatsSyncStatus.OFFLINE
                if (loading) showSkeleton() else renderChatPages(state)

                // Папки
                if (prev?.folders != state.folders || prev?.allChats != state.allChats ||
                    prev?.selectedFolderId != state.selectedFolderId
                ) {
                    renderFolderTabs()
                }

                // Сабтитул и счётчик непрочитанных
                if (prev == null ||
                    prev.syncStatus != state.syncStatus ||
                    prev.isRealtimeReconnecting != state.isRealtimeReconnecting ||
                    prev.unreadCount != state.unreadCount
                ) {
                    updateHeaderSubtitle()
                    publishMainUnread(state.unreadCount)
                }

                binding.toolbarRetryButton.visibility =
                    if (state.syncStatus == ChatsSyncStatus.OFFLINE) View.VISIBLE else View.GONE
                updateOfflineBanner()
                renderArchiveRow(state)

                previousState = state
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewModel.events.collect { event ->
                when (event) {
                    ChatsEvent.NavigateToLogin -> navigateToLogin()
                    is ChatsEvent.SessionRejected -> exitRejectedSession(event.validity)
                    ChatsEvent.RefreshUserAvatar -> loadUserAvatar()
                    is ChatsEvent.ChatLoadError -> Snackbar.make(
                        binding.root,
                        getString(R.string.chat_load_error, event.message),
                        Snackbar.LENGTH_LONG
                    ).show()
                    is ChatsEvent.ChatArchived -> Snackbar.make(binding.root, R.string.chat_archived_notice, Snackbar.LENGTH_LONG)
                        .setAnchorView(requireActivity().findViewById<View>(R.id.floatingNavContainer))
                        .setAction(R.string.cd_undo) {
                            if (viewModel.chatById(event.chatId)?.archived == true) viewModel.setArchived(event.chatId, false)
                        }.show()
                    is ChatsEvent.ChatActionFailed -> Snackbar.make(
                        binding.root,
                        getString(event.messageRes),
                        Snackbar.LENGTH_LONG
                    ).show()
                    is ChatsEvent.OpenSecretChat -> startActivity(
                        ChatActivity.secretChatIntent(requireContext(), secretChatId = event.chatId)
                    )
                }
            }
        }
    }

    private fun updateOfflineBanner() {
        val app = requireActivity().application as BarkFluffApplication
        val offline = isChatsOffline(app.networkAvailability.value, viewModel.uiState.value.syncStatus)
        binding.offlineBanner.visibility = if (offline) View.VISIBLE else View.GONE
    }

    fun showFolderPicker(): Boolean {
        val state = viewModel.uiState.value
        val folders = visibleFolders(state)
        if (folders.isEmpty()) {
            startActivity(Intent(requireContext(), ChatFoldersSettingsActivity::class.java))
            return true
        }
        val names = listOf(getString(R.string.all_chats)) + folders.map { it.folderName }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.chat_folders_settings_title)
            .setSingleChoiceItems(names.toTypedArray(), binding.chatPager.currentItem) { dialog, index ->
                val id = folders.getOrNull(index - 1)?.folderId
                pageKeys.indexOf(id).takeIf { it >= 0 }?.let { binding.chatPager.setCurrentItem(it, false) }
                dialog.dismiss()
            }.show()
        return true
    }

    private fun setupFolderTabs() {
        foldersAdapter = FolderTabsAdapter { folderId ->
            pageKeys.indexOf(folderId).takeIf { it >= 0 }?.let { binding.chatPager.setCurrentItem(it, true) }
        }
        binding.foldersRecyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            adapter = foldersAdapter
            addItemDecoration(FolderUnderlineDecoration(this))
        }
        binding.chatPager.registerOnPageChangeCallback(pageChangeCallback)
    }

    override fun onResume() {
        super.onResume()
        val appearance = AppearanceStore(requireContext()).style
        pageAdapters.values.forEach { it.refreshAppearance(appearance) }
        // Перерендерить сегмент папок с актуальным стилем вкладок
        if (_binding != null && ::foldersAdapter.isInitialized && viewModel.uiState.value.folders.isNotEmpty()) {
            if (!skeletonShown) renderChatPages(viewModel.uiState.value)
            renderFolderTabs()
        }
        val app = requireActivity().application as BarkFluffApplication
        if (app.cameFromBackground) {
            app.cameFromBackground = false
            // Перезагружаем список чатов при возврате из фона,
            // т.к. реалтайм-события в фоне не приходят
            viewModel.reloadFromBackground()
        }
    }

    private fun setupSearchButton() {
        binding.searchField.setOnClickListener {
            val intent = Intent(requireContext(), ChatSearchActivity::class.java)
            startActivity(intent)
        }
    }

    private fun setupToolbar() {
        updateHeaderSubtitle(animate = false)
        binding.headerCollapsible.doOnLayout {
            if (headerExpandedHeight == 0 && !headerCollapsed) headerExpandedHeight = it.height
        }
        binding.toolbarRetryButton.setOnClickListener {
            viewModel.retry()
        }
        binding.outgoingMessagesButton.setOnClickListener {
            startActivity(Intent(requireContext(), OutgoingMessagesActivity::class.java))
        }
    }

    private fun renderProxyState(state: BftProxyViewState) {
        bftProxyState = state
        if (_binding == null) return
        binding.proxyButton.visibility = if (state.enabled) View.VISIBLE else View.GONE
        binding.proxyButton.contentDescription = getString(
            R.string.bft_proxy_button_description,
            proxyStatusLabel(state)
        )
        val tint = when (state.status) {
            BftProxyStatus.CONNECTED -> ContextCompat.getColor(requireContext(), R.color.success)
            BftProxyStatus.NO_CONNECTION,
            BftProxyStatus.KEY_REJECTED,
            BftProxyStatus.SERVER_MISMATCH -> ContextCompat.getColor(requireContext(), R.color.error)
            BftProxyStatus.CONNECTING -> com.google.android.material.color.MaterialColors.getColor(
                binding.proxyButton,
                com.google.android.material.R.attr.colorOnSurfaceVariant
            )
            BftProxyStatus.DISABLED -> com.google.android.material.color.MaterialColors.getColor(
                binding.proxyButton,
                com.google.android.material.R.attr.colorOnSurfaceVariant
            )
        }
        ImageViewCompat.setImageTintList(binding.proxyButton, ColorStateList.valueOf(tint))
        updateHeaderSubtitle()
    }

    private fun proxyStatusLabel(state: BftProxyViewState): String = when (state.status) {
        BftProxyStatus.DISABLED -> getString(R.string.bft_proxy_status_disabled)
        BftProxyStatus.CONNECTING -> getString(R.string.bft_proxy_chat_connecting)
        BftProxyStatus.CONNECTED -> getString(
            R.string.bft_proxy_via_name,
            state.name?.takeIf { it.isNotBlank() } ?: getString(R.string.bft_proxy_name_unknown)
        )
        BftProxyStatus.NO_CONNECTION -> getString(R.string.bft_proxy_status_no_connection)
        BftProxyStatus.KEY_REJECTED -> getString(R.string.bft_proxy_key_rejected_summary)
        BftProxyStatus.SERVER_MISMATCH -> getString(R.string.bft_proxy_status_server_mismatch)
    }

    /**
     * Сабтитул показывает статус прокси вместе со статусом синхронизации или непрочитанными.
     */
    private fun updateHeaderSubtitle(animate: Boolean = true) {
        if (_binding == null) return
        val state = viewModel.uiState.value
        val updateSubtitle = when {
            state.isRealtimeReconnecting -> getString(R.string.connecting)
            state.syncStatus == ChatsSyncStatus.UPDATING -> getString(R.string.chats_sync_updating)
            else -> {
                val unread = state.unreadCount
                if (unread == 0) getString(R.string.chats_unread_none)
                else resources.getQuantityString(R.plurals.chats_unread_summary, unread, unread)
            }
        }
        val proxyState = bftProxyState?.takeIf { it.enabled }
        val subtitle = when {
            proxyState == null -> updateSubtitle
            // Проблему прокси ставим первой, чтобы её не обрезало многоточием.
            proxyState.status == BftProxyStatus.CONNECTED -> "$updateSubtitle · ${proxyStatusLabel(proxyState)}"
            else -> "${proxyStatusLabel(proxyState)} · $updateSubtitle"
        }

        if (lastHeaderSubtitle == subtitle) return
        lastHeaderSubtitle = subtitle
        subtitleHideJob?.cancel()
        val generation = ++titleAnimationGeneration

        binding.headerSubtitle.animate().cancel()
        if (!animate) {
            binding.headerSubtitle.alpha = 1f
            binding.headerSubtitle.translationY = 0f
            binding.headerSubtitle.text = subtitle
            scheduleSubtitleHide()
            return
        }

        val offset = 4 * resources.displayMetrics.density
        binding.headerSubtitle.animate()
            .alpha(0f)
            .translationY(-offset)
            .setDuration(TITLE_FADE_OUT_DURATION_MS)
            .withEndAction {
                if (_binding == null || generation != titleAnimationGeneration) return@withEndAction
                binding.headerSubtitle.text = subtitle
                binding.headerSubtitle.visibility = View.VISIBLE
                binding.headerSubtitle.translationY = offset
                binding.headerSubtitle.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(TITLE_FADE_IN_DURATION_MS)
                    .withEndAction {
                        if (_binding != null && generation == titleAnimationGeneration) {
                            scheduleSubtitleHide()
                        }
                    }
                    .start()
            }
            .start()
    }

    private fun scheduleSubtitleHide() {
        binding.headerSubtitle.visibility = View.VISIBLE
        subtitleHideJob?.cancel()
        subtitleHideJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(3_000L)
            _binding?.headerSubtitle?.visibility = View.INVISIBLE
        }
    }

    /**
     * Прокрутка вниз сворачивает крупный заголовок и сжимает поле поиска, прокрутка вверх — возвращает.
     */
    private fun updateHeaderCollapse(recyclerView: RecyclerView, dy: Int) {
        val density = resources.displayMetrics.density
        val threshold = HEADER_SCROLL_THRESHOLD_DP * density
        when {
            dy > threshold && recyclerView.computeVerticalScrollOffset() > HEADER_COLLAPSE_TRIGGER_DP * density ->
                setHeaderCollapsed(true)
            dy < -threshold -> setHeaderCollapsed(false)
        }
    }

    private fun setHeaderCollapsed(collapsed: Boolean) {
        if (headerCollapsed == collapsed || _binding == null) return
        val header = binding.headerCollapsible
        if (headerExpandedHeight == 0) {
            headerExpandedHeight = header.height
            if (headerExpandedHeight == 0) return
        }
        headerCollapsed = collapsed

        val target = if (collapsed) 0 else headerExpandedHeight
        headerAnimator?.cancel()
        headerAnimator = ValueAnimator.ofInt(header.height, target).apply {
            duration = HEADER_COLLAPSE_DURATION_MS
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animator ->
                if (_binding == null) return@addUpdateListener
                val value = animator.animatedValue as Int
                header.updateLayoutParams { height = value }
                header.alpha = value.toFloat() / headerExpandedHeight
            }
            doOnEnd {
                if (_binding == null || collapsed) return@doOnEnd
                header.updateLayoutParams { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            }
            start()
        }

        val searchField = binding.searchField
        val searchTarget = ((if (collapsed) SEARCH_HEIGHT_COLLAPSED_DP else SEARCH_HEIGHT_EXPANDED_DP) *
            resources.displayMetrics.density).toInt()
        searchAnimator?.cancel()
        searchAnimator = ValueAnimator.ofInt(searchField.height, searchTarget).apply {
            duration = SEARCH_RESIZE_DURATION_MS
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animator ->
                if (_binding == null) return@addUpdateListener
                searchField.updateLayoutParams { height = animator.animatedValue as Int }
            }
            start()
        }
    }

    private fun loadUserAvatar() {
        val fullName = "${globalParam.firstName} ${globalParam.lastName}".trim()
        val avatarFileId = globalParam.pictureFileId
        val avatarPreviewFileId = globalParam.picturePreviewFileId

        Log.d(TAG, "loadUserAvatar: fullName='$fullName', avatarFileId='$avatarFileId', avatarPreviewFileId='$avatarPreviewFileId', userId=${globalParam.userId}")

        // Пробуем загрузить из URL напрямую если он есть
        val urlToUse = globalParam.profilePictureUrl.ifBlank { globalParam.picturePreviewUrl }

        if (urlToUse.isNotBlank()) {
            Log.d(TAG, "loadUserAvatar: Loading from URL")
            // Сначала показываем placeholder пока изображение загружается
            AvatarLoader.showPlaceholder(binding.userAvatarPlaceholder, fullName.ifBlank { globalParam.userName }, globalParam.userId)
            binding.userAvatar.visibility = View.GONE
            
            AvatarLoader.load(
                imageView = binding.userAvatar,
                placeholderView = binding.userAvatarPlaceholder,
                avatarUrl = urlToUse,
                displayName = fullName.ifBlank { globalParam.userName },
                userId = globalParam.userId
            )
            return
        }

        val useFileId = avatarFileId.ifBlank { avatarPreviewFileId }

        if (useFileId.isBlank()) {
            Log.d(TAG, "loadUserAvatar: No fileId, showing placeholder")
            AvatarLoader.showPlaceholder(binding.userAvatarPlaceholder, fullName.ifBlank { globalParam.userName }, globalParam.userId)
            binding.userAvatar.visibility = View.GONE
            return
        }

        // Сначала показываем placeholder пока изображение загружается
        AvatarLoader.showPlaceholder(binding.userAvatarPlaceholder, fullName.ifBlank { globalParam.userName }, globalParam.userId)
        binding.userAvatar.visibility = View.GONE
        
        AvatarLoader.loadByFileId(
            imageView = binding.userAvatar,
            placeholderView = binding.userAvatarPlaceholder,
            fileId = useFileId,
            displayName = fullName.ifBlank { globalParam.userName },
            userId = globalParam.userId,
            size = 64
        ) {
            val result = fileMediaGateway.downloadUrl(useFileId)
            if (result.isSuccess) result.getOrNull() else null
        }
    }

    private fun setupChatList() {
        chatListActions = ChatListActions(requireContext(), childFragmentManager, viewLifecycleOwner, viewModel, ::onChatClicked)
        skeletonAdapter = ChatSkeletonAdapter()
        chatPagesAdapter = object : RecyclerView.Adapter<ChatPageHolder>() {
            init {
                setHasStableIds(true)
            }

            override fun getItemCount(): Int = pageKeys.size

            override fun getItemId(position: Int): Long = pageKeys[position]?.let { it.hashCode().toLong() + 1L } ?: 0L

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChatPageHolder = createChatPage(parent)

            override fun onBindViewHolder(holder: ChatPageHolder, position: Int) {
                holder.key = pageKeys[position]
                holder.recycler.adapter = pageRecyclerAdapter(holder.key)
                updatePageEmptyState(holder)
            }
        }
        binding.chatPager.apply {
            offscreenPageLimit = 1
            adapter = chatPagesAdapter
        }
        binding.chatPager.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> excludeRowSwipeEdges(view) }
        binding.archiveCard.setOnClickListener {
            archiveLauncher.launch(Intent(requireContext(), ArchiveActivity::class.java))
        }
    }

    /** Адаптер строк страницы: скелетон, пока список грузится, иначе чаты папки. */
    private fun pageRecyclerAdapter(key: String?): RecyclerView.Adapter<*> =
        if (skeletonShown) skeletonAdapter else pageAdapters.getOrPut(key) { createChatAdapter() }

    private fun createChatAdapter(): ChatAdapter = ChatAdapter({ chat ->
        onChatClicked(chat)
    }, { fileId ->
        Log.d(TAG, "setupChatList: Requesting URL for fileId=$fileId")
        val result = fileMediaGateway.downloadUrl(fileId)
        if (result.isSuccess) {
            val url = result.getOrNull()
            Log.d(TAG, "setupChatList: Got URL for fileId=$fileId")
            url
        } else {
            Log.e(TAG, "setupChatList: Failed to get URL for fileId=$fileId, error=${result.exceptionOrNull()?.message}")
            null
        }
    }, onChatLongClick = { chat -> chatListActions.showMenu(chat) },
        onSecretRowClick = ::onSecretRowClicked,
        onSecretAccept = viewModel::acceptSecretInvite,
        onSecretReject = viewModel::rejectSecretInvite,
        onSecretCancel = ::confirmCancelSecretInvite,
        onChatPreview = { chat -> chatListActions.showPreview(chat) },
    ).apply {
        currentUserId = globalParam.userId
    }

    /** Принятый секретный чат открывается; приглашения и ожидающие чаты действий по строке не имеют. */
    private fun onSecretRowClicked(row: SecretChatListRow) {
        if (row.kind != SecretChatRowKind.ACCEPTED) return
        startActivity(ChatActivity.secretChatIntent(requireContext(), secretChatId = row.chatId))
    }

    private fun confirmCancelSecretInvite(row: SecretChatListRow) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.secret_invite_cancel_title)
            .setMessage(R.string.secret_invite_cancel_message)
            .setPositiveButton(R.string.secret_invite_cancel_confirm) { _, _ -> viewModel.cancelOutgoingSecretChat(row) }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    /** Страница: свой RecyclerView, общий пул строк, жесты строки и вытягивание архива у верха «Все». */
    private fun createChatPage(parent: ViewGroup): ChatPageHolder {
        val context = parent.context
        val density = resources.displayMetrics.density
        val page = PageChatListBinding.inflate(LayoutInflater.from(context), parent, false)
        val recycler = page.recycler.apply {
            layoutManager = LinearLayoutManager(context)
            setRecycledViewPool(pagePool)
            clipToPadding = false
            applySpringOverscroll()
            setPadding((8 * density).toInt(), (2 * density).toInt(), (8 * density).toInt(), (16 * density).toInt())
        }
        val holder = ChatPageHolder(page)
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                updateHeaderCollapse(rv, dy)
                if (dy != 0) hideArchiveRow()
                if (dy <= 0 || viewModel.uiState.value.isLoadingNextPage) return
                val state = viewModel.uiState.value
                if (state.allChats.size >= state.totalChatsCount) return
                val layoutManager = rv.layoutManager as? LinearLayoutManager ?: return
                val itemCount = rv.adapter?.itemCount ?: return
                if (layoutManager.findLastVisibleItemPosition() >= itemCount - 6) viewModel.loadNextPage()
            }
        })
        ChatRowGestures(
            recyclerView = recycler,
            chatAt = { position -> chatAtPosition(recycler, position) },
            isChatListStateSupported = { viewModel.chatListStateSupported },
            onSwipeAction = { chat, action -> chatListActions.onSwipe(chat, action) },
        )
        ArchivePullGesture(
            recyclerView = recycler,
            touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop,
            canPull = {
                holder.key == null && viewModel.uiState.value.let { it.selectedFolderId == null && it.archivedCount > 0 }
            },
            currentHeight = { archiveRowPx },
            fullHeight = ::archiveRowFullPx,
            onPull = ::pullArchiveRow,
            onRelease = ::settleArchiveRow,
        )
        return holder
    }

    /** Страницы, которые ViewPager2 сейчас создал: текущая и соседняя. */
    private fun boundPageHolders(): List<ChatPageHolder> {
        val inner = binding.chatPager.getChildAt(0) as? RecyclerView ?: return emptyList()
        return (0 until inner.childCount).mapNotNull { index ->
            inner.getChildViewHolder(inner.getChildAt(index)) as? ChatPageHolder
        }
    }

    /** Чат под позицией адаптера страницы; заглушка загрузки и спейсер жестам не доступны. */
    private fun chatAtPosition(recycler: RecyclerView, position: Int): ChatSummary? {
        val adapter = recycler.adapter as? ChatAdapter ?: return null
        if (position !in 0 until adapter.itemCount) return null
        val item = adapter.displayItemAt(position)
        return if (item.isFooter || item.secret != null) null else item.chatData
    }

    /** Страницы и списки из состояния ViewModel. Загрузка уже показана скелетоном, поэтому тут её нет. */
    private var failedChatIds = emptySet<String>()


    private fun visibleFolders(state: ChatsUiState) =
        if (globalParam.showEmptyFolders) state.folders
        else state.folders.filter { folder ->
            state.pageDisplayItems[folder.folderId].orEmpty().any { !it.isFooter }
        }

    private fun renderChatPages(state: ChatsUiState) {
        val keys: List<String?> = listOf(null) + visibleFolders(state).map { it.folderId }
        if (state.selectedFolderId !in keys) viewModel.selectFolder(null)
        if (keys != pageKeys) {
            pageKeys = keys
            pageAdapters.keys.retainAll(keys.toSet())
            submittedPages.keys.retainAll(keys.toSet())
            chatPagesAdapter.notifyDataSetChanged()
            renderFolderTabs()
        }
        if (skeletonShown) {
            skeletonShown = false
            boundPageHolders().forEach { holder -> holder.recycler.adapter = pageRecyclerAdapter(holder.key) }
        }
        keys.forEach { key ->
            val items = state.pageDisplayItems[key].orEmpty()
            submitPage(key, if (failedChatIds.isEmpty()) items else items.map {
                if (it.chatData.id in failedChatIds) it.copy(sendFailed = true) else it
            })
        }
        syncPagerTo(state.selectedFolderId)
        boundPageHolders().forEach(::updatePageEmptyState)
    }

    private fun submitPage(key: String?, items: List<ChatAdapter.ChatDisplayItem>) {
        if (submittedPages[key] == items) return
        submittedPages[key] = items
        val adapter = pageAdapters.getOrPut(key) { createChatAdapter() }
        val isCurrent = key == viewModel.uiState.value.selectedFolderId
        val recycler = boundPageHolders().firstOrNull { it.key == key }?.recycler
        val preserveTop = recycler != null && !recycler.canScrollVertically(-1)
        val hasRealChat = items.any { !it.isFooter }
        adapter.submitList(items) {
            if (preserveTop && isAdded && _binding != null) {
                (recycler?.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            }
            if (isCurrent && hasRealChat && isAdded && PerfTrace.markFirstChatDisplayed()) {
                PerfTrace.endAppToChats()
                requireActivity().reportFullyDrawn()
            }
        }
        if (isCurrent && initialScrollPending && items.isNotEmpty() && recycler != null) {
            initialScrollPending = false
            recycler.post {
                if (_binding == null || recycler.adapter !== adapter) return@post
                (recycler.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
            }
        }
    }

    /** Выбранная во ViewModel папка — текущая страница. Во время жеста страницу не трогаем. */
    private fun syncPagerTo(folderId: String?) {
        val pager = binding.chatPager
        val target = pageKeys.indexOf(folderId).coerceAtLeast(0)
        if (pager.scrollState == ViewPager2.SCROLL_STATE_IDLE && pager.currentItem != target) {
            pager.setCurrentItem(target, false)
        }
    }

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {
            if (_binding == null) return
            foldersAdapter.setIndicatorPosition(position + positionOffset)
            val nearest = if (positionOffset > 0.5f) position + 1 else position
            if (nearest in pageKeys.indices) foldersAdapter.updateSelection(pageKeys[nearest])
            // Полоса рисуется по вкладкам текущей и следующей страницы: они должны оставаться на экране.
            val next = if (positionOffset > 0f) position + 1 else position
            if (next in pageKeys.indices) revealFolderTabs(position, next)
            // Полоса перерисовывается без перекладки: invalidateItemDecorations() запускает layout на каждом кадре.
            binding.foldersRecyclerView.invalidate()
            if (positionOffsetPixels != 0) hideArchiveRow()
        }

        override fun onPageSelected(position: Int) {
            if (_binding == null) return
            viewModel.selectFolder(pageKeys.getOrNull(position))
            revealFolderTabs(position, position)
        }
    }

    /**
     * Прокручивает полосу вкладок, если вкладки [lo]…[hi] не видны целиком. Левая вкладка ставится к краю,
     * правая идёт за ней: при листании вперёд обе остаются на экране, а не только частично видимая.
     */
    private fun revealFolderTabs(lo: Int, hi: Int) {
        val layoutManager = binding.foldersRecyclerView.layoutManager as? LinearLayoutManager ?: return
        val firstFull = layoutManager.findFirstCompletelyVisibleItemPosition()
        val lastFull = layoutManager.findLastCompletelyVisibleItemPosition()
        if (lo >= firstFull && hi <= lastFull) return
        layoutManager.scrollToPositionWithOffset(minOf(lo, hi), 0)
    }

    /** Полосы у краёв, где свайпается строка, не отдаём системному жесту «назад» (верхние до 200dp списка). */
    private fun excludeRowSwipeEdges(view: View) {
        val height = minOf(view.height, (SYSTEM_GESTURE_EXCLUSION_DP * resources.displayMetrics.density).toInt())
        val edge = (view.width * CHAT_SWIPE_EDGE_FRACTION).toInt()
        ViewCompat.setSystemGestureExclusionRects(
            view,
            listOf(Rect(0, 0, edge, height), Rect(view.width - edge, 0, view.width, height)),
        )
    }

    /** Естественная высота строки «Архив» при текущей ширине и размере шрифта. */
    private fun archiveRowFullPx(): Float {
        if (archiveRowFullCachePx > 0f) return archiveRowFullCachePx
        val row = binding.archiveRow
        val width = binding.headerContainer.width - row.paddingLeft - row.paddingRight
        if (width <= 0) return 0f
        binding.archiveRowContent.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        archiveRowFullCachePx = binding.archiveRowContent.measuredHeight.toFloat()
        return archiveRowFullCachePx
    }

    /** Вытягивание пальцем (сопротивление сверх полной высоты уже учтено жестом) и вибрация на пороге раскрытия. */
    private fun pullArchiveRow(height: Float) {
        archiveAnimator?.cancel()
        archiveAnimator = null
        val full = archiveRowFullPx()
        val wasExpanded = isArchiveRowExpanded(archiveRowPx, full)
        setArchiveRowHeight(height)
        val expanded = isArchiveRowExpanded(height, full)
        if (expanded != wasExpanded) binding.archiveRow.performHapticFeedback(archiveThresholdHaptic(expanded))
    }

    private fun archiveThresholdHaptic(expanded: Boolean): Int = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            if (expanded) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
            else HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE
        expanded -> HapticFeedbackConstants.CONTEXT_CLICK
        else -> HapticFeedbackConstants.CLOCK_TICK
    }

    private fun setArchiveRowHeight(heightPx: Float) {
        archiveRowPx = heightPx
        if (_binding == null) return
        binding.archiveRow.updateLayoutParams { height = heightPx.roundToInt() }
        binding.archiveRow.visibility = if (heightPx > 0f) View.VISIBLE else View.GONE
    }

    /** Отпускание: строка остаётся открытой, если вытянута больше чем наполовину, иначе прячется. */
    private fun settleArchiveRow(heightPx: Float) {
        val full = archiveRowFullPx()
        animateArchiveRow(if (isArchiveRowExpanded(heightPx, full)) full else 0f)
    }

    /**
     * Доводка пружиной. Раскрытие слегка перелетает и возвращается, сворачивание без отскока:
     * у нуля пружина упёрлась бы в минимум и снова раскрыла строку.
     */
    private fun animateArchiveRow(targetPx: Float) {
        archiveAnimator?.cancel()
        archiveAnimator = null
        if (!ValueAnimator.areAnimatorsEnabled()) {
            setArchiveRowHeight(targetPx)
            return
        }
        archiveAnimator = SpringAnimation(FloatValueHolder(archiveRowPx)).apply {
            spring = SpringForce(targetPx).apply {
                stiffness = SpringForce.STIFFNESS_MEDIUM
                dampingRatio = if (targetPx > 0f) SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY else SpringForce.DAMPING_RATIO_NO_BOUNCY
            }
            setMinValue(0f)
            addUpdateListener { _, value, _ -> setArchiveRowHeight(value) }
            addEndListener { animation, _, _, _ -> if (archiveAnimator === animation) archiveAnimator = null }
            start()
        }
    }

    /** Прячет строку без анимации: прокрутка списка, переход в папку или нет архивных чатов. */
    private fun hideArchiveRow() {
        // Прокрутка вызывает это на каждом кадре: без вытянутой строки и анимации выходим, не трогая layout.
        if (archiveRowPx <= 0f && archiveAnimator == null) return
        archiveAnimator?.cancel()
        archiveAnimator = null
        setArchiveRowHeight(0f)
    }

    private fun renderArchiveRow(state: ChatsUiState) {
        if (_binding == null) return
        binding.archiveUnreadCard.isVisible = state.archivedUnreadCount > 0
        binding.archiveUnread.text = state.archivedUnreadCount.toString()
        binding.archivePreview.isVisible = state.archivedPreview.isNotEmpty()
        binding.archivePreview.text = state.archivedPreview
        // Превью и счётчик меняют естественную высоту строки «Архив»: перемеряем при следующем вытягивании.
        archiveRowFullCachePx = 0f
        // Строка есть только в «Все» и только при архивных чатах.
        val onAllPage = state.selectedFolderId == null && state.archivedCount > 0
        if (!onAllPage) hideArchiveRow()
    }

    private fun renderFolderTabs() {
        val state = viewModel.uiState.value
        val folders = visibleFolders(state)
        if (folders.isEmpty()) {
            binding.foldersRecyclerView.visibility = View.GONE
            return
        }
        binding.foldersRecyclerView.visibility = View.VISIBLE

        val allChatsItem = FolderTabsAdapter.Item(
            id = null,
            iconKey = "",
            icon = "",
            name = getString(R.string.all_chats),
            unreadCount = computeAllChatsUnread(state)
        )
        val folderItems = folders.map { folder ->
            FolderTabsAdapter.Item(
                id = folder.folderId,
                iconKey = folder.folderIconKey,
                icon = folder.folderIcon,
                name = folder.folderName,
                unreadCount = computeFolderUnread(state, folder.chatIds)
            )
        }
        foldersAdapter.submit(
            newItems = listOf(allChatsItem) + folderItems,
            style = globalParam.folderTabStyle,
            selected = state.selectedFolderId
        )
        if (binding.chatPager.scrollState == ViewPager2.SCROLL_STATE_IDLE) {
            foldersAdapter.setIndicatorPosition(pageKeys.indexOf(state.selectedFolderId).coerceAtLeast(0).toFloat())
        }
        binding.foldersRecyclerView.invalidate()
    }

    /** Множество id чатов, входящих хотя бы в одну пользовательскую папку. */
    private fun chatsInUserFolders(state: ChatsUiState): Set<String> {
        if (state.folders.isEmpty()) return emptySet()
        val s = HashSet<String>()
        for (f in state.folders) s.addAll(f.chatIds)
        return s
    }

    private fun computeFolderUnread(state: ChatsUiState, folderChatIds: List<String>): Int {
        if (folderChatIds.isEmpty() || state.allChats.isEmpty()) return 0
        val ids = folderChatIds.toSet()
        var sum = 0
        for (chat in state.allChats) {
            if (!chat.archived && chat.id in ids) sum += chatUnreadBadgeCount(chat).toInt()
        }
        return sum
    }

    private fun computeAllChatsUnread(state: ChatsUiState): Int {
        if (state.allChats.isEmpty()) return 0
        val exclude = globalParam.excludeFolderChatsFromAll
        val inFolders = if (exclude) chatsInUserFolders(state) else emptySet()
        var sum = 0
        for (chat in state.allChats) {
            if (chat.archived || (exclude && chat.id in inFolders)) continue
            sum += chatUnreadBadgeCount(chat).toInt()
        }
        return sum
    }

    private fun publishMainUnread(unreadCount: Int) {
        if (!isAdded) return
        updateHeaderSubtitle()
        parentFragmentManager.setFragmentResult(
            MAIN_UNREAD_RESULT_KEY,
            bundleOf(MAIN_UNREAD_COUNT to unreadCount)
        )
    }

    fun scrollToTop() {
        if (_binding == null) return
        val selected = viewModel.uiState.value.selectedFolderId
        boundPageHolders().firstOrNull { it.key == selected }?.recycler?.smoothScrollToPosition(0)
    }

    private fun onChatClicked(chat: ChatSummary) {
        (activity as? MainActivity)?.cancelPendingChatRoute()
        federatedChatOpenJob?.cancel()
        viewModel.onChatOpened(chat.id)
        PerfTrace.beginChatOpen()
        // Находим display item для получения дополнительной информации
        val displayItem = viewModel.uiState.value.displayItems.find { !it.isFooter && it.chatData.id == chat.id }

        if (chat.chatType == barkfluff.shared.Shared.ChatType.CHAT_TYPE_PRIVATE) {
            startActivity(ChatActivity.privateChatIntent(
                requireContext(),
                chatId = chat.id,
                title = displayItem?.displayTitle ?: chat.title.ifBlank { getString(R.string.create_chat_private) },
                inviteState = chat.privateInviteState.number,
                inviterUserId = chat.privateInviterUserId,
                otherUserId = displayItem?.otherUserId ?: 0L,
                accountStatus = displayItem?.accountStatus ?: AccountStatus.ACTIVE,
            ).putExtra(PerfTrace.EXTRA_CHAT_OPEN, true))
            return
        }

        if (chat.isFederated) {
            val scope = CacheScope.from(globalParam) ?: return
            val session = federatedFirstMessageDraftRepository.captureSession(scope) ?: return
            val title = displayItem?.displayTitle
                ?: chat.title.ifBlank { "@${chat.remotePeerUuid}:${chat.remotePeerServerName}" }
            federatedChatOpenJob = viewLifecycleOwner.lifecycleScope.launch {
                val intent = ChatActivity.federatedChatIntentForOpen(
                    context = requireContext(),
                    drafts = federatedFirstMessageDraftRepository,
                    chatId = chat.id,
                    title = title,
                    peerUuid = chat.remotePeerUuid,
                    serverName = chat.remotePeerServerName,
                    session = session,
                ) ?: return@launch
                intent.putExtra("first_unread_message_id", chat.firstUnreadMessageId)
                startActivity(intent.putExtra(PerfTrace.EXTRA_CHAT_OPEN, true))
            }
            return
        }

        val intent = Intent(requireContext(), ChatActivity::class.java).apply {
            putExtra("chat_id", chat.id)
            putExtra(NotificationHelper.EXTRA_SCOPE_ID, CacheScope.from(globalParam)?.id)
            putExtra("first_unread_message_id", chat.firstUnreadMessageId)
            putExtra("chat_title", displayItem?.displayTitle ?: chat.title.ifBlank { getString(R.string.chat_title_default) })
            putExtra("chat_avatar_file_id", displayItem?.displayAvatarFileId ?: chat.pictureFileId.ifBlank { null })
            putExtra("is_group_chat", chat.isGroupChat)
            putExtra("other_user_id", if (com.barkfluff.client.utils.isSelfChat(chat.memberIds, globalParam.userId) && !chat.isGroupChat) globalParam.userId else displayItem?.otherUserId ?: 0L)
            putExtra("account_status", displayItem?.accountStatus?.ordinal ?: AccountStatus.ACTIVE.ordinal)
            putExtra(PerfTrace.EXTRA_CHAT_OPEN, true)
        }

        startActivity(intent)
    }

    private fun showSkeleton() {
        skeletonShown = true
        binding.loadingIndicator.visibility = View.GONE
        boundPageHolders().forEach { holder ->
            holder.recycler.adapter = skeletonAdapter
            updatePageEmptyState(holder)
        }
    }

    private fun updatePageEmptyState(holder: ChatPageHolder) {
        holder.page.emptyState.isVisible = !skeletonShown &&
            submittedPages[holder.key].orEmpty().none { !it.isFooter }
    }

    /** Ordinary cache and outbox stay scoped for a later login; only crypto state is wiped. */
    private suspend fun exitRejectedSession(validity: TokenValidity) {
        val app = requireContext().applicationContext as BarkFluffApplication
        if (com.barkfluff.client.utils.LogoutHelper.exitRejectedSession(app, app.prekeyManager)) {
            if (isAdded) navigateToLogin(requireContext().accountRestrictionSessionMessage(validity))
            return
        }
        val root = _binding?.root ?: return
        Snackbar.make(root, R.string.crypto_cleanup_failed, Snackbar.LENGTH_INDEFINITE)
            .setAction(R.string.action_retry) { viewModel.retry() }
            .show()
    }

    private fun navigateToLogin(restrictionNotice: String? = null) {
        val intent = Intent(requireContext(), LoginActivity::class.java).apply {
            restrictionNotice?.let { putExtra(LoginActivity.EXTRA_ACCOUNT_RESTRICTION_NOTICE, it) }
        }
        startActivity(intent)
        requireActivity().finish()
    }

    private val miniPlayerHost get() = (requireActivity().application as BarkFluffApplication).audioMiniPlayerHost

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        _binding?.let { miniPlayerHost.setSlotActive(requireActivity(), it.chatsMiniPlayerSlot, !hidden) }
    }

    override fun onDestroyView() {
        subtitleHideJob?.cancel()
        subtitleHideJob = null
        lastHeaderSubtitle = null
        titleAnimationGeneration++
        _binding?.headerSubtitle?.animate()?.cancel()
        _binding?.let { miniPlayerHost.detachSlot(requireActivity(), it.chatsMiniPlayerSlot) }
        super.onDestroyView()
        headerAnimator?.cancel()
        headerAnimator = null
        searchAnimator?.cancel()
        searchAnimator = null
        archiveAnimator?.cancel()
        archiveAnimator = null
        pageAdapters.clear()
        submittedPages.clear()
        pageKeys = listOf(null)
        skeletonShown = true
        _binding = null
    }
}

internal fun isChatsOffline(
    networkAvailability: NetworkAvailability,
    syncStatus: ChatsSyncStatus?,
): Boolean = networkAvailability != NetworkAvailability.INTERNET || syncStatus == ChatsSyncStatus.OFFLINE

internal fun shouldShowOutgoingMessagesButton(
    networkAvailability: NetworkAvailability,
    syncStatus: ChatsSyncStatus?,
    outgoingCount: Int,
    hasFailures: Boolean = false,
): Boolean = outgoingCount > 0 && (hasFailures || isChatsOffline(networkAvailability, syncStatus))

/** Страница ViewPager2: свой список над срезом папки, key — id папки (null — «Все»). */
private class ChatPageHolder(val page: PageChatListBinding) : RecyclerView.ViewHolder(page.root) {
    val recycler get() = page.recycler
    var key: String? = null
}
