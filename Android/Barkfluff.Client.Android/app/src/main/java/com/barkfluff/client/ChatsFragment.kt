package com.barkfluff.client

import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.ImageViewCompat
import androidx.fragment.app.Fragment
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.activity.result.contract.ActivityResultContracts
import com.barkfluff.client.adapter.ChatAdapter
import com.barkfluff.client.adapter.ChatSkeletonAdapter
import com.barkfluff.client.adapter.FolderTabsAdapter
import com.barkfluff.client.chatlist.ChatListActions
import com.barkfluff.client.chatlist.ChatRowGestures
import com.barkfluff.client.chatlist.chatUnreadBadgeCount
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.bft.BftProxyManager
import com.barkfluff.client.bft.BftProxyStatus
import com.barkfluff.client.bft.BftProxyViewState
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.OpenChatManager
import com.barkfluff.client.databinding.FragmentChatsBinding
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
    private lateinit var chatAdapter: ChatAdapter
    private lateinit var chatListActions: ChatListActions
    private val archiveLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val chatId = result.data?.getStringExtra(ArchiveActivity.EXTRA_OPEN_CHAT_ID) ?: return@registerForActivityResult
        viewModel.chatById(chatId)?.let { onChatClicked(it) }
    }
    private lateinit var foldersAdapter: FolderTabsAdapter
    private lateinit var skeletonAdapter: ChatSkeletonAdapter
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
                    shouldShowOutgoingMessagesButton(
                        networkAvailability = networkAvailability,
                        syncStatus = state.syncStatus,
                        outgoingCount = outgoing.size,
                    )
                }.distinctUntilChanged().collect { visible ->
                    binding.outgoingMessagesButton.visibility = if (visible) View.VISIBLE else View.GONE
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            var previousState: ChatsUiState? = null
            var previousItems: List<ChatAdapter.ChatDisplayItem> = emptyList()
            viewModel.uiState.collect { state ->
                val prev = previousState

                val loading = !state.contentAvailable && state.syncStatus != ChatsSyncStatus.OFFLINE
                if (loading) {
                    showSkeleton()
                } else if (state.displayItems != previousItems || binding.chatRecyclerView.adapter !== chatAdapter) {
                    if (binding.chatRecyclerView.adapter !== chatAdapter) {
                        binding.chatRecyclerView.adapter = chatAdapter
                    }
                    val preserveTop = previousItems.isNotEmpty() &&
                        !binding.chatRecyclerView.canScrollVertically(-1)
                    val hasRealChat = state.displayItems.any { !it.isFooter }
                    chatAdapter.submitList(state.displayItems) {
                        if (preserveTop && isAdded && _binding != null) {
                            (binding.chatRecyclerView.layoutManager as? LinearLayoutManager)
                                ?.scrollToPositionWithOffset(0, 0)
                        }
                        if (hasRealChat && isAdded && PerfTrace.markFirstChatDisplayed()) {
                            PerfTrace.endAppToChats()
                            requireActivity().reportFullyDrawn()
                        }
                    }
                    showEmptyState(state.displayItems.isEmpty())
                    if (initialScrollPending && state.displayItems.isNotEmpty()) {
                        initialScrollPending = false
                        val recyclerView = binding.chatRecyclerView
                        recyclerView.post {
                            if (_binding == null || recyclerView.adapter !== chatAdapter) return@post
                            (recyclerView.layoutManager as? LinearLayoutManager)
                                ?.scrollToPositionWithOffset(0, 0)
                        }
                    }
                    previousItems = state.displayItems
                }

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
                if (::chatAdapter.isInitialized) chatAdapter.updateMutedChats(globalParam.mutedChatIds)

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
                    is ChatsEvent.ChatActionFailed -> Snackbar.make(
                        binding.root,
                        getString(event.messageRes),
                        Snackbar.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun updateOfflineBanner() {
        val app = requireActivity().application as BarkFluffApplication
        val offline = isChatsOffline(app.networkAvailability.value, viewModel.uiState.value.syncStatus)
        binding.offlineBanner.visibility = if (offline) View.VISIBLE else View.GONE
    }

    private fun setupFolderTabs() {
        foldersAdapter = FolderTabsAdapter { folderId ->
            foldersAdapter.updateSelection(folderId)
            viewModel.selectFolder(folderId)
        }
        binding.foldersRecyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            adapter = foldersAdapter
        }
    }

    override fun onResume() {
        super.onResume()
        // Перерендерить сегмент папок с актуальным стилем вкладок
        if (_binding != null && ::foldersAdapter.isInitialized && viewModel.uiState.value.folders.isNotEmpty()) {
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
        chatListActions = ChatListActions(requireContext(), childFragmentManager, viewLifecycleOwner, viewModel)
        chatAdapter = ChatAdapter({ chat ->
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
        }, onChatLongClick = { chat -> chatListActions.showMenu(chat) })

        chatAdapter.currentUserId = globalParam.userId
        skeletonAdapter = ChatSkeletonAdapter()

        binding.chatRecyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = skeletonAdapter
            setHasFixedSize(false)
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    updateHeaderCollapse(recyclerView, dy)
                    if (dy <= 0 || viewModel.uiState.value.isLoadingNextPage) return
                    val state = viewModel.uiState.value
                    if (state.allChats.size >= state.totalChatsCount) return
                    val layoutManager = recyclerView.layoutManager as? LinearLayoutManager ?: return
                    if (layoutManager.findLastVisibleItemPosition() >= chatAdapter.itemCount - 6) viewModel.loadNextPage()
                }
            })
        }
        ChatRowGestures(
            recyclerView = binding.chatRecyclerView,
            chatAt = ::chatAtPosition,
            isChatListStateSupported = { viewModel.chatListStateSupported },
            onSwipeAction = { chat, action -> chatListActions.onSwipe(chat, action) },
            onFolderFling = ::onFolderFling,
        )
        binding.archiveRow.setOnClickListener {
            archiveLauncher.launch(Intent(requireContext(), ArchiveActivity::class.java))
        }
    }

    /** Чат под позицией адаптера; заглушка загрузки и спейсер жестам не доступны. */
    private fun chatAtPosition(position: Int): ChatSummary? {
        if (binding.chatRecyclerView.adapter !== chatAdapter) return null
        if (position !in 0 until chatAdapter.itemCount) return null
        val item = chatAdapter.displayItemAt(position)
        return if (item.isFooter) null else item.chatData
    }

    /** Быстрый горизонтальный свайп в центре списка переключает соседнюю папку. */
    private fun onFolderFling(step: Int) {
        val state = viewModel.uiState.value
        val pages: List<String?> = listOf(null) + state.folders.map { it.folderId }
        val target = pages.indexOf(state.selectedFolderId) + step
        if (target !in pages.indices) return
        val folderId = pages[target]
        foldersAdapter.updateSelection(folderId)
        viewModel.selectFolder(folderId)
    }

    private fun renderArchiveRow(state: ChatsUiState) {
        if (_binding == null) return
        val visible = state.archivedCount > 0 && state.selectedFolderId == null
        binding.archiveRow.visibility = if (visible) View.VISIBLE else View.GONE
        binding.archiveUnread.apply {
            isVisible = state.archivedUnreadCount > 0
            text = state.archivedUnreadCount.toString()
        }
    }

    private fun renderFolderTabs() {
        val state = viewModel.uiState.value
        if (state.folders.isEmpty()) {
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
        val folderItems = state.folders.map { folder ->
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
        if (_binding != null) binding.chatRecyclerView.smoothScrollToPosition(0)
    }

    private fun onChatClicked(chat: ChatSummary) {
        federatedChatOpenJob?.cancel()
        viewModel.onChatOpened(chat.id)
        PerfTrace.beginChatOpen()
        // Находим display item для получения дополнительной информации
        val displayItem = chatAdapter.currentList.find { !it.isFooter && it.chatData.id == chat.id }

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
                startActivity(intent.putExtra(PerfTrace.EXTRA_CHAT_OPEN, true))
            }
            return
        }

        val intent = Intent(requireContext(), ChatActivity::class.java).apply {
            putExtra("chat_id", chat.id)
            putExtra("chat_title", displayItem?.displayTitle ?: chat.title.ifBlank { getString(R.string.chat_title_default) })
            putExtra("chat_avatar_file_id", displayItem?.displayAvatarFileId ?: chat.pictureFileId.ifBlank { null })
            putExtra("is_group_chat", chat.isGroupChat)
            putExtra("other_user_id", if (com.barkfluff.client.utils.isSelfChat(chat.memberIds, globalParam.userId) && !chat.isGroupChat) globalParam.userId else displayItem?.otherUserId ?: 0L)
            putExtra("account_status", displayItem?.accountStatus?.ordinal ?: AccountStatus.ACTIVE.ordinal)
            putExtra(PerfTrace.EXTRA_CHAT_OPEN, true)
        }

        // Устанавливаем чат как открытый перед запуском Activity
        OpenChatManager.setOpenChat(chat.id)

        startActivity(intent)
    }

    private fun showSkeleton() {
        binding.loadingIndicator.visibility = View.GONE
        binding.emptyState.visibility = View.GONE
        binding.chatRecyclerView.visibility = View.VISIBLE
        if (::skeletonAdapter.isInitialized && binding.chatRecyclerView.adapter !== skeletonAdapter) {
            binding.chatRecyclerView.adapter = skeletonAdapter
        }
    }

    private fun showEmptyState(show: Boolean) {
        binding.emptyState.visibility = if (show) View.VISIBLE else View.GONE
        binding.chatRecyclerView.visibility = if (show) View.GONE else View.VISIBLE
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
): Boolean = isChatsOffline(networkAvailability, syncStatus) && outgoingCount > 0
