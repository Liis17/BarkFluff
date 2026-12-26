package com.barkfluff.client.domain.gateway

import android.content.Context
import barkfluff.files.FilesApiOuterClass
import barkfluff.identity.IdentityApiOuterClass
import barkfluff.shared.Shared
import barkfluff.users.UsersApiOuterClass
import com.barkfluff.client.data.ServerDataElement
import com.barkfluff.client.domain.model.*
import com.barkfluff.client.domain.model.toDomain
import com.barkfluff.client.grpc.GrpcApiTransport
import com.barkfluff.client.grpc.RealtimeService
import com.barkfluff.client.grpc.GrpcClientRegistry
import com.barkfluff.client.repository.ChatRepository
import com.barkfluff.client.calls.CallRepository
import com.barkfluff.client.repository.PrivateChatRepository
import com.barkfluff.client.repository.SecretChatRepository
import java.io.File
import kotlinx.coroutines.flow.Flow

class GrpcServerDiscoveryGateway(private val grpc: GrpcApiTransport) : ServerDiscoveryGateway {
    override suspend fun listServers(): Result<List<ServerDataElement>> = grpc.getServerList()
    override suspend fun serverInfo(): Result<ServerInfo> = grpc.getServerInfo().map { it.toDomain() }
    override suspend fun probe(address: String): Result<ServerInfo> =
        grpc.createOnlyBeaconClient(address).fold(
            onSuccess = { grpc.getServerInfo().map { it.toDomain() } },
            onFailure = { Result.failure(it) },
        )
    override fun createNavigator(address: String): Result<Unit> = grpc.createNavigatorClient(address)
    override fun createBeacon(address: String): Result<Unit> = grpc.createOnlyBeaconClient(address)
    override fun normalizeEndpoint(address: String): String = grpc.normalizeEndpointAddress(address)
}

class GrpcChatDraftGateway(private val repository: ChatRepository) : ChatDraftGateway {
    override suspend fun get(chatId: String): Result<ChatDraftData?> =
        repository.getChatDraft(chatId).map { it?.let { draft ->
            ChatDraftData(draft.text, draft.replyToMessageId, draft.revision, draft.updatedAtMillis, draft.replyQuote)
        } }

    override suspend fun upsert(
        chatId: String,
        text: String,
        replyToMessageId: Long,
        replyQuote: Shared.ReplyQuote?,
    ): Result<ChatDraftData> =
        repository.upsertChatDraft(chatId, text, replyToMessageId, replyQuote).map { draft ->
            ChatDraftData(draft.text, draft.replyToMessageId, draft.revision, draft.updatedAtMillis, draft.replyQuote)
        }

    override suspend fun delete(chatId: String, expectedRevision: String): Result<Boolean> =
        repository.deleteChatDraft(chatId, expectedRevision)
}

class GrpcMessageSearchGateway(private val grpc: GrpcApiTransport) : MessageSearchGateway {
    override suspend fun search(query: MessageSearchQuery): Result<MessageSearchPage> = grpc.searchMessages(query)
}

class GrpcAuthGateway(
    private val grpc: GrpcApiTransport,
) : AuthGateway {
    override suspend fun ensureValid(forceRefresh: Boolean): Boolean =
        grpc.tokenCoordinator().ensureValid(forceRefresh)

    override suspend fun tokenValidity(forceRefresh: Boolean): com.barkfluff.client.grpc.TokenValidity =
        grpc.tokenCoordinator().validity(forceRefresh)

    override suspend fun refresh(
        refreshToken: String,
        currentRefreshTokenExpiration: Long,
    ): Result<com.barkfluff.client.grpc.TokenRefreshResult> =
        grpc.refreshAccessToken(refreshToken, currentRefreshTokenExpiration)

    override suspend fun logout(): Result<Unit> = grpc.logout()

    override fun createIdentity(address: String, context: Context?, includeDeviceInfo: Boolean): Result<Unit> =
        grpc.createIdentityClient(address, context, includeDeviceInfo)
}

