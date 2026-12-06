package com.barkfluff.client

import android.app.Application
import android.app.DownloadManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.StrictMode
import android.os.Trace
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.window.embedding.RuleController
import barkfluff.calls.CallsApiOuterClass
import com.barkfluff.client.calls.CallEventsService
import com.barkfluff.client.bft.BftProxyManager
import com.barkfluff.client.calls.CallExtras
import com.barkfluff.client.calls.IncomingCallActivity
import com.barkfluff.client.calls.CallRepository
import com.barkfluff.client.calls.CallTelecomManager
import com.barkfluff.client.calls.CallTelecomRegistry
import com.barkfluff.client.crypto.BarkFluffSignalStore
import com.barkfluff.client.crypto.CryptoStoreScope
import com.barkfluff.client.crypto.E2EBootstrap
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.drafts.ChatDraftRepository
import com.barkfluff.client.drafts.FederatedFirstMessageDraftRepository
import com.barkfluff.client.crypto.PrekeyManager
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.editor.MediaEditCache
import com.barkfluff.client.domain.media.AutoDownloadNetworkState
import com.barkfluff.client.grpc.GrpcApiTransport
import com.barkfluff.client.grpc.GrpcClientRegistry
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.perf.PerfTrace
import com.barkfluff.client.repository.ChatRepository
import com.barkfluff.client.send.OutgoingMessageQueue
import com.barkfluff.client.repository.PrivateChatRepository
import com.barkfluff.client.repository.SecretChatRepository
import com.barkfluff.client.security.AppLockController
import com.barkfluff.client.security.AppLockGate
import com.barkfluff.client.domain.gateway.ServerDiscoveryGateway
import com.barkfluff.client.history.MessageHistoryHub
import com.barkfluff.client.utils.AvatarLoader
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.OfflineMediaStore
import com.barkfluff.client.utils.OfflineMediaShareFile
import com.barkfluff.client.utils.LocaleManager
import com.barkfluff.client.utils.ServerInfoRefreshResult
import com.barkfluff.client.utils.StickerCache
import com.barkfluff.client.utils.refreshServerInfoFromBeacon
import com.barkfluff.client.widget.WidgetRefreshWorker
import com.barkfluff.client.widget.WidgetUpdater
import com.google.android.material.color.DynamicColors
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Process-wide orchestration only. Transport clients and domain ports are owned by the Hilt
 * graph; the application keeps lifecycle bridges (realtime, outbox and incoming calls).
 */
@HiltAndroidApp
class BarkFluffApplication : Application() {

    @Inject lateinit var clientRegistry: GrpcClientRegistry

    @Inject lateinit var chatCacheRepository: ChatCacheRepository

    @Inject lateinit var messageHistoryHub: MessageHistoryHub

    @Inject lateinit var chatRepository: ChatRepository

    @Inject lateinit var chatDraftRepository: ChatDraftRepository

    @Inject lateinit var federatedFirstMessageDraftRepository: FederatedFirstMessageDraftRepository

    @Inject lateinit var outgoingMessageQueue: OutgoingMessageQueue

    @Inject lateinit var realtimeService: RealtimeService

    private val bftProxyManager by lazy { BftProxyManager.get(applicationContext) }

    @Inject lateinit var signalStore: BarkFluffSignalStore

    @Inject lateinit var prekeyManager: PrekeyManager

    @Inject lateinit var privateChatRepository: PrivateChatRepository

    @Inject lateinit var secretChatRepository: SecretChatRepository

    @Inject lateinit var grpcApiTransport: GrpcApiTransport

    @Inject lateinit var callRepository: CallRepository

    @Inject lateinit var audioPlayback: com.barkfluff.client.audio.AudioPlayback
    lateinit var audioMiniPlayerHost: com.barkfluff.client.audio.AudioMiniPlayerHost
        private set

    internal lateinit var appLockController: AppLockController
        private set

    @Inject lateinit var callEventsService: CallEventsService

    @Inject lateinit var autoDownloadNetworkState: AutoDownloadNetworkState

    @Inject lateinit var serverDiscoveryGateway: ServerDiscoveryGateway

