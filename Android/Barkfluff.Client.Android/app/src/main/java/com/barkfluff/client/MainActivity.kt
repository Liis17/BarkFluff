package com.barkfluff.client

import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.security.AppLockDeferredIntentHost

import android.annotation.SuppressLint
import android.Manifest
import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.Log
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityMainBinding
import com.barkfluff.client.deeplink.DeepLinkCommand
import com.barkfluff.client.deeplink.DeepLinkHandler
import com.barkfluff.client.stickers.StickerPackSheet
import com.barkfluff.client.domain.gateway.UserDirectoryGateway
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.grpc.GrpcClientRegistry
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.utils.UpdateChecker
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val OPEN_NOTIFICATION_SUMMARY = "com.barkfluff.client.OPEN_NOTIFICATION_SUMMARY"

@AndroidEntryPoint
class MainActivity : AppCompatActivity(), AppLockDeferredIntentHost {

    private lateinit var binding: ActivityMainBinding
    @javax.inject.Inject lateinit var clientRegistry: GrpcClientRegistry
    @javax.inject.Inject lateinit var userDirectoryGateway: UserDirectoryGateway
    @javax.inject.Inject lateinit var chatDirectoryGateway: ChatDirectoryGateway
    @javax.inject.Inject lateinit var chatCacheRepository: ChatCacheRepository

    private var pendingNotificationRoute: NotificationRoute? = null
    private var notificationRouteJob: kotlinx.coroutines.Job? = null

