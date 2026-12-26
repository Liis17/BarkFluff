package com.barkfluff.client.utils

import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.barkfluff.client.BarkFluffApplication
import com.barkfluff.client.R
import com.barkfluff.client.LoginActivity
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.PushRegistration
import com.barkfluff.client.domain.gateway.AuthGateway
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.calls.CallEventsService
import com.barkfluff.client.crypto.CryptoCleanupJournalException
import com.barkfluff.client.crypto.PrekeyManager
import com.barkfluff.client.send.OutgoingMessageQueue
import com.barkfluff.client.notifications.NotificationHelper
import com.barkfluff.client.editor.MediaEditCache
import com.barkfluff.client.editor.VideoEditCache
import com.barkfluff.client.repository.PrivateChatRepository
import com.barkfluff.client.repository.SecretChatRepository
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Хелпер для полного разлогина:
 * 1. Остановка realtime-стримов (иначе они продолжат ретраиться с 401 после очистки токенов)
 * 2. Серверный разлогин через Identity (удаляет refresh-токен на сервере)
 * 3. Удаление FCM-токена Firebase на устройстве
 * 4. Очистка данных аккаунта в SharedPreferences
 * 5. Очистка кешей (медиафайлы, аватары, стикеры)
 * 6. Переход на LoginActivity
 */
object LogoutHelper {

    private const val TAG = "LogoutHelper"
    private const val FCM_DELETE_TIMEOUT_MS = 5_000L
    private const val SERVER_LOGOUT_TIMEOUT_MS = 10_000L

    /** Used by every credential-clearing exit, including rejected refresh on Splash. */
    suspend fun clearCredentials(context: Context, prekeyManager: PrekeyManager): Boolean {
        val app = context.applicationContext as BarkFluffApplication
        val scope = CacheScope.from(GlobalParam(context))
        val scopeId = scope?.id
        MediaSessionGate.close(scopeId)
        return runCryptoExit(
            cryptoExit = { prepareCryptoExit(context, prekeyManager) },
            localCleanup = {
                clearPendingMediaEdits()
                if (scope != null) {
                    runCleanupStep("invalidate federated drafts", "Could not invalidate federated drafts") {
                        app.federatedFirstMessageDraftRepository.invalidateScope(scope)
                    }
                }
                runCleanupStep("wait for chat history", "Local history cleanup failed") {
                    app.secretChatRepository.awaitHistoryIdle()
                }
                if (scope != null) {
                    runCleanupStep("clear protected drafts", "Protected-draft cleanup failed") {
                        app.chatCacheRepository.clearProtectedChatDrafts(scope = scope)
                    }
                }
                forgetPrivateKeys(app.privateChatRepository::forgetAll)
                runCleanupStep("stop chat history sync", "Chat-history sync cleanup failed") {
                    if (scope != null) app.messageHistoryHub.stopAndPurge(scope)
                }
                runCleanupStep("clear chat cache", "Local chat-cache cleanup failed") {
                    app.chatCacheRepository.clearAll()
                }
                runCleanupStep("clear pinned media", "Pinned-media cleanup failed") {
                    OfflineMediaStore.clearScope(scopeId)
                }
                runCleanupStep("clear media shares", "Media-share cleanup failed") {
                    OfflineMediaShareFile.clearScope(context, scopeId)
                }
            },
            finalizeCredentials = {
                scopeId?.let { NotificationHelper.dismissAllForScope(context, it) }
                withContext(Dispatchers.IO) { GlobalParam(context).clearUserData() }
            },
            onStepError = { Log.e(TAG, "Local cleanup failed", it) },
        )
    }

    /**
     * Rejected refresh keeps the ordinary scoped cache and outbox for a later login, but the
     * account's crypto keys are wiped and the device id rotated so another account starts clean.
     */
    suspend fun exitRejectedSession(context: Context, prekeyManager: PrekeyManager): Boolean {
        val app = context.applicationContext as BarkFluffApplication
        val scope = CacheScope.from(GlobalParam(context))
        val scopeId = scope?.id
        MediaSessionGate.close(scopeId)
        return runCryptoExit(
            cryptoExit = { prepareCryptoExit(context, prekeyManager) },
            localCleanup = {
                clearPendingMediaEdits()
                if (scope != null) {
                    runCleanupStep("invalidate federated drafts", "Could not invalidate federated drafts") {
                        app.federatedFirstMessageDraftRepository.invalidateScope(scope)
                    }
                    runCleanupStep("clear protected drafts", "Protected-draft cleanup failed") {
                        app.chatCacheRepository.clearProtectedChatDrafts(scope = scope)
                    }
                }
                forgetPrivateKeys(app.privateChatRepository::forgetAll)
                runCleanupStep("clear pinned media", "Pinned-media cleanup failed") {
                    OfflineMediaStore.clearScope(scopeId)
                }
                runCleanupStep("clear media shares", "Media-share cleanup failed") {
                    OfflineMediaShareFile.clearScope(context, scopeId)
                }
            },
            finalizeCredentials = {
                scopeId?.let { NotificationHelper.dismissAllForScope(context, it) }
                withContext(Dispatchers.IO) {
                    val params = GlobalParam(context)
                    params.firebaseToken = ""
                    params.deviceId = UUID.randomUUID().toString()
                }
            },
        )
    }