    internal val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var callEventsUiJob: Job? = null
    private var secretChatEventsJob: Job? = null
    private lateinit var connectivityManager: ConnectivityManager
    private var defaultNetwork: Network? = null
    private val _networkAvailability = MutableStateFlow(NetworkAvailability.NONE)
    val networkAvailability = _networkAvailability.asStateFlow()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (defaultNetwork != network) {
                defaultNetwork = network
                if (bftProxyManager.isEnabled) bftProxyManager.onNetworkChanged()
            }
            autoDownloadNetworkState.available(network)
            realtimeService.onDefaultNetworkChanged(network)
            applicationScope.launch(Dispatchers.IO) {
                try {
                    chatDraftRepository.flushAll()
                    outgoingMessageQueue.retryAfterNetworkReturn()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("BarkFluffApplication", "Could not resume pending work after network change", error)
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (defaultNetwork == network) {
                _networkAvailability.value = NetworkAvailability.from(capabilities)
            }
            autoDownloadNetworkState.capabilities(
                network,
                wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            )
        }

        override fun onLost(network: Network) {
            autoDownloadNetworkState.lost(network)
            if (defaultNetwork == network) {
                defaultNetwork = null
                _networkAvailability.value = NetworkAvailability.NONE
                if (bftProxyManager.isEnabled) bftProxyManager.onNetworkChanged()
            }
        }
    }

    @Volatile
    private var presentedIncomingCallId: String? = null

    fun markCallPresented(callId: String) {
        if (callId.isNotBlank() && presentedIncomingCallId == null) {
            presentedIncomingCallId = callId
        }
    }

    /**
     * Флаг: приложение было свёрнуто и снова развёрнуто.
     * Устанавливается в true при уходе в фон, сбрасывается компонентами при обработке.
     */
    @Volatile
    var cameFromBackground: Boolean = false

    /**
     * Отложенный deep link URI, который будет обработан после инициализации gRPC в MainActivity.
     */
    @Volatile
    var pendingDeepLink: android.net.Uri? = null

    override fun onCreate() {
        if (BuildConfig.DEBUG) enableStrictMode()
        PerfTrace.beginAppToChats()
        Trace.beginSection(PerfTrace.APPLICATION_ON_CREATE)
        try {
            super.onCreate()
            MediaEditCache.initialize(this)
            RuleController.getInstance(this).setRules(RuleController.parseRules(this, R.xml.chat_split_rules))
            onApplicationCreate()
        } finally {
            Trace.endSection()
        }
    }

    private fun onApplicationCreate() {
        appLockController = AppLockController(this)
        AppLockGate.install(appLockController)
        appLockController.initialize()
        registerActivityLifecycleCallbacks(appLockController)
        applicationScope.launch(Dispatchers.IO) {
            try {
                prekeyManager.retryPendingCleanup()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("BarkFluffApplication", "Pending crypto cleanup failed", e)
            }
        }
        System.loadLibrary("sqlcipher")
        messageHistoryHub.start()
        // Применяем выбранный язык приложения до создания UI.
        // Для "system" сбрасывается override → используется системная локаль.
        LocaleManager.apply(GlobalParam(this).appLanguage)
        // Чистим APK обновления, оставшийся в Downloads после установки прошлой версии
        cleanupPendingUpdate()
        // Apply Material You dynamic colors system-wide (Android 12+)
        DynamicColors.applyToActivitiesIfAvailable(this)
        audioMiniPlayerHost = com.barkfluff.client.audio.AudioMiniPlayerHost(audioPlayback)
        registerActivityLifecycleCallbacks(audioMiniPlayerHost)
        NotificationHelper.createChannels(this)
        appLockController.addLockStateListener { locked ->
            NotificationHelper.onAppLockStateChanged(applicationContext, locked)
            applicationScope.launch(Dispatchers.IO) {
                WidgetUpdater.refreshAllWidgets(applicationContext)
            }
        }
        NotificationHelper.onAppLockStateChanged(this, appLockController.isContentLocked())
        CallTelecomManager.registerPhoneAccount(this)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        _networkAvailability.value = connectivityManager.activeNetwork?.let {
            NetworkAvailability.from(connectivityManager.getNetworkCapabilities(it))
        } ?: NetworkAvailability.NONE
        connectivityManager.registerDefaultNetworkCallback(networkCallback)

        // E2E-инфраструктура (приватные + секретные чаты) приходит из Hilt (AppModule).

        // Инициализируем персистентный кэш URL файлов
        AvatarLoader.initializeCache(this)

        // Медиа кеши и offline saves используют одну область endpoint+user.
        val mediaScope = { CacheScope.from(GlobalParam(applicationContext))?.id }
        OfflineMediaStore.init(this, mediaScope)
        FileCache.init(this, mediaScope)
        OfflineMediaShareFile.initialize(this)

        // Инициализируем кэш стикеров
        StickerCache.init(this)

        // Periodic refresh App Widget'ов раз в 30 минут — fallback когда приложение убито
        scheduleWidgetRefreshWorker()
        outgoingMessageQueue.resume()

        // Подписываемся на lifecycle всего приложения (foreground/background)
        // resume() вызывается когда ЛЮБАЯ activity приложения выходит на передний план
        // pause() вызывается когда ВСЕ activity приложения уходят в фон
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                startSecretChatEventBridge()
                realtimeService.resume()
                bftProxyManager.setPersistentNetworkDemand(!GlobalParam(this@BarkFluffApplication).refreshToken.isNullOrBlank())
                applicationScope.launch(Dispatchers.IO) {
                    chatDraftRepository.flushAll()
                    outgoingMessageQueue.resume()
                    val globalParam = GlobalParam(this@BarkFluffApplication)
                    if (globalParam.userId > 0 && !globalParam.accessToken.isNullOrBlank() && globalParam.secretChatsEnabled) {
                        E2EBootstrap.ensurePrekeyBundleRegistered(applicationContext)
                        secretChatRepository.retryPendingOperations()
                        reconcileSecretChatInvites()
                    }
                }
                startCallEventsUiBridge()
                callEventsService.resume()
            }

