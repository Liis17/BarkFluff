package com.barkfluff.client

import android.content.SharedPreferences
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import barkfluff.shared.Shared
import com.barkfluff.client.adapter.MessageAdapter
import com.barkfluff.client.adapter.MessageItem
import com.barkfluff.client.adapter.MessageType
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.ProtectedChatDraftKey
import com.barkfluff.client.cache.ProtectedChatDraftKind
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.databinding.ActivityChatBinding
import com.barkfluff.client.drafts.ProtectedChatComposerDraft
import com.barkfluff.client.drafts.ProtectedChatDraftRepository
import com.barkfluff.client.domain.gateway.ChatDirectoryGateway
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.repository.PrivateChatRepository
import com.barkfluff.client.security.AppLockGate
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

    companion object {
        private const val TAG = "PrivateChatController"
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
                if (restored && historyUnlocked && searchTargetKeyEpoch == null) loadHistory()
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
        historyLoadJob?.cancel()
        historyLoadJob = null
        historyUnlocked = false
        historyKeyEpoch = null
        unlockedDraftKeyEpoch = null
        unlockedComposerStarted = false
        draftComposer?.revoke()
        setInputEnabled(false)
        adapter.submitList(emptyList())
    }

    private fun isCurrentHistory(scope: CacheScope, epoch: Long, generation: Long): Boolean {
        if (generation != historyGeneration || cacheScope != scope) return false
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
            setInputEnabled(true)
            loadHistory(includeCache = true)
        }
    }

    private fun loadHistory(includeCache: Boolean = false) {
        historyLoadJob?.cancel()
        val generation = ++historyGeneration
        val scope = cacheScope ?: return
        val epoch = historyKeyEpoch ?: unlockedDraftKeyEpoch ?: return
        val fromLocalSearch = searchTargetKeyEpoch != null
        historyLoadJob = activity.lifecycleScope.launch {
            if (!isCurrentHistory(scope, epoch, generation)) return@launch
            if (includeCache || fromLocalSearch) {
                val cached = try {
                    if (fromLocalSearch) chatCacheRepository.cachedPrivateMessagesAround(scope, chatId, targetMessageId)
                    else chatCacheRepository.latestPrivateMessages(scope, chatId, limit = 50)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Failed to load cached private history", error)
                    emptyList()
                }
                if (!isCurrentHistory(scope, epoch, generation)) return@launch
                if (fromLocalSearch && cached.none { it.id == targetMessageId }) {
                    submitPrivateHistory(emptyList(), scope, epoch, generation, scrollToTarget = false)
                    Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val messages = withContext(Dispatchers.Default) {
                    cached.mapNotNull { repo.decryptIncoming(chatId, it) }
                }
                if (!isCurrentHistory(scope, epoch, generation)) return@launch
                if (messages.isNotEmpty()) showHistory(messages, scope, epoch, generation)
            }
            if (!isCurrentHistory(scope, epoch, generation)) return@launch
            historyUnlocked = true
            if (fromLocalSearch || networkAvailability.value == NetworkAvailability.NONE) return@launch
            val result = repo.listMessages(chatId, fromMessageId = 0, offsetBefore = 50, offsetAfter = 0)
            if (!isCurrentHistory(scope, epoch, generation)) return@launch
            result.onSuccess { messages ->
                val acceptedRaw = runCatching {
                    chatCacheRepository.savePrivateMessages(scope, chatId, messages.map { it.raw })
                }.getOrElse { messages.map { it.raw } }
                if (!isCurrentHistory(scope, epoch, generation)) return@onSuccess
                val accepted = withContext(Dispatchers.Default) {
                    acceptedRaw.mapNotNull { repo.decryptIncoming(chatId, it) }
                }
                if (!isCurrentHistory(scope, epoch, generation)) return@onSuccess
                showHistory(accepted, scope, epoch, generation)
                if (!AppLockGate.isContentLocked(activity)) {
                    accepted.maxOfOrNull { it.raw.id }?.let { repo.markMessagesRead(chatId, it) }
                }
            }.onFailure {
                Log.w(TAG, "Failed to load private history", it)
                if (adapter.currentList.isNotEmpty() || networkAvailability.value == NetworkAvailability.NONE) return@onFailure
                Toast.makeText(
                    activity,
                    activity.getString(R.string.private_chat_history_load_failed, it.message.orEmpty()),
                    Toast.LENGTH_LONG
                ).show()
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
                        if (!isUiActive()) return@withContext
                        val newList = adapter.currentList + sent.toItem()
                        adapter.submitList(newList) {
                            binding.messagesRecyclerView.scrollToPosition(adapter.itemCount.coerceAtLeast(1) - 1)
                        }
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
                    if (event.message.senderId == globalParam.userId) return@collect
                    val decrypted = repo.decryptIncoming(chatId, event.message) ?: return@collect
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    val newList = adapter.currentList + decrypted.toItem()
                    submitPrivateHistory(newList, scope, epoch, generation, scrollToTarget = false)
                    if (!AppLockGate.isContentLocked(activity)) {
                        repo.markMessagesRead(chatId, event.message.id)
                    }
                }
        }
        activity.lifecycleScope.launch {
            realtimeService.privateMessageEdits
                .filter { it.chatId == chatId }
                .collect { event ->
                    val scope = cacheScope ?: return@collect
                    val epoch = historyKeyEpoch ?: unlockedDraftKeyEpoch ?: return@collect
                    if (searchTargetKeyEpoch != null) {
                        loadHistory()
                        return@collect
                    }
                    val generation = historyGeneration
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    val decrypted = repo.decryptIncoming(chatId, event.message) ?: return@collect
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    val current = adapter.currentList
                    val index = current.indexOfFirst { it.type == MessageType.MESSAGE && it.messageId == event.message.id }
                    if (index < 0) return@collect
                    submitPrivateHistory(current.toMutableList().apply { this[index] = decrypted.toItem() },
                        scope, epoch, generation, scrollToTarget = false)
                }
        }
        activity.lifecycleScope.launch {
            realtimeService.privateMessageDeletes
                .filter { it.chatId == chatId }
                .collect { event ->
                    val scope = cacheScope ?: return@collect
                    val epoch = historyKeyEpoch ?: unlockedDraftKeyEpoch ?: return@collect
                    if (searchTargetKeyEpoch != null) loadHistory()
                    val generation = historyGeneration
                    if (!isCurrentHistory(scope, epoch, generation)) return@collect
                    val updated = adapter.currentList.filterNot {
                        it.type == MessageType.MESSAGE && it.messageId == event.messageId
                    }
                    submitPrivateHistory(updated, scope, epoch, generation, scrollToTarget = false)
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

    private fun showHistory(
        messages: List<PrivateChatRepository.DecryptedPrivateMessage>,
        scope: CacheScope,
        epoch: Long,
        generation: Long,
    ) {
        if (!isCurrentHistory(scope, epoch, generation)) return
        val items = messages.map { it.toItem() }
        if (targetMessageId > 0L && items.none { it.messageId == targetMessageId }) {
            Toast.makeText(activity, R.string.search_message_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        submitPrivateHistory(items, scope, epoch, generation, scrollToTarget = true)
    }

    private fun submitPrivateHistory(
        items: List<MessageItem>,
        scope: CacheScope,
        epoch: Long,
        generation: Long,
        scrollToTarget: Boolean,
    ) {
        if (!isCurrentHistory(scope, epoch, generation)) return
        adapter.submitList(items) {
            if (!isCurrentHistory(scope, epoch, generation)) {
                adapter.submitList(emptyList())
                return@submitList
            }
            if (!scrollToTarget) return@submitList
            val target = targetMessageId.takeIf { it > 0L }?.let { id ->
                items.indexOfFirst { it.type == MessageType.MESSAGE && it.messageId == id }
            } ?: -1
            binding.messagesRecyclerView.scrollToPosition(if (target >= 0) target else adapter.itemCount.coerceAtLeast(1) - 1)
        }
    }
}