class GrpcAuthenticationChallengeGateway(
    private val grpc: GrpcApiTransport,
) : AuthenticationChallengeGateway {
    override suspend fun capabilities(): Result<AuthenticationCapabilities> =
        grpc.getAuthCapabilities().map { response ->
            AuthenticationCapabilities(
                emailAvailable = response.emailAvailable,
                telegramAvailable = response.telegramAvailable,
                telegramBotUsername = response.telegramBotUsername,
            )
        }

    override suspend fun resolveSignIn(login: String): Result<SignInResolution> =
        grpc.resolveSignIn(
            IdentityApiOuterClass.ResolveSignInRequest.newBuilder()
                .setLogin(login)
                .build(),
        ).map { response ->
            SignInResolution(
                loginMode = response.loginMode.toResolvedDomain(),
                errorCode = response.errorCode,
            )
        }

    override suspend fun beginRegistration(request: RegistrationRequest): Result<AuthenticationChallenge> =
        grpc.beginRegistration(
            IdentityApiOuterClass.BeginRegistrationRequest.newBuilder()
                .setUsername(request.username)
                .setPassword(request.password)
                .setFirstName(request.firstName)
                .setLastName(request.lastName)
                .setEmail(request.email)
                .setConfirmationMethod(request.confirmationMethod.toProto())
                .setLoginMode(request.loginMode.toProto())
                .build(),
        ).map { it.toDomain() }

    override suspend fun beginSignIn(request: SignInRequest): Result<AuthenticationChallenge> =
        grpc.beginSignIn(
            IdentityApiOuterClass.BeginSignInRequest.newBuilder()
                .setLogin(request.login)
                .setPassword(request.password)
                .setLoginMode(request.loginMode.toProto())
                .setFactor(request.factor.toProto())
                .setUseRecoveryCode(request.useRecoveryCode)
                .setReportLoginModeMismatch(request.reportLoginModeMismatch)
                .build(),
        ).map { it.toDomain() }

    override suspend fun challenge(reference: AuthenticationChallengeReference): Result<AuthenticationChallenge> =
        grpc.getAuthChallenge(reference.toProto()).map { it.toDomain() }

    override suspend fun completeChallenge(
        reference: AuthenticationChallengeReference,
        code: String,
        useRecoveryCode: Boolean,
    ): Result<AuthenticationCompletion> =
        grpc.completeAuthChallenge(
            IdentityApiOuterClass.CompleteAuthChallengeRequest.newBuilder()
                .setChallenge(reference.toProto())
                .setCode(code)
                .setUseRecoveryCode(useRecoveryCode)
                .build(),
        ).map { it.toDomain() }

    override suspend fun cancelChallenge(reference: AuthenticationChallengeReference): Result<AuthenticationChallenge> =
        grpc.cancelAuthChallenge(reference.toProto()).map { it.toDomain() }

    override suspend fun resendChallenge(reference: AuthenticationChallengeReference): Result<AuthenticationChallenge> =
        grpc.resendAuthChallenge(reference.toProto()).map { it.toDomain() }

    override suspend fun securitySettings(): Result<SecuritySettings> =
        grpc.getSecuritySettings().map { it.toDomain() }

    override suspend fun beginReauthentication(
        password: String,
        factor: AuthenticationFactor,
        useRecoveryCode: Boolean,
    ): Result<AuthenticationChallenge> =
        grpc.beginReauthentication(
            IdentityApiOuterClass.BeginReauthenticationRequest.newBuilder()
                .setPassword(password)
                .setFactor(factor.toProto())
                .setUseRecoveryCode(useRecoveryCode)
                .build(),
        ).map { it.toDomain() }

    override suspend fun updateSecuritySettings(
        securityProof: AuthenticationChallengeReference,
        update: SecuritySettingsUpdate,
    ): Result<SecuritySettings> =
        grpc.updateSecuritySettings(update.toProto(securityProof)).map { it.toDomain() }

    override suspend fun beginTelegramBinding(securityProof: AuthenticationChallengeReference): Result<AuthenticationChallenge> =
        grpc.beginTelegramBinding(
            IdentityApiOuterClass.SecurityProofRequest.newBuilder()
                .setSecurityProof(securityProof.toProto())
                .build(),
        ).map { it.toDomain() }

    override suspend fun unlinkTelegram(
        securityProof: AuthenticationChallengeReference,
        update: SecuritySettingsUpdate,
    ): Result<SecuritySettings> =
        grpc.unlinkTelegram(update.toProto(securityProof)).map { it.toDomain() }

    override suspend fun beginEmailBinding(
        securityProof: AuthenticationChallengeReference,
        email: String,
    ): Result<AuthenticationChallenge> =
        grpc.beginEmailBinding(
            IdentityApiOuterClass.BeginEmailBindingRequest.newBuilder()
                .setSecurityProof(securityProof.toProto())
                .setEmail(email)
                .build(),
        ).map { it.toDomain() }

    override suspend fun generateRecoveryCodes(securityProof: AuthenticationChallengeReference): Result<List<String>> =
        grpc.generateRecoveryCodes(
            IdentityApiOuterClass.SecurityProofRequest.newBuilder()
                .setSecurityProof(securityProof.toProto())
                .build(),
        ).map { it.codesList }

    override suspend fun beginPasswordRecovery(login: String): Result<AuthenticationChallenge> =
        grpc.beginPasswordRecovery(
            IdentityApiOuterClass.BeginPasswordRecoveryRequest.newBuilder().setLogin(login).build(),
        ).map { it.toDomain() }

    override suspend fun setRecoveredPassword(
        securityProof: AuthenticationChallengeReference,
        password: String,
    ): Result<Unit> =
        grpc.setRecoveredPassword(
            IdentityApiOuterClass.SetRecoveredPasswordRequest.newBuilder()
                .setSecurityProof(securityProof.toProto())
                .setPassword(password)
                .build(),
        ).map { Unit }

    override suspend fun enableOtpVerification(
        factor: AuthenticationFactor,
        securityProof: AuthenticationChallengeReference,
    ): Result<OtpEnrollment> =
        grpc.enableOtpVerification(
            IdentityApiOuterClass.EnableOtpVerificationRequest.newBuilder()
                .setOtpType(factor.toProto())
                .setSecurityProof(securityProof.toProto())
                .build(),
        ).map { OtpEnrollment(it.otpQr, it.otpCode) }

    override suspend fun confirmOtpVerification(
        code: String,
        securityProof: AuthenticationChallengeReference,
    ): Result<List<String>> =
        grpc.confirmOtpVerification(
            IdentityApiOuterClass.ConfirmOtpVerificationRequest.newBuilder()
                .setOtpCode(code)
                .setSecurityProof(securityProof.toProto())
                .build(),
        ).map { it.recoveryCodesList }

    override suspend fun disableOtpVerification(
        factor: AuthenticationFactor,
        securityProof: AuthenticationChallengeReference,
    ): Result<Unit> =
        grpc.disableOtpVerificationWithProof(
            IdentityApiOuterClass.DisableOtpVerificationRequest.newBuilder()
                .setOtpType(factor.toProto())
                .setSecurityProof(securityProof.toProto())
                .build(),
        ).map { Unit }
}