            override fun onStop(owner: LifecycleOwner) {
                cameFromBackground = true
                appLockController.onProcessStopped()
                realtimeService.pause()
                bftProxyManager.setPersistentNetworkDemand(false)
                stopCallEventsUiBridge()
                if (!CallTelecomRegistry.hasActiveCall()) {
                    callEventsService.pause()
                }
            }
        })
    }

    private fun enableStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .detectCustomSlowCalls()
                .detectResourceMismatches()
                .penaltyLog()
                .build()
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectLeakedSqlLiteObjects()
                .detectActivityLeaks()
                .detectLeakedRegistrationObjects()
                .penaltyLog()
                .build()
        )
    }

    /**
     * Обновляет адреса сервера через Beacon и проверяет TLS-сертификаты, не задерживая открытие чатов из кеша.
     * Неподтверждённый сертификат и так отвергает TLS-слой каналов; если нужно решение пользователя,
     * задача заменяется экраном проверки сертификата, как раньше делала SplashActivity.
     */
    private companion object {
        const val BACKGROUND_SERVER_INFO_TIMEOUT_MS = 15_000L
    }

    fun refreshServerInfoInBackground() {
        // IO: создание Beacon-канала и TLS-проверки не должны конкурировать с первым кадром MainActivity.
        applicationScope.launch(Dispatchers.IO) {
            val globalParam = GlobalParam(this@BarkFluffApplication)
            val result = withTimeoutOrNull(BACKGROUND_SERVER_INFO_TIMEOUT_MS) {
                refreshServerInfoFromBeacon(serverDiscoveryGateway, globalParam, applicationContext)
            }
            if (
                result == ServerInfoRefreshResult.CertificateApprovalRequired ||
                result == ServerInfoRefreshResult.CertificateRejected
            ) {
                startActivity(
                    Intent(this@BarkFluffApplication, SelectServerActivity::class.java)
                        .putExtra(SelectServerActivity.EXTRA_TRUST_REVIEW_ADDRESS, globalParam.socketBeacon)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
            }
        }
    }

    override fun onTerminate() {
        audioPlayback.stop()
        connectivityManager.unregisterNetworkCallback(networkCallback)
        realtimeService.shutdown()
        stopCallEventsUiBridge()
        callEventsService.shutdown()
        applicationScope.cancel()
        clientRegistry.shutdown()
        super.onTerminate()
    }

    private fun startCallEventsUiBridge() {
        if (callEventsUiJob?.isActive == true) return
        callEventsUiJob = applicationScope.launch {
            callEventsService.events.collect { event ->
                handleCallEvent(event)
            }
        }
    }

    private fun startSecretChatEventBridge() {
        if (secretChatEventsJob?.isActive == true) return
        secretChatEventsJob = applicationScope.launch {
            launch(Dispatchers.IO) {
                realtimeService.scopedSecretChatInvites.collect { scoped -> handleSecretChatInvite(scoped) }
            }
            launch(Dispatchers.IO) {
                realtimeService.scopedSecretChatResolutions.collect { scoped -> handleSecretChatResolution(scoped) }
            }
            launch(Dispatchers.IO) {
                // The first value is the connection at start; onStart already reconciles, so only reconnects count.
                realtimeService.messagesConnectionEpoch.drop(1).collect { reconcileSecretChatInvites() }
            }
        }
    }

    private suspend fun handleSecretChatInvite(scoped: RealtimeService.ScopedSecretChatInvite) {
        val globalParam = GlobalParam(this)
        if (!globalParam.secretChatsEnabled || CryptoStoreScope.from(globalParam)?.scopeId != scoped.scopeId) return
        try {
            val invite = scoped.event
            secretChatRepository.receiveIncomingInvite(
                inviteId = invite.inviteId,
                inviteGroupId = invite.inviteGroupId,
                senderUserId = invite.senderUserId,
                senderDeviceId = invite.senderDeviceId,
                initialEnvelope = invite.initialEnvelope.toByteArray(),
                serverExpiresAtSeconds = invite.expiresAt.seconds,
            ).onSuccess { received ->
                if (received?.isNew == true) NotificationHelper.showSecretInviteNotification(this, invite.inviteId)
            }.onFailure {
                android.util.Log.w("BarkFluffApplication", "Secret invite could not be stored: ${it::class.java.simpleName}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BarkFluffApplication", "Secret invite could not be stored", e)
        }
    }

    private suspend fun handleSecretChatResolution(scoped: RealtimeService.ScopedSecretChatResolution) {
        val globalParam = GlobalParam(this)
        if (!globalParam.secretChatsEnabled || CryptoStoreScope.from(globalParam)?.scopeId != scoped.scopeId) return
        try {
            val event = scoped.event
            if (event.resolvedElsewhere) {
                secretChatRepository.markInvitedElsewhere(event.inviteId)
                NotificationHelper.cancelSecretInviteNotification(this, event.inviteId)
            } else if (secretChatRepository.markInviteResolution(event.inviteId, event.accepted, event.recipientDeviceId)) {
                // Only a pending outgoing chat that actually changed is announced to the initiator.
                NotificationHelper.showSecretInviteResolutionNotification(this, event.inviteId, event.accepted)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BarkFluffApplication", "Secret invite resolution could not be saved", e)
        }
    }

    /**
     * Сверяет локальные входящие инвайты с сервером: закрытые на другом устройстве и истёкшие удаляются
     * вместе с уведомлениями. Без ответа сервера удаляются только истёкшие.
     */
    private suspend fun reconcileSecretChatInvites() {
        val globalParam = GlobalParam(this)
        if (!globalParam.secretChatsEnabled || globalParam.userId <= 0 || globalParam.accessToken.isNullOrBlank()) return
        try {
            // Snapshot before the request: an invite that arrives while the list is in flight is not closed by it.
            val knownBeforeListing = secretChatRepository.incomingInviteIds()
            val serverPending = grpcApiTransport.listPendingSecretChatInvites().getOrNull()
            secretChatRepository.reconcileIncomingInvites(serverPending, knownBeforeListing).forEach {
                NotificationHelper.cancelSecretInviteNotification(this, it)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BarkFluffApplication", "Secret invite reconcile failed", e)
        }
    }

    private fun stopCallEventsUiBridge() {
        callEventsUiJob?.cancel()
        callEventsUiJob = null
    }

    private fun handleCallEvent(event: CallsApiOuterClass.CallEvent) {
        when (event.eventCase) {
            CallsApiOuterClass.CallEvent.EventCase.INCOMING -> presentIncomingCall(event.incoming)
            CallsApiOuterClass.CallEvent.EventCase.ACCEPTED -> acceptIncomingCall(event.accepted.callId)
            CallsApiOuterClass.CallEvent.EventCase.REJECTED -> dismissIncomingCall(event.rejected.callId)
            CallsApiOuterClass.CallEvent.EventCase.ENDED -> dismissIncomingCall(event.ended.callId)
            else -> Unit
        }
    }

    private fun presentIncomingCall(event: CallsApiOuterClass.IncomingCallEvent) {
        audioPlayback.pause()
        if (event.callId.isBlank() || presentedIncomingCallId == event.callId || CallTelecomRegistry.isAnsweringOrActive(event.callId)) return
        presentedIncomingCallId = event.callId

        val mediaType = if (event.mediaType == CallsApiOuterClass.CallMediaType.CALL_MEDIA_VIDEO) {
            "video"
        } else {
            "audio"
        }
        val displayName = getString(
            if (event.chatId.isNotBlank()) R.string.call_group_title else R.string.call_incoming_title
        )

        CallTelecomManager.reportIncomingCall(
            context = applicationContext,
            callId = event.callId,
            callerName = displayName,
            mediaType = mediaType,
            callerUserId = event.callerUserId,
            chatId = event.chatId,
            chatTitle = displayName
        )

        NotificationHelper.showIncomingCallNotification(
            context = applicationContext,
            callId = event.callId,
            callerName = displayName,
            mediaType = mediaType,
            callerUserId = event.callerUserId,
            chatId = event.chatId,
            chatTitle = displayName
        )

        try {
            startActivity(Intent(this, IncomingCallActivity::class.java).apply {
                putExtra(CallExtras.EXTRA_CALL_ID, event.callId)
                putExtra(CallExtras.EXTRA_CALLER_NAME, displayName)
                putExtra(CallExtras.EXTRA_CALLER_USER_ID, event.callerUserId)
                putExtra(CallExtras.EXTRA_CHAT_ID, event.chatId)
                putExtra(CallExtras.EXTRA_CHAT_TITLE, displayName)
                putExtra(CallExtras.EXTRA_MEDIA_TYPE, mediaType)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            })
        } catch (e: Exception) {
            Log.w("BarkFluffApplication", "Failed to open incoming call UI", e)
        }
    }

    private fun acceptIncomingCall(callId: String) {
        if (callId.isBlank()) return
        val localAnsweringOrActive = CallTelecomRegistry.isAnsweringOrActive(callId)
        val hadIncomingUi = presentedIncomingCallId == callId
        if (hadIncomingUi) {
            presentedIncomingCallId = null
        }
        NotificationHelper.clearIncomingCallAlert(applicationContext, callId)
        if (!localAnsweringOrActive && (hadIncomingUi || CallTelecomRegistry.hasConnection(callId))) {
            dismissIncomingCall(callId)
        }
    }
    private fun dismissIncomingCall(callId: String) {
        if (callId.isBlank()) return
        if (presentedIncomingCallId == callId) {
            presentedIncomingCallId = null
        }
        NotificationHelper.dismissCall(applicationContext, callId)
        sendBroadcast(Intent(CallExtras.ACTION_DISMISS_INCOMING_CALL).apply {
            setPackage(packageName)
            putExtra(CallExtras.EXTRA_CALL_ID, callId)
        })
    }
    private fun scheduleWidgetRefreshWorker() {
        try {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<WidgetRefreshWorker>(30, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(this).enqueueUniquePeriodicWork(
                "widget-refresh",
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        } catch (e: Exception) {
            Log.w("BarkFluffApplication", "Failed to schedule widget refresh worker", e)
        }
    }

    private fun cleanupPendingUpdate() {
        try {
            val gp = GlobalParam(this)
            val path = gp.pendingUpdateApkPath
            val downloadId = gp.pendingUpdateDownloadId

            if (path != null) {
                runCatching { File(path).takeIf { it.exists() }?.delete() }
            }

            if (downloadId > 0) {
                runCatching {
                    val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
                    dm.remove(downloadId)
                }
            }

            runCatching {
                File(cacheDir, "update_pending.apk").takeIf { it.exists() }?.delete()
            }

            if (path != null || downloadId > 0) {
                gp.clearPendingUpdate()
            }
        } catch (e: Exception) {
            Log.w("BarkFluffApplication", "cleanupPendingUpdate failed", e)
        }
    }
}
