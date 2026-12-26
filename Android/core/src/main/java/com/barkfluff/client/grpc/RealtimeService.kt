package com.barkfluff.client.grpc

import android.content.Context
import android.net.Network
import android.os.SystemClock
import android.util.Log
import com.barkfluff.client.data.NotificationOwner
import com.barkfluff.client.domain.gateway.MessageGateway
import barkfluff.onliner.OnlinerApiOuterClass
import barkfluff.updates.UpdatesApiOuterClass
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.bft.BftProxyManager
import com.barkfluff.client.crypto.CryptoStoreScope
import com.barkfluff.client.perf.PerfTrace
import io.grpc.Status
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Updates шлёт пустой NewMessageEvent сразу после подписки и как heartbeat (keep-alive для прокси):
 * без chat_id и сообщения. Такие события не являются сообщениями и не должны попадать в UI.
 */
internal fun UpdatesApiOuterClass.NewMessageEvent.isHeartbeat(): Boolean =
    chatId.isBlank() || !hasMessage() || message.id <= 0L

/** A subscription is ready only after its first response, which may be an empty heartbeat. */
internal fun <T> Flow<T>.reportFirstMessagesResponse(
    onConnected: () -> Unit,
): Flow<T> = flow {
    var firstResponse = true
    collect { event ->
        if (firstResponse) {
            firstResponse = false
            onConnected()
        }
        emit(event)
    }
}

internal fun UpdatesApiOuterClass.MessageReadEvent.readByCurrentUser(userId: Long): Boolean =
    userId > 0 && chatId.isNotBlank() && messageId > 0 && userId in newReadByList

/** Каналы, созданные процессом (FCM, воркер) дольше этого до открытия UI, могли быть тихо закрыты NAT. */
internal const val STALE_CHANNELS_MS = 60_000L

/** Стрим, проживший столько без ошибки, считается установившимся: счётчик попыток начинается заново. */
internal const val STABLE_STREAM_MS = 30_000L

/**
 * Решение о пересоздании каналов на resume. После ухода в фон — всегда: Android обрывает соединения
 * фоновых приложений уже за секунды (замер на Pixel 10 Pro: после 10 с фона стримы сразу UNAVAILABLE).
 * Не пересоздаются только каналы холодного старта, созданные меньше [STALE_CHANNELS_MS] назад.
 */
internal fun shouldRecreateChannelsOnResume(networkChanged: Boolean, wasPaused: Boolean, idleMs: Long): Boolean =
    networkChanged || wasPaused || idleMs >= STALE_CHANNELS_MS

/** Equal jitter: половина паузы фиксирована, половина случайна, чтобы ~20 стримов не переподключались строем. */
internal fun jitteredBackoff(backoffMs: Long, random: Random = Random.Default): Long =
    backoffMs / 2 + random.nextLong(backoffMs / 2 + 1)

/**
 * Сервис реального времени — подписывается на обновления сообщений, прочтений и онлайн-статусов.
 * Аналог RealtimeUpdateService + OnlineStatusService из WPF клиента.
 *
 * Использует типизированный GrpcClientRegistry для всех gRPC стримов.
 * Поддерживает resume/pause для корректной работы при сворачивании/разворачивании.
 */