private fun AuthenticationChallengeReference.toProto(): IdentityApiOuterClass.AuthChallengeReference =
    IdentityApiOuterClass.AuthChallengeReference.newBuilder().setId(id).setSecret(secret).build()

private fun AuthenticationFactor.toProto(): IdentityApiOuterClass.OtpTypeId = when (this) {
    AuthenticationFactor.NONE -> IdentityApiOuterClass.OtpTypeId.Unknown
    AuthenticationFactor.AUTHENTICATOR -> IdentityApiOuterClass.OtpTypeId.Authenticator
    AuthenticationFactor.EMAIL -> IdentityApiOuterClass.OtpTypeId.Email
    AuthenticationFactor.TELEGRAM -> IdentityApiOuterClass.OtpTypeId.Telegram
}

private fun AuthenticationLoginMode.toProto(): IdentityApiOuterClass.AuthLoginMode = when (this) {
    AuthenticationLoginMode.PASSWORD -> IdentityApiOuterClass.AuthLoginMode.PASSWORD
    AuthenticationLoginMode.TELEGRAM_LOGIN -> IdentityApiOuterClass.AuthLoginMode.TELEGRAM_LOGIN
    AuthenticationLoginMode.PASSWORD_SECOND_FACTOR -> IdentityApiOuterClass.AuthLoginMode.PASSWORD_SECOND_FACTOR
}

private fun SecuritySettingsUpdate.toProto(
    securityProof: AuthenticationChallengeReference,
): IdentityApiOuterClass.UpdateSecuritySettingsRequest =
    IdentityApiOuterClass.UpdateSecuritySettingsRequest.newBuilder()
        .setSecurityProof(securityProof.toProto())
        .setLoginMode(loginMode.toProto())
        .setPreferredFactor(preferredFactor.toProto())
        .setTelegramEnabled(telegramEnabled)
        .setTelegramOtpEnabled(telegramOtpEnabled)
        .setFastAuthTelegramEnabled(fastAuthTelegramEnabled)
        .build()

private fun IdentityApiOuterClass.AuthChallengeReference.toDomain(): AuthenticationChallengeReference =
    AuthenticationChallengeReference(id = id, secret = secret)

private fun IdentityApiOuterClass.OtpTypeId.toDomain(): AuthenticationFactor = when (this) {
    IdentityApiOuterClass.OtpTypeId.Authenticator -> AuthenticationFactor.AUTHENTICATOR
    IdentityApiOuterClass.OtpTypeId.Email -> AuthenticationFactor.EMAIL
    IdentityApiOuterClass.OtpTypeId.Telegram -> AuthenticationFactor.TELEGRAM
    else -> AuthenticationFactor.NONE
}

private fun IdentityApiOuterClass.AuthLoginMode.toDomain(): AuthenticationLoginMode = when (this) {
    IdentityApiOuterClass.AuthLoginMode.TELEGRAM_LOGIN -> AuthenticationLoginMode.TELEGRAM_LOGIN
    IdentityApiOuterClass.AuthLoginMode.PASSWORD_SECOND_FACTOR -> AuthenticationLoginMode.PASSWORD_SECOND_FACTOR
    else -> AuthenticationLoginMode.PASSWORD
}

private fun IdentityApiOuterClass.AuthLoginMode.toResolvedDomain(): AuthenticationLoginMode? = when (this) {
    IdentityApiOuterClass.AuthLoginMode.PASSWORD -> AuthenticationLoginMode.PASSWORD
    IdentityApiOuterClass.AuthLoginMode.TELEGRAM_LOGIN -> AuthenticationLoginMode.TELEGRAM_LOGIN
    IdentityApiOuterClass.AuthLoginMode.PASSWORD_SECOND_FACTOR -> AuthenticationLoginMode.PASSWORD_SECOND_FACTOR
    else -> null
}