    private suspend fun prepareCryptoExit(context: Context, manager: PrekeyManager): Boolean {
        try {
            withContext(Dispatchers.IO) { manager.reset(manager.invalidateForLogout()) }
        } catch (e: CryptoCleanupJournalException) {
            // Retain credentials if even the exact-scope cleanup journal could not be saved.
            Log.e(TAG, "Could not record crypto cleanup journal", e)
            showCleanupError(context, e)
            return false
        } catch (e: Exception) {
            // The journal was committed first, so startup retries the remaining cleanup.
            Log.e(TAG, "Crypto cleanup failed; retry is required", e)
            showCleanupError(context, e)
        }
        withContext(Dispatchers.IO) { PushRegistration.revoke(GlobalParam(context)) }
        return true
    }

    private suspend fun showCleanupError(context: Context, e: Exception) = withContext(Dispatchers.Main) {
        Toast.makeText(context, context.getString(R.string.settings_error_detail, e.message.orEmpty()), Toast.LENGTH_LONG).show()
    }

    suspend fun performFullLogout(context: Context, authGateway: AuthGateway) {
        val app = context.applicationContext as BarkFluffApplication
        performFullLogout(context, authGateway, app.realtimeService, app.callEventsService,
            app.outgoingMessageQueue, app.chatCacheRepository, app.privateChatRepository,
            app.prekeyManager, app.secretChatRepository)
    }

    /** Gateway-only entry point used by migrated screens and tests. */
    suspend fun performFullLogout(
        context: Context,
        authGateway: AuthGateway,
        realtimeService: RealtimeService,
        callEventsService: CallEventsService,
        outgoingMessageQueue: OutgoingMessageQueue,
        chatCacheRepository: ChatCacheRepository,
        privateChatRepository: PrivateChatRepository,
        prekeyManager: PrekeyManager,
        secretChatRepository: SecretChatRepository,
    ) {
        val scope = CacheScope.from(GlobalParam(context))
        performFullLogoutInternal(
            context = context,
            scope = scope,
            serverLogout = { authGateway.logout() },
            realtimeShutdown = realtimeService::shutdown,
            callEventsShutdown = callEventsService::shutdown,
            cancelOutgoing = outgoingMessageQueue::cancelAllForCurrentScope,
            clearChatCache = {
                secretChatRepository.awaitHistoryIdle()
                // Координатор останавливается до удаления базы, иначе он может писать в закрытый кеш.
                if (scope != null) {
                    (context.applicationContext as? BarkFluffApplication)?.messageHistoryHub?.stopAndPurge(scope)
                }
                chatCacheRepository.clearAll()
            },
            forgetPrivateChats = privateChatRepository::forgetAll,
            clearProtectedDrafts = {
                if (scope != null) chatCacheRepository.clearProtectedChatDrafts(scope = scope)
            },
            prekeyManager = prekeyManager,
        )
    }