class RealtimeService(
    private val context: Context,
    private val clientRegistry: GrpcClientRegistry,
    private val tokenCoordinator: TokenCoordinator,
    private val messageGateway: MessageGateway,
    private val sideEffects: RealtimeSideEffects? = null
) {
    private val bftProxyManager = BftProxyManager.get(context.applicationContext)

    data class ScopedSecretChatInvite(
        val scopeId: String,
        val event: UpdatesApiOuterClass.SecretChatInviteEvent,
    )

    data class ScopedSecretChatResolution(
        val scopeId: String,
        val event: UpdatesApiOuterClass.SecretChatInviteResolutionEvent,
    )

    companion object {
        private const val TAG = "RealtimeService"
        private const val ONLINE_PING_INTERVAL_MS = 3000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val BASE_BACKOFF_MS = 2000L
        private const val TOKEN_REFRESH_AFTER_ATTEMPTS = 3
        private const val NETWORK_CHANGE_DEBOUNCE_MS = 1000L
        private const val DEDUP_MAX_SIZE = 1000
    }

    enum class ConnectionState { IDLE, DISCONNECTED, CONNECTING, CONNECTED }

    // Public event flows
    private val _newMessages = MutableSharedFlow<UpdatesApiOuterClass.NewMessageEvent>(extraBufferCapacity = 64)
    val newMessages: SharedFlow<UpdatesApiOuterClass.NewMessageEvent> = _newMessages

    private val _messagesRead = MutableSharedFlow<UpdatesApiOuterClass.MessageReadEvent>(extraBufferCapacity = 64)
    val messagesRead: SharedFlow<UpdatesApiOuterClass.MessageReadEvent> = _messagesRead

    private val _onlineStatuses = MutableSharedFlow<OnlinerApiOuterClass.UserOnlineStatus>(extraBufferCapacity = 64)
    val onlineStatuses: SharedFlow<OnlinerApiOuterClass.UserOnlineStatus> = _onlineStatuses

    private val _typingEvents = MutableSharedFlow<OnlinerApiOuterClass.TypingEvent>(extraBufferCapacity = 64)
    val typingEvents: SharedFlow<OnlinerApiOuterClass.TypingEvent> = _typingEvents

    private val _messageEdited = MutableSharedFlow<UpdatesApiOuterClass.MessageEditedEvent>(extraBufferCapacity = 64)
    val messageEdited: SharedFlow<UpdatesApiOuterClass.MessageEditedEvent> = _messageEdited

    private val _messageDeleted = MutableSharedFlow<UpdatesApiOuterClass.MessageDeletedEvent>(extraBufferCapacity = 64)
    val messageDeleted: SharedFlow<UpdatesApiOuterClass.MessageDeletedEvent> = _messageDeleted

    private val _messagePinned = MutableSharedFlow<UpdatesApiOuterClass.MessagePinnedEvent>(extraBufferCapacity = 64)
    val messagePinned: SharedFlow<UpdatesApiOuterClass.MessagePinnedEvent> = _messagePinned

    private val _messageUnpinned = MutableSharedFlow<UpdatesApiOuterClass.MessageUnpinnedEvent>(extraBufferCapacity = 64)
    val messageUnpinned: SharedFlow<UpdatesApiOuterClass.MessageUnpinnedEvent> = _messageUnpinned

    private val _allMessagesUnpinned = MutableSharedFlow<UpdatesApiOuterClass.AllMessagesUnpinnedEvent>(extraBufferCapacity = 16)
    val allMessagesUnpinned: SharedFlow<UpdatesApiOuterClass.AllMessagesUnpinnedEvent> = _allMessagesUnpinned

    private val _chatHidden = MutableSharedFlow<UpdatesApiOuterClass.ChatHiddenEvent>(extraBufferCapacity = 16)
    val chatHidden: SharedFlow<UpdatesApiOuterClass.ChatHiddenEvent> = _chatHidden

    // Сигнал без данных: папки чатов изменились на любом устройстве пользователя.
    // Подряд идущие сигналы схлопываются — подписчик всё равно перечитывает папки целиком.
    private val _chatFoldersChanged = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val chatFoldersChanged: SharedFlow<Unit> = _chatFoldersChanged

    // Архив, закрепление и «непрочитанный» на любом устройстве. Событие несёт состояние чата целиком.
    private val _chatListStateChanged = MutableSharedFlow<UpdatesApiOuterClass.ChatListStateChangedEvent>(
        extraBufferCapacity = 64,
    )
    val chatListStateChanged: SharedFlow<UpdatesApiOuterClass.ChatListStateChangedEvent> = _chatListStateChanged

    // --- Приватные чаты (user-scope) ---
    private val _privateMessages = MutableSharedFlow<UpdatesApiOuterClass.NewEncryptedMessageEvent>(extraBufferCapacity = 64)
    val privateMessages: SharedFlow<UpdatesApiOuterClass.NewEncryptedMessageEvent> = _privateMessages

    private val _privateMessageEdits = MutableSharedFlow<UpdatesApiOuterClass.EncryptedMessageEditedEvent>(extraBufferCapacity = 64)
    val privateMessageEdits: SharedFlow<UpdatesApiOuterClass.EncryptedMessageEditedEvent> = _privateMessageEdits

    private val _privateMessageDeletes = MutableSharedFlow<UpdatesApiOuterClass.EncryptedMessageDeletedEvent>(extraBufferCapacity = 64)
    val privateMessageDeletes: SharedFlow<UpdatesApiOuterClass.EncryptedMessageDeletedEvent> = _privateMessageDeletes

    private val _privateMessagesRead = MutableSharedFlow<UpdatesApiOuterClass.PrivateMessagesReadEvent>(extraBufferCapacity = 64)
    val privateMessagesRead: SharedFlow<UpdatesApiOuterClass.PrivateMessagesReadEvent> = _privateMessagesRead

    private val _privateChatInvites = MutableSharedFlow<UpdatesApiOuterClass.PrivateChatInviteEvent>(extraBufferCapacity = 32)
    val privateChatInvites: SharedFlow<UpdatesApiOuterClass.PrivateChatInviteEvent> = _privateChatInvites

    private val _privateChatInviteResolutions = MutableSharedFlow<UpdatesApiOuterClass.PrivateChatInviteResolutionEvent>(extraBufferCapacity = 32)
    val privateChatInviteResolutions: SharedFlow<UpdatesApiOuterClass.PrivateChatInviteResolutionEvent> = _privateChatInviteResolutions

    // --- Секретные чаты (device-scope) ---
    private val _secretChatInvites = MutableSharedFlow<UpdatesApiOuterClass.SecretChatInviteEvent>(extraBufferCapacity = 16)
    val secretChatInvites: SharedFlow<UpdatesApiOuterClass.SecretChatInviteEvent> = _secretChatInvites

    private val _scopedSecretChatInvites = MutableSharedFlow<ScopedSecretChatInvite>(extraBufferCapacity = 16)
    val scopedSecretChatInvites: SharedFlow<ScopedSecretChatInvite> = _scopedSecretChatInvites

    private val _secretChatResolutions = MutableSharedFlow<UpdatesApiOuterClass.SecretChatInviteResolutionEvent>(extraBufferCapacity = 16)
    val secretChatResolutions: SharedFlow<UpdatesApiOuterClass.SecretChatInviteResolutionEvent> = _secretChatResolutions

    private val _scopedSecretChatResolutions = MutableSharedFlow<ScopedSecretChatResolution>(extraBufferCapacity = 16)
    val scopedSecretChatResolutions: SharedFlow<ScopedSecretChatResolution> = _scopedSecretChatResolutions

    private val _secretMessages = MutableSharedFlow<UpdatesApiOuterClass.NewSecretMessageEvent>(extraBufferCapacity = 64)
    val secretMessages: SharedFlow<UpdatesApiOuterClass.NewSecretMessageEvent> = _secretMessages

    private val _connectionState = MutableStateFlow(ConnectionState.IDLE)
    val connectionState: StateFlow<ConnectionState> = _connectionState
    private val _messagesConnectionEpoch = MutableStateFlow(0L)
    val messagesConnectionEpoch: StateFlow<Long> = _messagesConnectionEpoch

    // Internal state
    private val globalParam = GlobalParam(context)
    @Volatile
    private var serviceScope: CoroutineScope? = null
    private val seenMessageIds = LinkedHashSet<Triple<NotificationOwner, String, Long>>()

    @Volatile
    private var hasEstablishedMessagesConnection = false

    /** Поколение каналов: растёт при каждом recreateAllClients из стримов, resume() и смены сети. */
    private val clientsGeneration = AtomicInteger()

    private val createdAtElapsedMs = SystemClock.elapsedRealtime()

    @Volatile
    private var wasPaused = false

    @Volatile
    private var defaultNetwork: Network? = null

    /** Смена сети, после которой каналы ещё не пересозданы; выполняет отложенная job или resume(). */
    private val networkChangePending = AtomicBoolean(false)

    private var networkChangeJob: Job? = null

    // Online subscription state
    @Volatile
    private var subscribedUserIds: List<Long> = emptyList()

    // Typing subscription state
    @Volatile
    private var subscribedTypingChatIds: List<String> = emptyList()

    /**
     * Возобновляет стримы реального времени.
     * Безопасно вызывать повторно — пересоздаёт scope если предыдущий был отменён.
     */
    fun resume() {
        // Если scope ещё активен, ничего не делаем
        val currentScope = serviceScope
        if (currentScope != null && currentScope.isActive) {
            Log.v(TAG, "resume: scope already active, skipping")
            return
        }

        // Пользователь не вошёл — стримы бессмысленны, сервер вернёт 401 на каждый
        if (globalParam.refreshToken.isNullOrBlank()) {
            Log.i(TAG, "resume: пропущено — пользователь не авторизован")
            return
        }

        Log.i(TAG, "Resuming realtime streams")

        val idleMs = SystemClock.elapsedRealtime() - createdAtElapsedMs
        if (shouldRecreateChannelsOnResume(networkChangePending.getAndSet(false), wasPaused, idleMs)) {
            // Старые каналы после фона могли сломаться (оборванные сокеты, DNS failure).
            clientsGeneration.incrementAndGet()
            clientRegistry.recreateAllClients(globalParam, context)
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serviceScope = scope

        scope.launch { streamWithReconnect("NewMessages", reportsConnectionState = true) { collectNewMessages() } }
        scope.launch { streamWithReconnect("MessagesRead") { collectMessagesRead() } }
        scope.launch { streamWithReconnect("MessagesEdited") { collectMessagesEdited() } }
        scope.launch { streamWithReconnect("MessagesDeleted") { collectMessagesDeleted() } }
        scope.launch { streamWithReconnect("MessagesPinned") { collectMessagesPinned() } }
        scope.launch { streamWithReconnect("MessagesUnpinned") { collectMessagesUnpinned() } }
        scope.launch { streamWithReconnect("AllMessagesUnpinned") { collectAllMessagesUnpinned() } }
        // Ноды до DeleteChat не знают этот RPC — UNIMPLEMENTED завершает только этот стрим.
        scope.launch { streamWithReconnect("ChatHidden", stopOnUnimplemented = true) { collectChatHidden() } }
        // Ноды без синхронизации папок не знают этот RPC — UNIMPLEMENTED завершает только этот стрим.
        scope.launch { streamWithReconnect("ChatFoldersChanged", stopOnUnimplemented = true) { collectChatFoldersChanged() } }
        // Ноды без архива и закрепления не знают этот RPC — UNIMPLEMENTED завершает только этот стрим.
        scope.launch { streamWithReconnect("ChatListStateChanged", stopOnUnimplemented = true) { collectChatListStateChanged() } }
        scope.launch { streamWithReconnect("OnlineStatus") { collectOnlineStatus() } }
        scope.launch { streamWithReconnect("Typing") { collectTyping() } }
        // E2E приватные чаты (user-scope)
        scope.launch { streamWithReconnect("PrivateMessages") { collectPrivateMessages() } }
        scope.launch { streamWithReconnect("PrivateMessageEdits") { collectPrivateMessageEdits() } }
        scope.launch { streamWithReconnect("PrivateMessageDeletes") { collectPrivateMessageDeletes() } }
        scope.launch { streamWithReconnect("PrivateMessagesRead") { collectPrivateMessagesRead() } }
        scope.launch { streamWithReconnect("PrivateChatInvites") { collectPrivateChatInvites() } }
        scope.launch { streamWithReconnect("PrivateChatInviteResolutions") { collectPrivateChatInviteResolutions() } }
        // E2E секретные чаты (device-scope)
        scope.launch { streamWithReconnect("SecretChatInvites") { collectSecretChatInvites() } }
        scope.launch { streamWithReconnect("SecretChatResolutions") { collectSecretChatResolutions() } }
        scope.launch { streamWithReconnect("SecretMessages") { collectSecretMessages() } }
        scope.launch { onlinePingLoop() }
        sideEffects?.reconcileNotifications()
        // Сеть могла смениться, пока scope ещё не был назначен.
        if (networkChangePending.get()) scheduleNetworkRecreate(scope)
    }

    /**
     * Приостанавливает все стримы (при сворачивании приложения).
     * Каналы НЕ закрываются — они управляются GrpcClientRegistry.
     */
    fun pause() {
        Log.i(TAG, "Pausing realtime streams")
        _connectionState.value = if (hasEstablishedMessagesConnection) {
            ConnectionState.DISCONNECTED
        } else {
            ConnectionState.IDLE
        }
        serviceScope?.cancel()
        serviceScope = null
        wasPaused = true
    }

    /**
     * Сообщает о новой сети по умолчанию (ConnectivityManager default network callback).
     * Первая сеть после старта процесса только запоминается. При смене сети в foreground каналы
     * пересоздаются через ~1 с (схлопывая серию колбэков), в фоне — при следующем resume().
     */
    fun onDefaultNetworkChanged(network: Network) {
        val previous = defaultNetwork
        defaultNetwork = network
        if (previous == network) return
        if (previous == null) {
            // Первая сеть процесса (в том числе после старта офлайн): пересоздавать нечего, но стримы
            // в ожидании переподключения пробуют сразу.
            if (!bftProxyManager.isEnabled) clientRegistry.onNetworkChanged()
            return
        }
        if (bftProxyManager.isEnabled) {
            networkChangePending.set(false)
            networkChangeJob?.cancel()
            return
        }
        // Если pause() отменит отложенное пересоздание, его выполнит resume().
        networkChangePending.set(true)
        val scope = serviceScope
        if (scope != null && scope.isActive) scheduleNetworkRecreate(scope)
    }

    private fun scheduleNetworkRecreate(scope: CoroutineScope) = synchronized(this) {
        networkChangeJob?.cancel()
        networkChangeJob = scope.launch {
            delay(NETWORK_CHANGE_DEBOUNCE_MS)
            if (!networkChangePending.getAndSet(false)) return@launch
            Log.i(TAG, "Default network changed, recreating channels")
            clientsGeneration.incrementAndGet()
            clientRegistry.recreateAllClients(globalParam, context)
            clientRegistry.onNetworkChanged()
        }
    }

    /**
     * Полностью останавливает сервис (при завершении приложения).
     */
    fun shutdown() {
        Log.i(TAG, "Shutting down realtime streams")
        hasEstablishedMessagesConnection = false
        synchronized(seenMessageIds) { seenMessageIds.clear() }
        _connectionState.value = ConnectionState.IDLE
        serviceScope?.cancel()
        serviceScope = null
    }

    /**
     * Обновляет список пользователей для отслеживания онлайн-статуса.
     */
    fun changeOnlineSubscription(userIds: List<Long>) {
        subscribedUserIds = userIds
        val scope = serviceScope ?: return
        scope.launch {
            try {
                val client = clientRegistry.onlinerClient ?: return@launch
                val request = OnlinerApiOuterClass.ChangeUsersInSubscriptionRequest.newBuilder()
                    .addAllUserIds(userIds)
                    .build()
                client.changeUsersInSubscription(request)
                Log.v(TAG, "Online subscription updated: ${userIds.size} users")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to change online subscription", e)
            }
        }
    }

    /**
     * Обновляет список чатов для отслеживания индикатора набора текста.
     * При ошибке — один retry через 2 сек; если и он упал, только логируем
     * (при реконнекте стрим Typing откроется с актуальным volatile-списком).
     */
    fun changeTypingSubscription(chatIds: List<String>) {
        subscribedTypingChatIds = chatIds
        val scope = serviceScope ?: return
        scope.launch {
            try {
                val client = clientRegistry.onlinerClient ?: return@launch
                val request = OnlinerApiOuterClass.ChangeChatsInTypingSubscriptionRequest.newBuilder()
                    .addAllChatIds(chatIds)
                    .build()
                client.changeChatsInTypingSubscription(request)
                Log.v(TAG, "Typing subscription updated: ${chatIds.size} chats")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to change typing subscription, retrying", e)
                delay(2000)
                try {
                    val client = clientRegistry.onlinerClient ?: return@launch
                    val request = OnlinerApiOuterClass.ChangeChatsInTypingSubscriptionRequest.newBuilder()
                        .addAllChatIds(chatIds)
                        .build()
                    client.changeChatsInTypingSubscription(request)
                    Log.v(TAG, "Typing subscription updated on retry: ${chatIds.size} chats")
                } catch (e2: Exception) {
                    Log.w(TAG, "Failed to change typing subscription after retry", e2)
                }
            }
        }
    }

    /**
     * Отправляет статус набора текста (heartbeat), fire-and-forget.
     */
    fun sendTypingStatus(chatId: String, typing: Boolean) {
        val scope = serviceScope ?: return
        scope.launch {
            try {
                val client = clientRegistry.onlinerClient ?: return@launch
                val request = OnlinerApiOuterClass.SetTypingStatusRequest.newBuilder()
                    .setChatId(chatId)
                    .setAction(
                        if (typing) OnlinerApiOuterClass.TypingAction.TYPING_ACTION_TYPING
                        else OnlinerApiOuterClass.TypingAction.TYPING_ACTION_CANCELLED
                    )
                    .build()
                client.setTypingStatus(request)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send typing status: ${e.message}")
            }
        }
    }

    /**
     * Отмечает сообщение как прочитанное (вызывается из BroadcastReceiver).
     */
    fun markAsRead(messageId: Long) {
        val scope = serviceScope ?: return
        scope.launch {
            try {
                messageGateway.markAsRead(listOf(messageId))
                Log.v(TAG, "Marked message $messageId as read")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to mark message as read: ${e.message}")
            }
        }
    }

    // --- Stream collectors ---

    private suspend fun <T> applyRealtimeCacheUpdate(update: suspend RealtimeSideEffects.() -> T): Result<T>? {
        val effects = sideEffects ?: return null
        try {
            return Result.success(effects.update())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Failed to apply realtime cache update")
            return Result.failure(error)
        }
    }

    private suspend fun awaitNotificationOwner(): NotificationOwner {
        while (true) {
            NotificationOwner.from(globalParam)?.let { return it }
            delay(BASE_BACKOFF_MS)
        }
    }

    // Read/edit/delete/hidden streams may stay silent indefinitely. Reconcile on resubscription
    // as well as the first response, which can arrive after a long network handshake.
    private fun <T> Flow<T>.reconcileOnSubscription(): Flow<T> {
        sideEffects?.reconcileNotifications()
        return reportFirstMessagesResponse { sideEffects?.reconcileNotifications() }
    }

    private suspend fun collectNewMessages() {
        val owner = awaitNotificationOwner()
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeNewMessagesRequest.getDefaultInstance()
        client.subscribeNewMessages(request).reconcileOnSubscription().reportFirstMessagesResponse {
            hasEstablishedMessagesConnection = true
            _connectionState.value = ConnectionState.CONNECTED
            _messagesConnectionEpoch.update { it + 1 }
        }.collect { event ->
            if (event.isHeartbeat() || NotificationOwner.from(globalParam) != owner) return@collect
            val msgId = event.message.id
            // Dedup
            synchronized(seenMessageIds) {
                if (!seenMessageIds.add(Triple(owner, event.chatId, msgId))) {
                    return@collect
                }
                if (seenMessageIds.size > DEDUP_MAX_SIZE) {
                    val iter = seenMessageIds.iterator()
                    iter.next()
                    iter.remove()
                }
            }
            Log.v(TAG, "New message: id=$msgId, chatId=${event.chatId}")
            val cached = applyRealtimeCacheUpdate { cacheRegularMessage(event) }
            val message = when {
                cached == null || cached.isFailure -> event.message
                cached.getOrNull() != null -> cached.getOrThrow()
                else -> {
                    sideEffects?.onChatChanged(event.chatId)
                    return@collect
                }
            }
            if (NotificationOwner.from(globalParam) != owner) return@collect
            val accepted = event.toBuilder().setMessage(message).build()
            _newMessages.emit(accepted)
            // Never wait for presence, metadata or avatars in a stream collector. Dispatch
            // directly so the first event cannot race registration of a SharedFlow collector.
            if (sideEffects != null) serviceScope?.launch {
                if (NotificationOwner.from(globalParam) != owner) return@launch
                try {
                    sideEffects.showMessageNotification(accepted)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Notification dispatch failed: ${error.javaClass.simpleName}")
                }
            }
            sideEffects?.onChatChanged(event.chatId)
        }
    }

    private suspend fun collectMessagesRead() {
        val owner = awaitNotificationOwner()
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeMessagesReadRequest.getDefaultInstance()
        client.subscribeMessagesRead(request).reconcileOnSubscription().collect { event ->
            if (NotificationOwner.from(globalParam) != owner) return@collect
            Log.v(TAG, "Message read: chatId=${event.chatId}, msgId=${event.messageId}")
            _messagesRead.emit(event)
            // Если текущий пользователь в списке прочитавших — убираем уведомление из шторки
            if (event.readByCurrentUser(owner.userId) && NotificationOwner.from(globalParam) == owner) {
                sideEffects?.dismissChatNotifications(event.chatId, event.messageId)
                sideEffects?.onChatChanged(event.chatId)
            }
        }
    }

    private suspend fun collectMessagesEdited() {
        val owner = awaitNotificationOwner()
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeMessagesEditedRequest.getDefaultInstance()
        Log.d(TAG, "Subscribing to MessagesEdited stream")
        client.subscribeMessagesEdited(request).reconcileOnSubscription().collect { event ->
            if (NotificationOwner.from(globalParam) != owner) return@collect
            Log.d(TAG, "Message edited received: chatId=${event.chatId}, msgId=${event.message.id}")
            val cached = applyRealtimeCacheUpdate { editRegularMessage(event) }
            val message = when {
                cached == null || cached.isFailure -> event.message
                cached.getOrNull() != null -> cached.getOrThrow()
                else -> return@collect
            }
            _messageEdited.emit(event.toBuilder().setMessage(message).build())
            sideEffects?.onChatChanged(event.chatId)
        }
    }

    private suspend fun collectMessagesDeleted() {
        val owner = awaitNotificationOwner()
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeMessagesDeletedRequest.getDefaultInstance()
        Log.d(TAG, "Subscribing to MessagesDeleted stream")
        client.subscribeMessagesDeleted(request).reconcileOnSubscription().collect { event ->
            if (NotificationOwner.from(globalParam) != owner) return@collect
            Log.d(TAG, "Message deleted received: chatId=${event.chatId}, msgId=${event.messageId}")
            applyRealtimeCacheUpdate { deleteRegularMessage(event) }
            _messageDeleted.emit(event)
            sideEffects?.onChatChanged(event.chatId)
        }
    }

    private suspend fun collectMessagesPinned() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeMessagesPinnedRequest.getDefaultInstance()
        Log.d(TAG, "Subscribing to MessagesPinned stream")
        client.subscribeMessagesPinned(request).collect { event ->
            Log.d(TAG, "Message pinned received: chatId=${event.chatId}, msgId=${event.messageId}")
            _messagePinned.emit(event)
        }
    }

    private suspend fun collectMessagesUnpinned() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeMessagesUnpinnedRequest.getDefaultInstance()
        Log.d(TAG, "Subscribing to MessagesUnpinned stream")
        client.subscribeMessagesUnpinned(request).collect { event ->
            Log.d(TAG, "Message unpinned received: chatId=${event.chatId}, msgId=${event.messageId}")
            _messageUnpinned.emit(event)
        }
    }

    private suspend fun collectAllMessagesUnpinned() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeAllMessagesUnpinnedRequest.getDefaultInstance()
        Log.d(TAG, "Subscribing to AllMessagesUnpinned stream")
        client.subscribeAllMessagesUnpinned(request).collect { event ->
            Log.d(TAG, "All messages unpinned: chatId=${event.chatId}")
            _allMessagesUnpinned.emit(event)
        }
    }

    private suspend fun collectChatHidden() {
        val owner = awaitNotificationOwner()
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeChatHiddenRequest.getDefaultInstance()
        client.subscribeChatHidden(request).reconcileOnSubscription().collect { event ->
            if (NotificationOwner.from(globalParam) != owner) return@collect
            Log.d(TAG, "Chat hidden: chatId=${event.chatId}, contentWiped=${event.contentWiped}")
            applyRealtimeCacheUpdate { markChatHidden(event) }
            _chatHidden.emit(event)
            sideEffects?.onChatChanged(event.chatId)
        }
    }

    private suspend fun collectChatFoldersChanged() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeChatFoldersChangedRequest.getDefaultInstance()
        client.subscribeChatFoldersChanged(request).collect {
            Log.d(TAG, "Chat folders changed")
            _chatFoldersChanged.tryEmit(Unit)
        }
    }

    private suspend fun collectChatListStateChanged() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeChatListStateChangedRequest.getDefaultInstance()
        client.subscribeChatListStateChanged(request).collect { event ->
            Log.d(TAG, "Chat list state changed: chatId=${event.chatId}")
            _chatListStateChanged.emit(event)
        }
    }

    private suspend fun collectPrivateMessages() {
        val owner = awaitNotificationOwner()
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribePrivateMessagesRequest.getDefaultInstance()
        Log.d(TAG, "Subscribing to PrivateMessages stream")
        client.subscribePrivateMessages(request).collect { event ->
            if (NotificationOwner.from(globalParam) != owner) return@collect
            Log.v(TAG, "Private encrypted msg received: chatId=${event.chatId}, msgId=${event.message.id}")
            val cached = applyRealtimeCacheUpdate { cachePrivateMessage(event) }
            val message = when {
                cached == null || cached.isFailure -> event.message
                cached.getOrNull() != null -> cached.getOrThrow()
                else -> return@collect
            }
            _privateMessages.emit(event.toBuilder().setMessage(message).build())
            try {
                sideEffects?.showPrivateMessageNotification(event.chatId, event.message.id, event.message.senderId, owner.scopeId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Private notification dispatch error: ${e::class.java.simpleName}")
            }
        }
    }

    private suspend fun collectPrivateMessageEdits() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribePrivateMessageEditsRequest.getDefaultInstance()
        client.subscribePrivateMessageEdits(request).collect { event ->
            Log.v(TAG, "Private msg edited: chatId=${event.chatId}, msgId=${event.message.id}")
            val cached = applyRealtimeCacheUpdate { editPrivateMessage(event) }
            val message = when {
                cached == null || cached.isFailure -> event.message
                cached.getOrNull() != null -> cached.getOrThrow()
                else -> return@collect
            }
            _privateMessageEdits.emit(event.toBuilder().setMessage(message).build())
        }
    }

    private suspend fun collectPrivateMessageDeletes() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribePrivateMessageDeletesRequest.getDefaultInstance()
        client.subscribePrivateMessageDeletes(request).collect { event ->
            Log.v(TAG, "Private msg deleted: chatId=${event.chatId}, msgId=${event.messageId}")
            applyRealtimeCacheUpdate { deletePrivateMessage(event) }
            _privateMessageDeletes.emit(event)
        }
    }

    private suspend fun collectPrivateMessagesRead() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribePrivateMessagesReadRequest.getDefaultInstance()
        client.subscribePrivateMessagesRead(request).collect { event ->
            Log.v(TAG, "Private messages read: chatId=${event.chatId}, userId=${event.userId}")
            _privateMessagesRead.emit(event)
        }
    }

    private suspend fun collectPrivateChatInvites() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribePrivateChatInvitesRequest.getDefaultInstance()
        client.subscribePrivateChatInvites(request).collect { event ->
            Log.d(TAG, "Private chat invite received: chatId=${event.chatId}, inviter=${event.inviterUserId}")
            _privateChatInvites.emit(event)
        }
    }

    private suspend fun collectPrivateChatInviteResolutions() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribePrivateChatInviteResolutionsRequest.getDefaultInstance()
        client.subscribePrivateChatInviteResolutions(request).collect { event ->
            Log.d(TAG, "Private chat invite resolution: chatId=${event.chatId}, accepted=${event.accepted}")
            _privateChatInviteResolutions.emit(event)
        }
    }

    private suspend fun collectSecretChatInvites() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeSecretChatInvitesRequest.getDefaultInstance()
        val scopeId = awaitCryptoScopeId()
        Log.d(TAG, "Subscribing to SecretChatInvites stream (device-scope)")
        client.subscribeSecretChatInvites(request).collect { event ->
            Log.d(TAG, "Secret chat invite received: inviteId=${event.inviteId}, sender=${event.senderUserId}/${event.senderDeviceId}")
            _secretChatInvites.emit(event)
            if (CryptoStoreScope.from(globalParam)?.scopeId == scopeId) {
                _scopedSecretChatInvites.emit(ScopedSecretChatInvite(scopeId, event))
            }
        }
    }

    private suspend fun collectSecretChatResolutions() {
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeSecretChatResolutionsRequest.getDefaultInstance()
        val scopeId = awaitCryptoScopeId()
        client.subscribeSecretChatResolutions(request).collect { event ->
            Log.d(TAG, "Secret chat resolution: inviteId=${event.inviteId}, accepted=${event.accepted}")
            _secretChatResolutions.emit(event)
            if (CryptoStoreScope.from(globalParam)?.scopeId == scopeId) {
                _scopedSecretChatResolutions.emit(ScopedSecretChatResolution(scopeId, event))
            }
        }
    }

    /** Waits with backoff for a signed-in crypto scope; only real cancellation ends the stream. */
    private suspend fun awaitCryptoScopeId(): String {
        var waitMs = BASE_BACKOFF_MS
        while (true) {
            CryptoStoreScope.from(globalParam)?.scopeId?.let { return it }
            delay(waitMs)
            waitMs = min(waitMs * 2, MAX_BACKOFF_MS)
        }
    }

    private suspend fun collectSecretMessages() {
        val owner = awaitNotificationOwner()
        val client = clientRegistry.updatesClient ?: throw IllegalStateException("Updates client not created")
        val request = UpdatesApiOuterClass.SubscribeSecretMessagesRequest.getDefaultInstance()
        Log.d(TAG, "Subscribing to SecretMessages stream (device-scope)")
        client.subscribeSecretMessages(request).collect { event ->
            if (NotificationOwner.from(globalParam) != owner) return@collect
            Log.v(TAG, "Secret envelope received: msgId=${event.envelope.messageId}")
            _secretMessages.emit(event)
            try {
                sideEffects?.showSecretMessageNotification(
                    event.envelope.messageId, event.envelope.senderUserId, event.envelope.senderDeviceId, owner.scopeId
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Secret notification dispatch error: ${e::class.java.simpleName}")
            }
        }
    }

    private suspend fun collectOnlineStatus() {
        val client = clientRegistry.onlinerClient ?: throw IllegalStateException("Onliner client not created")
        val request = OnlinerApiOuterClass.SubscribeToOnlineStatusRequest.newBuilder()
            .addAllUserIds(subscribedUserIds)
            .build()
        client.subscribeToOnlineStatus(request).collect { status ->
            Log.v(TAG, "Online status: userId=${status.userId}, status=${status.status}")
            _onlineStatuses.emit(status)
        }
    }

    private suspend fun collectTyping() {
        val client = clientRegistry.onlinerClient ?: throw IllegalStateException("Onliner client not created")
        val request = OnlinerApiOuterClass.SubscribeToTypingRequest.newBuilder()
            .addAllChatIds(subscribedTypingChatIds)
            .build()
        client.subscribeToTyping(request).collect { event ->
            Log.v(TAG, "Typing event: chatId=${event.chatId}, userId=${event.userId}, action=${event.action}")
            _typingEvents.emit(event)
        }
    }

    private suspend fun onlinePingLoop() {
        while (coroutineContext.isActive) {
            try {
                val client = clientRegistry.onlinerClient
                if (client != null) {
                    val request = OnlinerApiOuterClass.SetOnlineStatusRequest.getDefaultInstance()
                    val cookie = PerfTrace.beginOnlinePing()
                    try {
                        client.setOnlineStatus(request)
                    } finally {
                        PerfTrace.endOnlinePing(cookie)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Online ping failed: ${e.message}")
            }
            delay(ONLINE_PING_INTERVAL_MS)
        }
    }

    // --- Reconnection ---

    private suspend fun streamWithReconnect(
        name: String,
        reportsConnectionState: Boolean = false,
        stopOnUnimplemented: Boolean = false,
        block: suspend () -> Unit
    ) {
        var attempts = 0
        while (coroutineContext.isActive) {
            val generation = clientsGeneration.get()
            val epoch = clientRegistry.networkEpoch.value
            val startedAt = SystemClock.elapsedRealtime()
            try {
                if (reportsConnectionState && hasEstablishedMessagesConnection) {
                    _connectionState.value = ConnectionState.CONNECTING
                }
                ensureTokenValid()
                Log.v(TAG, "[$name] Connecting...")
                block()
                // Stream ended normally (server closed) — reset and reconnect
                attempts = 0
                Log.v(TAG, "[$name] Stream ended normally, reconnecting")
            } catch (e: CancellationException) {
                throw e // shutdown requested
            } catch (e: Exception) {
                if (stopOnUnimplemented && Status.fromThrowable(e).code == Status.Code.UNIMPLEMENTED) {
                    Log.i(TAG, "[$name] Not supported by server, stream disabled")
                    return
                }
                // Обрыв давно работавшего стрима (смена сети, keepalive) не копит попытки до refresh токена.
                if (SystemClock.elapsedRealtime() - startedAt >= STABLE_STREAM_MS) attempts = 0
                attempts++
                Log.w(TAG, "[$name] Stream error (attempt $attempts): ${e.message}")

                if (attempts >= TOKEN_REFRESH_AFTER_ATTEMPTS) {
                    Log.d(TAG, "[$name] Force-refreshing token after $attempts attempts")
                    forceRefreshToken()
                }

                val backoff = jitteredBackoff(
                    min(
                        BASE_BACKOFF_MS * 2.0.pow((attempts - 1).coerceAtMost(10).toDouble()),
                        MAX_BACKOFF_MS.toDouble()
                    ).toLong()
                )

                if (reportsConnectionState && hasEstablishedMessagesConnection) {
                    _connectionState.value = ConnectionState.DISCONNECTED
                }
                Log.v(TAG, "[$name] Waiting ${backoff}ms before reconnect")
                clientRegistry.delayUnlessNetworkChanges(backoff, epoch)

                // Переинициализируем клиенты (каналы могли сломаться). Пересоздание закрывает
                // старые каналы и роняет все стримы на них — пересоздаёт только первый упавший
                // стрим поколения, остальные просто переподключаются, иначе каскад бесконечен.
                if (clientsGeneration.compareAndSet(generation, generation + 1)) {
                    clientRegistry.recreateAllClients(globalParam, context)
                }
            }
        }
    }

    // --- Token management ---

    private suspend fun ensureTokenValid() {
        tokenCoordinator.ensureValid()
    }

    private suspend fun forceRefreshToken() {
        tokenCoordinator.ensureValid(forceRefresh = true)
    }
}