private fun IdentityApiOuterClass.AuthChallengeState.toDomain(): AuthenticationChallengeState = when (this) {
    IdentityApiOuterClass.AuthChallengeState.APPROVED -> AuthenticationChallengeState.APPROVED
    IdentityApiOuterClass.AuthChallengeState.REJECTED -> AuthenticationChallengeState.REJECTED
    IdentityApiOuterClass.AuthChallengeState.EXPIRED -> AuthenticationChallengeState.EXPIRED
    IdentityApiOuterClass.AuthChallengeState.COMPLETED -> AuthenticationChallengeState.COMPLETED
    IdentityApiOuterClass.AuthChallengeState.CANCELLED -> AuthenticationChallengeState.CANCELLED
    else -> AuthenticationChallengeState.WAITING
}

private fun IdentityApiOuterClass.AuthChallengeResponse.toDomain(): AuthenticationChallenge =
    AuthenticationChallenge(
        reference = challenge.toDomain(),
        state = state.toDomain(),
        factor = factor.toDomain(),
        telegramUrl = telegramUrl,
        expiresAtMillis = expiresAt.seconds * 1_000L + expiresAt.nanos / 1_000_000L,
        availableFactors = availableFactorsList.map { it.toDomain() },
        needsCode = needsCode,
        errorCode = errorCode,
    )

private fun IdentityApiOuterClass.CompleteAuthChallengeResponse.toDomain(): AuthenticationCompletion =
    AuthenticationCompletion(
        state = state.toDomain(),
        session = session.takeIf { hasSession() && it.accessToken.value.isNotBlank() }?.let {
            AuthSession(
                accessToken = it.accessToken.value,
                accessTokenExpiration = it.accessToken.expirationDate.seconds * 1_000L + it.accessToken.expirationDate.nanos / 1_000_000L,
                refreshToken = it.refreshToken.value,
                refreshTokenExpiration = it.refreshToken.expirationDate.seconds * 1_000L + it.refreshToken.expirationDate.nanos / 1_000_000L,
            )
        },
        securityProof = securityProof.takeIf { hasSecurityProof() && it.id.isNotBlank() }?.toDomain(),
        recoveryCodes = recoveryCodesList,
        errorCode = errorCode,
        accountRestriction = takeIf { hasAccountRestriction() }?.accountRestriction?.let { restriction ->
            AccountRestriction(
                status = restriction.status.toDomain(),
                reason = restriction.reason,
                deletionScheduledAtMillis = restriction.deletionScheduledAt
                    .takeIf { restriction.hasDeletionScheduledAt() }
                    ?.let { it.seconds * 1_000L + it.nanos / 1_000_000L },
            )
        },
    )

private fun IdentityApiOuterClass.SecuritySettingsResponse.toDomain(): SecuritySettings =
    SecuritySettings(
        loginMode = loginMode.toDomain(),
        preferredFactor = preferredFactor.toDomain(),
        authenticatorEnabled = authenticatorEnabled,
        emailEnabled = emailEnabled,
        telegramLinked = telegramLinked,
        telegramEnabled = telegramEnabled,
        telegramOtpEnabled = telegramOtpEnabled,
        fastAuthTelegramEnabled = fastAuthTelegramEnabled,
        telegramUsername = telegramUsername,
        verifiedEmail = verifiedEmail,
        remainingRecoveryCodes = remainingRecoveryCodes,
    )

class GrpcUserProfileGateway(private val grpc: GrpcApiTransport) : UserProfileGateway {
    override suspend fun currentUser(): Result<UserProfile> = grpc.getCurrentUserData().map { it.toDomain() }
    override suspend fun user(userId: Long): Result<UserProfile> = grpc.getUserData(userId).map { it.toDomain() }
    override suspend fun setFirebaseToken(token: String, registrationId: String): Result<Unit> = grpc.setFirebaseToken(token, registrationId)
    override suspend fun changeName(firstName: String, lastName: String): Result<Unit> = grpc.changeName(firstName, lastName)
    override suspend fun changeBio(bio: String): Result<Unit> = grpc.changeBio(bio)
    override suspend fun changeUsername(username: String): Result<Unit> = grpc.changeUsername(username)
    override suspend fun setProfilePicture(fileId: String): Result<Unit> = grpc.setProfilePicture(fileId)
    override suspend fun uploadAvatar(bytes: ByteArray): Result<String> = grpc.uploadUserAvatar(bytes)
    override suspend fun getProfilePoster(): Result<String> = grpc.getProfilePoster()
    override suspend fun setProfilePoster(fileId: String): Result<Unit> = grpc.setProfilePoster(fileId)
    override suspend fun uploadProfilePoster(bytes: ByteArray): Result<String> = grpc.uploadProfilePoster(bytes)
    override suspend fun getActiveSessions(context: Context): Result<List<SessionData>> =
        grpc.getActiveSessions(context).map { sessions -> sessions.map(::toDomain) }
    override suspend fun renameDevice(deviceId: String, customName: String): Result<Unit> = grpc.renameDevice(deviceId, customName)
    override suspend fun removeActiveSession(deviceId: String): Result<Unit> = grpc.removeActiveSession(deviceId)
    override suspend fun password(password: String): Result<Unit> = grpc.setPassword(password)
    override suspend fun changePassword(oldPassword: String, newPassword: String): Result<Unit> = grpc.changePassword(oldPassword, newPassword)
    override suspend fun storageInfo(): Result<StorageInfo> = grpc.getUserStorageInfo().map(::toDomain)
}

