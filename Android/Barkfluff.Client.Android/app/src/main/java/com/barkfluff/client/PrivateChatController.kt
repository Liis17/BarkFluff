package com.barkfluff.client

import android.content.SharedPreferences
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import barkfluff.shared.Shared
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.ProtectedChatDraftKey
import com.barkfluff.client.cache.ProtectedChatDraftKind
import com.barkfluff.client.chat.PrivateChatTimeline
import com.barkfluff.client.chat.PrivateReadReceiptState
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityChatBinding
import com.barkfluff.client.drafts.ProtectedChatComposerDraft
import com.barkfluff.client.drafts.ProtectedChatDraftRepository
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.grpc.MessageErrorCodes
import com.barkfluff.client.grpc.grpcErrorCode
import com.barkfluff.client.repository.PrivateChatRepository
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import com.barkfluff.client.utils.showImeAware
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

private val privateMessageChronology = compareBy<Shared.EncryptedMessage> { it.sentAt.seconds }
    .thenBy { it.sentAt.nanos }.thenBy { it.id }

/**
 * Контроллер приватного чата (E2E через passphrase). Рендерит в общий shell ChatActivity
 * (ActivityChatBinding + MessageAdapter). Порт логики бывшего PrivateChatActivity:
 * загрузка/расшифровка истории, отправка текста, realtime, машина состояний инвайта
 * (принять/отклонить/ожидание/отклонён) и passphrase-диалоги.
 */