    private val notificationPermissionLauncher = AppLockGate.registerActivityResult(this,
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) requestFullScreenIntentPermission()
    }

    // Порядок табов: Чаты (0) | Звонки (1) | Профиль (2)
    private val fragments = mutableMapOf<Int, Fragment>()
    private var currentTabIndex = TAB_CHATS
    private var chatUnreadCount = 0
    private var profileUpdateAvailable = false

    companion object {
        private const val TAB_CHATS = 0
        private const val TAB_CALLS = 1
        private const val TAB_PROFILE = 2
        private const val KEY_CURRENT_TAB = "current_tab"
        private const val KEY_ROUTE_SCOPE = "notification_route_scope"
        private const val KEY_ROUTE_KIND = "notification_route_kind"
        private const val KEY_ROUTE_CHAT = "notification_route_chat"
        private const val KEY_ROUTE_EVENT = "notification_route_event"
        private const val KEY_ROUTE_THREAD = "notification_route_thread"
        private const val KEY_ROUTE_DATA = "notification_route_data"
        private const val KEY_ROUTE_NOTIFICATION = "notification_route_is_notification"
        private const val KEY_ROUTE_PRIVATE_INVITE = "notification_route_private_invite"

    }

    private data class NotificationRoute(
        val scopeId: String?,
        val kind: String,
        val chatId: String,
        val eventId: String,
        val threadId: String,
        val dataUri: String?,
        val isNotification: Boolean,
        val isPrivateInvite: Boolean,
        val generation: Long = 0L,
        val cutoff: Long = 0L,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        if (AppLockGate.shouldDeferCreate(this)) {
            super.onCreate(AppLockGate.safeDeferredSavedState(this, savedInstanceState))
            AppLockGate.deferCreate(this)
            return
        }
        val restoredState = AppLockGate.restoreDeferredSavedState(this, savedInstanceState)
        super.onCreate(restoredState)

        // Контент рисуется под системными полосами и на Android 14 и ниже: иначе там виден фон окна,
        // который отличается от фона списка чатов. Отступы задаёт fitsSystemWindows у mainRoot.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        requestNotificationPermission()

        if (restoredState != null && restoredState.containsKey(KEY_CURRENT_TAB)) {
            currentTabIndex = restoredState.getInt(KEY_CURRENT_TAB, TAB_CHATS)
            // Восстанавливаем ссылки на существующие фрагменты
            supportFragmentManager.findFragmentByTag("tab_$TAB_CHATS")?.let { fragments[TAB_CHATS] = it }
            supportFragmentManager.findFragmentByTag("tab_$TAB_CALLS")?.let { fragments[TAB_CALLS] = it }
            supportFragmentManager.findFragmentByTag("tab_$TAB_PROFILE")?.let { fragments[TAB_PROFILE] = it }
        } else {
            // Первый запуск — показываем чаты
            showFragment(TAB_CHATS)
        }

        setupBottomNavigation()
        setupCreateChatFab()
        setupChatUnreadBadge()
        val restoredRoute = restoredState?.getString(KEY_ROUTE_CHAT)?.let { chatId ->
            NotificationRoute(
                scopeId = restoredState.getString(KEY_ROUTE_SCOPE),
                kind = restoredState.getString(KEY_ROUTE_KIND) ?: NotificationHelper.KIND_REGULAR,
                chatId = chatId,
                eventId = restoredState.getString(KEY_ROUTE_EVENT).orEmpty(),
                threadId = restoredState.getString(KEY_ROUTE_THREAD) ?: chatId,
                dataUri = restoredState.getString(KEY_ROUTE_DATA),
                isNotification = restoredState.getBoolean(KEY_ROUTE_NOTIFICATION),
                isPrivateInvite = restoredState.getBoolean(KEY_ROUTE_PRIVATE_INVITE),
                generation = restoredState.getLong(NotificationHelper.EXTRA_CARD_GENERATION),
                cutoff = restoredState.getLong(NotificationHelper.EXTRA_RECEIVED_CUTOFF),
            )
        }
        val deferredLockEntry = intent.getBooleanExtra(AppLockGate.EXTRA_DEFERRED_ENTRY, false)
        if (deferredLockEntry && intent.hasChatRoute()) {
            handleChatIntent(intent)
        } else if (restoredRoute != null) {
            clearConsumedRouteIntent()
            scheduleChatRoute(restoredRoute)
        } else if (restoredState?.containsKey(KEY_CURRENT_TAB) != true) {
            handleChatIntent(intent)
        } else {
            clearConsumedRouteIntent()
        }
        checkForUpdates()
        registerPrekeyBundleIfNeeded()
        startRealtimeAfterLogin()
    }

    /**
     * Поднимает realtime-стримы после входа: ProcessLifecycleOwner.onStart уже отработал
     * (на экране логина, где токенов ещё не было) и повторно не вызовется.
     * Оба resume() идемпотентны — при холодном старте залогиненного пользователя ничего не делают.
     */
    private fun startRealtimeAfterLogin() {
        val app = applicationContext as BarkFluffApplication
        app.realtimeService.resume()
        app.callEventsService.resume()
        app.outgoingMessageQueue.resume()
    }

    private fun registerPrekeyBundleIfNeeded() {
        if (GlobalParam(this).secretChatsEnabled) {
            lifecycleScope.launch {
                com.barkfluff.client.crypto.E2EBootstrap.ensurePrekeyBundleRegistered(this@MainActivity)
            }
        }
        // Подписка на входящие E2E-инвайты (приватные и секретные)
        com.barkfluff.client.crypto.EncryptedInviteHandler.attach(this, this)
    }

    override fun onNewIntent(intent: Intent) {
        if (intent.hasNotificationMarker() && !intent.isValidNotification()) return
        if (AppLockGate.deferNewIntent(this, intent)) {
            if (intent.hasChatRoute()) cancelPendingChatRoute()
            return
        }
        super.onNewIntent(intent)
        setIntent(intent)
        handleChatIntent(intent)
    }

    override fun dispatchDeferredAppLockIntent(intent: Intent) = onNewIntent(intent)

    override fun onResume() {
        super.onResume()
        if (AppLockGate.isDeferredCreate(this)) return
        // Покрывает холодный старт и живую activity: DeepLinkActivity кладёт ссылку в pendingDeepLink
        // и запускает SplashActivity, который возвращает пользователя в уже открытый MainActivity.
        val route = pendingNotificationRoute
        if (route != null && notificationRouteJob?.isActive != true) scheduleChatRoute(route)
        if (route == null) handlePendingDeepLink()
        if (::binding.isInitialized) {
            applyBottomNavigationVisibility()
            if (!isPhoneFloatingNavigation()) {
                binding.bottomNavigation.selectedItemId = tabIndexToMenuId(currentTabIndex)
            }
            updateCreateChatFabVisibility()
        }
    }

    private fun Intent.hasNotificationMarker() = action == OPEN_NOTIFICATION_SUMMARY ||
        hasExtra(NotificationHelper.EXTRA_KIND) || hasExtra(NotificationHelper.EXTRA_OPEN_CHAT_LIST) ||
        data?.let { it.scheme == "barkfluff" && it.authority == "message-notification" } == true ||
        (action == Intent.ACTION_VIEW && hasExtra("chat_id"))

    private fun Intent.hasChatRoute() = hasNotificationMarker() || hasExtra(NotificationHelper.EXTRA_CHAT_ID)

    private fun Intent.isValidNotification(): Boolean = if (action == OPEN_NOTIFICATION_SUMMARY) {
        val scope = getStringExtra(NotificationHelper.EXTRA_SCOPE_ID)
        !scope.isNullOrBlank() && scope == CacheScope.from(GlobalParam(this@MainActivity))?.id
    } else action == Intent.ACTION_VIEW && NotificationHelper.currentTarget(this@MainActivity, this) != null

    internal fun handleChatIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == OPEN_NOTIFICATION_SUMMARY) {
            clearConsumedRouteIntent()
            if (intent.isValidNotification()) {
                scheduleChatRoute(NotificationRoute(
                    scopeId = intent.getStringExtra(NotificationHelper.EXTRA_SCOPE_ID),
                    kind = OPEN_NOTIFICATION_SUMMARY, chatId = "", eventId = "", threadId = "",
                    dataUri = null, isNotification = true, isPrivateInvite = false,
                ))
            }
            return
        }
        val notificationMarker = intent.hasNotificationMarker()
        val target = if (notificationMarker && intent.action == Intent.ACTION_VIEW) NotificationHelper.currentTarget(this, intent) else null
        if (notificationMarker && target == null) {
            Log.w("MainActivity", "Rejected an unscoped or invalid notification route")
            clearConsumedRouteIntent()
            if (pendingNotificationRoute == null) showNotificationRouteError()
            return
        }

        val route = if (target != null) {
            NotificationRoute(
                scopeId = target.scopeId,
                kind = target.kind,
                chatId = target.chatId,
                eventId = target.eventId,
                threadId = target.threadId,
                dataUri = intent.data?.toString(),
                isNotification = true,
                isPrivateInvite = target.kind == NotificationHelper.KIND_PRIVATE &&
                    intent.getBooleanExtra(NotificationHelper.EXTRA_IS_PRIVATE_CHAT, false),
                generation = intent.getLongExtra(NotificationHelper.EXTRA_CARD_GENERATION, 0L),
                cutoff = intent.getLongExtra(NotificationHelper.EXTRA_RECEIVED_CUTOFF, target.eventId.toLongOrNull() ?: 0L),
            )
        } else {
            val chatId = intent.getStringExtra(NotificationHelper.EXTRA_CHAT_ID)?.takeIf(String::isNotBlank) ?: return
            NotificationRoute(
                scopeId = CacheScope.from(GlobalParam(this))?.id,
                kind = NotificationHelper.KIND_REGULAR,
                chatId = chatId,
                eventId = "",
                threadId = chatId,
                dataUri = null,
                isNotification = false,
                isPrivateInvite = intent.getBooleanExtra(NotificationHelper.EXTRA_IS_PRIVATE_CHAT, false),
            )
        }

        clearConsumedRouteIntent()
        scheduleChatRoute(route)
    }

    internal fun cancelPendingChatRoute() {
        notificationRouteJob?.cancel()
        pendingNotificationRoute = null
    }

    private fun scheduleChatRoute(route: NotificationRoute) {
        cancelPendingChatRoute()
        pendingNotificationRoute = route
        notificationRouteJob = lifecycleScope.launch { navigateNotificationRoute(route) }
    }

    private suspend fun canNavigate(route: NotificationRoute): Boolean {
        lifecycle.withResumed { }
        currentCoroutineContext().ensureActive()
        if (pendingNotificationRoute !== route || isFinishing || isDestroyed) return false
        if (AppLockGate.isContentLocked(this)) return false
        if (route.scopeId == null || CacheScope.from(GlobalParam(this))?.id != route.scopeId) {
            pendingNotificationRoute = null
            showNotificationRouteError()
            return false
        }
        return true
    }

    private suspend fun navigateNotificationRoute(route: NotificationRoute) {
        if (!canNavigate(route)) return
        if (route.isNotification && route.kind != NotificationHelper.KIND_REGULAR && !route.isPrivateInvite) {
            showChatsAfterNotification()
            pendingNotificationRoute = null
            return
        }
        val hasNetwork = (application as BarkFluffApplication).networkAvailability.value != NetworkAvailability.NONE
        if (hasNetwork && (clientRegistry.messagesClient == null || clientRegistry.usersClient == null)) {
            val globalParam = GlobalParam(this)
            val isExpired = System.currentTimeMillis() + 5 * 60 * 1000L >= globalParam.accessTokenExpiration
            if (globalParam.accessToken == null || isExpired) {
                startActivity(splashIntent(route))
                finish()
                return
            }
            clientRegistry.initAllClients(globalParam, this)
        }
        if (!canNavigate(route)) return

        if (route.isPrivateInvite) {
            startActivity(ChatActivity.privateChatIntent(this, route.chatId, "").apply {
                putExtra(NotificationHelper.EXTRA_SCOPE_ID, route.scopeId)
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
            pendingNotificationRoute = null
            return
        }
        if (route.isNotification) {
            val scope = CacheScope(route.scopeId ?: return)
            val cached = try {
                chatCacheRepository.readChatList(scope)?.chats?.firstOrNull { it.id == route.chatId }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("MainActivity", "Could not read cached notification chat", error)
                null
            }
            if (!canNavigate(route)) return
            val freshResult = try {
                if (hasNetwork) chatDirectoryGateway.chat(route.chatId) else null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            if (!canNavigate(route)) return
            (freshResult?.exceptionOrNull() as? CancellationException)?.let { throw it }
            val freshChat = freshResult?.getOrNull()
            val permanentFailure = freshResult?.exceptionOrNull()?.isPermanentNotificationChatFailure() == true
            val cachedRegular = cached?.takeIf {
                it.chatType == barkfluff.shared.Shared.ChatType.CHAT_TYPE_REGULAR
            }
            if (permanentFailure || (freshChat != null && freshChat.id != route.chatId) ||
                freshChat?.chatType?.let { it != barkfluff.shared.Shared.ChatType.CHAT_TYPE_REGULAR } == true ||
                (freshChat == null && cachedRegular == null)) {
                pendingNotificationRoute = null
                showChatsAfterNotification()
                Toast.makeText(this, R.string.notification_chat_unavailable, Toast.LENGTH_LONG).show()
                return
            }
            val chat = freshChat ?: cachedRegular ?: return
            val title = chat.title.ifBlank { cachedRegular?.title.orEmpty() }
            val avatarId = chat.picturePreviewFileId.ifBlank { chat.pictureFileId }
            val otherUserId = if (chat.isGroupChat) 0L else
                chat.memberIds.firstOrNull { it != GlobalParam(this).userId } ?: 0L
            showChatsAfterNotification()
            val chatIntent = Intent(this, ChatActivity::class.java).apply {
                putExtra("chat_id", route.chatId)
                putExtra("chat_title", title)
                putExtra("chat_avatar_file_id", avatarId)
                putExtra("is_group_chat", chat.isGroupChat)
                putExtra("other_user_id", otherUserId)
                putExtra("first_unread_message_id", chat.firstUnreadMessageId)
                putExtra(NotificationHelper.EXTRA_SCOPE_ID, route.scopeId)
                putExtra(NotificationHelper.EXTRA_EVENT_ID, route.eventId)
                putExtra(NotificationHelper.EXTRA_CARD_GENERATION, route.generation)
                putExtra(NotificationHelper.EXTRA_RECEIVED_CUTOFF, route.cutoff)
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(chatIntent)
            pendingNotificationRoute = null
            return
        }

        startActivity(Intent(this, ChatActivity::class.java).apply {
            putExtra("chat_id", route.chatId)
            putExtra(NotificationHelper.EXTRA_SCOPE_ID, route.scopeId)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        })
        pendingNotificationRoute = null
    }

    private fun clearConsumedRouteIntent() {
        setIntent(Intent(this, MainActivity::class.java))
    }

    private fun splashIntent(route: NotificationRoute) = Intent(this, SplashActivity::class.java).apply {
        if (route.isNotification) {
            action = Intent.ACTION_VIEW
            data = route.dataUri?.let(android.net.Uri::parse)
            putExtra(NotificationHelper.EXTRA_SCOPE_ID, route.scopeId)
            putExtra(NotificationHelper.EXTRA_KIND, route.kind)
            putExtra(NotificationHelper.EXTRA_CARD_GENERATION, route.generation)
            putExtra(NotificationHelper.EXTRA_RECEIVED_CUTOFF, route.cutoff)
            putExtra(NotificationHelper.EXTRA_CHAT_ID, route.chatId)
            putExtra(NotificationHelper.EXTRA_EVENT_ID, route.eventId)
            putExtra(NotificationHelper.EXTRA_THREAD_ID, route.threadId)
            putExtra(NotificationHelper.EXTRA_IS_PRIVATE_CHAT, route.isPrivateInvite)
        } else {
            putExtra(NotificationHelper.EXTRA_CHAT_ID, route.chatId)
            putExtra(NotificationHelper.EXTRA_IS_PRIVATE_CHAT, route.isPrivateInvite)
        }
    }

    private fun showChatsAfterNotification() {
        if (currentTabIndex != TAB_CHATS) switchTab(TAB_CHATS)
        binding.bottomNavigation.selectedItemId = R.id.navigation_chats
    }

    private fun showNotificationRouteError() {
        showChatsAfterNotification()
        Toast.makeText(this, R.string.notification_chat_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun handlePendingDeepLink() {
        val app = applicationContext as BarkFluffApplication
        val pendingLink = app.pendingDeepLink ?: return
        app.pendingDeepLink = null

        when (val command = DeepLinkHandler.parse(pendingLink)) {
            is DeepLinkCommand.OpenSetting -> SettingsIndex.find(command.key)?.open(this)
            is DeepLinkCommand.OpenUserChat -> resolveDeepLinkUser(command.username)
            is DeepLinkCommand.OpenStickerPack -> {
                if (supportFragmentManager.findFragmentByTag(StickerPackSheet.TAG) == null) {
                    StickerPackSheet
                        .newInstance(StickerPackSheet.Source.SHORT_NAME, command.shortName, allowSend = false)
                        .show(supportFragmentManager, StickerPackSheet.TAG)
                }
            }
            else -> Unit
        }
    }

    private fun resolveDeepLinkUser(username: String) {
        val scope = CacheScope.from(GlobalParam(this)) ?: return
        cancelPendingChatRoute()
        notificationRouteJob = lifecycleScope.launch {
            val searchResult = userDirectoryGateway.search(username, size = 20)
            if (!isActive || CacheScope.from(GlobalParam(this@MainActivity)) != scope) return@launch
            if (searchResult.isFailure) {
                Toast.makeText(this@MainActivity, R.string.main_user_search_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }

            val users = searchResult.getOrNull() ?: emptyList()
            val user = users.find { it.username.equals(username, ignoreCase = true) }

            if (user == null) {
                Toast.makeText(this@MainActivity, getString(R.string.deep_link_user_not_found, username), Toast.LENGTH_SHORT).show()
                return@launch
            }

            val chatResult = userDirectoryGateway.personChatId(user.userId)
            if (!isActive || CacheScope.from(GlobalParam(this@MainActivity)) != scope) return@launch
            if (chatResult.isFailure) {
                Toast.makeText(this@MainActivity, R.string.deep_link_chat_open_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }

            val chatId = chatResult.getOrNull()!!
            val displayName = getString(R.string.register_full_name_format, user.firstName, user.lastName)
                .trim().ifBlank { user.username }
            val avatarFileId = user.profilePicturePreviewFileId.ifBlank { user.profilePictureFileId }.ifBlank { null }

            val chatIntent = Intent(this@MainActivity, ChatActivity::class.java).apply {
                putExtra("chat_id", chatId)
                putExtra(NotificationHelper.EXTRA_SCOPE_ID, scope.id)
                putExtra("chat_title", displayName)
                putExtra("chat_avatar_file_id", avatarFileId)
                putExtra("is_group_chat", false)
                putExtra("other_user_id", user.userId)
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(chatIntent)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!AppLockGate.isDeferredCreate(this)) {
            outState.putInt(KEY_CURRENT_TAB, currentTabIndex)
            pendingNotificationRoute?.let { route ->
                outState.putString(KEY_ROUTE_SCOPE, route.scopeId)
                outState.putString(KEY_ROUTE_KIND, route.kind)
                outState.putString(KEY_ROUTE_CHAT, route.chatId)
                outState.putString(KEY_ROUTE_EVENT, route.eventId)
                outState.putString(KEY_ROUTE_THREAD, route.threadId)
                outState.putString(KEY_ROUTE_DATA, route.dataUri)
                outState.putBoolean(KEY_ROUTE_NOTIFICATION, route.isNotification)
                outState.putBoolean(KEY_ROUTE_PRIVATE_INVITE, route.isPrivateInvite)
                outState.putLong(NotificationHelper.EXTRA_CARD_GENERATION, route.generation)
                outState.putLong(NotificationHelper.EXTRA_RECEIVED_CUTOFF, route.cutoff)
            }
        }
        super.onSaveInstanceState(outState)
    }

    private fun setupBottomNavigation() {
        if (isPhoneFloatingNavigation()) {
            setupFloatingNavigation()
            return
        }

        applyBottomNavigationVisibility()

        binding.bottomNavigation.selectedItemId = tabIndexToMenuId(currentTabIndex)
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            val newTabIndex = menuIdToTabIndex(item.itemId)
            if (newTabIndex == currentTabIndex) return@setOnItemSelectedListener true
            switchTab(newTabIndex)
            true
        }
    }

    private fun setupFloatingNavigation() {
        findViewById<MaterialButton>(R.id.chatNavButton).setOnLongClickListener {
            val chats = fragments[TAB_CHATS] as? ChatsFragment
            if (chats?.isVisible == true) chats.showFolderPicker() else false
        }
        findViewById<MaterialButton>(R.id.chatNavButton).setOnClickListener { onFloatingTabClicked(TAB_CHATS) }
        findViewById<MaterialButton>(R.id.callsNavButton).setOnClickListener { onFloatingTabClicked(TAB_CALLS) }
        findViewById<MaterialButton>(R.id.profileNavButton).setOnClickListener { onFloatingTabClicked(TAB_PROFILE) }
        applyBottomNavigationVisibility()
    }

    private fun onFloatingTabClicked(tabIndex: Int) {
        if (tabIndex == currentTabIndex) {
            if (tabIndex == TAB_CHATS) {
                (fragments[TAB_CHATS] as? ChatsFragment)?.scrollToTop()
            }
            return
        }
        switchTab(tabIndex)
    }

    private fun setupCreateChatFab() {
        supportFragmentManager.setFragmentResultListener(CreateChatBottomSheet.RESULT_KEY, this) { _, result ->
            when (result.getString(CreateChatBottomSheet.RESULT_TYPE)) {
                CreateChatBottomSheet.TYPE_REGULAR -> startActivity(Intent(this, SearchActivity::class.java))
                CreateChatBottomSheet.TYPE_GROUP -> startActivity(Intent(this, CreateGroupChatActivity::class.java))
                CreateChatBottomSheet.TYPE_PRIVATE -> startActivity(Intent(this, NewPrivateChatActivity::class.java))
                CreateChatBottomSheet.TYPE_SECRET -> startActivity(Intent(this, NewSecretChatActivity::class.java))
            }
        }

        binding.createChatFab.setOnClickListener {
            if (supportFragmentManager.findFragmentByTag(CreateChatBottomSheet.TAG) == null) {
                val globalParam = GlobalParam(this)
                CreateChatBottomSheet.newInstance(
                    privateEnabled = globalParam.privateChatsEnabled,
                    secretEnabled = globalParam.secretChatsEnabled
                )
                    .show(supportFragmentManager, CreateChatBottomSheet.TAG)
            }
        }
        updateCreateChatFabVisibility()
    }

    private fun setupChatUnreadBadge() {
        supportFragmentManager.setFragmentResultListener(ChatsFragment.MAIN_UNREAD_RESULT_KEY, this) { _, result ->
            chatUnreadCount = result.getInt(ChatsFragment.MAIN_UNREAD_COUNT, 0).coerceAtLeast(0)
            renderFloatingNavigation(animate = false)
        }
    }

    private fun updateCreateChatFabVisibility() {
        binding.createChatFab.visibility = if (currentTabIndex == TAB_CHATS) android.view.View.VISIBLE else android.view.View.GONE
    }

    private var navigationStyle = ChatAppearance()

    private fun applyBottomNavigationVisibility() {
        navigationStyle = AppearanceStore(this).style
        val visibleTabs = visibleTabIndices()
        if (isPhoneFloatingNavigation()) {
            val container = findViewById<LinearLayout>(R.id.floatingNavTabs)
            val tabs = listOf(R.id.chatNavTab, R.id.callsNavTab, R.id.profileNavTab).map { findViewById<View>(it) }
            navigationStyle.visibleTabs(true).forEachIndexed { position, index ->
                val tab = tabs[index]
                val params = tab.layoutParams as LinearLayout.LayoutParams
                val margin = if (index == visibleTabs.first()) 0 else dpToPx(8)
                if (params.marginStart != margin) {
                    params.marginStart = margin
                    tab.layoutParams = params
                }
                if (container.indexOfChild(tab) != position) {
                    container.removeView(tab)
                    container.addView(tab, position)
                }
            }
            findViewById<View>(R.id.callsNavTab).visibility =
                if (visibleTabs.contains(TAB_CALLS)) View.VISIBLE else View.GONE
            if (!visibleTabs.contains(currentTabIndex)) {
                showFragment(visibleTabs.first())
            }
            renderFloatingNavigation(animate = false)
            return
        }

        val menu = binding.bottomNavigation.menu
        val order = navigationStyle.visibleTabs(true)
        if (order.indices.any { menu.getItem(it).itemId != tabIndexToMenuId(order[it]) }) {
            val labels = listOf(R.string.nav_chats, R.string.nav_calls, R.string.nav_profile)
            menu.clear()
            order.forEachIndexed { position, index ->
                menu.add(0, tabIndexToMenuId(index), position, labels[index])
            }
        }
        menu.findItem(R.id.navigation_chats).setIcon(chatTabIcon())
        menu.findItem(R.id.navigation_calls).setIcon(R.drawable.icon_calls)
        menu.findItem(R.id.navigation_profile).setIcon(if (navigationStyle.alternateIcons) R.drawable.icon_personal else R.drawable.icon_info)
        binding.bottomNavigation.menu.findItem(R.id.navigation_chats).isVisible = visibleTabs.contains(TAB_CHATS)
        binding.bottomNavigation.menu.findItem(R.id.navigation_calls).isVisible = visibleTabs.contains(TAB_CALLS)
        binding.bottomNavigation.menu.findItem(R.id.navigation_profile).isVisible = visibleTabs.contains(TAB_PROFILE)

        if (!visibleTabs.contains(currentTabIndex)) {
            showFragment(visibleTabs.first())
        }
    }

    private fun chatTabIcon() = if (navigationStyle.alternateIcons) R.drawable.icon_all_chats else R.drawable.icon_messages

    private fun visibleTabIndices(): List<Int> = navigationStyle.visibleTabs(GlobalParam(this).mainTabCallsVisible)

    private fun switchTab(newTabIndex: Int) {
        if (!visibleTabIndices().contains(newTabIndex)) return

        val transaction = supportFragmentManager.beginTransaction()
        transaction.setCustomAnimations(R.anim.fade_in, R.anim.fade_out)

        // Скрываем текущий фрагмент
        fragments[currentTabIndex]?.let { transaction.hide(it) }

        // Показываем или создаём новый фрагмент
        val fragment = fragments[newTabIndex]
        if (fragment != null) {
            transaction.show(fragment)
        } else {
            val newFragment = createFragment(newTabIndex)
            fragments[newTabIndex] = newFragment
            transaction.add(R.id.fragmentContainer, newFragment, "tab_$newTabIndex")
        }

        transaction.runOnCommit {
            // Входящий фрагмент поверх уходящего
            fragments[newTabIndex]?.view?.bringToFront()
        }

        transaction.commit()
        currentTabIndex = newTabIndex
        updateCreateChatFabVisibility()
        renderFloatingNavigation(animate = true)
    }

    private fun showFragment(tabIndex: Int) {
        val fragment = fragments[tabIndex] ?: createFragment(tabIndex).also {
            fragments[tabIndex] = it
        }

        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment, "tab_$tabIndex")
            .commit()

        currentTabIndex = tabIndex
        if (::binding.isInitialized) {
            updateCreateChatFabVisibility()
            renderFloatingNavigation(animate = false)
        }
    }

    private fun createFragment(tabIndex: Int): Fragment {
        return when (tabIndex) {
            TAB_CHATS -> ChatsFragment()
            TAB_CALLS -> CallsFragment()
            TAB_PROFILE -> ProfileFragment()
            else -> ChatsFragment()
        }
    }

    private fun tabIndexToMenuId(tabIndex: Int): Int {
        return when (tabIndex) {
            TAB_CHATS -> R.id.navigation_chats
            TAB_CALLS -> R.id.navigation_calls
            TAB_PROFILE -> R.id.navigation_profile
            else -> R.id.navigation_chats
        }
    }

    private fun menuIdToTabIndex(menuId: Int): Int {
        return when (menuId) {
            R.id.navigation_chats -> TAB_CHATS
            R.id.navigation_calls -> TAB_CALLS
            R.id.navigation_profile -> TAB_PROFILE
            else -> TAB_CHATS
        }
    }

    private fun checkForUpdates() {
        lifecycleScope.launch {
            try {
                val currentVersion = GlobalParam.getAppVersion(this@MainActivity)
                val hasUpdate = UpdateChecker.hasUpdate(currentVersion, applicationContext)
                if (hasUpdate) {
                    profileUpdateAvailable = true
                    if (isPhoneFloatingNavigation()) {
                        findViewById<View>(R.id.profileUpdateBadge).visibility = View.VISIBLE
                    } else {
                        val badge = binding.bottomNavigation.getOrCreateBadge(R.id.navigation_profile)
                        badge.isVisible = true
                        badge.backgroundColor = MaterialColors.getColor(
                            binding.bottomNavigation,
                            com.google.android.material.R.attr.colorErrorContainer
                        )
                    }
                } else {
                    profileUpdateAvailable = false
                    if (isPhoneFloatingNavigation()) {
                        findViewById<View>(R.id.profileUpdateBadge).visibility = View.GONE
                    } else {
                        binding.bottomNavigation.removeBadge(R.id.navigation_profile)
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Error checking for updates", e)
            }
        }
    }

    private fun isPhoneFloatingNavigation(): Boolean = findViewById<LinearLayout>(R.id.floatingNavContainer) != null

    private fun renderFloatingNavigation(animate: Boolean) {
        val container = findViewById<LinearLayout>(R.id.floatingNavContainer) ?: return
        if (animate && ValueAnimator.areAnimatorsEnabled()) {
            TransitionManager.beginDelayedTransition(container, TransitionSet().apply {
                ordering = TransitionSet.ORDERING_TOGETHER
                addTransition(ChangeBounds())
                addTransition(Fade())
                duration = 380L
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            })
        }

        renderFloatingTab(
            button = findViewById(R.id.chatNavButton),
            tabIndex = TAB_CHATS,
            label = getString(R.string.nav_chats),
            iconRes = chatTabIcon(),
            selected = currentTabIndex == TAB_CHATS
        )
        renderFloatingTab(
            button = findViewById(R.id.callsNavButton),
            tabIndex = TAB_CALLS,
            label = getString(R.string.nav_calls),
            iconRes = R.drawable.icon_calls,
            selected = currentTabIndex == TAB_CALLS
        )
        renderFloatingTab(
            button = findViewById(R.id.profileNavButton),
            tabIndex = TAB_PROFILE,
            label = getString(R.string.nav_profile),
            iconRes = if (navigationStyle.alternateIcons) R.drawable.icon_info else R.drawable.icon_personal,
            selected = currentTabIndex == TAB_PROFILE
        )

        val unreadBadge = findViewById<android.widget.TextView>(R.id.chatUnreadBadge)
        unreadBadge.visibility = if (chatUnreadCount > 0) View.VISIBLE else View.GONE
        unreadBadge.text = if (chatUnreadCount > 99) "99+" else chatUnreadCount.toString()
        findViewById<View>(R.id.profileUpdateBadge).visibility =
            if (profileUpdateAvailable) View.VISIBLE else View.GONE
    }

    private fun renderFloatingTab(
        button: MaterialButton,
        tabIndex: Int,
        label: String,
        iconRes: Int,
        selected: Boolean
    ) {
        val contentColor = MaterialColors.getColor(
            button,
            if (selected) com.google.android.material.R.attr.colorOnPrimaryContainer
            else com.google.android.material.R.attr.colorOnSurfaceVariant
        )
        button.text = if (selected) label else ""
        button.setIconResource(iconRes)
        button.iconTint = ColorStateList.valueOf(contentColor)
        button.backgroundTintList = ColorStateList.valueOf(
            MaterialColors.getColor(
                button,
                if (selected) com.google.android.material.R.attr.colorPrimaryContainer
                else com.google.android.material.R.attr.colorSurfaceContainerHigh
            )
        )
        button.setTextColor(contentColor)
        button.iconPadding = if (selected) dpToPx(8) else 0
        button.setPaddingRelative(dpToPx(if (selected) 20 else 15), 0, dpToPx(if (selected) 20 else 15), 0)
        button.isSelected = selected
        button.stateDescription = if (selected) getString(R.string.nav_selected) else null
        button.contentDescription = when (tabIndex) {
            TAB_CHATS -> getString(R.string.cd_chats_with_unread, chatUnreadCount)
            TAB_PROFILE -> getString(R.string.cd_profile)
            else -> label
        }
    }

    private fun dpToPx(valueDp: Int): Int = (valueDp * resources.displayMetrics.density).toInt()

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.notification_settings_title)
                .setMessage(R.string.incoming_call_notifications_message)
                .setNegativeButton(R.string.incoming_call_fullscreen_later, null)
                .setPositiveButton(R.string.incoming_call_fullscreen_open_settings) { _, _ ->
                    runCatching { startActivity(NotificationHelper.notificationSettingsIntent(this)) }
                        .onFailure { Log.w("MainActivity", "Failed to open notification settings", it) }
                }
                .show()
            return
        }

        requestFullScreenIntentPermission()
    }

    private fun requestFullScreenIntentPermission() {
        val settingsIntent = NotificationHelper.fullScreenIntentSettingsIntent(this) ?: return

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.incoming_call_fullscreen_title)
            .setMessage(R.string.incoming_call_fullscreen_message)
            .setNegativeButton(R.string.incoming_call_fullscreen_later, null)
            .setPositiveButton(R.string.incoming_call_fullscreen_open_settings) { _, _ ->
                runCatching { startActivity(settingsIntent) }
                    .onFailure { Log.w("MainActivity", "Failed to open full-screen intent settings", it) }
            }
            .show()
    }

    @SuppressLint("MissingSuperCall")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.logout_dialog_title)
            .setMessage(R.string.logout_dialog_message)
            .setPositiveButton(R.string.logout_dialog_confirm) { _, _ ->
                finishAffinity()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }
}