class GrpcUserBadgeGateway(private val grpc: GrpcApiTransport) : UserBadgeGateway {
    override suspend fun badges(userId: Long): Result<List<UserBadgeInfo>> = grpc.getUserBadges(userId)

    override suspend fun setPrimary(badgeId: Int): Result<UserBadgeInfo?> = grpc.setPrimaryBadge(badgeId)
}

class GrpcUserSettingsGateway(private val grpc: GrpcApiTransport) : UserSettingsGateway {
    override suspend fun notificationsEnabled(): Result<Boolean> = grpc.getNotificationsEnabled()
    override suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit> = grpc.setNotificationsEnabled(enabled)
    override suspend fun privacySettings(): Result<UsersApiOuterClass.PrivacySettings> = grpc.getPrivacySettings()
    override suspend fun updatePrivacySettings(settings: UsersApiOuterClass.PrivacySettings): Result<Unit> = grpc.updatePrivacySettings(settings)
    override suspend fun setChatMuted(chatId: String, muted: Boolean, mutedUntilEpochSeconds: Long?): Result<Unit> =
        grpc.setChatMuted(chatId, muted, mutedUntilEpochSeconds)
    override suspend fun mutedChats(): Result<Set<String>> = grpc.getMutedChats()
    override suspend fun personalization(): Result<List<String>> = grpc.getPersonalization()
    override suspend fun updatePersonalizationBackgrounds(fileIds: List<String>): Result<Unit> = grpc.updatePersonalizationBackgrounds(fileIds)
    override suspend fun syncedChatBackgrounds(): Result<SyncedChatBackgroundSettings> = grpc.getUserSettings().map {
        SyncedChatBackgroundSettings(it.globalChatBackgroundFileId, it.chatBackgroundFileIds)
    }
    override suspend fun setGlobalChatBackground(fileId: String): Result<Unit> = grpc.setGlobalChatBackground(fileId)
    override suspend fun setChatBackground(chatId: String, fileId: String): Result<Unit> = grpc.setChatBackground(chatId, fileId)
}

class GrpcUserDirectoryGateway(private val grpc: GrpcApiTransport) : UserDirectoryGateway {
    override suspend fun search(query: String, offset: Int, size: Int): Result<List<UserProfile>> =
        grpc.searchUsers(query, offset, size).map { users -> users.map { it.toDomain() } }

    override suspend fun addRecentProfile(userId: Long): Result<Unit> = grpc.addRecentProfile(userId)
    override suspend fun getRecentProfiles(limit: Int): Result<List<UserProfile>> =
        grpc.getRecentProfiles(limit).map { users -> users.map { it.toDomain() } }
    override suspend fun removeRecentProfile(userId: Long): Result<Unit> = grpc.removeRecentProfile(userId)
    override suspend fun clearRecentProfiles(): Result<Unit> = grpc.clearRecentProfiles()

    override suspend fun checkEmail(email: String): Result<Boolean> = grpc.checkEmail(email)
    override suspend fun checkUsername(username: String): Result<Boolean> = grpc.checkUsername(username)
    override suspend fun personChatId(userId: Long): Result<String> = grpc.getPersonChatId(userId)
    override suspend fun personChatId(userUuid: String): Result<String> = grpc.getPersonChatId(userUuid)
    override suspend fun resolveFederatedUser(fid: String): Result<FederatedUserProfile?> =
        grpc.resolveFederatedUser(fid).map { response ->
            if (!response.found || response.uuid.isBlank() || response.username.isBlank() || response.serverName.isBlank()) {
                null
            } else {
                FederatedUserProfile(
                    uuid = response.uuid,
                    username = response.username,
                    serverName = response.serverName,
                    firstName = response.firstName,
                    lastName = response.lastName,
                    bio = response.bio,
                    avatarUrl = if (response.localUserId > 0L) {
                        response.avatarUrl
                    } else {
                        response.avatarUrl.takeIf { it.startsWith("https://") }.orEmpty()
                    },
                    localUserId = response.localUserId,
                )
            }
        }
    override suspend fun peerDevices(userId: Long): Result<List<barkfluff.users.UsersApiOuterClass.PeerDeviceInfo>> = grpc.listPeerDevices(userId)
}

class GrpcPresenceGateway(
    private val registry: GrpcClientRegistry,
) : PresenceGateway {
    override suspend fun status(userIds: List<Long>): Result<List<UserPresence>> = runCatching {
        val client = registry.onlinerClient ?: error("Onliner client is unavailable")
        val request = barkfluff.onliner.OnlinerApiOuterClass.GetOnlineStatusRequest.newBuilder()
            .addAllUserIds(userIds.filter { it > 0L })
            .build()
        client.getOnlineStatus(request).usersStatusesList.map { value ->
            UserPresence(
                userId = value.userId,
                isOnline = value.status == barkfluff.onliner.OnlinerApiOuterClass.StatusTypeId.STATUS_ONLINE,
                lastSeenEpochMillis = value.lastSeen.seconds * 1000 + value.lastSeen.nanos / 1_000_000,
            )
        }
    }
}

