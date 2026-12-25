package com.barkfluff.client

import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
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
import com.barkfluff.client.drafts.secretChatDraftBindingId
import com.barkfluff.client.crypto.E2EBootstrap
import com.barkfluff.client.grpc.GrpcApiTransport
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.repository.SecretChatRepository
import com.barkfluff.client.utils.accountRestrictionRpcMessage
import com.barkfluff.client.utils.exitToLoginIfAccountRestricted
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

sealed interface SecretSendOutcome {
    data object Sent : SecretSendOutcome
    data class SendFailed(val error: Throwable) : SecretSendOutcome
    data class HistoryFailed(val error: Throwable) : SecretSendOutcome
}

/** A definite server send is never reported as a send failure because local history failed. */
internal suspend fun sendThenRefresh(
    send: suspend () -> Result<*>,
    refresh: suspend () -> Unit,
    onServerAccepted: suspend () -> Unit = {},
): SecretSendOutcome {
    val result = try {
        send()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return SecretSendOutcome.SendFailed(e)
    }
    result.exceptionOrNull()?.let { return SecretSendOutcome.SendFailed(it) }
    try {
        withContext(NonCancellable) { onServerAccepted() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("SecretChatController", "Could not finalize an accepted secret send", e)
    }
    return try {
        refresh()
        SecretSendOutcome.Sent
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        SecretSendOutcome.HistoryFailed(e)
    }
}

/**
 * Контроллер секретного чата (E2E через Signal Double Ratchet). Рендерит в общий shell
 * ChatActivity (ActivityChatBinding + MessageAdapter). Порт логики бывшего SecretChatActivity.
 *
 * История не грузится с сервера (сервер её не хранит) — только локальный кэш + realtime
 * в рамках активной сессии.
 */
class SecretChatController(
    private val activity: AppCompatActivity,
    private val binding: ActivityChatBinding,
    private val adapter: MessageAdapter,
    private val repo: SecretChatRepository,
    private val chatCacheRepository: ChatCacheRepository,
    private val protectedChatDraftRepository: ProtectedChatDraftRepository,
    private val realtimeService: RealtimeService,
    private val globalParam: GlobalParam,
    private val chat: SecretChatRepository.SecretChat,
    private val playMessageSound: (Boolean) -> Unit,
) {

    private val cacheScope: CacheScope? = CacheScope.from(globalParam)
    private var draftComposer: ProtectedChatComposerDraft? = null
    private var activeChat: SecretChatRepository.SecretChat? = null
    private var activeDraftBindingId: String? = null

    // Секретные сообщения идентифицируются строкой (envelope.messageId), а MessageItem требует
    // Long — держим стабильный маппинг в рамках сессии, чтобы DiffUtil корректно различал элементы.
    private val idMap = HashMap<String, Long>()
    private var idCounter = 0L

    private fun longIdFor(stringId: String): Long = idMap.getOrPut(stringId) { ++idCounter }

    companion object {
        private const val TAG = "SecretChatController"
        private const val SELF_LABEL = "Вы"
    }

    private val historyMutex = Mutex()

    fun start() {
        setInputEnabled(false)
        binding.messageEditText.setHint(R.string.hint_secret_message)
        binding.sendButton.setOnClickListener { onSendClicked() }
        loadCachedHistory()
        observeChatState()

        observeRealtime()
    }

    private fun setupDraftComposer(current: SecretChatRepository.SecretChat, bindingId: String) {
        val scope = cacheScope ?: return
        val applicationContext = activity.applicationContext
        val secretRepository = repo
        val currentChatId = current.id
        val expectedUserId = globalParam.userId
        val expectedDeviceId = globalParam.deviceId
        draftComposer = ProtectedChatComposerDraft.secretChat(
            activity = activity,
            editText = binding.messageEditText,
            drafts = protectedChatDraftRepository,
            key = ProtectedChatDraftKey(scope, globalParam.deviceId, chat.id, ProtectedChatDraftKind.SECRET),
            bindingId = bindingId,
            canAccess = { requestedBinding ->
                val currentGlobal = GlobalParam(applicationContext)
                CacheScope.from(currentGlobal) == scope && currentGlobal.userId == expectedUserId &&
                    currentGlobal.deviceId == expectedDeviceId && withContext(Dispatchers.IO) {
                        secretRepository.getChat(currentChatId)?.let { latest ->
                            val sessionBindingId = latest.sessionBindingId
                            latest.accepted && sessionBindingId != null &&
                                secretChatDraftBindingId(latest) == requestedBinding &&
                                secretRepository.hasCurrentSessionBinding(currentChatId, sessionBindingId)
                        } == true
                    }
            },
        )
    }

    private fun observeChatState() {
        activity.lifecycleScope.launch {
            val state = repo.observeChat(chat.id)
            withContext(Dispatchers.IO) { repo.refreshActiveSessionBinding(chat.id) }
            state.collect { current -> updateComposerAccess(current) }
        }
    }

    private suspend fun updateComposerAccess(current: SecretChatRepository.SecretChat?) {
        val sessionBindingId = current?.sessionBindingId
        val scope = cacheScope
        if (sessionBindingId != activeChat?.sessionBindingId) {
            activeChat = null
            activeDraftBindingId = null
            setInputEnabled(false)
            draftComposer?.revoke()
        }
        if (current == null || scope == null || !isCurrentScope(scope) ||
            !withContext(Dispatchers.IO) { repo.hasActiveSession(current) }) {
            activeChat = null
            activeDraftBindingId = null
            draftComposer?.revoke()
            setInputEnabled(false)
            return
        }

        if (sessionBindingId.isNullOrBlank()) {
            activeChat = current.copy(initialPlaintext = "")
            activeDraftBindingId = null
            draftComposer?.revoke()
            setInputEnabled(true)
            return
        }
        val draftBindingId = secretChatDraftBindingId(current)
        if (activeDraftBindingId == draftBindingId && draftComposer?.isActivated == true &&
            withContext(Dispatchers.IO) { repo.hasCurrentSessionBinding(current.id, sessionBindingId) }) {
            activeChat = current.copy(initialPlaintext = "")
            setInputEnabled(true)
            return
        }

        setInputEnabled(false)
        if (draftComposer == null) {
            setupDraftComposer(current, draftBindingId)
        }
        val activation = runCatching {
            draftComposer?.rebind(draftBindingId)
        }
        activation.onFailure { Log.w(TAG, "Could not restore secret chat draft", it) }

        val stillAvailable = activation.isSuccess && draftComposer?.isActivated == true && isCurrentScope(scope) && withContext(Dispatchers.IO) {
            repo.hasActiveSession(chat.id, sessionBindingId)
        }
        if (stillAvailable) {
            activeChat = current.copy(initialPlaintext = "")
            activeDraftBindingId = draftBindingId
            setInputEnabled(true)
        } else {
            activeChat = null
            activeDraftBindingId = null
            draftComposer?.revoke()
            setInputEnabled(false)
        }
    }

    private fun isCurrentScope(scope: CacheScope): Boolean {
        val current = GlobalParam(activity.applicationContext)
        return CacheScope.from(current) == scope &&
            current.userId == globalParam.userId &&
            current.deviceId == globalParam.deviceId
    }

    private fun setInputEnabled(enabled: Boolean) {
        binding.messageEditText.isEnabled = enabled
        binding.sendButton.isEnabled = enabled
    }

    private fun loadCachedHistory() {
        activity.lifecycleScope.launch {
            try {
                refreshHistory()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not recover secret history", e)
            }
        }
    }

    private suspend fun refreshHistory() = historyMutex.withLock {
        val scope = checkNotNull(cacheScope) { "Secret history requires an account scope" }
        val attemptedAcks = repo.persistPendingHistory(chat.id) { message ->
            chatCacheRepository.saveSecretMessage(scope, chat.id, message.messageId,
                if (message.senderUserId == globalParam.userId) SELF_LABEL else "ID ${message.senderUserId}",
                message.plaintext, message.sentAtMillis)
        }
        val messages = chatCacheRepository.latestSecretMessages(scope, chat.id, limit = 50)
        val items = messages.map {
            MessageItem(
                messageId = longIdFor(it.messageId),
                senderId = if (it.senderLabel == SELF_LABEL) globalParam.userId else chat.peerUserId,
                text = it.plaintext, timestamp = it.sentAtMillis,
                attachments = emptyList(), type = MessageType.MESSAGE,
            )
        }
        if (isUiActive()) {
            adapter.submitList(items) {
                binding.messagesRecyclerView.scrollToPosition(adapter.itemCount.coerceAtLeast(1) - 1)
            }
        }
        attemptedAcks
    }

    private fun onSendClicked() {
        val sendChat = activeChat ?: return
        val snapshot = draftComposer?.captureForSend()
        val expectedSessionBindingId = sendChat.sessionBindingId
        if (expectedSessionBindingId == null) {
            if (snapshot != null) return
        } else if (snapshot == null || snapshot.bindingId != activeDraftBindingId ||
            snapshot.bindingId != secretChatDraftBindingId(sendChat)) return
        val text = snapshot?.text ?: binding.messageEditText.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val expectedScope = cacheScope
        val acceptedComposer = draftComposer
        val send = snapshot?.let { acceptedComposer?.beginSend(it) }
        if (snapshot != null && send == null) return
        if (snapshot == null) binding.messageEditText.setText("")
        val protectedSend = snapshot != null
        val pendingText = AtomicReference(text)
        val fallbackText = if (protectedSend) null else text
        protectedChatDraftRepository.launchInApplication {
            var restoreText = fallbackText
            var serverAccepted = false
            try {
                val prepared = send?.prepared?.await() ?: true
                val outcome = sendThenRefresh(
                    send = {
                        var requestText: String? = null
                        try {
                            if (!prepared) {
                                pendingText.set(null)
                                Result.failure<GrpcApiTransport.SecretMessageSent>(
                                    IllegalStateException("Secret chat draft could not be saved before sending."),
                                )
                            } else if (expectedScope != null && isCurrentScope(expectedScope) &&
                                (send == null || protectedChatDraftRepository.isCurrent(send.lease)) &&
                                repo.hasActiveSession(sendChat)
                            ) {
                                requestText = pendingText.getAndSet(null)
                                repo.sendMessage(sendChat, checkNotNull(requestText), expectedSessionBindingId)
                            } else {
                                pendingText.set(null)
                                Result.failure<GrpcApiTransport.SecretMessageSent>(
                                    IllegalStateException("Secret chat session changed before send."),
                                )
                            }
                        } finally {
                            requestText = null
                        }
                    },
                    onServerAccepted = {
                        serverAccepted = true
                        if (protectedSend && send != null) acceptedComposer?.sendSucceeded(send)
                        restoreText = null
                        withContext(Dispatchers.Main.immediate) { playMessageSound(true) }
                    },
                    refresh = {
                        withContext(Dispatchers.Main.immediate) {
                            if (isUiActive()) refreshHistory()
                        }
                    }
                )
                pendingText.set(null)
                withContext(Dispatchers.Main.immediate) {
                    if (!isUiActive()) return@withContext
                    when (outcome) {
                        is SecretSendOutcome.Sent -> Unit
                        is SecretSendOutcome.SendFailed -> {
                            if (!protectedSend && binding.messageEditText.text.isNullOrEmpty()) {
                                restoreText?.let { text ->
                                    binding.messageEditText.setText(text)
                                    binding.messageEditText.setSelection(text.length)
                                }
                            }
                            if (activity.exitToLoginIfAccountRestricted(outcome.error)) return@withContext
                            Toast.makeText(activity,
                                activity.accountRestrictionRpcMessage(outcome.error)
                                    ?: activity.getString(R.string.private_chat_message_send_failed, outcome.error.message.orEmpty()),
                                Toast.LENGTH_LONG).show()
                        }
                        is SecretSendOutcome.HistoryFailed -> {
                            Log.w(TAG, "Sent secret message is not in local history yet", outcome.error)
                            Toast.makeText(activity, R.string.secret_message_history_failed, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } finally {
                restoreText = null
                pendingText.set(null)
                if (!serverAccepted && send != null) acceptedComposer?.sendFailed(send)
            }
        }
    }

    private fun isUiActive(): Boolean = !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun observeRealtime() {
        activity.lifecycleScope.launch {
            realtimeService.secretMessages
                .filter {
                    it.envelope.senderUserId == chat.peerUserId &&
                        it.envelope.senderDeviceId == chat.peerDeviceId
                }
                .collect { event ->
                    repo.decryptIncoming(event.envelope)
                        .onSuccess { decrypted ->
                            playMessageSound(false)
                            try {
                                val attemptedAcks = refreshHistory()
                                if (decrypted.messageId !in attemptedAcks) repo.ack(decrypted.messageId)
                                if (decrypted.isPrekeyMessage) {
                                    activity.lifecycleScope.launch(Dispatchers.IO) {
                                        E2EBootstrap.ensurePrekeyBundleRegistered(activity.applicationContext)
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "Could not persist incoming secret message", e)
                            }
                        }
                        .onFailure {
                            Log.w(TAG, "Failed to decrypt incoming secret envelope", it)
                        }
                }
        }
    }
}
