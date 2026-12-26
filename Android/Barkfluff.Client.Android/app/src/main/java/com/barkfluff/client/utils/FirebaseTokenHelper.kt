package com.barkfluff.client.utils

import android.content.Context
import android.util.Log
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.NotificationOwner
import com.barkfluff.client.data.PushRegistration
import com.barkfluff.client.domain.gateway.UserProfileGateway
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object FirebaseTokenHelper {
    private const val TAG = "FirebaseTokenHelper"
    private val uploads = Mutex()

    suspend fun getTokenAndSendToServer(context: Context, profileGateway: UserProfileGateway) =
        register(context, profileGateway, signingIn = true)

    suspend fun deleteAndRefreshTokenThenSend(context: Context, profileGateway: UserProfileGateway) =
        register(context, profileGateway, signingIn = true, delete = true)

    suspend fun refreshTokenAndSendToServer(context: Context, profileGateway: UserProfileGateway) =
        register(context, profileGateway)

    suspend fun onNewToken(context: Context, profileGateway: UserProfileGateway, token: String) =
        register(context, profileGateway, receivedToken = token)

    /** Serialize startup and token refresh. A late callback must not register a previous session. */
    private suspend fun register(
        context: Context,
        gateway: UserProfileGateway,
        signingIn: Boolean = false,
        delete: Boolean = false,
        receivedToken: String? = null,
    ) {
        val params = GlobalParam(context)
        val owner = NotificationOwner.from(params) ?: return
        try {
            withContext(Dispatchers.IO) {
                uploads.withLock {
                    if (NotificationOwner.from(params) != owner) return@withLock
                    val registration = PushRegistration.current(params, signingIn) ?: return@withLock
                    if (delete) FirebaseMessaging.getInstance().deleteToken().await()
                    val token = receivedToken ?: FirebaseMessaging.getInstance().token.await()
                    if (token.isBlank() || !registration.isCurrent(params)) return@withLock
                    params.firebaseToken = token
                    val sent = withTimeoutOrNull(5_000) { gateway.setFirebaseToken(token, registration.id).isSuccess }
                    if (sent != true) Log.w(TAG, "Firebase registration deferred until next startup")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Firebase registration failed: ${error.javaClass.simpleName}")
        }
    }
}