    private suspend fun performFullLogoutInternal(
        context: Context,
        scope: CacheScope?,
        serverLogout: suspend () -> Result<Unit>,
        realtimeShutdown: () -> Unit,
        callEventsShutdown: () -> Unit,
        cancelOutgoing: suspend () -> Unit,
        clearChatCache: suspend () -> Unit,
        forgetPrivateChats: suspend () -> Unit,
        clearProtectedDrafts: suspend () -> Unit,
        prekeyManager: PrekeyManager,
    ) {
        val scopeId = scope?.id
        MediaSessionGate.close(scopeId)
        val notificationScopeId = scopeId
        val federatedDraftRepository = (context.applicationContext as? BarkFluffApplication)
            ?.let { application -> runCatching { application.federatedFirstMessageDraftRepository }.getOrNull() }
        // 1. Остановка realtime-стримов — первым делом, чтобы они не писали в кеши
        //    во время очистки и не ушли в бесконечный retry после сброса токенов
        runCatching(realtimeShutdown).onFailure { Log.e(TAG, "Realtime shutdown failed", it) }
        runCatching(callEventsShutdown).onFailure { Log.e(TAG, "Call-events shutdown failed", it) }
        // The captured scope survives credential/device-id removal and remains usable only by cleanup.
        val completed = runCryptoExit(
            cryptoExit = { prepareCryptoExit(context, prekeyManager) },
            localCleanup = {
                clearLocalData(
                    context = context,
                    cancelOutgoing = cancelOutgoing,
                    clearChatCache = clearChatCache,
                    forgetPrivateChats = forgetPrivateChats,
                    clearProtectedDrafts = clearProtectedDrafts,
                    mediaScopeId = scopeId,
                    invalidateFederatedDrafts = {
                        if (scope != null) federatedDraftRepository?.invalidateScope(scope)
                    },
                )
            },
            network = listOf(
                // 3. Удаление FCM-токена Firebase
                BoundedNetworkStep(FCM_DELETE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { FirebaseMessaging.getInstance().deleteToken().await() }
                    Log.i(TAG, "Firebase FCM токен удалён")
                },
                // 4. Серверный разлогин выполняется до удаления локального токена.
                BoundedNetworkStep(SERVER_LOGOUT_TIMEOUT_MS) {
                    val result = serverLogout()
                    if (result.isSuccess) {
                        Log.i(TAG, "Серверный разлогин выполнен успешно")
                    } else {
                        Log.w(TAG, "Серверный разлогин завершился с ошибкой: ${result.exceptionOrNull()?.message}")
                    }
                },
            ),
            // 5. Очистка всех настроек аккаунта (оставляем только адреса сервера).
            //    device_id удаляется — при следующем входе будет создан новый.
            finalizeCredentials = {
                notificationScopeId?.let { NotificationHelper.dismissAllForScope(context, it) }
                withContext(Dispatchers.IO) {
                    GlobalParam(context).clearUserData()
                }
                Log.i(TAG, "Настройки аккаунта очищены (device_id сброшен)")
            },
            onStepError = { Log.e(TAG, "Шаг разлогина завершился с ошибкой", it) },
        )
        if (!completed) return

        // 6. Переход на экран входа.
        val intent = Intent(context, LoginActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        context.startActivity(intent)
    }

    private suspend fun clearLocalData(
        context: Context,
        cancelOutgoing: suspend () -> Unit,
        clearChatCache: suspend () -> Unit,
        forgetPrivateChats: suspend () -> Unit,
        clearProtectedDrafts: suspend () -> Unit,
        mediaScopeId: String?,
        invalidateFederatedDrafts: suspend () -> Unit,
    ) {
        // Each cleanup runs independently so one failing operation cannot skip scoped media removal.
        runCleanupStep("cancel outgoing", "Could not cancel outgoing work") { cancelOutgoing() }
        Log.i(TAG, "Realtime-стримы остановлены")
        runCleanupStep("invalidate federated drafts", "Could not invalidate federated drafts") {
            invalidateFederatedDrafts()
        }

        // 2. Очистка кешей приложения — до очистки настроек, пока контекст ещё валиден
        runCleanupStep("clear avatar cache", "Ошибка очистки кеша аватаров") {
            AvatarLoader.clearAllCaches(context)
            Log.i(TAG, "Кеш аватаров очищен")
        }

        clearPendingMediaEdits()

        runCleanupStep("clear stickers", "Ошибка очистки кеша стикеров") {
            StickerCache.clear()
            Log.i(TAG, "Кеш стикеров очищен")
        }

        runCleanupStep("clear ordinary media", "Ошибка очистки обычного кеша") {
            FileCache.clearAll(mediaScopeId)
            FileCache.clearTransientScope(mediaScopeId)
            Log.i(TAG, "Обычный кеш медиафайлов очищен")
        }
        runCleanupStep("clear pinned media", "Ошибка очистки сохранённых медиафайлов") {
            OfflineMediaStore.clearScope(mediaScopeId)
        }
        runCleanupStep("clear media shares", "Ошибка очистки копий для открытия") {
            OfflineMediaShareFile.clearScope(context, mediaScopeId)
        }
        runCleanupStep("clear protected drafts", "Protected-draft cleanup failed") {
            clearProtectedDrafts()
        }
        forgetPrivateKeys(forgetPrivateChats)
        runCleanupStep("clear chat cache", "Ошибка очистки кеша чатов") {
            clearChatCache()
            Log.i(TAG, "Кеш чатов очищен")
        }
    }

    private suspend fun runCleanupStep(name: String, message: String, action: suspend () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            Log.e(TAG, "$name: $message", error)
        }
    }

    private suspend fun clearPendingMediaEdits() {
        runCleanupStep("clear pending media edits", "Could not clear pending media edits") {
            MediaEditCache.clearAll()
            VideoEditCache.clearAll()
        }
    }

    private suspend fun forgetPrivateKeys(forget: suspend () -> Unit) {
        try {
            forget()
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка очистки ключей приватных чатов", e)
        }
    }
}
