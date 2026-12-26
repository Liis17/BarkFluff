package com.barkfluff.client.grpc

import android.content.Context
import android.util.Log
import barkfluff.beacon.BeaconApiGrpcKt
import barkfluff.beacon.BeaconApiOuterClass
import barkfluff.calls.CallsApiGrpcKt
import barkfluff.fast.auth.FastAuthApiGrpcKt
import barkfluff.fast.auth.FastAuthApiOuterClass
import barkfluff.fast.auth.FastAuthApiOuterClass.ScanFastAuthResponse
import barkfluff.identity.IdentityApiGrpcKt
import barkfluff.identity.IdentityApiOuterClass
import barkfluff.navigator.NavigatorApiGrpcKt
import barkfluff.navigator.NavigatorApiOuterClass
import barkfluff.users.UsersApiGrpcKt
import barkfluff.users.UsersApiOuterClass
import barkfluff.files.FilesApiGrpcKt
import barkfluff.files.FilesApiOuterClass
import barkfluff.messages.MessagesApiGrpcKt
import barkfluff.messages.MessagesApiOuterClass
import barkfluff.updates.UpdatesApiGrpcKt
import barkfluff.onliner.OnlinerApiGrpcKt
import barkfluff.shared.Shared
import com.barkfluff.client.data.ClientColors
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.data.PushRegistration
import com.barkfluff.client.data.ServerDataElement
import com.barkfluff.client.domain.model.MessageSearchAuthor
import com.barkfluff.client.domain.model.MessageSearchCursor
import com.barkfluff.client.domain.model.MessageSearchHit
import com.barkfluff.client.domain.model.MessageSearchPage
import com.barkfluff.client.domain.model.MessageSearchQuery
import com.barkfluff.client.domain.model.MessageSearchUnavailableException
import com.barkfluff.client.domain.model.SearchAttachmentPresence
import com.barkfluff.client.domain.model.StickerPackErrorException
import com.barkfluff.client.domain.model.BadgeFeatureUnavailableException
import com.barkfluff.client.domain.model.UserBadgeInfo
import com.barkfluff.client.domain.model.toDomain
import com.barkfluff.client.domain.model.toChatListFailure
import com.barkfluff.client.history.MessageHistoryUnsupportedException
import com.google.protobuf.Timestamp
import kotlinx.coroutines.CancellationException
import com.barkfluff.client.security.TlsTransportFactory
import io.grpc.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Internal RPC transport adapter kept while individual domain gateways migrate to typed ports.
 * Channel/stub lifecycle belongs to [GrpcClientRegistry]; this class only preserves the existing
 * request/response mapping for production adapters and background workers.
 */
open class GrpcApiTransport(context: Context) {

    companion object {
        private const val TAG = "GrpcApiTransport"
        const val DEFAULT_NAVIGATOR_URL = "https://navigator.barkfluff.com:443"

        // Error codes from x-error-code trailer
        const val ERROR_INVALID_OLD_PASSWORD = "A7E3F1B2-9C4D-4E8A-B5F6-2D1A3C7E9F04"
        const val ERROR_USERNAME_INVALID_FORMAT = "E7A4C9D2-3B61-4F82-A5E0-9C1D8F2B6A47"

        private val ERROR_CODE_KEY: Metadata.Key<String> =
            Metadata.Key.of("x-error-code", Metadata.ASCII_STRING_MARSHALLER)
    }

    private val appContext = context.applicationContext
    private val tlsTransport = TlsTransportFactory(appContext)
    /** Typed client lifecycle owner used by the compatibility facade below. */
    private val clientRegistry = GrpcClientRegistry(appContext, tlsTransport)
    private val mediaTransport = MediaHttpTransport(appContext, tlsTransport)

    /** Единая политика freshness/refresh для всех legacy и новых consumers. */
    private val tokenCoordinator: TokenCoordinator by lazy {
        val store = GlobalParamTokenStore(appContext)
        GrpcTokenCoordinator(
            store = store,
            ensureIdentityClient = {
                val address = store.identityAddress
                address.isNotBlank() && createIdentityClient(
                    address,
                    appContext,
                    includeDeviceInfo = true
                ).isSuccess
            },
            refreshAccessToken = { refreshToken, expiration ->
                refreshAccessToken(refreshToken, expiration).map { result ->
                    TokenRefreshResult(
                        accessToken = result.accessToken,
                        accessTokenExpiration = result.accessTokenExpiration,
                        refreshToken = result.refreshToken,
                        refreshTokenExpiration = result.refreshTokenExpiration,
                    )
                }
            },
        )
    }

    // Compatibility properties. Mutable slots and lazy creation live in the registry.
    val navigatorChannel: Channel? get() = clientRegistry.navigatorChannel
    val beaconChannel: Channel? get() = clientRegistry.beaconChannel
    val identityChannel: Channel? get() = clientRegistry.identityChannel
    val usersChannel: Channel? get() = clientRegistry.usersChannel
    val filesChannel: Channel? get() = clientRegistry.filesChannel
    val messagesChannel: Channel? get() = clientRegistry.messagesChannel
    val updatesChannel: Channel? get() = clientRegistry.updatesChannel
    val onlinerChannel: Channel? get() = clientRegistry.onlinerChannel
    val fastAuthChannel: Channel? get() = clientRegistry.fastAuthChannel
    val callsChannel: Channel? get() = clientRegistry.callsChannel

    val navigatorClient: NavigatorApiGrpcKt.NavigatorApiCoroutineStub?
        get() = clientRegistry.navigatorClient
    val beaconClient: BeaconApiGrpcKt.BeaconApiCoroutineStub?
        get() = clientRegistry.beaconClient
    val identityClient: IdentityApiGrpcKt.IdentityApiCoroutineStub?
        get() = clientRegistry.identityClient
    val usersClient: UsersApiGrpcKt.UsersApiCoroutineStub?
        get() = clientRegistry.usersClient
    val filesClient: FilesApiGrpcKt.FilesApiCoroutineStub?
        get() = clientRegistry.filesClient
    val messagesClient: MessagesApiGrpcKt.MessagesApiCoroutineStub?
        get() = clientRegistry.messagesClient
    val updatesClient: UpdatesApiGrpcKt.UpdatesApiCoroutineStub?
        get() = clientRegistry.updatesClient
    val onlinerClient: OnlinerApiGrpcKt.OnlinerApiCoroutineStub?
        get() = clientRegistry.onlinerClient
    val fastAuthClient: FastAuthApiGrpcKt.FastAuthApiCoroutineStub?
        get() = clientRegistry.fastAuthClient
    val callsClient: CallsApiGrpcKt.CallsApiCoroutineStub?
        get() = clientRegistry.callsClient

    /**
     * Проверяет, инициализированы ли основные клиенты (identity, users, files, messages).
     */
    fun isInitialized(): Boolean {
        return identityClient != null && usersClient != null && filesClient != null && messagesClient != null
    }

    /**
     * Typed access to the shared token policy for services that do not need the
     * rest of the legacy RPC facade.
     */
    fun tokenCoordinator(): TokenCoordinator = tokenCoordinator

    fun normalizeEndpointAddress(address: String): String = clientRegistry.normalizeEndpointAddress(address)

    /** Typed registry seam for adapters being migrated away from this facade. */
    fun clientRegistry(): GrpcClientRegistry = clientRegistry

    /**
     * Files выдаёт ссылки на свой основной адрес (за CDN с лимитом на размер файла).
     * Если нода объявила отдельный файловый origin — качаем и грузим через него.
     */
    fun toMediaUrl(url: String): String =
        mediaTransport.rewrite(url)

    /**
     * Инициализирует все клиенты по адресам из GlobalParam.
     * Идемпотентно — если клиент уже создан с тем же адресом, пропускает пересоздание.
     */
    fun initAllClients(context: Context, globalParam: GlobalParam) {
        clientRegistry.initAllClients(globalParam, context)
    }

    /**
     * Создает только Beacon клиент для работы с Beacon API на сервере
     * Аналог CreateOnlyBeaconAC в WPF
     */
    fun createOnlyBeaconClient(beaconAddress: String): Result<Unit> {
        return clientRegistry.createBeaconClient(beaconAddress)
    }

    /**
     * Создает Navigator клиент для работы с навигатором
     * Аналог CreateNavigatorAC в WPF
     */
    fun createNavigatorClient(navigatorUrl: String = DEFAULT_NAVIGATOR_URL): Result<Unit> {
        return clientRegistry.createNavigatorClient(navigatorUrl)
    }