class GrpcChatDirectoryGateway(private val grpc: GrpcApiTransport) : ChatDirectoryGateway {
    override suspend fun setArchived(chatId: String, archived: Boolean): Result<Unit> = grpc.setChatArchived(chatId, archived)
    override suspend fun setPinned(chatId: String, pinned: Boolean): Result<Unit> = grpc.setChatPinned(chatId, pinned)
    override suspend fun setMarkedUnread(chatId: String, markedUnread: Boolean): Result<Unit> =
        grpc.setChatMarkedUnread(chatId, markedUnread)
    override suspend fun deleteChat(chatId: String, deleteForEveryone: Boolean): Result<Unit> =
        grpc.deleteChat(chatId, deleteForEveryone)
    override suspend fun leaveChat(chatId: String): Result<Unit> = grpc.leaveChat(chatId)

    override suspend fun chats(offset: Int, size: Int): Result<ChatPage> =
        grpc.getChatsPage(offset, size).map { page ->
            ChatPage(page.chats.map { it.toDomain() }, page.totalCount)
        }

    override suspend fun chat(chatId: String): Result<ChatSummary> = grpc.getChat(chatId).map { chat -> chat.toDomain() }

    override suspend fun members(chatId: String): Result<List<ChatMember>> =
        grpc.listChatMembers(chatId).map { members -> members.map { ChatMember(it.userId, it.firstName, it.lastName) } }

    override suspend fun addMember(chatId: String, userId: Long): Result<Unit> = grpc.addUser(chatId, userId)
    override suspend fun removeMember(chatId: String, userId: Long): Result<Unit> = grpc.kickUser(chatId, userId)
    override suspend fun createGroup(userIds: List<Long>, title: String, pictureFileId: String?): Result<ChatSummary> =
        grpc.createGroupChat(userIds, title, pictureFileId).map { it.toDomain() }
    override suspend fun updateGroup(chatId: String, title: String?, pictureFileId: String?): Result<ChatSummary> =
        grpc.updateGroupChat(chatId, title, pictureFileId).map { it.toDomain() }
}

class GrpcMessageGateway(
    private val repository: ChatRepository,
    private val grpc: GrpcApiTransport,
) : MessageGateway {
    override suspend fun loadMessages(
        chatId: String,
        fromMessageId: Long,
        offsetBefore: Int,
        offsetAfter: Int,
        count: Int,
    ): Result<List<Shared.Message>> = repository.loadMessages(chatId, fromMessageId, offsetBefore, offsetAfter, count)

    override suspend fun sendMessage(
        chatId: String,
        text: String,
        fileIds: List<String>,
        replyToMessageId: Long,
        forwardedMessageIds: List<Long>,
        clientOperationId: String?,
        replyQuote: Shared.ReplyQuote?,
    ): Result<Shared.Message> = repository.sendMessage(
        chatId,
        text,
        fileIds,
        replyToMessageId,
        forwardedMessageIds,
        clientOperationId,
        replyQuote,
    )

    override suspend fun sendFirstFederatedMessage(
        userUuid: String,
        text: String,
        clientOperationId: String,
    ): Result<FederatedSendReceipt> = repository.sendFirstFederatedMessage(userUuid, text, clientOperationId)

    override suspend fun editMessage(messageId: Long, text: String, fileIds: List<String>): Result<Shared.Message> =
        repository.editMessage(messageId, text, fileIds)

    override suspend fun deleteMessage(messageId: Long): Result<Unit> = repository.deleteMessage(messageId)
    override suspend fun markAsRead(messageIds: List<Long>): Result<Unit> = repository.markAsRead(messageIds)
    override suspend fun markChatAsReadUpTo(chatId: String, upToMessageId: Long): Result<Boolean> =
        repository.markChatAsReadUpTo(chatId, upToMessageId)
    override suspend fun chatInfo(chatId: String): Result<ChatInfo> = repository.getChatInfo(chatId).map { value ->
        ChatInfo(
            chatId = value.chatId,
            title = value.title,
            pictureFileId = value.pictureFileId,
            isGroupChat = value.isGroupChat,
            lastMessageId = value.lastMessageId,
            firstUnreadMessageId = value.firstUnreadMessageId,
            countUnread = value.countUnread,
            memberIds = value.memberIds,
            muted = value.muted,
            isFederated = value.isFederated,
            federatedStatus = value.federatedStatus.toFederatedChatStatus(),
            remotePeerUuid = value.remotePeerUuid,
            remotePeerServerName = value.remotePeerServerName,
        )
    }

    override suspend fun pinnedMessages(chatId: String, offset: Int, size: Int): Result<PinnedMessagePage> =
        grpc.listPinnedMessages(chatId, offset, size).map { (messages, total) -> PinnedMessagePage(messages, total) }

    override suspend fun pinMessage(chatId: String, messageId: Long): Result<Shared.PinnedMessageInfo> {
        val result = grpc.pinMessage(chatId, messageId)
        val cause = result.exceptionOrNull()
        return if (cause is GrpcApiTransport.PinErrorException) {
            Result.failure(PinErrorException(cause.errorCode, cause))
        } else {
            result
        }
    }

    override suspend fun unpinMessage(chatId: String, messageId: Long): Result<Unit> =
        grpc.unpinMessage(chatId, messageId)

    override suspend fun unpinAllMessages(chatId: String): Result<Int> = grpc.unpinAllMessages(chatId)

    override suspend fun attachments(
        chatId: String,
        type: Shared.MessageAttachmentType,
        pageSize: Int,
        fileNameQuery: String,
    ) = repository.getChatAttachments(chatId, type, pageSize, fileNameQuery)
}