class PrivateChatController(
    private val activity: AppCompatActivity,
    private val binding: ActivityChatBinding,
    private val adapter: MessageAdapter,
    private val repo: PrivateChatRepository,
    private val chatCacheRepository: ChatCacheRepository,
    private val protectedChatDraftRepository: ProtectedChatDraftRepository,
    private val realtimeService: RealtimeService,
    private val globalParam: GlobalParam,
    private val chatId: String,
    private val chatDirectoryGateway: ChatDirectoryGateway,
) {

    private val cacheScope: CacheScope? = CacheScope.from(globalParam)
    private val accountUserId = globalParam.userId
    private val accountDeviceId = globalParam.deviceId
    private val networkAvailability = (activity.application as BarkFluffApplication).networkAvailability
    private var historyUnlocked = false
    private var targetMessageId = 0L
    private var searchTargetScopeId: String? = null
    private var searchTargetKeyEpoch: Long? = null
    private var unlockedComposerStarted = false
    private var draftComposer: ProtectedChatComposerDraft? = null
    private var unlockedDraftKeyEpoch: Long? = null
    private var historyKeyEpoch: Long? = null
    private var historyLoadJob: Job? = null
    private var historyGeneration = 0L
    private var historyNeedsRetry = false
    private var privateRenderGeneration = 0L
    private val privateTimeline = PrivateChatTimeline(chatId)
    private val readReceiptState = PrivateReadReceiptState()
    private var privateCacheBeforeMessageId: Long? = null
    private var privateCacheAfterMessageId: Long? = null
    private var hasMoreCachedBefore = false
    private var hasMoreCachedAfter = false
    private var serverBeforeCursor: PrivateCursor? = null
    private var serverAfterCursor: PrivateCursor? = null
    private var hasMoreServerBefore = false
    private var hasMoreServerAfter = false
    private var loadingBefore = false
    private var loadingAfter = false
    private var beforePageRequestGeneration = 0L
    private var afterPageRequestGeneration = 0L
    private var loadBeforeJob: Job? = null
    private var loadAfterJob: Job? = null
    private var readReceiptJob: Job? = null
    private var readReceiptAttempt = 0L
    private var readObserversInstalled = false

    private data class PrivateCursor(val messageId: Long, val seconds: Long, val nanos: Int)
    private data class ScrollAnchor(val messageId: Long, val top: Int)
    private enum class PageDirection { BEFORE, AFTER }
    private enum class ScrollAfterSubmit { PRESERVE, TARGET, BOTTOM }

    private fun Shared.EncryptedMessage.toPrivateCursor() = PrivateCursor(id, sentAt.seconds, sentAt.nanos)

    private val privateTimelineScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            super.onScrolled(recyclerView, dx, dy)
            maybeLoadPrivateHistoryAtEdges()
            requestVisibleReadReceipts()
        }
    }

    private val windowFocusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
        if (hasFocus) requestVisibleReadReceipts() else readReceiptState.observe(active = false, eligibleCutoff = null)
    }

    private val readLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) {
            if (historyUnlocked) {
                if (historyNeedsRetry && historyLoadJob?.isActive != true &&
                    networkAvailability.value != NetworkAvailability.NONE
                ) {
                    loadHistory(includeCache = true)
                } else {
                    maybeLoadPrivateHistoryAtEdges()
                }
            }
            requestVisibleReadReceipts()
        }

        override fun onPause(owner: LifecycleOwner) {
            readReceiptState.observe(active = false, eligibleCutoff = null)
        }

        override fun onDestroy(owner: LifecycleOwner) {
            removePrivateTimelineObservers()
            readReceiptJob?.cancel()
            cancelPrivatePageLoads()
            historyLoadJob?.cancel()
            privateRenderGeneration++
            privateTimeline.clear()
            readReceiptState.clear()
            adapter.submitList(null)
        }
    }

    companion object {
        private const val TAG = "PrivateChatController"
        private const val PRIVATE_HISTORY_PAGE_SIZE = 50
        private const val PRIVATE_SEARCH_WINDOW_SIZE = 15
        private const val PRIVATE_FALLBACK_ANCHOR_LIMIT = 3
        private const val PRIVATE_PAGE_EDGE_THRESHOLD = 3
    }

    fun start(
        inviteState: Int,
        inviterUserId: Long,
        targetMessageId: Long = 0L,
        searchTargetScopeId: String? = null,
        searchTargetKeyEpoch: Long? = null,
    ) {
        this.targetMessageId = targetMessageId
        this.searchTargetScopeId = searchTargetScopeId
        this.searchTargetKeyEpoch = searchTargetKeyEpoch
        if ((targetMessageId > 0L || searchTargetScopeId != null || searchTargetKeyEpoch != null) &&
            (targetMessageId <= 0L || searchTargetScopeId != cacheScope?.id || searchTargetKeyEpoch == null)
        ) {
            Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
            activity.finish()
            return
        }
        setInputEnabled(false)
        binding.messageEditText.setHint(R.string.hint_encrypted_message)
        binding.sendButton.setOnClickListener { onSendClicked() }
        installPrivateTimelineObservers()
        setupDraftComposer()
        observeDraftKeyEpoch()
        binding.e2eInviteAcceptButton.setOnClickListener { promptPassphraseAndAccept() }
        binding.e2eInviteDeclineButton.setOnClickListener { declineInvite() }
        resolveModeAndStart(inviteState, inviterUserId)
        observeRealtime()
        observeAccountScope()
        activity.lifecycleScope.launch {
            var previous = networkAvailability.value
            networkAvailability.collect { availability ->
                val restored = availability.isRestoredFrom(previous)
                previous = availability
                if (restored && historyUnlocked) loadHistory()
            }
        }
    }

    /**
     * Определяет режим экрана по состоянию инвайта. Состояние берётся из extras, при входе
     * с push (state < 0) — из ListChats через getChat.
     */
    private fun resolveModeAndStart(stateNumber: Int, inviterUserId: Long) {
        if (stateNumber >= 0) {
            applyMode(stateNumber, inviterUserId)
            return
        }
        activity.lifecycleScope.launch {
            val chat = if (networkAvailability.value == NetworkAvailability.NONE) {
                cacheScope?.let { scope ->
                    runCatching { chatCacheRepository.readChatList(scope) }.getOrNull()
                        ?.chats?.firstOrNull { it.id == chatId && it.chatType == Shared.ChatType.CHAT_TYPE_PRIVATE }
                }
            } else chatDirectoryGateway.chat(chatId).getOrNull()
            if (chat == null) {
                Toast.makeText(activity, R.string.chat_not_found, Toast.LENGTH_LONG).show()
                activity.finish()
                return@launch
            }
            if (chat.title.isNotBlank()) {
                binding.chatNameTextView.text = chat.title
                binding.chatAvatarPlaceholder.text = chat.title.trim().firstOrNull()?.uppercase() ?: "?"
            }
            applyMode(chat.privateInviteState.number, chat.privateInviterUserId)
        }
    }

    private fun applyMode(stateNumber: Int, inviterUserId: Long) {
        val isInvitee = inviterUserId != 0L && inviterUserId != globalParam.userId
        when (stateNumber) {
            Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_PENDING_VALUE ->
                if (isInvitee) showInviteRequest() else showWaitingMode()

            Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_REJECTED_VALUE ->
                showRejectedMode()

            else -> ensureUnlockedThenLoad()
        }
    }

    // ─── Приглашённый: запрос «принять/отклонить» ────────────────────────────

    private fun showInviteRequest() {
        setInputEnabled(false)
        binding.e2eInviteContainer.visibility = View.VISIBLE
        binding.e2eInvitePrompt.text =
            activity.getString(R.string.private_chat_invite_prompt, binding.chatNameTextView.text)
    }

    private fun promptPassphraseAndAccept() {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val margin = (24 * activity.resources.displayMetrics.density).toInt()
            setPadding(margin, 0, margin, 0)
        }
        val passwordLayout = TextInputLayout(activity, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
            hint = activity.getString(R.string.private_chat_password_hint)
        }
        val edit = TextInputEditText(passwordLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        passwordLayout.addView(edit)
        val remember = MaterialCheckBox(activity).apply {
            text = activity.getString(R.string.private_chat_remember_password)
            isChecked = false
        }
        content.addView(passwordLayout)
        content.addView(remember)
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.passphrase_dialog_title)
            .setMessage(R.string.private_chat_accept_message)
            .setView(content)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val passphrase = edit.text?.toString()?.trim().orEmpty()
                if (passphrase.isEmpty()) return@setPositiveButton
                activity.lifecycleScope.launch {
                    val chat = chatDirectoryGateway.chat(chatId).getOrNull()
                    if (chat == null) {
                        Toast.makeText(activity, R.string.chat_not_found, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    repo.acceptPrivateChatInvite(
                        chatId,
                        passphrase,
                        // The repository still owns E2E wire material; only chat lookup crosses
                        // the UI seam through the typed directory gateway.
                        chat.kdfSalt,
                        chat.passphraseVerifier,
                        remember.isChecked
                    ).onSuccess {
                        binding.e2eInviteContainer.visibility = View.GONE
                        startUnlockedComposer()
                    }.onFailure { error ->
                        Log.w(TAG, "Failed to accept private chat invite", error)
                        if (activity.exitToLoginIfAccountRestricted(error)) return@onFailure
                        Toast.makeText(
                            activity,
                            activity.accountRestrictionRpcMessage(error) ?: activity.getString(R.string.invalid_passphrase),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .showImeAware()
    }

    private fun declineInvite() {
        activity.lifecycleScope.launch {
            repo.rejectPrivateChat(chatId)
                .onSuccess { activity.finish() }
                .onFailure {
                    Toast.makeText(
                        activity,
                        activity.getString(R.string.private_chat_decline_failed, it.message.orEmpty()),
                        Toast.LENGTH_LONG
                    ).show()
                }
        }
    }

    // ─── Инициатор: ожидание подтверждения / отклонено ───────────────────────

    private fun showWaitingMode() {
        setInputEnabled(false)
        binding.e2eBanner.text = activity.getString(R.string.private_chat_invite_waiting)
        binding.e2eBanner.visibility = View.VISIBLE
        activity.lifecycleScope.launch {
            realtimeService.privateChatInviteResolutions
                .filter { it.chatId == chatId }
                .collect { event ->
                    if (event.accepted) {
                        binding.e2eBanner.visibility = View.GONE
                        ensureUnlockedThenLoad()
                    } else {
                        showRejectedMode()
                    }
                }
        }
    }

    private fun showRejectedMode() {
        setInputEnabled(false)
        binding.e2eBanner.text = activity.getString(R.string.private_chat_invite_rejected)
        binding.e2eBanner.visibility = View.VISIBLE
    }

    private fun setInputEnabled(enabled: Boolean) {
        binding.messageEditText.isEnabled = enabled
        binding.sendButton.isEnabled = enabled
    }

    private fun ensureUnlockedThenLoad() {
        if (repo.hasKey(chatId)) {
            startUnlockedComposer()
            return
        }
        promptPassphraseAndUnlock()
    }

    private fun promptPassphraseAndUnlock() {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val margin = (24 * activity.resources.displayMetrics.density).toInt()
            setPadding(margin, 0, margin, 0)
        }
        val passwordLayout = TextInputLayout(activity, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
            hint = activity.getString(R.string.private_chat_password_hint)
        }
        val edit = TextInputEditText(passwordLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        passwordLayout.addView(edit)
        val remember = MaterialCheckBox(activity).apply {
            text = activity.getString(R.string.private_chat_remember_password)
            isChecked = false
        }
        content.addView(passwordLayout)
        content.addView(remember)
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.passphrase_dialog_title)
            .setMessage(R.string.private_chat_unlock_message)
            .setView(content)
            .setCancelable(false)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val passphrase = edit.text?.toString()?.trim().orEmpty()
                if (passphrase.isEmpty()) {
                    activity.finish()
                    return@setPositiveButton
                }
                activity.lifecycleScope.launch {
                    val chat = chatDirectoryGateway.chat(chatId).getOrNull()
                    if (chat == null) {
                        Toast.makeText(activity, R.string.chat_not_found, Toast.LENGTH_LONG).show()
                        activity.finish()
                        return@launch
                    }
                    val ok = repo.unlockExistingChat(
                        chatId = chat.id,
                        kdfSalt = chat.kdfSalt,
                        passphraseVerifier = chat.passphraseVerifier,
                        passphrase = passphrase,
                        rememberKey = remember.isChecked,
                    )
                    if (ok) {
                        startUnlockedComposer()
                    } else {
                        Toast.makeText(activity, R.string.invalid_passphrase, Toast.LENGTH_LONG).show()
                        activity.finish()
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel) { _, _ -> activity.finish() }
            .showImeAware()
    }

    private fun setupDraftComposer() {
        val scope = cacheScope ?: return
        val deviceId = accountDeviceId
        val userId = accountUserId
        draftComposer = ProtectedChatComposerDraft.privateChat(
            activity = activity,
            editText = binding.messageEditText,
            drafts = protectedChatDraftRepository,
            key = ProtectedChatDraftKey(scope, deviceId, chatId, ProtectedChatDraftKind.PRIVATE),
            scopeId = scope.id,
            deviceId = deviceId,
            chatId = chatId,
            canAccess = { bindingId ->
                val epoch = unlockedDraftKeyEpoch
                bindingId == "private-draft-v1" && epoch != null && isCurrentScope(scope, userId, deviceId) &&
                    withContext(Dispatchers.IO) { repo.isDraftKeyCurrent(chatId, epoch) }
            },
            encodePrivateText = { text -> repo.encryptDraft(chatId, scope.id, deviceId, text) },
            decodePrivateText = { encrypted -> repo.decryptDraft(chatId, scope.id, deviceId, encrypted) },
        )
    }

    private fun observeDraftKeyEpoch() {
        activity.lifecycleScope.launch {
            repo.observeDraftKeyEpoch(chatId).collect { epoch ->
                val expected = unlockedDraftKeyEpoch ?: return@collect
                if (epoch != expected) {
                    revokeHistoryAndComposer()
                    if (searchTargetKeyEpoch != null) {
                        Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                        activity.finish()
                    }
                }
            }
        }
    }

    private fun observeAccountScope() {
        activity.lifecycleScope.launch {
            callbackFlow {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
                globalParam.sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
                awaitClose { globalParam.sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener) }
            }.collect {
                val scope = cacheScope ?: return@collect
                if (!isCurrentScope(scope, accountUserId, accountDeviceId)) {
                    revokeHistoryAndComposer()
                    if (searchTargetKeyEpoch != null) {
                        Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                        activity.finish()
                    }
                }
            }
        }
    }

    private fun revokeHistoryAndComposer() {
        historyGeneration++
        privateRenderGeneration++
        historyNeedsRetry = false
        historyLoadJob?.cancel()
        historyLoadJob = null
        cancelPrivatePageLoads()
        readReceiptAttempt++
        readReceiptJob?.cancel()
        readReceiptJob = null
        privateTimeline.clear()
        readReceiptState.clear()
        resetPrivatePagination()
        historyUnlocked = false
        historyKeyEpoch = null
        unlockedDraftKeyEpoch = null
        unlockedComposerStarted = false
        draftComposer?.revoke()
        setInputEnabled(false)
        binding.messagesRecyclerView.visibility = View.INVISIBLE
        adapter.submitList(null)
    }

    private fun resetPrivatePagination() {
        privateCacheBeforeMessageId = null
        privateCacheAfterMessageId = null
        hasMoreCachedBefore = false
        hasMoreCachedAfter = false
        serverBeforeCursor = null
        serverAfterCursor = null
        hasMoreServerBefore = false
        hasMoreServerAfter = false
    }

    private fun cancelPrivatePageLoads() {
        beforePageRequestGeneration++
        afterPageRequestGeneration++
        loadBeforeJob?.cancel()
        loadBeforeJob = null
        loadAfterJob?.cancel()
        loadAfterJob = null
        loadingBefore = false
        loadingAfter = false
    }

    private fun isCurrentHistory(scope: CacheScope, epoch: Long, generation: Long): Boolean {
        if (generation != historyGeneration) return false
        return isCurrentPrivateAccess(scope, epoch)
    }

    private fun isCurrentPrivateAccess(scope: CacheScope, epoch: Long): Boolean {
        if (cacheScope != scope) return false
        val current = GlobalParam(activity.applicationContext)
        if (CacheScope.from(current) != scope || current.userId != accountUserId || current.deviceId != accountDeviceId) return false
        if (searchTargetScopeId != null && searchTargetScopeId != scope.id) return false
        if (searchTargetKeyEpoch != null && searchTargetKeyEpoch != epoch) return false
        return repo.isSearchKeyCurrent(chatId, epoch)
    }

    private fun isCurrentScope(scope: CacheScope, userId: Long, deviceId: String): Boolean {
        val current = GlobalParam(activity.applicationContext)
        return CacheScope.from(current) == scope && current.userId == userId && current.deviceId == deviceId
    }

    private fun startUnlockedComposer() {
        if (unlockedComposerStarted) {
            loadHistory(includeCache = true)
            return
        }
        activity.lifecycleScope.launch {
            val scope = cacheScope
            val userId = accountUserId
            val deviceId = accountDeviceId
            val epoch = withContext(Dispatchers.IO) { repo.activeDraftKeyEpoch(chatId) }
            if (scope == null || epoch == null) {
                unlockedDraftKeyEpoch = null
                setInputEnabled(false)
                if (searchTargetKeyEpoch != null) {
                    Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                    activity.finish()
                }
                return@launch
            }
            if ((searchTargetScopeId != null && searchTargetScopeId != scope.id) ||
                (searchTargetKeyEpoch != null && searchTargetKeyEpoch != epoch)
            ) {
                Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                activity.finish()
                return@launch
            }
            unlockedDraftKeyEpoch = epoch
            val activation = runCatching { draftComposer?.activate() }
            activation.onFailure { Log.w(TAG, "Could not restore private chat draft", it) }
            val accessible = activation.isSuccess && draftComposer?.isActivated == true &&
                isCurrentScope(scope, userId, deviceId) &&
                withContext(Dispatchers.IO) { repo.isDraftKeyCurrent(chatId, epoch) }
            if (!accessible) {
                unlockedDraftKeyEpoch = null
                draftComposer?.revoke()
                setInputEnabled(false)
                return@launch
            }
            unlockedComposerStarted = true
            historyKeyEpoch = epoch
            binding.messagesRecyclerView.visibility = View.VISIBLE
            setInputEnabled(true)
            loadHistory(includeCache = true)
        }
    }

    private fun loadHistory(includeCache: Boolean = false) {
        historyNeedsRetry = false
        historyLoadJob?.cancel()
        cancelPrivatePageLoads()
        val generation = ++historyGeneration
        val scope = cacheScope ?: return
        val epoch = historyKeyEpoch ?: unlockedDraftKeyEpoch ?: return
        val isSearchTarget = targetMessageId > 0L
        val shouldScrollToSearchTarget = isSearchTarget && privateTimeline.message(targetMessageId) == null
        val wasAtBottom = isAtBottom()
        historyLoadJob = activity.lifecycleScope.launch {
            if (!isCurrentHistory(scope, epoch, generation)) return@launch
            if (includeCache || isSearchTarget) {
                val cached = try {
                    if (isSearchTarget) {
                        privateCacheBeforeMessageId = targetMessageId
                        privateCacheAfterMessageId = targetMessageId
                        hasMoreCachedBefore = true
                        hasMoreCachedAfter = true
                        chatCacheRepository.cachedPrivateMessagesAround(scope, chatId, targetMessageId)
                    } else {
                        val page = chatCacheRepository.cachedPrivateMessagesPage(
                            scope, chatId, beforeMessageId = null, limit = PRIVATE_HISTORY_PAGE_SIZE,
                        )
                        privateCacheBeforeMessageId = page.nextBeforeMessageId
                        privateCacheAfterMessageId = page.nextAfterMessageId
                        hasMoreCachedBefore = page.nextBeforeMessageId != null
                        hasMoreCachedAfter = page.nextAfterMessageId != null
                        page.messages
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Failed to load cached private history", error)
                    emptyList()
                }
                if (!isCurrentHistory(scope, epoch, generation)) return@launch
                if (isSearchTarget && cached.none { it.id == targetMessageId } &&
                    networkAvailability.value == NetworkAvailability.NONE
                ) {
                    Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                    activity.finish()
                    return@launch
                }
                val messages = decryptPrivateMessages(cached, scope, epoch, generation)
                if (!isCurrentHistory(scope, epoch, generation)) return@launch
                if (messages.isNotEmpty()) {
                    privateTimeline.upsertAll(messages)
                    renderPrivateTimeline(
                        scope,
                        epoch,
                        generation,
                        when {
                            shouldScrollToSearchTarget -> ScrollAfterSubmit.TARGET
                            wasAtBottom -> ScrollAfterSubmit.BOTTOM
                            else -> ScrollAfterSubmit.PRESERVE
                        },
                    )
                }
            }
            if (!isCurrentHistory(scope, epoch, generation)) return@launch
            historyUnlocked = true
            if (networkAvailability.value == NetworkAvailability.NONE) return@launch
            val result = repo.listEncryptedMessages(
                chatId,
                fromMessageId = if (isSearchTarget) targetMessageId else 0L,
                offsetBefore = if (isSearchTarget) PRIVATE_SEARCH_WINDOW_SIZE else PRIVATE_HISTORY_PAGE_SIZE,
                offsetAfter = if (isSearchTarget) PRIVATE_SEARCH_WINDOW_SIZE else 0,
            )
            if (!isCurrentHistory(scope, epoch, generation)) return@launch
            result.onSuccess { rawMessages ->
                val messages = decryptPrivateMessages(rawMessages, scope, epoch, generation)
                if (!isCurrentHistory(scope, epoch, generation)) return@onSuccess
                historyNeedsRetry = false
                val accepted = acceptPrivateHistoryPage(messages, scope, epoch, generation)
                if (!isCurrentHistory(scope, epoch, generation)) return@onSuccess
                if (isSearchTarget) {
                    val target = messages.firstOrNull { it.raw.id == targetMessageId }
                    if (target == null || target.raw.isDeleted) {
                        Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                        activity.finish()
                        return@onSuccess
                    }
                    setInitialServerSearchCursors(messages)
                } else {
                    setInitialServerTailCursors(messages)
                }
                privateTimeline.upsertAll(accepted)
                renderPrivateTimeline(
                    scope,
                    epoch,
                    generation,
                    when {
                        shouldScrollToSearchTarget -> ScrollAfterSubmit.TARGET
                        wasAtBottom -> ScrollAfterSubmit.BOTTOM
                        else -> ScrollAfterSubmit.PRESERVE
                    },
                )
            }.onFailure { error ->
                historyNeedsRetry = true
                Log.w(TAG, "Failed to load private history", error)
                if (adapter.currentList.isNotEmpty() || networkAvailability.value == NetworkAvailability.NONE) return@onFailure
                Toast.makeText(
                    activity,
                    activity.getString(R.string.private_chat_history_load_failed, error.message.orEmpty()),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private suspend fun decryptPrivateMessages(
        messages: List<Shared.EncryptedMessage>,
        scope: CacheScope,
        epoch: Long,
        generation: Long,
    ): List<PrivateChatRepository.DecryptedPrivateMessage> = withContext(Dispatchers.Default) {
        val decrypted = ArrayList<PrivateChatRepository.DecryptedPrivateMessage>(messages.size)
        for (message in messages) {
            if (!isCurrentHistory(scope, epoch, generation)) return@withContext emptyList()
            repo.decryptIncoming(chatId, message, epoch)?.let(decrypted::add)
        }
        decrypted
    }.takeIf { isCurrentHistory(scope, epoch, generation) }.orEmpty()

    private suspend fun acceptPrivateHistoryPage(
        messages: List<PrivateChatRepository.DecryptedPrivateMessage>,
        scope: CacheScope,
        epoch: Long,
        generation: Long,
    ): List<PrivateChatRepository.DecryptedPrivateMessage> {
        val originalById = messages.associateBy { it.raw.id }
        val raw = runCatching {
            chatCacheRepository.savePrivateMessages(scope, chatId, messages.map { it.raw })
        }.getOrElse {
            Log.w(TAG, "Failed to cache private history page", it)
            messages.map { it.raw }
        }
        if (!isCurrentHistory(scope, epoch, generation)) return emptyList()
        val acceptedMessages = withContext(Dispatchers.Default) {
            val decrypted = ArrayList<PrivateChatRepository.DecryptedPrivateMessage>(raw.size)
            for (accepted in raw) {
                if (!isCurrentHistory(scope, epoch, generation)) return@withContext emptyList()
                val original = originalById[accepted.id]?.takeIf { it.raw == accepted }
                    ?: repo.decryptIncoming(chatId, accepted, epoch)
                original?.let(decrypted::add)
            }
            decrypted
        }
        return acceptedMessages.takeIf { isCurrentHistory(scope, epoch, generation) }.orEmpty()
    }

    private fun setInitialServerTailCursors(messages: List<PrivateChatRepository.DecryptedPrivateMessage>) {
        val raw = messages.map { it.raw }
        val oldest = raw.minWithOrNull(privateMessageChronology)
        val newest = raw.maxWithOrNull(privateMessageChronology)
        serverBeforeCursor = oldest?.toPrivateCursor()
        serverAfterCursor = newest?.toPrivateCursor()
        hasMoreServerBefore = raw.size >= PRIVATE_HISTORY_PAGE_SIZE
        hasMoreServerAfter = false
    }

    private fun setInitialServerSearchCursors(messages: List<PrivateChatRepository.DecryptedPrivateMessage>) {
        val raw = messages.map { it.raw }
        val target = raw.firstOrNull { it.id == targetMessageId } ?: return
        val before = raw.count { privateMessageChronology.compare(it, target) < 0 }
        val after = raw.count { privateMessageChronology.compare(it, target) > 0 }
        serverBeforeCursor = raw.minWithOrNull(privateMessageChronology)?.toPrivateCursor()
        serverAfterCursor = raw.maxWithOrNull(privateMessageChronology)?.toPrivateCursor()
        hasMoreServerBefore = before >= PRIVATE_SEARCH_WINDOW_SIZE
        hasMoreServerAfter = after >= PRIVATE_SEARCH_WINDOW_SIZE
    }

    private fun installPrivateTimelineObservers() {
        if (readObserversInstalled) return
        readObserversInstalled = true
        binding.messagesRecyclerView.addOnScrollListener(privateTimelineScrollListener)
        activity.lifecycle.addObserver(readLifecycleObserver)
        activity.window.decorView.viewTreeObserver.takeIf { it.isAlive }
            ?.addOnWindowFocusChangeListener(windowFocusListener)
    }

    private fun removePrivateTimelineObservers() {
        if (!readObserversInstalled) return
        readObserversInstalled = false
        binding.messagesRecyclerView.removeOnScrollListener(privateTimelineScrollListener)
        activity.lifecycle.removeObserver(readLifecycleObserver)
        activity.window.decorView.viewTreeObserver.takeIf { it.isAlive }
            ?.removeOnWindowFocusChangeListener(windowFocusListener)
    }

    private fun maybeLoadPrivateHistoryAtEdges() {
        if (!historyUnlocked) return
        val layoutManager = binding.messagesRecyclerView.layoutManager as? LinearLayoutManager ?: return
        if (layoutManager.itemCount == 0) return
        if (layoutManager.findFirstVisibleItemPosition() in 0..PRIVATE_PAGE_EDGE_THRESHOLD) {
            loadPrivateHistory(PageDirection.BEFORE)
        }
        if (layoutManager.findLastVisibleItemPosition() >= layoutManager.itemCount - 1 - PRIVATE_PAGE_EDGE_THRESHOLD) {
            loadPrivateHistory(PageDirection.AFTER)
        }
    }

    private fun loadPrivateHistory(direction: PageDirection) {
        val scope = cacheScope ?: return
        val epoch = historyKeyEpoch ?: return
        val generation = historyGeneration
        val before = direction == PageDirection.BEFORE
        if (before && loadingBefore || !before && loadingAfter) return
        val online = networkAvailability.value != NetworkAvailability.NONE
        if (online) {
            val cursor = if (before) serverBeforeCursor else serverAfterCursor
            if (cursor == null || if (before) !hasMoreServerBefore else !hasMoreServerAfter) return
        } else {
            val cursor = if (before) privateCacheBeforeMessageId else privateCacheAfterMessageId
            if (cursor == null || if (before) !hasMoreCachedBefore else !hasMoreCachedAfter) return
        }

        if (before) loadingBefore = true else loadingAfter = true
        val requestGeneration = if (before) ++beforePageRequestGeneration else ++afterPageRequestGeneration
        val job = activity.lifecycleScope.launch {
            try {
                if (online) loadServerHistoryPage(direction, scope, epoch, generation)
                else loadCachedHistoryPage(direction, scope, epoch, generation)
            } finally {
                val currentRequestGeneration = if (before) beforePageRequestGeneration else afterPageRequestGeneration
                if (requestGeneration == currentRequestGeneration) {
                    if (before) {
                        loadingBefore = false
                        loadBeforeJob = null
                    } else {
                        loadingAfter = false
                        loadAfterJob = null
                    }
                }
            }
        }
        if (before) loadBeforeJob = job else loadAfterJob = job
    }

    private suspend fun loadCachedHistoryPage(
        direction: PageDirection,
        scope: CacheScope,
        epoch: Long,
        generation: Long,
    ) {
        val before = direction == PageDirection.BEFORE
        val cursor = (if (before) privateCacheBeforeMessageId else privateCacheAfterMessageId) ?: return
        val page = try {
            if (before) {
                chatCacheRepository.cachedPrivateMessagesPage(scope, chatId, cursor, PRIVATE_HISTORY_PAGE_SIZE)
            } else {
                chatCacheRepository.cachedPrivateMessagesAfterPage(scope, chatId, cursor, PRIVATE_HISTORY_PAGE_SIZE)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Failed to load cached private history page", error)
            return
        }
        if (!isCurrentHistory(scope, epoch, generation)) return

        val nextCursor = if (before) page.nextBeforeMessageId else page.nextAfterMessageId
        val advances = nextCursor != null && if (before) nextCursor < cursor else nextCursor > cursor
        if (before) {
            privateCacheBeforeMessageId = nextCursor.takeIf { advances }
            hasMoreCachedBefore = advances
        } else {
            privateCacheAfterMessageId = nextCursor.takeIf { advances }
            hasMoreCachedAfter = advances
        }

        val decrypted = decryptPrivateMessages(page.messages, scope, epoch, generation)
        if (!isCurrentHistory(scope, epoch, generation)) return
        privateTimeline.upsertAll(decrypted)
        renderPrivateTimeline(scope, epoch, generation, ScrollAfterSubmit.PRESERVE)
    }

    private suspend fun loadServerHistoryPage(
        direction: PageDirection,
        scope: CacheScope,
        epoch: Long,
        generation: Long,
    ) {
        val before = direction == PageDirection.BEFORE
        val cursor = (if (before) serverBeforeCursor else serverAfterCursor) ?: return
        val offsetBefore = if (before) PRIVATE_HISTORY_PAGE_SIZE else 0
        val offsetAfter = if (before) 0 else PRIVATE_HISTORY_PAGE_SIZE
        val result = fetchServerPageWithFallback(
            cursor = cursor,
            direction = direction,
            offsetBefore = offsetBefore,
            offsetAfter = offsetAfter,
            scope = scope,
            epoch = epoch,
            generation = generation,
        )
        if (!isCurrentHistory(scope, epoch, generation)) return
        if (result.isFailure) {
            Log.w(TAG, "Failed to load private history page", result.exceptionOrNull())
            return
        }
        if (!isCurrentHistory(scope, epoch, generation)) return
        val serverPage = result.getOrThrow()
        val messages = serverPage.messages
        val accepted = acceptPrivateHistoryPage(messages, scope, epoch, generation)
        if (!isCurrentHistory(scope, epoch, generation)) return

        val anchor = messages.firstOrNull { it.raw.id == serverPage.anchorMessageId }?.raw
        if (anchor == null) {
            if (before) hasMoreServerBefore = false else hasMoreServerAfter = false
            return
        }
        advanceServerCursor(direction, anchor, messages)
        privateTimeline.upsertAll(accepted)
        renderPrivateTimeline(scope, epoch, generation, ScrollAfterSubmit.PRESERVE)
    }

    private data class ServerPage(
        val anchorMessageId: Long,
        val messages: List<PrivateChatRepository.DecryptedPrivateMessage>,
    )

    private suspend fun fetchServerPageWithFallback(
        cursor: PrivateCursor,
        direction: PageDirection,
        offsetBefore: Int,
        offsetAfter: Int,
        scope: CacheScope,
        epoch: Long,
        generation: Long,
    ): Result<ServerPage> {
        val known = privateTimeline.snapshot().map { it.raw }
        val marker = cursor.toRawMarker()
        val adjacentKnownAnchors = if (direction == PageDirection.BEFORE) {
            known.filter { it.id != cursor.messageId && privateMessageChronology.compare(it, marker) > 0 }
                .sortedWith(privateMessageChronology) +
                known.filter { it.id != cursor.messageId && privateMessageChronology.compare(it, marker) < 0 }
                    .sortedWith(privateMessageChronology.reversed())
        } else {
            known.filter { it.id != cursor.messageId && privateMessageChronology.compare(it, marker) < 0 }
                .sortedWith(privateMessageChronology.reversed()) +
                known.filter { it.id != cursor.messageId && privateMessageChronology.compare(it, marker) > 0 }
                    .sortedWith(privateMessageChronology)
        }
        val anchors = (listOf(cursor.messageId) + adjacentKnownAnchors.map { it.id })
            .distinct()
            .take(PRIVATE_FALLBACK_ANCHOR_LIMIT + 1)
        var lastError: Throwable? = null
        for (anchorId in anchors) {
            if (!isCurrentHistory(scope, epoch, generation)) return Result.failure(CancellationException())
            val result = repo.listEncryptedMessages(chatId, anchorId, offsetBefore, offsetAfter)
            if (result.isSuccess) {
                if (!isCurrentHistory(scope, epoch, generation)) return Result.failure(CancellationException())
                val messages = decryptPrivateMessages(result.getOrThrow(), scope, epoch, generation)
                if (!isCurrentHistory(scope, epoch, generation)) return Result.failure(CancellationException())
                if (messages.any { it.raw.id == anchorId }) return Result.success(ServerPage(anchorId, messages))
                continue
            }
            val error = result.exceptionOrNull() ?: continue
            lastError = error
            if (!error.grpcErrorCode().equals(MessageErrorCodes.MESSAGE_NOT_FOUND, ignoreCase = true)) {
                return Result.failure(error)
            }
        }
        return Result.failure(lastError ?: IllegalStateException("Private history anchor was not found"))
    }

    private fun PrivateCursor.toRawMarker(): Shared.EncryptedMessage = Shared.EncryptedMessage.newBuilder()
        .setId(messageId)
        .setChatId(chatId)
        .setSentAt(com.google.protobuf.Timestamp.newBuilder().setSeconds(seconds).setNanos(nanos))
        .build()

    private fun advanceServerCursor(
        direction: PageDirection,
        anchor: Shared.EncryptedMessage,
        messages: List<PrivateChatRepository.DecryptedPrivateMessage>,
    ) {
        val before = direction == PageDirection.BEFORE
        val sideRows = messages.map { it.raw }.filter {
            val comparison = privateMessageChronology.compare(it, anchor)
            if (before) comparison < 0 else comparison > 0
        }
        val next = if (before) sideRows.minWithOrNull(privateMessageChronology)
        else sideRows.maxWithOrNull(privateMessageChronology)
        val progressed = next != null && if (before) {
            privateMessageChronology.compare(next, anchor) < 0
        } else {
            privateMessageChronology.compare(next, anchor) > 0
        }
        if (before) {
            serverBeforeCursor = next?.takeIf { progressed }?.toPrivateCursor()
            hasMoreServerBefore = progressed && sideRows.size >= PRIVATE_HISTORY_PAGE_SIZE
        } else {
            serverAfterCursor = next?.takeIf { progressed }?.toPrivateCursor()
            hasMoreServerAfter = progressed && sideRows.size >= PRIVATE_HISTORY_PAGE_SIZE
        }
    }

    private fun isAtBottom(): Boolean = !binding.messagesRecyclerView.canScrollVertically(1)

    private fun captureFirstVisibleMessageAnchor(): ScrollAnchor? {
        val recycler = binding.messagesRecyclerView
        val layoutManager = recycler.layoutManager as? LinearLayoutManager ?: return null
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        if (first < 0 || last < first) return null
        for (position in first..last) {
            val item = adapter.currentList.getOrNull(position) ?: continue
            if (item.type != MessageType.MESSAGE) continue
            val view = layoutManager.findViewByPosition(position) ?: continue
            return ScrollAnchor(item.messageId, layoutManager.getDecoratedTop(view))
        }
        return null
    }

    private fun renderPrivateTimeline(
        scope: CacheScope,
        epoch: Long,
        generation: Long,
        scrollAfterSubmit: ScrollAfterSubmit,
    ) {
        if (!isCurrentHistory(scope, epoch, generation)) return
        val anchor = if (scrollAfterSubmit == ScrollAfterSubmit.PRESERVE) captureFirstVisibleMessageAnchor() else null
        val wasAtBottom = isAtBottom()
        val items = privateTimeline.snapshot().map { it.toItem() }.toList()
        val renderGeneration = ++privateRenderGeneration
        adapter.submitList(items) {
            if (!isCurrentPrivateRender(scope, epoch, generation, renderGeneration)) return@submitList
            val recycler = binding.messagesRecyclerView
            when (scrollAfterSubmit) {
                ScrollAfterSubmit.PRESERVE -> if (anchor != null) {
                    recycler.doOnNextLayout {
                        if (!isCurrentPrivateRender(scope, epoch, generation, renderGeneration)) return@doOnNextLayout
                        val position = adapter.currentList.indexOfFirst {
                            it.type == MessageType.MESSAGE && it.messageId == anchor.messageId
                        }
                        if (position >= 0) {
                            (recycler.layoutManager as? LinearLayoutManager)
                                ?.scrollToPositionWithOffset(position, anchor.top)
                        }
                        requestVisibleReadReceipts()
                    }
                } else recycler.post {
                    if (isCurrentPrivateRender(scope, epoch, generation, renderGeneration)) requestVisibleReadReceipts()
                }
                ScrollAfterSubmit.TARGET -> {
                    val target = targetMessageId.takeIf { it > 0L }?.let { id ->
                        adapter.currentList.indexOfFirst { it.type == MessageType.MESSAGE && it.messageId == id }
                    } ?: -1
                    recycler.scrollToPosition(if (target >= 0) target else adapter.itemCount.coerceAtLeast(1) - 1)
                    recycler.post {
                        if (isCurrentPrivateRender(scope, epoch, generation, renderGeneration)) requestVisibleReadReceipts()
                    }
                }
                ScrollAfterSubmit.BOTTOM -> {
                    recycler.scrollToPosition(adapter.itemCount.coerceAtLeast(1) - 1)
                    recycler.post {
                        if (isCurrentPrivateRender(scope, epoch, generation, renderGeneration)) requestVisibleReadReceipts()
                    }
                }
            }
        }
    }

    private fun isCurrentPrivateRender(
        scope: CacheScope,
        epoch: Long,
        generation: Long,
        renderGeneration: Long,
    ): Boolean = renderGeneration == privateRenderGeneration && isCurrentHistory(scope, epoch, generation)

    private fun requestVisibleReadReceipts() {
        val active = isPrivateReadActive()
        if (!active) {
            readReceiptState.observe(active = false, eligibleCutoff = null)
            return
        }
        val recycler = binding.messagesRecyclerView
        if (recycler.hasPendingAdapterUpdates()) {
            readReceiptState.observe(active = true, eligibleCutoff = null)
            return
        }
        val layoutManager = recycler.layoutManager as? LinearLayoutManager ?: return
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        val visibleIds = if (first < 0 || last < first) emptyList() else (first..last).mapNotNull { position ->
            adapter.currentList.getOrNull(position)
                ?.takeIf { it.type == MessageType.MESSAGE && layoutManager.findViewByPosition(position) != null }
                ?.messageId
        }
        val cutoff = privateTimeline.visibleIncomingReadCutoff(visibleIds, accountUserId)
        val next = readReceiptState.observe(active = true, eligibleCutoff = cutoff) ?: return
        val scope = cacheScope ?: return
        val epoch = historyKeyEpoch ?: return
        sendReadReceipt(next, scope, epoch)
    }

    private fun isPrivateReadActive(): Boolean {
        if (activity.isFinishing || activity.isDestroyed ||
            activity.lifecycle.currentState != Lifecycle.State.RESUMED ||
            !activity.window.decorView.hasWindowFocus()
        ) return false
        val scope = cacheScope ?: return false
        val epoch = historyKeyEpoch ?: return false
        return isCurrentPrivateAccess(scope, epoch)
    }

    private fun sendReadReceipt(cutoff: Long, scope: CacheScope, epoch: Long) {
        val attempt = ++readReceiptAttempt
        readReceiptJob = activity.lifecycleScope.launch {
            val result = try {
                repo.markMessagesRead(chatId, cutoff)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            withContext(Dispatchers.Main.immediate) {
                if (attempt != readReceiptAttempt) return@withContext
                readReceiptJob = null
                if (!isCurrentPrivateAccess(scope, epoch)) {
                    readReceiptState.clear()
                    return@withContext
                }
                result.exceptionOrNull()?.let { Log.w(TAG, "Private read receipt failed", it) }
                val next = readReceiptState.complete(cutoff, result.isSuccess, isPrivateReadActive())
                if (next != null && isPrivateReadActive()) sendReadReceipt(next, scope, epoch)
            }
        }
    }

    private fun onSendClicked() {
        val snapshot = draftComposer?.captureForSend()
        val text = snapshot?.text ?: binding.messageEditText.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val expectedScope = cacheScope ?: return
        val expectedUserId = accountUserId
        val expectedDeviceId = accountDeviceId
        val expectedKeyEpoch = unlockedDraftKeyEpoch ?: return
        val composer = draftComposer
        val send = snapshot?.let { composer?.beginSend(it) }
        if (snapshot != null && send == null) return
        if (snapshot == null) binding.messageEditText.setText("")
        val protectedSend = snapshot != null
        val pendingText = AtomicReference(text)
        val fallbackText = if (protectedSend) null else text
        protectedChatDraftRepository.launchInApplication {
            var requestText: String? = null
            var restoreText = fallbackText
            var serverAccepted = false
            try {
                val prepared = send?.prepared?.await() ?: true
                val result = when {
                    !prepared -> Result.failure(IllegalStateException("Private chat draft could not be saved before sending."))
                    !isCurrentScope(expectedScope, expectedUserId, expectedDeviceId) ||
                        !repo.isDraftKeyCurrent(chatId, expectedKeyEpoch) ||
                        (send != null && !protectedChatDraftRepository.isCurrent(send.lease)) ->
                        Result.failure(IllegalStateException("Private chat access changed before sending."))
                    else -> {
                        requestText = pendingText.getAndSet(null)
                        repo.sendText(chatId, checkNotNull(requestText))
                    }
                }
                pendingText.set(null)
                requestText = null
                val sent = result.getOrNull()
                if (sent != null) {
                    serverAccepted = true
                    if (protectedSend && send != null) {
                        withContext(NonCancellable) { composer?.sendSucceeded(send) }
                    }
                    restoreText = null
                    if (isCurrentScope(expectedScope, expectedUserId, expectedDeviceId)) {
                        runCatching { chatCacheRepository.savePrivateMessages(expectedScope, chatId, listOf(sent.raw)) }
                    }
                    withContext(Dispatchers.Main.immediate) {
                        if (!isUiActive() || !isCurrentPrivateAccess(expectedScope, expectedKeyEpoch)) return@withContext
                        privateTimeline.upsert(sent)
                        renderPrivateTimeline(
                            expectedScope,
                            expectedKeyEpoch,
                            historyGeneration,
                            ScrollAfterSubmit.BOTTOM,
                        )
                    }
                } else {
                    val error = result.exceptionOrNull() ?: IllegalStateException("Private message send failed")
                    if (!protectedSend) {
                        withContext(Dispatchers.Main.immediate) {
                            if (isUiActive() && binding.messageEditText.text.isNullOrEmpty()) {
                                restoreText?.let { text ->
                                    binding.messageEditText.setText(text)
                                    binding.messageEditText.setSelection(text.length)
                                }
                            }
                        }
                    }
                    restoreText = null
                    withContext(Dispatchers.Main.immediate) {
                        if (!isUiActive()) return@withContext
                        if (activity.exitToLoginIfAccountRestricted(error)) return@withContext
                        Toast.makeText(
                            activity,
                            activity.accountRestrictionRpcMessage(error)
                                ?: activity.getString(R.string.private_chat_message_send_failed, error.message.orEmpty()),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } finally {
                requestText = null
                restoreText = null
                pendingText.set(null)
                if (!serverAccepted && send != null) composer?.sendFailed(send)
            }
        }
    }

    private fun isUiActive(): Boolean = !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun observeRealtime() {
        activity.lifecycleScope.launch {
            realtimeService.privateMessages
                .filter { it.chatId == chatId }
                .collect { event ->
                    val scope = cacheScope ?: return@collect
                    val epoch = historyKeyEpoch ?: unlockedDraftKeyEpoch ?: return@collect
                    val generation = historyGeneration
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    val decrypted = repo.decryptIncoming(chatId, event.message, epoch) ?: return@collect
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    privateTimeline.upsert(decrypted)
                    renderPrivateTimeline(scope, epoch, generation, ScrollAfterSubmit.PRESERVE)
                }
        }
        activity.lifecycleScope.launch {
            realtimeService.privateMessageEdits
                .filter { it.chatId == chatId }
                .collect { event ->
                    val scope = cacheScope ?: return@collect
                    val epoch = historyKeyEpoch ?: unlockedDraftKeyEpoch ?: return@collect
                    val generation = historyGeneration
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    val decrypted = repo.decryptIncoming(chatId, event.message, epoch) ?: return@collect
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    privateTimeline.upsert(decrypted)
                    renderPrivateTimeline(scope, epoch, generation, ScrollAfterSubmit.PRESERVE)
                }
        }
        activity.lifecycleScope.launch {
            realtimeService.privateMessageDeletes
                .filter { it.chatId == chatId }
                .collect { event ->
                    val scope = cacheScope ?: return@collect
                    val epoch = historyKeyEpoch ?: unlockedDraftKeyEpoch ?: return@collect
                    val generation = historyGeneration
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    privateTimeline.delete(event.messageId)
                    renderPrivateTimeline(scope, epoch, generation, ScrollAfterSubmit.PRESERVE)
                    if (event.messageId == targetMessageId) {
                        Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                        activity.finish()
                    }
                }
        }
    }

    private fun PrivateChatRepository.DecryptedPrivateMessage.toItem(): MessageItem {
        return MessageItem(
            messageId = raw.id,
            senderId = raw.senderId,
            text = plaintext ?: activity.getString(R.string.private_chat_decryption_failed),
            timestamp = raw.sentAt.seconds * 1000L,
            attachments = emptyList(),
            type = MessageType.MESSAGE
        )
    }

}