    /**
     * Создает Identity клиент для авторизации
     */
    fun createIdentityClient(identityAddress: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit> {
        return clientRegistry.createIdentityClient(
            address = identityAddress,
            context = context,
            includeDeviceInfo = includeDeviceInfo,
        )
    }

    /**
     * Создает Users клиент для работы с пользователями
     */
    fun createUsersClient(usersAddress: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit> {
        return clientRegistry.createUsersClient(
            address = usersAddress,
            context = context,
            includeDeviceInfo = includeDeviceInfo,
        )
    }

    private suspend fun <T> identityCall(
        operation: String,
        call: suspend (IdentityApiGrpcKt.IdentityApiCoroutineStub) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        val client = identityClient
            ?: return@withContext Result.failure(IllegalStateException("Identity клиент не создан"))
        try {
            Result.success(call(client))
        } catch (error: Exception) {
            Log.e(TAG, "Identity $operation failed", error)
            Result.failure(error)
        }
    }

    suspend fun getAuthCapabilities(): Result<IdentityApiOuterClass.GetAuthCapabilitiesResponse> =
        identityCall("GetAuthCapabilities") { client ->
            client.getAuthCapabilities(IdentityApiOuterClass.GetAuthCapabilitiesRequest.getDefaultInstance())
        }

    suspend fun resolveSignIn(
        request: IdentityApiOuterClass.ResolveSignInRequest,
    ): Result<IdentityApiOuterClass.ResolveSignInResponse> =
        identityCall("ResolveSignIn") { client -> client.resolveSignIn(request) }

    suspend fun beginRegistration(
        request: IdentityApiOuterClass.BeginRegistrationRequest,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("BeginRegistration") { client -> client.beginRegistration(request) }

    suspend fun beginSignIn(
        request: IdentityApiOuterClass.BeginSignInRequest,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("BeginSignIn") { client -> client.beginSignIn(request) }

    suspend fun getAuthChallenge(
        reference: IdentityApiOuterClass.AuthChallengeReference,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("GetAuthChallenge") { client -> client.getAuthChallenge(reference) }

    suspend fun completeAuthChallenge(
        request: IdentityApiOuterClass.CompleteAuthChallengeRequest,
    ): Result<IdentityApiOuterClass.CompleteAuthChallengeResponse> =
        identityCall("CompleteAuthChallenge") { client -> client.completeAuthChallenge(request) }

    suspend fun cancelAuthChallenge(
        reference: IdentityApiOuterClass.AuthChallengeReference,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("CancelAuthChallenge") { client -> client.cancelAuthChallenge(reference) }

    suspend fun resendAuthChallenge(
        reference: IdentityApiOuterClass.AuthChallengeReference,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("ResendAuthChallenge") { client -> client.resendAuthChallenge(reference) }

    suspend fun getSecuritySettings(): Result<IdentityApiOuterClass.SecuritySettingsResponse> =
        identityCall("GetSecuritySettings") { client ->
            client.getSecuritySettings(IdentityApiOuterClass.GetSecuritySettingsRequest.getDefaultInstance())
        }

    suspend fun beginReauthentication(
        request: IdentityApiOuterClass.BeginReauthenticationRequest,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("BeginReauthentication") { client -> client.beginReauthentication(request) }

    suspend fun updateSecuritySettings(
        request: IdentityApiOuterClass.UpdateSecuritySettingsRequest,
    ): Result<IdentityApiOuterClass.SecuritySettingsResponse> =
        identityCall("UpdateSecuritySettings") { client -> client.updateSecuritySettings(request) }

    suspend fun beginTelegramBinding(
        request: IdentityApiOuterClass.SecurityProofRequest,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("BeginTelegramBinding") { client -> client.beginTelegramBinding(request) }

    suspend fun unlinkTelegram(
        request: IdentityApiOuterClass.UpdateSecuritySettingsRequest,
    ): Result<IdentityApiOuterClass.SecuritySettingsResponse> =
        identityCall("UnlinkTelegram") { client -> client.unlinkTelegram(request) }

    suspend fun beginEmailBinding(
        request: IdentityApiOuterClass.BeginEmailBindingRequest,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("BeginEmailBinding") { client -> client.beginEmailBinding(request) }

    suspend fun generateRecoveryCodes(
        request: IdentityApiOuterClass.SecurityProofRequest,
    ): Result<IdentityApiOuterClass.RecoveryCodesResponse> =
        identityCall("GenerateRecoveryCodes") { client -> client.generateRecoveryCodes(request) }

    suspend fun beginPasswordRecovery(
        request: IdentityApiOuterClass.BeginPasswordRecoveryRequest,
    ): Result<IdentityApiOuterClass.AuthChallengeResponse> =
        identityCall("BeginPasswordRecovery") { client -> client.beginPasswordRecovery(request) }

    suspend fun setRecoveredPassword(
        request: IdentityApiOuterClass.SetRecoveredPasswordRequest,
    ): Result<IdentityApiOuterClass.SetPasswordResponse> =
        identityCall("SetRecoveredPassword") { client -> client.setRecoveredPassword(request) }

    suspend fun enableOtpVerification(
        request: IdentityApiOuterClass.EnableOtpVerificationRequest,
    ): Result<IdentityApiOuterClass.EnableOtpVerificationResponse> =
        identityCall("EnableOtpVerification") { client -> client.enableOtpVerification(request) }

    suspend fun confirmOtpVerification(
        request: IdentityApiOuterClass.ConfirmOtpVerificationRequest,
    ): Result<IdentityApiOuterClass.ConfirmOtpVerificationResponse> =
        identityCall("ConfirmOtpVerification") { client -> client.confirmOtpVerification(request) }

    suspend fun disableOtpVerificationWithProof(
        request: IdentityApiOuterClass.DisableOtpVerificationRequest,
    ): Result<IdentityApiOuterClass.DisableOtpVerificationResponse> =
        identityCall("DisableOtpVerification") { client -> client.disableOtpVerification(request) }

    /**
     * Обновляет access токен используя refresh токен
     * Аналог TokenUpdate в WebApiTokenManager
     */
    suspend fun refreshAccessToken(refreshToken: String, currentRefreshTokenExpiration: Long = 0L): Result<TokenRefreshResult> = withContext(Dispatchers.IO) {
        try {
            if (identityClient == null) {
                return@withContext Result.failure(IllegalStateException("Identity клиент не создан"))
            }

            val request = IdentityApiOuterClass.CreateTokenRequest.newBuilder()
                .setRefreshToken(refreshToken)
                .build()

            val response = identityClient!!.createToken(request)

            // CreateTokenResponse возвращает только accessToken, refresh token не обновляется
            Result.success(
                TokenRefreshResult(
                    accessToken = response.accessToken.value,
                    accessTokenExpiration = response.accessToken.expirationDate.seconds * 1000,
                    refreshToken = refreshToken, // Используем тот же refresh token
                    refreshTokenExpiration = currentRefreshTokenExpiration // Используем существующее время истечения
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка обновления токена", e)
            Result.failure(Exception("Ошибка обновления токена: ${e.message}", e))
        }
    }

    /**
     * Проверяет валидность access токена и обновляет его при необходимости.
     * Вызывается перед критическими операциями (загрузка чатов, сообщений).
     *
     * @param context Контекст приложения
     * @return true если токен валиден или успешно обновлён, false если обновление не удалось
     */
    suspend fun ensureTokenValid(context: Context): Boolean = tokenCoordinator.ensureValid()

    /**
     * Принудительно обновляет токен, игнорируя время истечения.
     * Используется при получении UNAUTHENTICATED ошибки.
     *
     * @param context Контекст приложения
     * @return true если токен успешно обновлён
     */
    suspend fun forceRefreshToken(context: Context): Boolean = tokenCoordinator.ensureValid(forceRefresh = true)

    /**
     * Получает данные текущего пользователя
     * Аналог GetUserData в WebApiUserManager
     */
    suspend fun getCurrentUserData(): Result<UserData> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.GetUserRequest.newBuilder()
                .setUserId(0) // 0 означает текущего пользователя
                .build()

            val response = usersClient!!.getUser(request)
            val user = response.user

            Log.d(TAG, "getCurrentUserData: userId=${user.id}")

            val profilePictureFileId = extractGuidFromUrl(user.profilePicture)
            val profilePicturePreviewFileId = extractGuidFromUrl(user.profilePicturePreview)
            
            Log.d(TAG, "getCurrentUserData: profilePictureFileId='$profilePictureFileId', profilePicturePreviewFileId='$profilePicturePreviewFileId'")

            Result.success(
                UserData(
                    userId = user.id,
                    username = user.username,
                    firstName = user.firstName,
                    lastName = user.lastName,
                    bio = user.bio,
                    profilePictureUrl = toMediaUrl(user.profilePicture),
                    profilePicturePreviewUrl = toMediaUrl(user.profilePicturePreview),
                    profilePictureFileId = profilePictureFileId,
                    profilePicturePreviewFileId = profilePicturePreviewFileId,
                    profilePosterFileId = user.profilePosterFileId,
                    registrationDate = user.registrationDate.seconds * 1000,
                    accountStatus = user.accountStatus,
                    isBot = user.isBot,
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения данных пользователя", e)
            Result.failure(Exception("Ошибка получения данных пользователя: ${e.message}"))
        }
    }

    /**
     * Отправляет Firebase токен на сервер
     */
    suspend fun setFirebaseToken(token: String, registrationId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val params = GlobalParam(appContext)
            if (registrationId.isBlank() || PushRegistration.current(params)?.id != registrationId ||
                token.isBlank() || params.firebaseToken != token) {
                return@withContext Result.failure(IllegalStateException("Stale push registration"))
            }
            val request = UsersApiOuterClass.SetFirebaseTokenRequest.newBuilder()
                .setPushPlatform(UsersApiOuterClass.PushPlatform.PUSH_PLATFORM_ANDROID)
                .setRegistrationId(registrationId)
                .setFirebaseToken(token)
                .build()

            usersClient!!.setFirebaseToken(request)
            Log.d(TAG, "Firebase токен успешно отправлен на сервер")
            Result.success(Unit)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(e)
        }
    }

    /**
     * Переименовывает устройство
     */
    suspend fun renameDevice(deviceId: String, customName: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.RenameDeviceRequest.newBuilder()
                .setDeviceId(deviceId)
                .setCustomName(customName)
                .build()

            usersClient!!.renameDevice(request)
            Log.d(TAG, "Устройство успешно переименовано")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка переименования устройства", e)
            Result.failure(Exception("Ошибка переименования устройства: ${e.message}"))
        }
    }

    /**
     * Получает статус уведомлений для текущего устройства
     */
    suspend fun getNotificationsEnabled(): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.GetCurrentDeviceRequest.newBuilder().build()
            val response = usersClient!!.getCurrentDevice(request)

            if (response.hasDevice()) {
                Result.success(response.device.notificationsEnabled)
            } else {
                Result.success(true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения статуса уведомлений", e)
            Result.failure(Exception("Ошибка получения статуса уведомлений: ${e.message}"))
        }
    }

    /**
     * Получает настройки приватности текущего пользователя
     */
    suspend fun getPrivacySettings(): Result<UsersApiOuterClass.PrivacySettings> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }
            val response = usersClient!!.getPrivacySettings(
                UsersApiOuterClass.GetPrivacySettingsRequest.newBuilder().build()
            )
            Result.success(response.settings)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения настроек приватности", e)
            Result.failure(Exception("Ошибка получения настроек приватности: ${e.message}"))
        }
    }

    /**
     * Обновляет настройки приватности текущего пользователя
     */
    suspend fun updatePrivacySettings(settings: UsersApiOuterClass.PrivacySettings): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }
            usersClient!!.updatePrivacySettings(
                UsersApiOuterClass.UpdatePrivacySettingsRequest.newBuilder()
                    .setSettings(settings)
                    .build()
            )
            Log.d(TAG, "Настройки приватности успешно обновлены")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка обновления настроек приватности", e)
            Result.failure(Exception("Ошибка обновления настроек приватности: ${e.message}"))
        }
    }

    /**
     * Включает или выключает push-уведомления для текущего устройства
     */
    suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.SetNotificationsEnabledRequest.newBuilder()
                .setEnabled(enabled)
                .build()

            usersClient!!.setNotificationsEnabled(request)
            Log.d(TAG, "Статус уведомлений успешно обновлён: $enabled")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка обновления статуса уведомлений", e)
            Result.failure(Exception("Ошибка обновления статуса уведомлений: ${e.message}"))
        }
    }

    /**
     * Заглушить/включить уведомления для конкретного чата (per-chat mute).
     * mutedUntilEpochSeconds == null при muted=true => замьютить навсегда.
     */
    suspend fun setChatMuted(
        chatId: String,
        muted: Boolean,
        mutedUntilEpochSeconds: Long? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val builder = UsersApiOuterClass.SetChatMutedRequest.newBuilder()
                .setChatId(chatId)
                .setMuted(muted)

            if (muted && mutedUntilEpochSeconds != null) {
                builder.mutedUntil = com.google.protobuf.Timestamp.newBuilder()
                    .setSeconds(mutedUntilEpochSeconds)
                    .build()
            }

            usersClient!!.setChatMuted(builder.build())
            Log.d(TAG, "Mute чата $chatId обновлён: muted=$muted")
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка обновления mute чата", e)
            Result.failure(Exception("Ошибка обновления mute чата: ${e.message}"))
        }
    }

    /**
     * Возвращает набор идентификаторов замьюченных чатов текущего пользователя.
     */
    suspend fun getMutedChats(): Result<Set<String>> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val response = usersClient!!.getMutedChats(
                UsersApiOuterClass.GetMutedChatsRequest.getDefaultInstance()
            )
            Result.success(response.chatsList.map { it.chatId }.toSet())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения списка замьюченных чатов", e)
            Result.failure(Exception("Ошибка получения списка замьюченных чатов: ${e.message}"))
        }
    }

    /**
     * Получает список серверов из навигатора
     * Аналог GetServerList в WebApiServerManager
     */
    suspend fun getServerList(): Result<List<ServerDataElement>> = withContext(Dispatchers.IO) {
        try {
            if (navigatorClient == null) {
                return@withContext Result.failure(IllegalStateException("Navigator клиент не создан"))
            }

            val request = NavigatorApiOuterClass.ListServersRequest.newBuilder().build()
            val response = navigatorClient!!.listServers(request)

            val serverList = response.serversList.map { server ->
                ServerDataElement(
                    ip = "${server.beaconUri.host}:${server.beaconUri.port}",
                    title = server.name,
                    description = server.description,
                    userCount = server.accountsCount.toString(),
                    publicName = server.serverPublicName,
                    location = server.location,
                    hexColor = server.color.mainHex,
                    filesMediaEndpoint = server.filesMediaEndpoint
                )
            }

            Log.d(TAG, "Получено ${serverList.size} серверов")
            Result.success(serverList)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения списка серверов", e)
            Result.failure(Exception("Ошибка получения списка серверов: ${e.message}"))
        }
    }

    /**
     * Получает информацию о сервере через Beacon API
     * Аналог GetServerInfo в WebApiServerManager
     */
    suspend fun getServerInfo(): Result<ServerInfo> = withContext(Dispatchers.IO) {
        try {
            if (beaconClient == null) {
                return@withContext Result.failure(IllegalStateException("Beacon клиент не создан"))
            }

            val request = BeaconApiOuterClass.GetServerInfoRequest.newBuilder().build()
            val response = beaconClient!!.getServerInfo(request)
            Log.d(
                TAG,
                "Beacon calls: has=${response.hasCalls()}, " +
                    "host=${if (response.hasCalls()) response.calls.endpoint.host else ""}, " +
                    "port=${if (response.hasCalls()) response.calls.endpoint.port else 0}, " +
                    "tls=${response.hasCalls() && response.calls.tlsEnabled}, " +
                    "livekit=${response.livekitUrl.isNotBlank()}"
            )

            val serverInfo = ServerInfo(
                name = response.name,
                description = response.description,
                color = ClientColors(
                    response.color.liteHex,
                    response.color.mainHex,
                    response.color.hardHex
                ),
                identityEndpoint = buildEndpointUrl(response.identity.endpoint.host, response.identity.endpoint.port, response.identity.tlsEnabled),
                usersEndpoint = buildEndpointUrl(response.users.endpoint.host, response.users.endpoint.port, response.users.tlsEnabled),
                filesEndpoint = buildEndpointUrl(response.files.endpoint.host, response.files.endpoint.port, response.files.tlsEnabled),
                messagesEndpoint = buildEndpointUrl(response.messages.endpoint.host, response.messages.endpoint.port, response.messages.tlsEnabled),
                updatesEndpoint = buildEndpointUrl(response.updates.endpoint.host, response.updates.endpoint.port, response.updates.tlsEnabled),
                onlinerEndpoint = buildEndpointUrl(response.onliner.endpoint.host, response.onliner.endpoint.port, response.onliner.tlsEnabled),
                fastAuthEndpoint = buildEndpointUrl(response.fastAuth.endpoint.host, response.fastAuth.endpoint.port, response.fastAuth.tlsEnabled),
                callsEndpoint = if (response.hasCalls()) buildEndpointUrl(response.calls.endpoint.host, response.calls.endpoint.port, response.calls.tlsEnabled) else "",
                livekitUrl = normalizeLivekitUrl(response.livekitUrl),
                filesMediaEndpoint = response.filesMediaEndpoint
            )

            Log.d(TAG, "Получена информация о сервере: ${serverInfo.name}")
            Result.success(serverInfo)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения информации о сервере: ${e.message}", e)
            var cause = e.cause
            while (cause != null) {
                Log.e(TAG, "  Caused by: ${cause.javaClass.simpleName}: ${cause.message}")
                cause = cause.cause
            }
            Result.failure(Exception("Ошибка получения информации о сервере: ${e.message}"))
        }
    }

    /**
     * Собирает URL вида {scheme}://{host}:{port}, где scheme выбирается
     * по флагу tlsEnabled. Если в host уже есть схема — она срезается,
     * чтобы избежать двойного префикса.
     */
    private fun buildEndpointUrl(host: String, port: Int, tlsEnabled: Boolean): String {
        if (host.isBlank() || port <= 0) {
            return ""
        }

        var cleanHost = host
        if (cleanHost.startsWith("https://", ignoreCase = true)) {
            cleanHost = cleanHost.substring(8)
        } else if (cleanHost.startsWith("http://", ignoreCase = true)) {
            cleanHost = cleanHost.substring(7)
        }
        cleanHost = cleanHost.trimEnd('/')
        val scheme = if (tlsEnabled) "https" else "http"
        return tlsTransport.normalizeGrpcAddress("$scheme://$cleanHost:$port")
    }

    private fun normalizeLivekitUrl(url: String): String {
        if (url.isBlank()) {
            return ""
        }
        return tlsTransport.normalizeUrl(url)
    }

    /** Applies the same host-scoped TLS policy to presigned HTTP(S) connections. */
    fun configureHttpConnection(connection: HttpURLConnection) {
        mediaTransport.configure(connection)
    }

    /**
     * Пересоздаёт все каналы принудительно.
     * Вызывается при возврате из фона, когда старые каналы могли сломаться (DNS resolution failure).
     *
     * Использует swap-then-close: сначала создаёт новые каналы, потом закрывает старые.
     * Это исключает окно, в котором клиенты == null и IO-корутины падают с NPE.
     */
    fun recreateAllClients(context: Context, globalParam: GlobalParam) {
        clientRegistry.recreateAllClients(globalParam, context)
    }

    /**
     * Закрывает все gRPC каналы
     * Аналог Dispose в WPF
     */
    fun shutdown() {
        clientRegistry.shutdown()
    }

    /**
     * Создает Files клиент для работы с файлами
     */
    fun createFilesClient(filesAddress: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit> {
        return clientRegistry.createFilesClient(
            address = filesAddress,
            context = context,
            includeDeviceInfo = includeDeviceInfo,
        )
    }

    /**
     * Создает Messages клиент для работы с чатами и сообщениями
     */
    fun createMessagesClient(messagesAddress: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit> {
        return clientRegistry.createMessagesClient(
            address = messagesAddress,
            context = context,
            includeDeviceInfo = includeDeviceInfo,
        )
    }

    /**
     * Создает Updates клиент для подписки на обновления сообщений
     */
    fun createUpdatesClient(updatesAddress: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit> {
        return clientRegistry.createUpdatesClient(
            address = updatesAddress,
            context = context,
            includeDeviceInfo = includeDeviceInfo,
        )
    }

    /**
     * Создает Onliner клиент для отслеживания онлайн-статусов
     */
    fun createOnlinerClient(onlinerAddress: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit> {
        return clientRegistry.createOnlinerClient(
            address = onlinerAddress,
            context = context,
            includeDeviceInfo = includeDeviceInfo,
        )
    }

    fun createFastAuthClient(address: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit> {
        return clientRegistry.createFastAuthClient(
            address = address,
            context = context,
            includeDeviceInfo = includeDeviceInfo,
        )
    }

    fun createCallsClient(address: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit> {
        return clientRegistry.createCallsClient(
            address = address,
            context = context,
            includeDeviceInfo = includeDeviceInfo,
        )
    }
    suspend fun scanFastAuth(fastAuthId: String): Result<ScanFastAuthResponse> = withContext(Dispatchers.IO) {
        try {
            if (fastAuthClient == null) {
                return@withContext Result.failure(IllegalStateException("FastAuth клиент не создан"))
            }
            val request = FastAuthApiOuterClass.ScanFastAuthRequest.newBuilder()
                .setFastAuthId(fastAuthId)
                .build()
            val response = fastAuthClient!!.scanFastAuth(request)
            Result.success(response)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка scanFastAuth", e)
            Result.failure(e)
        }
    }

    suspend fun acceptFastAuth(fastAuthId: String, confirmationCode: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (fastAuthClient == null) {
                return@withContext Result.failure(IllegalStateException("FastAuth клиент не создан"))
            }
            val request = FastAuthApiOuterClass.AcceptFastAuthRequest.newBuilder()
                .setFastAuthId(fastAuthId)
                .setConfirmationCode(confirmationCode)
                .build()
            fastAuthClient!!.acceptFastAuth(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка acceptFastAuth", e)
            Result.failure(e)
        }
    }

    suspend fun rejectFastAuth(fastAuthId: String, confirmationCode: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (fastAuthClient == null) {
                return@withContext Result.failure(IllegalStateException("FastAuth клиент не создан"))
            }
            val request = FastAuthApiOuterClass.RejectFastAuthRequest.newBuilder()
                .setFastAuthId(fastAuthId)
                .setConfirmationCode(confirmationCode)
                .build()
            fastAuthClient!!.rejectFastAuth(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка rejectFastAuth", e)
            Result.failure(e)
        }
    }

    /**
     * Получает список чатов
     * Аналог GetChats в WebApiMessageManager
     */
    suspend fun getChats(offset: Int = 0, size: Int = 50): Result<List<ChatData>> =
        getChatsPage(offset, size).map { it.chats }

    /** Страница списка с totalCount для последовательной подгрузки в ChatsFragment. */
    suspend fun getChatsPage(offset: Int = 0, size: Int = 50): Result<ChatPage> = withContext(Dispatchers.IO) {
        try {
            if (messagesClient == null) {
                return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            }

            val pagination = Shared.PageRequest.newBuilder()
                .setOffset(offset)
                .setSize(size)
                .build()

            val request = MessagesApiOuterClass.ListChatsRequest.newBuilder()
                .setPagination(pagination)
                .build()

            val response = messagesClient!!.listChats(request)

            val chats = response.chatsList.map(::toChatData)
            Log.d(TAG, "Получено ${chats.size} чатов из ${response.totalCount}")
            Result.success(ChatPage(chats, response.totalCount))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения чатов", e)
            Result.failure(Exception("Ошибка получения чатов: ${e.message}"))
        }
    }

    private fun toChatData(chat: MessagesApiOuterClass.Chat): ChatData {
        val lastMsg = if (chat.hasLastMessage()) {
            val msg = chat.lastMessage
            LastMessageData(
                id = msg.id,
                senderId = msg.senderId,
                text = msg.content?.text ?: "",
                sentAt = msg.sentAt.seconds * 1000,
                readBy = msg.readByList,
                senderUuid = msg.senderUuid,
            )
        } else null
        val remoteMember = chat.membersList.firstOrNull { it.userId <= 0L && it.userUuid.isNotBlank() }

        return ChatData(
            id = chat.id,
            title = chat.title,
            picture = toMediaUrl(chat.picture),
            pictureFileId = extractGuidFromUrl(chat.picture),
            picturePreviewFileId = extractGuidFromUrl(chat.picture),
            isGroupChat = chat.isGroupChat,
            lastMessage = lastMsg,
            memberIds = chat.membersList.map { it.userId }.filter { it > 0L },
            countUnread = chat.countUnread,
            firstUnreadMessageId = chat.firstUnreadMessageId,
            chatType = chat.chatType,
            lastActivityAt = if (chat.hasLastActivityAt()) chat.lastActivityAt.seconds * 1000 else lastMsg?.sentAt ?: 0L,
            privateInviteState = chat.privateInviteState,
            privateInviterUserId = chat.privateInviterUserId,
            hasDraft = chat.hasDraft,
            remotePeerUuid = remoteMember?.userUuid.orEmpty(),
            remotePeerServerName = remoteMember?.serverName.orEmpty(),
            isFederated = chat.isFederated,
            federatedStatus = chat.federatedStatus.number,
            archived = chat.archived,
            pinned = chat.pinned,
            pinnedAt = if (chat.pinned) chat.pinnedAt.seconds * 1000L + chat.pinnedAt.nanos / 1_000_000L else 0L,
            markedUnread = chat.markedUnread,
            muted = chat.muted,
            mutedUntil = if (chat.muted && chat.hasMutedUntil()) {
                chat.mutedUntil.seconds * 1000L + chat.mutedUntil.nanos / 1_000_000L
            } else 0L,
        )
    }

    /**
     * Получает список участников группового чата
     */
    suspend fun listChatMembers(chatId: String, offset: Int = 0, size: Int = 50): Result<List<ChatMemberInfo>> = withContext(Dispatchers.IO) {
        try {
            if (messagesClient == null) {
                return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            }

            val pagination = Shared.PageRequest.newBuilder()
                .setOffset(offset)
                .setSize(size)
                .build()

            val request = MessagesApiOuterClass.ListChatMembersRequest.newBuilder()
                .setChatId(chatId)
                .setPagination(pagination)
                .build()

            val response = messagesClient!!.listChatMembers(request)

            val members = response.chatMembersList.map { m ->
                ChatMemberInfo(
                    userId = m.generalInfo.userId,
                    firstName = m.firstName,
                    lastName = m.lastName
                )
            }

            Result.success(members)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения участников чата $chatId", e)
            Result.failure(Exception("Ошибка получения участников чата: ${e.message}"))
        }
    }

    /**
     * Исключает пользователя из группового чата
     */
    suspend fun kickUser(chatId: String, userId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (messagesClient == null) {
                return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            }

            val request = MessagesApiOuterClass.KickUserRequest.newBuilder()
                .setChatId(chatId)
                .setUserId(userId)
                .build()

            messagesClient!!.kickUser(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка исключения пользователя $userId из чата $chatId", e)
            Result.failure(Exception("Ошибка исключения пользователя: ${e.message}"))
        }
    }

    /**
     * Добавляет пользователя в групповой чат
     */
    suspend fun addUser(chatId: String, userId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (messagesClient == null) {
                return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            }

            val request = MessagesApiOuterClass.AddUserRequest.newBuilder()
                .setChatId(chatId)
                .setUserId(userId)
                .build()

            messagesClient!!.addUser(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка добавления пользователя $userId в чат $chatId", e)
            Result.failure(Exception("Ошибка добавления пользователя: ${e.message}"))
        }
    }

    /**
     * Изменяет групповой чат (название и/или аватар).
     * Пустые параметры (null) — не менять соответствующее поле.
     */
    suspend fun updateGroupChat(chatId: String, title: String? = null, pictureFileId: String? = null): Result<ChatData> = withContext(Dispatchers.IO) {
        try {
            if (messagesClient == null) {
                return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            }

            val request = MessagesApiOuterClass.UpdateGroupChatRequest.newBuilder()
                .setChatId(chatId)
                .setTitle(title ?: "")
                .setPictureFileId(pictureFileId ?: "")
                .build()

            val response = messagesClient!!.updateGroupChat(request)
            Result.success(toChatData(response.chat))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка изменения группового чата $chatId", e)
            Result.failure(Exception("Ошибка изменения чата: ${e.message}"))
        }
    }

    suspend fun createGroupChat(userIds: List<Long>, title: String, pictureFileId: String? = null): Result<ChatData> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.CreateGroupChatRequest.newBuilder()
                .addAllUserIds(userIds)
                .setTitle(title)
                .setPictureFileId(pictureFileId.orEmpty())
                .build()
            Result.success(toChatData(client.createGroupChat(request).createdChat))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка создания группового чата", e)
            Result.failure(e)
        }
    }

    /**
     * Получает данные пользователя по ID
     */
    suspend fun getUserData(userId: Long): Result<UserData> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.GetUserRequest.newBuilder()
                .setUserId(userId)
                .build()

            val response = usersClient!!.getUser(request)
            val user = response.user

            Result.success(
                UserData(
                    userId = user.id,
                    username = user.username,
                    firstName = user.firstName,
                    lastName = user.lastName,
                    bio = user.bio,
                    profilePictureUrl = toMediaUrl(user.profilePicture),
                    profilePicturePreviewUrl = toMediaUrl(user.profilePicturePreview),
                    profilePictureFileId = extractGuidFromUrl(user.profilePicture),
                    profilePicturePreviewFileId = extractGuidFromUrl(user.profilePicturePreview),
                    profilePosterFileId = user.profilePosterFileId,
                    registrationDate = user.registrationDate.seconds * 1000,
                    accountStatus = user.accountStatus,
                    isBot = user.isBot,
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения данных пользователя $userId", e)
            Result.failure(Exception("Ошибка получения данных пользователя: ${e.message}"))
        }
    }

    suspend fun getUserBadges(userId: Long): Result<List<UserBadgeInfo>> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val response = client.getUserBadges(
                UsersApiOuterClass.GetUserBadgesRequest.newBuilder()
                    .setUserId(userId)
                    .build()
            )
            Result.success(response.badgesList.map { badge ->
                badge.toDomain().copy(
                    imageUrl = toMediaUrl(badge.badge.imageUrl),
                    miniImageUrl = toMediaUrl(badge.badge.miniImageUrl),
                )
            })
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.e(TAG, "Ошибка получения бейджей пользователя $userId", error)
            Result.failure(error)
        }
    }

    suspend fun setPrimaryBadge(badgeId: Int): Result<UserBadgeInfo?> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val response = client.setPrimaryBadge(
                UsersApiOuterClass.SetPrimaryBadgeRequest.newBuilder()
                    .setBadgeId(badgeId)
                    .build()
            )
            val primary = if (response.hasPrimaryBadge()) {
                response.primaryBadge.toDomain().copy(
                    imageUrl = toMediaUrl(response.primaryBadge.badge.imageUrl),
                    miniImageUrl = toMediaUrl(response.primaryBadge.badge.miniImageUrl),
                )
            } else {
                null
            }
            Result.success(primary)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.e(TAG, "Ошибка выбора основного бейджа", error)
            val mappedError = if (Status.fromThrowable(error).code == Status.Code.UNIMPLEMENTED) {
                BadgeFeatureUnavailableException(error)
            } else {
                error
            }
            Result.failure(mappedError)
        }
    }

    /** Search accessible regular chats; preserve nanoseconds in the pagination cursor. */
    suspend fun searchMessages(query: MessageSearchQuery): Result<MessageSearchPage> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages client unavailable"))
            val builder = MessagesApiOuterClass.SearchMessagesRequest.newBuilder()
                .setQuery(query.text)
                .setPageSize(query.pageSize)
                .setChatId(query.chatId)
                .setAttachmentPresence(when (query.attachmentPresence) {
                    SearchAttachmentPresence.Any -> MessagesApiOuterClass.MessageSearchAttachmentPresence.MESSAGE_SEARCH_ATTACHMENT_PRESENCE_ANY
                    SearchAttachmentPresence.With -> MessagesApiOuterClass.MessageSearchAttachmentPresence.MESSAGE_SEARCH_ATTACHMENT_PRESENCE_WITH
                    SearchAttachmentPresence.Without -> MessagesApiOuterClass.MessageSearchAttachmentPresence.MESSAGE_SEARCH_ATTACHMENT_PRESENCE_WITHOUT
                })
                .addAllAttachmentTypes(query.attachmentTypes)
            query.author?.let { author ->
                if (author.userId > 0L) builder.authorUserId = author.userId else builder.authorUserUuid = author.userUuid
            }
            query.sentFromSeconds?.let { builder.sentFrom = Timestamp.newBuilder().setSeconds(it).build() }
            query.sentBeforeSeconds?.let { builder.sentBefore = Timestamp.newBuilder().setSeconds(it).build() }
            query.cursor?.let { cursor ->
                builder.cursor = MessagesApiOuterClass.MessageSearchCursor.newBuilder()
                    .setMessageId(cursor.messageId)
                    .setSentAt(Timestamp.newBuilder().setSeconds(cursor.sentAtSeconds).setNanos(cursor.sentAtNanos)).build()
            }
            val response = client.searchMessages(builder.build())
            response.toMessageSearchPage(query.chatId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(if (Status.fromThrowable(error).code == Status.Code.UNIMPLEMENTED) MessageSearchUnavailableException() else error)
        }
    }

    /** Поиск пользователей по запросу, аналог SearchUser в WebApiSearchManager. */
    suspend fun searchUsers(query: String, offset: Int = 0, size: Int = 50): Result<List<UserData>> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val pagination = Shared.PageRequest.newBuilder()
                .setOffset(offset)
                .setSize(size)
                .build()

            val request = UsersApiOuterClass.SearchUsersRequest.newBuilder()
                .setQuery(query)
                .setPagination(pagination)
                .build()

            val response = usersClient!!.searchUsers(request)

            val users = response.usersList.map { it.toUserData() }

            Log.d(TAG, "Поиск: найдено ${users.size} пользователей")
            Result.success(users)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка поиска пользователей", e)
            Result.failure(Exception("Ошибка поиска пользователей: ${e.message}"))
        }
    }

    suspend fun addRecentProfile(userId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            client.addRecentProfile(
                UsersApiOuterClass.AddRecentProfileRequest.newBuilder()
                    .setUserId(userId)
                    .build()
            )
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    suspend fun getRecentProfiles(limit: Int = 20): Result<List<UserData>> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val response = client.getRecentProfiles(
                UsersApiOuterClass.GetRecentProfilesRequest.newBuilder()
                    .setLimit(limit)
                    .build()
            )
            Result.success(response.profilesList.map { it.toUserData() })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    suspend fun removeRecentProfile(userId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            client.removeRecentProfile(
                UsersApiOuterClass.RemoveRecentProfileRequest.newBuilder()
                    .setUserId(userId)
                    .build()
            )
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    suspend fun clearRecentProfiles(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            client.clearRecentProfiles(UsersApiOuterClass.ClearRecentProfilesRequest.getDefaultInstance())
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private fun UsersApiOuterClass.User.toUserData() = UserData(
        userId = id,
        username = username,
        firstName = firstName,
        lastName = lastName,
        bio = bio,
        profilePictureUrl = toMediaUrl(profilePicture),
        profilePicturePreviewUrl = toMediaUrl(profilePicturePreview),
        profilePictureFileId = extractGuidFromUrl(profilePicture),
        profilePicturePreviewFileId = extractGuidFromUrl(profilePicturePreview),
        registrationDate = registrationDate.seconds * 1000,
        accountStatus = accountStatus,
        isBot = isBot,
    )

    /**
     * Получает ID личного чата с пользователем
     */
    suspend fun getPersonChatId(userId: Long): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (messagesClient == null) {
                return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            }

            val request = MessagesApiOuterClass.GetPersonChatIdRequest.newBuilder()
                .setUserId(userId)
                .build()

            val response = messagesClient!!.getPersonChatId(request)
            Result.success(response.chatId)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения ID чата с пользователем $userId", e)
            Result.failure(Exception("Ошибка получения ID чата: ${e.message}", e))
        }
    }

    suspend fun getPersonChatId(userUuid: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (messagesClient == null) {
                return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            }
            val response = messagesClient!!.getPersonChatId(
                MessagesApiOuterClass.GetPersonChatIdRequest.newBuilder()
                    .setUserUuid(userUuid)
                    .build()
            )
            Result.success(response.chatId)
        } catch (e: Exception) {
            Result.failure(Exception("Ошибка получения ID федеративного чата: ${e.message}", e))
        }
    }

    suspend fun resolveFederatedUser(fid: String): Result<UsersApiOuterClass.ResolveFederatedUserResponse> =
        withContext(Dispatchers.IO) {
            try {
                if (usersClient == null) {
                    return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
                }
                val response = usersClient!!.resolveFederatedUser(
                    UsersApiOuterClass.ResolveFederatedUserRequest.newBuilder().setFid(fid).build()
                )
                Result.success(response)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /**
     * Получает временные URL для скачивания файлов
     * Аналог GetFile/GetFiles в WebApiFileManager
     */
    suspend fun getFileDownloadUrls(fileIds: List<String>): Result<Map<String, String>> = withContext(Dispatchers.IO) {
        try {
            if (filesClient == null) {
                return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            }

            val request = FilesApiOuterClass.GetTempDownloadUrlRequest.newBuilder()
                .addAllFileIds(fileIds)
                .build()

            val response = filesClient!!.getTempDownloadUrl(request)
            val urlMap = response.fileUrlsList.associate { it.fileId to toMediaUrl(it.url) }

            Result.success(urlMap)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения URL файлов", e)
            Result.failure(Exception("Ошибка получения URL файлов: ${e.message}"))
        }
    }

    /**
     * Получает временный URL для скачивания файла по fileId.
     * Аналог GetFile в WebApiFileManager.
     * @param originServer нода-владелец файла, пусто для файла своей ноды
     */
    suspend fun getFileDownloadUrl(fileId: String, originServer: String = ""): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (filesClient == null) {
                Log.e(TAG, "getFileDownloadUrl: Files клиент не создан")
                return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            }

            val request = FilesApiOuterClass.GetTempDownloadUrlRequest.newBuilder()
                .apply {
                    if (originServer.isBlank()) {
                        addFileIds(fileId)
                    } else {
                        addFedFiles(
                            FilesApiOuterClass.FedFileRef.newBuilder()
                                .setOriginServer(originServer)
                                .setFileId(fileId)
                        )
                    }
                }
                .build()

            val response = filesClient!!.getTempDownloadUrl(request)

            val fileUrl = response.fileUrlsList.firstOrNull { it.fileId.equals(fileId, ignoreCase = true) }
            if (fileUrl == null) {
                Log.e(TAG, "getFileDownloadUrl: В ответе нет ссылки")
                return@withContext Result.failure(Exception("URL не получен: пустой ответ"))
            }

            val url = fileUrl.url

            if (url.isNullOrBlank()) {
                Log.e(TAG, "getFileDownloadUrl: Пустой URL")
                return@withContext Result.failure(Exception("URL не получен"))
            }

            Result.success(toMediaUrl(url))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "getFileDownloadUrl: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }

    /**
     * Проверяет существует ли email
     * Аналог CheckEmail в WebApiUserManager
     */
    suspend fun checkEmail(email: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.CheckExistEmailRequest.newBuilder()
                .setEmail(email.lowercase())
                .build()

            val response = usersClient!!.checkExistEmail(request)
            Result.success(response.exist)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка проверки email", e)
            Result.failure(Exception("Ошибка проверки email: ${e.message}"))
        }
    }

    /**
     * Проверяет существует ли username
     * Аналог CheckUsername в WebApiUserManager
     */
    suspend fun checkUsername(username: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.CheckExistUsernameRequest.newBuilder()
                .setUsername(username.lowercase())
                .build()

            val response = usersClient!!.checkExistUsername(request)
            Result.success(response.exist)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка проверки username", e)
            Result.failure(Exception("Ошибка проверки username: ${e.message}"))
        }
    }

    /**
     * Устанавливает аватар пользователя из file_id
     * Аналог SetProfilePicture в WebApiUserManager
     */
    suspend fun setProfilePicture(fileId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.SetProfilePictureRequest.newBuilder()
                .setFileId(fileId)
                .build()

            usersClient!!.setProfilePicture(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка установки аватара", e)
            Result.failure(Exception("Ошибка установки аватара: ${e.message}"))
        }
    }

    /**
     * Загружает аватар пользователя через Files API
     * Сначала получает URL для загрузки, затем загружает файл
     */
    suspend fun uploadUserAvatar(jpegImageBytes: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (filesClient == null) {
                return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            }

            // Получаем URL для загрузки
            val uploadUrlResult = getUploadUrl(FilesApiOuterClass.UploadFileType.USER_AVATAR)
            if (uploadUrlResult.isFailure) {
                return@withContext Result.failure(uploadUrlResult.exceptionOrNull()!!)
            }

            val uploadData = uploadUrlResult.getOrNull()!!
            val fileId = uploadData.fileId

            // Выполняем HTTP POST multipart/form-data для загрузки файла
            Log.d(TAG, "Avatar upload URL получен, fileId: $fileId")

            val boundary = "----BarkFluff${System.currentTimeMillis()}"
            val connection = mediaTransport.openConnection(uploadData.url)

            configureHttpConnection(connection)

            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.doOutput = true

            connection.outputStream.use { out ->
                val writer = out.bufferedWriter()
                // Часть с файлом
                writer.write("--$boundary\r\n")
                writer.write("Content-Disposition: form-data; name=\"file\"; filename=\"avatar.jpg\"\r\n")
                writer.write("Content-Type: image/jpeg\r\n")
                writer.write("\r\n")
                writer.flush()
                out.write(jpegImageBytes)
                out.flush()
                writer.write("\r\n")
                writer.write("--$boundary--\r\n")
                writer.flush()
            }

            val responseCode = connection.responseCode
            connection.disconnect()

            if (responseCode !in 200..299) {
                return@withContext Result.failure(Exception("Upload failed: HTTP $responseCode"))
            }

            Log.d(TAG, "Avatar uploaded successfully, fileId: $fileId")
            Result.success(fileId)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка загрузки аватара", e)
            Result.failure(Exception("Ошибка загрузки аватара: ${e.message}"))
        }
    }

    /**
     * Проверяет, существует ли на сервере файл с таким SHA-256 хешем (lowercase hex, 64 символа).
     * Возвращает существующий fileId или пустую строку, если файла нет — для дедупликации до загрузки.
     */
    suspend fun checkFileHash(fileHash: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (filesClient == null) {
                return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            }

            val request = FilesApiOuterClass.CheckFileHashRequest.newBuilder()
                .setFileHash(fileHash)
                .build()

            val response = filesClient!!.checkFileHash(request)
            Result.success(response.fileId)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка проверки хеша файла", e)
            Result.failure(e)
        }
    }

    /**
     * Получает URL для загрузки файла
     */
    suspend fun getUploadUrl(fileType: FilesApiOuterClass.UploadFileType): Result<UploadUrlResult> = withContext(Dispatchers.IO) {
        try {
            if (filesClient == null) {
                return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            }

            val request = FilesApiOuterClass.GetUploadUrlRequest.newBuilder()
                .setFileType(fileType)
                .build()

            val response = filesClient!!.getUploadUrl(request)

            Result.success(
                UploadUrlResult(
                    url = toMediaUrl(response.url),
                    fileId = response.fileId
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения URL загрузки", e)
            Result.failure(Exception("Ошибка получения URL загрузки: ${e.message}"))
        }
    }

    /**
     * Устанавливает пароль для пользователя
     * Аналог SetPassword в WebApiPasswordManager
     */
    suspend fun setPassword(password: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (identityClient == null) {
                return@withContext Result.failure(IllegalStateException("Identity клиент не создан"))
            }

            val request = IdentityApiOuterClass.SetPasswordRequest.newBuilder()
                .setPassword(password)
                .build()

            identityClient!!.setPassword(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка установки пароля", e)
            Result.failure(Exception("Ошибка установки пароля: ${e.message}"))
        }
    }

    /**
     * Изменяет био пользователя
     * Аналог ChangeBio в WebApiUserManager
     */
    suspend fun changeBio(bio: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.ChangeBioRequest.newBuilder()
                .setBio(bio)
                .build()

            usersClient!!.changeBio(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка изменения био", e)
            Result.failure(Exception("Ошибка изменения био: ${e.message}"))
        }
    }

    /**
     * Изменяет имя и фамилию пользователя
     */
    suspend fun changeName(firstName: String, lastName: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.ChangeNameRequest.newBuilder()
                .setFirstName(firstName)
                .setLastName(lastName)
                .build()

            usersClient!!.changeName(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка изменения имени", e)
            Result.failure(Exception("Ошибка изменения имени: ${e.message}"))
        }
    }

    /**
     * Изменяет имя пользователя (username)
     */
    suspend fun changeUsername(username: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }

            val request = UsersApiOuterClass.ChangeUsernameRequest.newBuilder()
                .setUsername(username)
                .build()

            usersClient!!.changeUsername(request)
            Result.success(Unit)
        } catch (e: StatusRuntimeException) {
            val errorCode = e.trailers?.get(ERROR_CODE_KEY)
            if (errorCode == ERROR_USERNAME_INVALID_FORMAT) {
                Log.w(TAG, "Недопустимый формат имени пользователя")
                Result.failure(Exception("Имя пользователя имеет недопустимый формат: латинские буквы, цифры и подчёркивание, 3–32 символа"))
            } else {
                Log.e(TAG, "Ошибка изменения username", e)
                Result.failure(Exception("Ошибка изменения username: ${e.message}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка изменения username", e)
            Result.failure(Exception("Ошибка изменения username: ${e.message}"))
        }
    }

    /**
     * Получает список активных сессий
     */
    suspend fun getActiveSessions(context: Context): Result<List<SessionData>> = withContext(Dispatchers.IO) {
        suspend fun doCall(): List<SessionData> {
            if (identityClient == null) throw IllegalStateException("Identity клиент не создан")
            val request = IdentityApiOuterClass.GetActiveSessionsRequest.newBuilder().build()
            val response = identityClient!!.getActiveSessions(request)
            return response.sessionsList.map { session ->
                SessionData(
                    id = session.id,
                    createdAt = session.createdAt.seconds * 1000,
                    expirationAt = session.expirationAt.seconds * 1000,
                    deviceId = session.deviceId,
                    originalName = session.originalName,
                    customName = session.customName,
                    appName = session.appName,
                    os = session.operationSystem,
                    location = session.location
                )
            }
        }

        try {
            Result.success(doCall())
        } catch (e: StatusException) {
            if (e.status.code == Status.Code.UNAUTHENTICATED && forceRefreshToken(context)) {
                try {
                    Result.success(doCall())
                } catch (e2: Exception) {
                    Log.e(TAG, "Ошибка получения сессий после обновления токена", e2)
                    Result.failure(Exception("Ошибка получения сессий: ${e2.message}"))
                }
            } else {
                Log.e(TAG, "Ошибка получения сессий", e)
                Result.failure(Exception("Ошибка получения сессий: ${e.message}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения сессий", e)
            Result.failure(Exception("Ошибка получения сессий: ${e.message}"))
        }
    }

    /**
     * Удаляет активную сессию
     */
    suspend fun removeActiveSession(deviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (identityClient == null) {
                return@withContext Result.failure(IllegalStateException("Identity клиент не создан"))
            }

            val request = IdentityApiOuterClass.RemoveActiveSessionRequest.newBuilder()
                .setDeviceId(deviceId)
                .build()

            identityClient!!.removeActiveSession(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка удаления сессии", e)
            Result.failure(Exception("Ошибка удаления сессии: ${e.message}"))
        }
    }

    /**
     * Разлогинивает текущее устройство на сервере (удаляет refresh-токен).
     */
    suspend fun logout(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (identityClient == null) {
                return@withContext Result.failure(IllegalStateException("Identity клиент не создан"))
            }

            val request = IdentityApiOuterClass.LogoutRequest.newBuilder().build()
            identityClient!!.logout(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка logout", e)
            Result.failure(Exception("Ошибка logout: ${e.message}"))
        }
    }

    /**
     * Изменяет пароль с проверкой старого
     */
    suspend fun changePassword(oldPassword: String, newPassword: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (identityClient == null) {
                return@withContext Result.failure(IllegalStateException("Identity клиент не создан"))
            }

            val request = IdentityApiOuterClass.SetPasswordRequest.newBuilder()
                .setPassword(newPassword)
                .setOldPassword(oldPassword)
                .build()

            identityClient!!.setPassword(request)
            Result.success(Unit)
        } catch (e: StatusRuntimeException) {
            val errorCode = e.trailers?.get(ERROR_CODE_KEY)
            if (errorCode == ERROR_INVALID_OLD_PASSWORD) {
                Log.w(TAG, "Неверный старый пароль")
                Result.failure(InvalidOldPasswordException())
            } else {
                Log.e(TAG, "Ошибка смены пароля", e)
                Result.failure(Exception("Ошибка смены пароля: ${e.message}"))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка смены пароля", e)
            Result.failure(Exception("Ошибка смены пароля: ${e.message}"))
        }
    }

    /**
     * Получает информацию о хранилище пользователя
     */
    suspend fun getUserStorageInfo(): Result<StorageInfo> = withContext(Dispatchers.IO) {
        try {
            if (filesClient == null) {
                return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            }

            val request = FilesApiOuterClass.GetUserStorageInfoRequest.newBuilder().build()
            val response = filesClient!!.getUserStorageInfo(request)

            val byType = response.storageByTypesList.associate { it.fileType.name to it.usedStorage }

            Result.success(
                StorageInfo(
                    totalUsed = response.totalUsedStorage,
                    limit = response.storageLimit,
                    byType = byType
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения информации о хранилище", e)
            Result.failure(Exception("Ошибка получения информации о хранилище: ${e.message}"))
        }
    }

    /**
     * Отмечает сообщения как прочитанные
     */
    suspend fun markAsRead(messageIds: List<Long>): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (messagesClient == null) {
                return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            }

            val request = MessagesApiOuterClass.MarkAsReadRequest.newBuilder()
                .addAllMessageIds(messageIds)
                .build()

            messagesClient!!.markAsRead(request)
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка отметки сообщений как прочитанных", e)
            Result.failure(e)
        }
    }

    /** Архив, закрепление и отметка «непрочитанный» — ноды без RPC отвечают UNIMPLEMENTED. */
    suspend fun setChatArchived(chatId: String, archived: Boolean): Result<Unit> =
        messagesCall("SetChatArchived") { client ->
            client.setChatArchived(
                MessagesApiOuterClass.SetChatArchivedRequest.newBuilder()
                    .setChatId(chatId)
                    .setArchived(archived)
                    .build()
            )
        }

    suspend fun setChatPinned(chatId: String, pinned: Boolean): Result<Unit> =
        messagesCall("SetChatPinned", pinOperation = true) { client ->
            client.setChatPinned(
                MessagesApiOuterClass.SetChatPinnedRequest.newBuilder()
                    .setChatId(chatId)
                    .setPinned(pinned)
                    .build()
            )
        }

    suspend fun setChatMarkedUnread(chatId: String, markedUnread: Boolean): Result<Unit> =
        messagesCall("SetChatMarkedUnread") { client ->
            client.setChatMarkedUnread(
                MessagesApiOuterClass.SetChatMarkedUnreadRequest.newBuilder()
                    .setChatId(chatId)
                    .setMarkedUnread(markedUnread)
                    .build()
            )
        }

    /** DeleteChat для личных и приватных чатов; deleteForEveryone недоступен для федеративных. */
    suspend fun deleteChat(chatId: String, deleteForEveryone: Boolean): Result<Unit> =
        messagesCall("DeleteChat") { client ->
            client.deleteChat(
                MessagesApiOuterClass.DeleteChatRequest.newBuilder()
                    .setChatId(chatId)
                    .setDeleteForEveryone(deleteForEveryone)
                    .build()
            )
        }

    suspend fun leaveChat(chatId: String): Result<Unit> =
        messagesCall("LeaveChat") { client ->
            client.leaveChat(
                MessagesApiOuterClass.LeaveChatRequest.newBuilder().setChatId(chatId).build()
            )
        }

    private suspend fun messagesCall(
        operation: String,
        pinOperation: Boolean = false,
        call: suspend (MessagesApiGrpcKt.MessagesApiCoroutineStub) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val client = messagesClient
            ?: return@withContext Result.failure(IllegalStateException("Messages client not created"))
        try {
            call(client)
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка операции $operation", e)
            Result.failure(e.toChatListFailure(pinOperation))
        }
    }

    suspend fun markChatAsReadUpTo(chatId: String, upToMessageId: Long): Result<Boolean> =
        withContext(Dispatchers.IO) {
            try {
                val client = messagesClient
                    ?: return@withContext Result.failure(IllegalStateException("Messages client not created"))
                val response = client.markChatAsReadUpTo(
                    MessagesApiOuterClass.MarkChatAsReadUpToRequest.newBuilder()
                        .setChatId(chatId)
                        .setUpToMessageId(upToMessageId)
                        .build()
                )
                Result.success(response.hasMore)
            } catch (e: Exception) {
                Log.e(TAG, "Error marking chat messages read through $upToMessageId", e)
                // Keep StatusRuntimeException intact so legacy fallback is limited to UNIMPLEMENTED.
                Result.failure(e)
            }
        }

    /**
     * Server stream истории чатов по общему Messages channel. Только явный UNIMPLEMENTED становится
     * [MessageHistoryUnsupportedException]; permission и transport ошибки остаются как есть для backoff.
     */
    fun syncMessageHistory(
        request: MessagesApiOuterClass.SyncMessageHistoryRequest,
    ): Flow<MessagesApiOuterClass.MessageHistoryFrame> = historyStream { client -> client.syncMessageHistory(request) }

    fun validateMessageChunk(
        request: MessagesApiOuterClass.ValidateMessageChunkRequest,
    ): Flow<MessagesApiOuterClass.MessageHistoryFrame> = historyStream { client -> client.validateMessageChunk(request) }

    suspend fun otherSessionActive(): Boolean {
        val client = messagesClient ?: return false
        return try {
            client.getOtherSessionActivity(MessagesApiOuterClass.GetOtherSessionActivityRequest.getDefaultInstance()).active
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Older nodes do not expose presence. Network failure must not suppress a notification.
            false
        }
    }

    suspend fun getMessageReadStates(
        request: MessagesApiOuterClass.GetMessageReadStatesRequest,
    ): Result<MessagesApiOuterClass.GetMessageReadStatesResponse> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages client not created"))
            Result.success(client.getMessageReadStates(request))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(historyError(error))
        }
    }

    private fun historyStream(
        call: (MessagesApiGrpcKt.MessagesApiCoroutineStub) -> Flow<MessagesApiOuterClass.MessageHistoryFrame>,
    ): Flow<MessagesApiOuterClass.MessageHistoryFrame> = flow {
        val client = messagesClient ?: throw IllegalStateException("Messages client not created")
        emitAll(call(client))
    }.catch { error -> throw historyError(error) }

    private fun historyError(error: Throwable): Throwable =
        if (Status.fromThrowable(error).code == Status.Code.UNIMPLEMENTED) {
            MessageHistoryUnsupportedException("Messages history RPC is not implemented by server")
        } else {
            error
        }

    data class UploadUrlResult(
        val url: String,
        val fileId: String
    )

    data class UserData(
        val userId: Long,
        val username: String,
        val firstName: String,
        val lastName: String,
        val bio: String,
        val profilePictureUrl: String,
        val profilePicturePreviewUrl: String,
        val profilePictureFileId: String = "",
        val profilePicturePreviewFileId: String = "",
        val profilePosterFileId: String = "",
        val registrationDate: Long,
        val accountStatus: UsersApiOuterClass.AccountStatus = UsersApiOuterClass.AccountStatus.ACTIVE,
        val isBot: Boolean = false,
    )

    data class ServerInfo(
        val name: String,
        val description: String,
        val color: ClientColors,
        val identityEndpoint: String,
        val usersEndpoint: String,
        val filesEndpoint: String,
        val messagesEndpoint: String,
        val updatesEndpoint: String,
        val onlinerEndpoint: String,
        val fastAuthEndpoint: String,
        val callsEndpoint: String,
        val livekitUrl: String,
        val filesMediaEndpoint: String = ""
    )

    data class ChatData(
        val id: String,
        val title: String,
        val picture: String,
        val pictureFileId: String = "",
        val picturePreviewFileId: String = "",
        val isGroupChat: Boolean,
        val lastMessage: LastMessageData?,
        val memberIds: List<Long>,
        val countUnread: Long,
        val firstUnreadMessageId: Long,
        val chatType: Shared.ChatType = Shared.ChatType.CHAT_TYPE_REGULAR,
        val lastActivityAt: Long = lastMessage?.sentAt ?: 0L,
        val privateInviteState: Shared.PrivateChatInviteState = Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED,
        val privateInviterUserId: Long = 0L,
        val hasDraft: Boolean = false,
        val remotePeerUuid: String = "",
        val remotePeerServerName: String = "",
        val isFederated: Boolean = false,
        val federatedStatus: Int = 0,
        val archived: Boolean = false,
        val pinned: Boolean = false,
        val pinnedAt: Long = 0L,
        val markedUnread: Boolean = false,
        val muted: Boolean = false,
        val mutedUntil: Long = 0L,
    )

    data class ChatPage(val chats: List<ChatData>, val totalCount: Int)

    data class PrivateChatCreateResult(val chat: MessagesApiOuterClass.Chat, val created: Boolean)

    data class LastMessageData(
        val id: Long,
        val senderId: Long,
        val text: String,
        val sentAt: Long,
        val readBy: List<Long>,
        val senderUuid: String = "",
    )

    data class ChatMemberInfo(
        val userId: Long,
        val firstName: String,
        val lastName: String
    )

    data class ChatFolder(
        val folderId: String,
        val folderName: String,
        val folderIcon: String,
        val chatIds: List<String>,
        val sortOrder: Int,
        val folderIconKey: String = "",
    )

    /**
     * Извлекает GUID (fileId) из URL файла.
     * Сервер файлов возвращает URL вида: https://files.barkfluff.com/web/download/{fileId}
     */
    internal fun extractGuidFromUrl(urlOrGuid: String): String {
        if (urlOrGuid.isBlank()) return urlOrGuid

        // Если это URL (начинается с http), извлекаем GUID из конца
        if (urlOrGuid.startsWith("http://") || urlOrGuid.startsWith("https://")) {
            val lastSegment = urlOrGuid.substringAfterLast("/")
            // Проверяем что это GUID (36 символов с дефисами)
            if (lastSegment.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE))) {
                return lastSegment
            }
            // Если не GUID, возвращаем URL как есть
            return urlOrGuid
        }

        // Это уже GUID
        return urlOrGuid
    }

    data class SessionData(
        val id: Long,
        val createdAt: Long,
        val expirationAt: Long,
        val deviceId: String,
        val originalName: String,
        val customName: String,
        val appName: String,
        val os: String,
        val location: String
    )

    data class StorageInfo(
        val totalUsed: Long,
        val limit: Long,
        val byType: Map<String, Long>
    )

    class InvalidOldPasswordException : Exception("Неверный старый пароль")

    // --- Стикеры ---

    /** Код ошибки ноды из trailer сохраняется, чтобы окно набора отличало «не найден» от сбоя сети. */
    private fun stickerFailure(e: Exception): Throwable =
        if (e is StatusException) StickerPackErrorException(e.trailers?.get(ERROR_CODE_KEY), e) else e

    /**
     * Добавленные пользователем наборы со стикерами, недавно добавленные первыми.
     * ListStickerPacks (все наборы ноды) клиент не вызывает.
     */
    suspend fun listMyStickerPacks(): Result<List<FilesApiOuterClass.StickerPackContent>> = withContext(Dispatchers.IO) {
        try {
            val client = filesClient ?: return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            val response = client.listMyStickerPacks(FilesApiOuterClass.ListMyStickerPacksRequest.getDefaultInstance())
            Result.success(response.packsList)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка загрузки наборов стикеров пользователя", e)
            Result.failure(e)
        }
    }

    /** Набор по id с полем is_added для текущего пользователя. */
    suspend fun getStickerPack(packId: String): Result<FilesApiOuterClass.GetStickerPackResponse> = withContext(Dispatchers.IO) {
        try {
            val client = filesClient ?: return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            val request = FilesApiOuterClass.GetStickerPackRequest.newBuilder().setPackId(packId).build()
            Result.success(client.getStickerPack(request))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка загрузки набора стикеров $packId", e)
            Result.failure(stickerFailure(e))
        }
    }

    /** Набор по file_id стикера из вложения сообщения. */
    suspend fun getStickerPackByFile(fileId: String): Result<FilesApiOuterClass.GetStickerPackResponse> = withContext(Dispatchers.IO) {
        try {
            val client = filesClient ?: return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            val request = FilesApiOuterClass.GetStickerPackByFileRequest.newBuilder().setFileId(fileId).build()
            Result.success(client.getStickerPackByFile(request))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка загрузки набора стикеров по файлу $fileId", e)
            Result.failure(stickerFailure(e))
        }
    }

    /** Набор по короткому имени из ссылки /addstickers/<short_name>. */
    suspend fun getStickerPackByName(shortName: String): Result<FilesApiOuterClass.GetStickerPackResponse> = withContext(Dispatchers.IO) {
        try {
            val client = filesClient ?: return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            val request = FilesApiOuterClass.GetStickerPackByNameRequest.newBuilder().setShortName(shortName).build()
            Result.success(client.getStickerPackByName(request))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка загрузки набора стикеров по имени $shortName", e)
            Result.failure(stickerFailure(e))
        }
    }

    /** Добавить набор себе. Идемпотентно на сервере. */
    suspend fun addMyStickerPack(packId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = filesClient ?: return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            client.addMyStickerPack(FilesApiOuterClass.AddMyStickerPackRequest.newBuilder().setPackId(packId).build())
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка добавления набора стикеров $packId", e)
            Result.failure(stickerFailure(e))
        }
    }

    /** Убрать набор у себя. Идемпотентно на сервере. */
    suspend fun removeMyStickerPack(packId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = filesClient ?: return@withContext Result.failure(IllegalStateException("Files клиент не создан"))
            client.removeMyStickerPack(FilesApiOuterClass.RemoveMyStickerPackRequest.newBuilder().setPackId(packId).build())
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка удаления набора стикеров $packId", e)
            Result.failure(e)
        }
    }

    // -------------------------------------------------------------------------
    // Персонализация
    // -------------------------------------------------------------------------

    /**
     * Получает персонализацию текущего пользователя с сервера.
     * Возвращает список fileId фоновых изображений.
     */
    suspend fun getPersonalization(): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }
            val request = UsersApiOuterClass.GetPersonalizationRequest.newBuilder().build()
            val response = usersClient!!.getPersonalization(request)
            Result.success(response.personalization.chatBackgroundFileIdsList.toList())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения персонализации", e)
            Result.failure(e)
        }
    }

    /**
     * Обновляет список fileId фоновых изображений на сервере.
     */
    suspend fun updatePersonalizationBackgrounds(fileIds: List<String>): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }
            val personalization = UsersApiOuterClass.UserPersonalizationData.newBuilder()
                .addAllChatBackgroundFileIds(fileIds)
                .build()
            val request = UsersApiOuterClass.UpdatePersonalizationRequest.newBuilder()
                .setPersonalization(personalization)
                .build()
            usersClient!!.updatePersonalization(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка обновления персонализации", e)
            Result.failure(e)
        }
    }

    data class SyncedChatBackgroundSettings(
        val globalChatBackgroundFileId: String,
        val chatBackgroundFileIds: Map<String, String>
    )

    suspend fun getUserSettings(): Result<SyncedChatBackgroundSettings> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }
            val response = usersClient!!.getUserSettings(
                UsersApiOuterClass.GetUserSettingsRequest.newBuilder().build()
            )
            Result.success(
                SyncedChatBackgroundSettings(
                    globalChatBackgroundFileId = response.settings.globalChatBackgroundFileId,
                    chatBackgroundFileIds = response.settings.chatBackgroundsList
                        .filter { it.chatId.isNotBlank() && it.chatBackgroundFileId.isNotBlank() }
                        .associate { it.chatId to it.chatBackgroundFileId }
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения настроек фонов", e)
            Result.failure(e)
        }
    }

    suspend fun setGlobalChatBackground(fileId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }
            usersClient!!.setGlobalChatBackground(
                UsersApiOuterClass.SetGlobalChatBackgroundRequest.newBuilder()
                    .setChatBackgroundFileId(fileId)
                    .build()
            )
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка установки глобального фона", e)
            Result.failure(e)
        }
    }

    suspend fun setChatBackground(chatId: String, fileId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            }
            usersClient!!.setChatBackground(
                UsersApiOuterClass.SetChatBackgroundRequest.newBuilder()
                    .setChatId(chatId)
                    .setChatBackgroundFileId(fileId)
                    .build()
            )
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка установки фона чата", e)
            Result.failure(e)
        }
    }

    /**
     * Получает FileId постера профиля текущего пользователя
     */
    suspend fun getProfilePoster(): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Клиент Users не создан"))
            }
            val request = UsersApiOuterClass.GetProfilePosterRequest.newBuilder().build()
            val response = usersClient!!.getProfilePoster(request)
            Result.success(response.profilePosterFileId)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения постера профиля", e)
            Result.failure(e)
        }
    }

    /**
     * Устанавливает постер профиля. Пустой fileId — удаляет постер.
     */
    suspend fun setProfilePoster(fileId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            if (usersClient == null) {
                return@withContext Result.failure(IllegalStateException("Клиент Users не создан"))
            }
            val request = UsersApiOuterClass.SetProfilePosterRequest.newBuilder()
                .setProfilePosterFileId(fileId)
                .build()
            usersClient!!.setProfilePoster(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка установки постера профиля", e)
            Result.failure(e)
        }
    }

    /**
     * Загружает постер профиля через Files API (JPEG 85%, MESSAGE_ATTACHMENT_IMAGE)
     * @return fileId загруженного файла
     */
    suspend fun uploadProfilePoster(jpegImageBytes: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (filesClient == null) {
                return@withContext Result.failure(IllegalStateException("Клиент Files не создан"))
            }
            val uploadUrlResult = getUploadUrl(FilesApiOuterClass.UploadFileType.USER_PROFILE_POSTER)
            if (uploadUrlResult.isFailure) {
                return@withContext Result.failure(uploadUrlResult.exceptionOrNull()!!)
            }
            val uploadData = uploadUrlResult.getOrNull()!!
            val fileId = uploadData.fileId
            Log.d(TAG, "Profile poster upload URL получен, fileId: $fileId")

            val boundary = "----BarkFluff${System.currentTimeMillis()}"
            val connection = mediaTransport.openConnection(uploadData.url)
            configureHttpConnection(connection)
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.doOutput = true
            connection.outputStream.use { out ->
                val writer = out.bufferedWriter()
                writer.write("--$boundary\r\n")
                writer.write("Content-Disposition: form-data; name=\"file\"; filename=\"poster.jpg\"\r\n")
                writer.write("Content-Type: image/jpeg\r\n")
                writer.write("\r\n")
                writer.flush()
                out.write(jpegImageBytes)
                out.flush()
                writer.write("\r\n")
                writer.write("--$boundary--\r\n")
                writer.flush()
            }
            val responseCode = connection.responseCode
            connection.disconnect()
            if (responseCode !in 200..299) {
                return@withContext Result.failure(Exception("Upload failed: HTTP $responseCode"))
            }
            Log.d(TAG, "Постер профиля загружен, fileId: $fileId")
            Result.success(fileId)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка загрузки постера профиля", e)
            Result.failure(Exception("Ошибка загрузки постера: ${e.message}"))
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Папки чатов (UsersApi)
    // ═══════════════════════════════════════════════════════════════

    private fun UsersApiOuterClass.ChatFolderData.toDomain(): ChatFolder = ChatFolder(
        folderId = folderId,
        folderName = folderName,
        folderIcon = folderIcon,
        chatIds = chatListList.toList(),
        sortOrder = sortOrder,
        folderIconKey = folderIconKey,
    )

    suspend fun getChatFolders(): Result<List<ChatFolder>> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val request = UsersApiOuterClass.GetChatFoldersRequest.getDefaultInstance()
            val response = client.getChatFolders(request)
            Result.success(response.foldersList.map { it.toDomain() })
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения папок чатов", e)
            Result.failure(e)
        }
    }

    suspend fun createChatFolder(name: String, icon: String, iconKey: String = ""): Result<ChatFolder> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val request = UsersApiOuterClass.CreateChatFolderRequest.newBuilder()
                .setFolderName(name)
                .setFolderIcon(icon)
                .setFolderIconKey(iconKey)
                .build()
            val response = client.createChatFolder(request)
            Result.success(response.folder.toDomain())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка создания папки", e)
            Result.failure(e)
        }
    }

    suspend fun updateChatFolder(
        folderId: String,
        name: String? = null,
        icon: String? = null,
        chatList: List<String>? = null,
        iconKey: String? = null,
    ): Result<ChatFolder> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val builder = UsersApiOuterClass.UpdateChatFolderRequest.newBuilder()
                .setFolderId(folderId)
            if (name != null) builder.folderName = name
            if (icon != null) builder.folderIcon = icon
            if (iconKey != null) builder.folderIconKey = iconKey
            if (chatList != null) {
                builder.hasChatListUpdate = true
                builder.addAllChatList(chatList)
            }
            val response = client.updateChatFolder(builder.build())
            Result.success(response.folder.toDomain())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка обновления папки $folderId", e)
            Result.failure(e)
        }
    }

    suspend fun deleteChatFolder(folderId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val request = UsersApiOuterClass.DeleteChatFolderRequest.newBuilder()
                .setFolderId(folderId)
                .build()
            client.deleteChatFolder(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка удаления папки $folderId", e)
            Result.failure(e)
        }
    }

    suspend fun addChatToFolder(folderId: String, chatId: String): Result<ChatFolder> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val request = UsersApiOuterClass.AddChatToFolderRequest.newBuilder()
                .setFolderId(folderId)
                .setChatId(chatId)
                .build()
            val response = client.addChatToFolder(request)
            Result.success(response.folder.toDomain())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка добавления чата $chatId в папку $folderId", e)
            Result.failure(e)
        }
    }

    suspend fun removeChatFromFolder(folderId: String, chatId: String): Result<ChatFolder> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val request = UsersApiOuterClass.RemoveChatFromFolderRequest.newBuilder()
                .setFolderId(folderId)
                .setChatId(chatId)
                .build()
            val response = client.removeChatFromFolder(request)
            Result.success(response.folder.toDomain())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка удаления чата $chatId из папки $folderId", e)
            Result.failure(e)
        }
    }

    suspend fun reorderChatFolders(orders: List<Pair<String, Int>>): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val builder = UsersApiOuterClass.ReorderChatFoldersRequest.newBuilder()
            for ((folderId, sortOrder) in orders) {
                builder.addOrders(
                    UsersApiOuterClass.ChatFolderOrder.newBuilder()
                        .setFolderId(folderId)
                        .setSortOrder(sortOrder)
                        .build()
                )
            }
            client.reorderChatFolders(builder.build())
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка изменения порядка папок", e)
            Result.failure(e)
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Закреплённые сообщения (MessagesApi)
    // ═══════════════════════════════════════════════════════════════

    suspend fun pinMessage(chatId: String, messageId: Long): Result<Shared.PinnedMessageInfo> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.PinMessageRequest.newBuilder()
                .setChatId(chatId)
                .setMessageId(messageId)
                .build()
            val response = client.pinMessage(request)
            Result.success(response.pinned)
        } catch (e: StatusException) {
            val errorCode = e.trailers?.get(ERROR_CODE_KEY)
            Log.e(TAG, "Ошибка закрепления сообщения $messageId, errorCode=$errorCode", e)
            Result.failure(PinErrorException(errorCode, e))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка закрепления сообщения $messageId", e)
            Result.failure(e)
        }
    }

    suspend fun unpinMessage(chatId: String, messageId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.UnpinMessageRequest.newBuilder()
                .setChatId(chatId)
                .setMessageId(messageId)
                .build()
            client.unpinMessage(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка открепления сообщения $messageId", e)
            Result.failure(e)
        }
    }

    suspend fun listPinnedMessages(
        chatId: String,
        offset: Int = 0,
        size: Int = 50
    ): Result<Pair<List<Shared.PinnedMessageInfo>, Int>> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.ListPinnedMessagesRequest.newBuilder()
                .setChatId(chatId)
                .setPagination(
                    Shared.PageRequest.newBuilder()
                        .setOffset(offset)
                        .setSize(size)
                        .build()
                )
                .build()
            val response = client.listPinnedMessages(request)
            Result.success(response.pinnedList.toList() to response.totalCount)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения закреплённых сообщений чата $chatId", e)
            Result.failure(e)
        }
    }

    suspend fun unpinAllMessages(chatId: String): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.UnpinAllRequest.newBuilder()
                .setChatId(chatId)
                .build()
            val response = client.unpinAll(request)
            Result.success(response.unpinnedCount)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка открепления всех сообщений чата $chatId", e)
            Result.failure(e)
        }
    }

    class PinErrorException(val errorCode: String?, cause: Throwable) : Exception(cause) {
        companion object {
            const val ERROR_TOO_MANY_PINNED = "F7E1A4B8-2C9D-4F3A-B6E7-8D5C1A0F9B23"
        }
        val isTooManyPinned: Boolean get() = errorCode.equals(ERROR_TOO_MANY_PINNED, ignoreCase = true)
    }

    /**
     * Найти Chat по ID через ListChats. Используется приватным чатом для получения kdf_salt+verifier
     * после повторного открытия (когда локальный ключ не сохранён).
     */
    suspend fun getChat(chatId: String): Result<MessagesApiOuterClass.Chat> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            var offset = 0
            while (true) {
                val response = client.listChats(MessagesApiOuterClass.ListChatsRequest.newBuilder()
                    .setPagination(Shared.PageRequest.newBuilder().setOffset(offset).setSize(50).build())
                    .build())
                response.chatsList.firstOrNull { it.id == chatId }?.let { return@withContext Result.success(it) }
                offset += response.chatsCount
                if (response.chatsCount == 0 || offset >= response.totalCount) break
            }
            Result.failure(NoSuchElementException("Чат $chatId не найден"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения чата $chatId", e)
            Result.failure(e)
        }
    }

    // ==================== Приватные чаты (E2E через passphrase) ====================

    suspend fun createPrivateChat(
        peerUserId: Long,
        kdfSalt: ByteArray,
        passphraseVerifier: ByteArray
    ): Result<PrivateChatCreateResult> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.CreatePrivateChatRequest.newBuilder()
                .setPeerUserId(peerUserId)
                .setKdfSalt(com.google.protobuf.ByteString.copyFrom(kdfSalt))
                .setPassphraseVerifier(com.google.protobuf.ByteString.copyFrom(passphraseVerifier))
                .build()
            val response = client.createPrivateChat(request)
            Result.success(PrivateChatCreateResult(response.chat, response.created))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка создания приватного чата с $peerUserId", e)
            Result.failure(e)
        }
    }

    suspend fun acceptPrivateChat(chatId: String): Result<MessagesApiOuterClass.Chat> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.AcceptPrivateChatRequest.newBuilder().setChatId(chatId).build()
            Result.success(client.acceptPrivateChat(request).chat)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка принятия приватного чата $chatId", e)
            Result.failure(e)
        }
    }

    suspend fun rejectPrivateChat(chatId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.RejectPrivateChatRequest.newBuilder().setChatId(chatId).build()
            client.rejectPrivateChat(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка отклонения приватного чата $chatId", e)
            Result.failure(e)
        }
    }

    suspend fun sendPrivateMessage(
        chatId: String,
        ciphertext: ByteArray,
        nonce: ByteArray,
        associatedData: ByteArray
    ): Result<Shared.EncryptedMessage> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.SendPrivateMessageRequest.newBuilder()
                .setChatId(chatId)
                .setCiphertext(com.google.protobuf.ByteString.copyFrom(ciphertext))
                .setNonce(com.google.protobuf.ByteString.copyFrom(nonce))
                .setAssociatedData(com.google.protobuf.ByteString.copyFrom(associatedData))
                .build()
            Result.success(client.sendPrivateMessage(request).message)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка отправки приватного сообщения в $chatId", e)
            Result.failure(e)
        }
    }

    suspend fun listPrivateMessages(
        chatId: String,
        fromMessageId: Long,
        offsetBefore: Int,
        offsetAfter: Int
    ): Result<List<Shared.EncryptedMessage>> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.ListPrivateMessagesRequest.newBuilder()
                .setChatId(chatId)
                .setFromMessageId(fromMessageId)
                .setOffsetBefore(offsetBefore)
                .setOffsetAfter(offsetAfter)
                .build()
            Result.success(client.listPrivateMessages(request).messagesList.toList())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения приватных сообщений чата $chatId", e)
            Result.failure(e)
        }
    }

    suspend fun markPrivateMessagesAsRead(chatId: String, lastReadMessageId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            client.markPrivateMessagesAsRead(MessagesApiOuterClass.MarkPrivateMessagesAsReadRequest.newBuilder()
                .setChatId(chatId)
                .setLastReadMessageId(lastReadMessageId)
                .build())
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка отметки приватных сообщений прочитанными", e)
            Result.failure(e)
        }
    }

    suspend fun editPrivateMessage(
        messageId: Long,
        ciphertext: ByteArray,
        nonce: ByteArray,
        associatedData: ByteArray
    ): Result<Shared.EncryptedMessage> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.EditPrivateMessageRequest.newBuilder()
                .setMessageId(messageId)
                .setCiphertext(com.google.protobuf.ByteString.copyFrom(ciphertext))
                .setNonce(com.google.protobuf.ByteString.copyFrom(nonce))
                .setAssociatedData(com.google.protobuf.ByteString.copyFrom(associatedData))
                .build()
            Result.success(client.editPrivateMessage(request).message)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка редактирования приватного сообщения $messageId", e)
            Result.failure(e)
        }
    }

    suspend fun deletePrivateMessage(messageId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.DeletePrivateMessageRequest.newBuilder().setMessageId(messageId).build()
            client.deletePrivateMessage(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка удаления приватного сообщения $messageId", e)
            Result.failure(e)
        }
    }

    // ==================== Секретные чаты (Signal Double Ratchet) ====================

    data class SecretGroupInviteSent(
        val inviteGroupId: String,
        /** recipient device ID → invite ID для каждого устройства получателя. */
        val invites: Map<String, String>,
        val expiresAtSeconds: Long,
    )
    data class SecretMessageSent(val messageId: String, val expiresAtSeconds: Long)

    /** Один запрос на все устройства получателя: envelopes — пары (recipient device ID, PreKeySignalMessage). */
    open suspend fun sendSecretChatUserInvite(
        recipientUserId: Long,
        envelopes: List<Pair<String, ByteArray>>,
    ): Result<SecretGroupInviteSent> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.SendSecretChatUserInviteRequest.newBuilder()
                .setRecipientUserId(recipientUserId)
                .addAllEnvelopes(envelopes.map { (deviceId, envelope) ->
                    MessagesApiOuterClass.SecretChatDeviceEnvelope.newBuilder()
                        .setRecipientDeviceId(deviceId)
                        .setInitialEnvelope(com.google.protobuf.ByteString.copyFrom(envelope))
                        .build()
                })
                .build()
            val resp = client.sendSecretChatUserInvite(request)
            Result.success(
                SecretGroupInviteSent(
                    inviteGroupId = resp.inviteGroupId,
                    invites = resp.invitesList.associate { it.recipientDeviceId to it.inviteId },
                    expiresAtSeconds = resp.inviteExpiresAt.seconds,
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка отправки инвайта секретного чата на устройства пользователя", e)
            Result.failure(e)
        }
    }

    /** Инвайты секретных чатов, ещё ожидающие ответа на этом устройстве. */
    open suspend fun listPendingSecretChatInvites(): Result<Set<String>> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.ListPendingSecretChatInvitesRequest.getDefaultInstance()
            Result.success(client.listPendingSecretChatInvites(request).inviteIdsList.toSet())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения ожидающих секретных инвайтов", e)
            Result.failure(e)
        }
    }

    open suspend fun acceptSecretChatInvite(inviteId: String, responseEnvelope: ByteArray = ByteArray(0)): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.AcceptSecretChatInviteRequest.newBuilder()
                .setInviteId(inviteId)
                .setResponseEnvelope(com.google.protobuf.ByteString.copyFrom(responseEnvelope))
                .build()
            client.acceptSecretChatInvite(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка принятия секретного инвайта $inviteId", e)
            Result.failure(e)
        }
    }

    suspend fun rejectSecretChatInvite(inviteId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.RejectSecretChatInviteRequest.newBuilder().setInviteId(inviteId).build()
            client.rejectSecretChatInvite(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка отклонения секретного инвайта $inviteId", e)
            Result.failure(e)
        }
    }

    open suspend fun sendSecretMessage(
        recipientUserId: Long,
        recipientDeviceId: String,
        envelope: ByteArray
    ): Result<SecretMessageSent> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.SendSecretMessageRequest.newBuilder()
                .setRecipientUserId(recipientUserId)
                .setRecipientDeviceId(recipientDeviceId)
                .setEnvelope(com.google.protobuf.ByteString.copyFrom(envelope))
                .build()
            val resp = client.sendSecretMessage(request)
            Result.success(SecretMessageSent(resp.messageId, resp.expiresAt.seconds))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка отправки секретного сообщения", e)
            Result.failure(e)
        }
    }

    open suspend fun ackSecretMessage(messageId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = messagesClient ?: return@withContext Result.failure(IllegalStateException("Messages клиент не создан"))
            val request = MessagesApiOuterClass.AckSecretMessageRequest.newBuilder().setMessageId(messageId).build()
            client.ackSecretMessage(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка подтверждения секретного сообщения $messageId", e)
            Result.failure(e)
        }
    }

    // ==================== Prekey bundle (X3DH) ====================

    suspend fun registerPrekeyBundle(
        request: UsersApiOuterClass.RegisterPrekeyBundleRequest,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            client.registerPrekeyBundle(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка регистрации prekey-bundle", e)
            Result.failure(e)
        }
    }

    open suspend fun fetchPrekeyBundle(
        userId: Long,
        deviceId: String
    ): Result<UsersApiOuterClass.FetchPrekeyBundleResponse> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val request = UsersApiOuterClass.FetchPrekeyBundleRequest.newBuilder()
                .setUserId(userId)
                .setDeviceId(deviceId)
                .setRequirePqxdh(true)
                .build()
            Result.success(client.fetchPrekeyBundle(request))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения prekey-bundle для $userId/$deviceId", e)
            Result.failure(e)
        }
    }

    open suspend fun listPeerDevices(userId: Long): Result<List<UsersApiOuterClass.PeerDeviceInfo>> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            val request = UsersApiOuterClass.ListPeerDevicesRequest.newBuilder().setUserId(userId).build()
            Result.success(client.listPeerDevices(request).devicesList.toList())
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения списка устройств пользователя $userId", e)
            Result.failure(e)
        }
    }

    suspend fun replenishOneTimePrekeys(
        request: UsersApiOuterClass.ReplenishOneTimePrekeysRequest,
    ): Result<UsersApiOuterClass.ReplenishOneTimePrekeysResponse> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            Result.success(client.replenishOneTimePrekeys(request))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка пополнения one-time prekeys", e)
            Result.failure(e)
        }
    }

    suspend fun rotateSignedPrekey(request: UsersApiOuterClass.RotateSignedPrekeyRequest): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            client.rotateSignedPrekey(request)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка ротации signed prekey", e)
            Result.failure(e)
        }
    }

    suspend fun getOwnPrekeyStatus(): Result<UsersApiOuterClass.GetOwnPrekeyStatusResponse> = withContext(Dispatchers.IO) {
        try {
            val client = usersClient ?: return@withContext Result.failure(IllegalStateException("Users клиент не создан"))
            Result.success(client.getOwnPrekeyStatus(UsersApiOuterClass.GetOwnPrekeyStatusRequest.getDefaultInstance()))
        } catch (e: Exception) {
            Log.e(TAG, "Ошибка получения статуса собственных prekeys", e)
            Result.failure(e)
        }
    }
}