class GrpcChatFolderGateway(private val grpc: GrpcApiTransport) : ChatFolderGateway {
    override suspend fun folders(): Result<List<ChatFolder>> = grpc.getChatFolders().map { folders -> folders.map { it.toDomain() } }
    override suspend fun create(name: String, icon: String, iconKey: String): Result<ChatFolder> =
        grpc.createChatFolder(name, icon, iconKey).map { it.toDomain() }
    override suspend fun update(
        folderId: String,
        name: String,
        icon: String,
        chatIds: List<String>,
        iconKey: String?,
    ): Result<ChatFolder> = grpc.updateChatFolder(folderId, name, icon, chatIds, iconKey).map { it.toDomain() }
    override suspend fun delete(folderId: String): Result<Unit> = grpc.deleteChatFolder(folderId)
    override suspend fun addChat(folderId: String, chatId: String): Result<ChatFolder> = grpc.addChatToFolder(folderId, chatId).map { it.toDomain() }
    override suspend fun removeChat(folderId: String, chatId: String): Result<ChatFolder> = grpc.removeChatFromFolder(folderId, chatId).map { it.toDomain() }
    override suspend fun reorder(orders: List<Pair<String, Int>>): Result<Unit> = grpc.reorderChatFolders(orders)
}

class GrpcFileMediaGateway(private val repository: ChatRepository) : FileMediaGateway {
    override suspend fun downloadUrl(fileId: String, originServer: String): Result<String> =
        repository.getFileDownloadUrl(fileId, originServer)

    override suspend fun uploadUrl(fileType: FilesApiOuterClass.UploadFileType): Result<MediaUpload> =
        repository.getUploadUrl(fileType).map { MediaUpload(it.url, it.fileId) }

    override suspend fun upload(bytes: ByteArray, fileType: FilesApiOuterClass.UploadFileType): Result<String> =
        repository.uploadFile(bytes, fileType)

    override suspend fun upload(file: File, fileType: FilesApiOuterClass.UploadFileType): Result<String> =
        repository.uploadFile(file, fileType)

    override suspend fun download(fileId: String, originServer: String, onProgress: (Int) -> Unit): File? =
        repository.downloadFile(fileId, originServer, onProgress)

    override suspend fun downloadAuto(fileId: String, maxBytes: Long, onProgress: (Int) -> Unit): File? =
        repository.downloadFileAuto(fileId, maxBytes, onProgress)
}

class GrpcStickerGateway(private val grpc: GrpcApiTransport) : StickerGateway {
    override suspend fun myPacks(): Result<List<FilesApiOuterClass.StickerPackContent>> = grpc.listMyStickerPacks()

    override suspend fun packById(packId: String): Result<FilesApiOuterClass.GetStickerPackResponse> =
        grpc.getStickerPack(packId)

    override suspend fun packByFile(fileId: String): Result<FilesApiOuterClass.GetStickerPackResponse> =
        grpc.getStickerPackByFile(fileId)

    override suspend fun packByShortName(shortName: String): Result<FilesApiOuterClass.GetStickerPackResponse> =
        grpc.getStickerPackByName(shortName)

    override suspend fun addPack(packId: String): Result<Unit> = grpc.addMyStickerPack(packId)

    override suspend fun removePack(packId: String): Result<Unit> = grpc.removeMyStickerPack(packId)
}

private fun toDomain(value: GrpcApiTransport.SessionData): SessionData = SessionData(
    id = value.id,
    createdAt = value.createdAt,
    expirationAt = value.expirationAt,
    deviceId = value.deviceId,
    originalName = value.originalName,
    customName = value.customName,
    appName = value.appName,
    os = value.os,
    location = value.location,
)

private fun toDomain(value: GrpcApiTransport.StorageInfo): StorageInfo = StorageInfo(
    totalUsed = value.totalUsed,
    limit = value.limit,
    byType = value.byType,
)

class GrpcRealtimeGateway(private val realtime: RealtimeService) : RealtimeGateway {
    override val newMessages: Flow<barkfluff.updates.UpdatesApiOuterClass.NewMessageEvent> = realtime.newMessages
    override val messagesRead: Flow<barkfluff.updates.UpdatesApiOuterClass.MessageReadEvent> = realtime.messagesRead
    override val messageEdited: Flow<barkfluff.updates.UpdatesApiOuterClass.MessageEditedEvent> = realtime.messageEdited
    override val messageDeleted: Flow<barkfluff.updates.UpdatesApiOuterClass.MessageDeletedEvent> = realtime.messageDeleted
    override val messagePinned: Flow<barkfluff.updates.UpdatesApiOuterClass.MessagePinnedEvent> = realtime.messagePinned
    override val messageUnpinned: Flow<barkfluff.updates.UpdatesApiOuterClass.MessageUnpinnedEvent> = realtime.messageUnpinned
    override val allMessagesUnpinned: Flow<barkfluff.updates.UpdatesApiOuterClass.AllMessagesUnpinnedEvent> = realtime.allMessagesUnpinned
    override val onlineStatuses: Flow<barkfluff.onliner.OnlinerApiOuterClass.UserOnlineStatus> = realtime.onlineStatuses
    override val typingEvents: Flow<barkfluff.onliner.OnlinerApiOuterClass.TypingEvent> = realtime.typingEvents

    override fun resume() = realtime.resume()
    override fun pause() = realtime.pause()
    override fun shutdown() = realtime.shutdown()
    override fun changeOnlineSubscription(userIds: List<Long>) = realtime.changeOnlineSubscription(userIds)
    override fun changeTypingSubscription(chatIds: List<String>) = realtime.changeTypingSubscription(chatIds)
    override fun sendTypingStatus(chatId: String, typing: Boolean) = realtime.sendTypingStatus(chatId, typing)
}

class GrpcCallGateway(private val repository: CallRepository) : CallGateway {
    override suspend fun listHistory(
        filter: barkfluff.calls.CallsApiOuterClass.CallHistoryFilter,
        limit: Int,
    ) = repository.listCallHistory(filter, limit)

    override suspend fun initiateDirect(
        calleeUserId: Long,
        mediaType: barkfluff.calls.CallsApiOuterClass.CallMediaType,
    ) = repository.initiateDirect(calleeUserId, mediaType)

    override suspend fun initiateGroup(
        chatId: String,
        mediaType: barkfluff.calls.CallsApiOuterClass.CallMediaType,
    ) = repository.initiateGroup(chatId, mediaType)

    override suspend fun end(callId: String): Result<Unit> = repository.end(callId)
    override suspend fun reject(callId: String): Result<Unit> = repository.reject(callId)
    override suspend fun accept(callId: String) = repository.accept(callId)
    override suspend fun join(callId: String) = repository.join(callId)
    override suspend fun setAudioQuality(
        callId: String,
        quality: barkfluff.calls.CallsApiOuterClass.CallAudioQuality,
    ): Result<Unit> = repository.setAudioQuality(callId, quality)
}

class GrpcFastAuthGateway(private val grpc: GrpcApiTransport) : FastAuthGateway {
    override suspend fun scan(fastAuthId: String) = grpc.scanFastAuth(fastAuthId)
    override suspend fun accept(fastAuthId: String, confirmationCode: String) = grpc.acceptFastAuth(fastAuthId, confirmationCode)
    override suspend fun reject(fastAuthId: String, confirmationCode: String) = grpc.rejectFastAuth(fastAuthId, confirmationCode)
}

class GrpcPrekeyGateway(private val grpc: GrpcApiTransport) : PrekeyGateway {
    override suspend fun register(request: barkfluff.users.UsersApiOuterClass.RegisterPrekeyBundleRequest): Result<Unit> =
        grpc.registerPrekeyBundle(request)

    override suspend fun replenish(
        request: barkfluff.users.UsersApiOuterClass.ReplenishOneTimePrekeysRequest,
    ): Result<barkfluff.users.UsersApiOuterClass.ReplenishOneTimePrekeysResponse> =
        grpc.replenishOneTimePrekeys(request)

    override suspend fun rotate(request: barkfluff.users.UsersApiOuterClass.RotateSignedPrekeyRequest): Result<Unit> =
        grpc.rotateSignedPrekey(request)

    override suspend fun ownStatus(): Result<barkfluff.users.UsersApiOuterClass.GetOwnPrekeyStatusResponse> =
        grpc.getOwnPrekeyStatus()
}

/**
 * Production E2E ports. Encryption/key storage remains inside the repositories; callers only
 * receive a success/failure result and never need the compatibility transport or wire DTOs.
 */
class GrpcPrivateChatGateway(
    private val repository: PrivateChatRepository,
) : PrivateChatGateway {
    override suspend fun send(chatId: String, plaintext: String): Result<Unit> =
        repository.sendText(chatId, plaintext).map { Unit }
}

class GrpcSecretChatGateway(
    private val repository: SecretChatRepository,
) : SecretChatGateway {
    override suspend fun send(chatId: String, plaintext: String): Result<Unit> {
        val chat = repository.getChat(chatId)
            ?: return Result.failure(IllegalArgumentException("Secret chat $chatId is unavailable"))
        return repository.sendMessage(chat, plaintext).map { Unit }
    }
}
