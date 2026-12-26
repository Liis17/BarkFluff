package com.barkfluff.client.domain.gateway

import android.content.Context
import barkfluff.calls.CallsApiOuterClass
import barkfluff.fast.auth.FastAuthApiOuterClass
import barkfluff.onliner.OnlinerApiOuterClass
import barkfluff.shared.Shared
import barkfluff.updates.UpdatesApiOuterClass
import barkfluff.users.UsersApiOuterClass
import com.barkfluff.client.domain.model.AuthenticationCapabilities
import com.barkfluff.client.domain.model.ChatListActionUnsupportedException
import com.barkfluff.client.domain.model.AuthenticationChallenge
import com.barkfluff.client.domain.model.AuthenticationChallengeReference
import com.barkfluff.client.domain.model.AuthenticationCompletion
import com.barkfluff.client.domain.model.AuthenticationFactor
import com.barkfluff.client.domain.model.RegistrationRequest
import com.barkfluff.client.domain.model.SecuritySettings
import com.barkfluff.client.domain.model.SecuritySettingsUpdate
import com.barkfluff.client.domain.model.SignInResolution
import com.barkfluff.client.domain.model.SignInRequest
import com.barkfluff.client.domain.model.OtpEnrollment
import com.barkfluff.client.domain.model.ChatFolder
import com.barkfluff.client.domain.model.FederatedSendReceipt
import com.barkfluff.client.domain.model.FederatedUserProfile
import com.barkfluff.client.domain.model.ChatInfo
import com.barkfluff.client.domain.model.ChatMember
import com.barkfluff.client.domain.model.ChatPage
import com.barkfluff.client.domain.model.ChatSummary
import com.barkfluff.client.domain.model.MediaUpload
import com.barkfluff.client.domain.model.PinnedMessagePage
import com.barkfluff.client.domain.model.ServerInfo
import com.barkfluff.client.domain.model.UserProfile
import com.barkfluff.client.domain.model.UserBadgeInfo
import com.barkfluff.client.domain.model.UserPresence
import com.barkfluff.client.domain.model.InvalidOldPasswordException
import com.barkfluff.client.domain.model.PrivateChatCreateResult
import com.barkfluff.client.domain.model.SecretInviteSent
import com.barkfluff.client.domain.model.SecretMessageSent
import com.barkfluff.client.domain.model.SessionData
import com.barkfluff.client.domain.model.StorageInfo
import com.barkfluff.client.domain.model.SyncedChatBackgroundSettings
import com.barkfluff.client.grpc.TokenCoordinator
import java.io.File
import kotlinx.coroutines.flow.Flow

/** Remote portion of the durable composer journal. Attachments never cross this boundary. */
interface ChatDraftGateway {
    suspend fun get(chatId: String): Result<com.barkfluff.client.domain.model.ChatDraftData?>
    suspend fun upsert(
        chatId: String,
        text: String,
        replyToMessageId: Long,
        replyQuote: Shared.ReplyQuote?,
    ): Result<com.barkfluff.client.domain.model.ChatDraftData>
    suspend fun delete(chatId: String, expectedRevision: String): Result<Boolean>
}

interface ServerDiscoveryGateway {
    companion object {
        const val DEFAULT_NAVIGATOR_ENDPOINT = "https://navigator.barkfluff.com:443"
    }

    suspend fun listServers(): Result<List<com.barkfluff.client.data.ServerDataElement>>
    suspend fun serverInfo(): Result<ServerInfo>
    /** Probe an arbitrary beacon without exposing a stub to the UI. */
    suspend fun probe(address: String): Result<ServerInfo>
    fun createNavigator(address: String = DEFAULT_NAVIGATOR_ENDPOINT): Result<Unit>
    fun createBeacon(address: String): Result<Unit>
    fun normalizeEndpoint(address: String): String
}

interface AuthGateway {
    suspend fun ensureValid(forceRefresh: Boolean = false): Boolean
    suspend fun tokenValidity(forceRefresh: Boolean = false): com.barkfluff.client.grpc.TokenValidity
    suspend fun refresh(refreshToken: String, currentRefreshTokenExpiration: Long = 0L): Result<com.barkfluff.client.grpc.TokenRefreshResult>
    suspend fun logout(): Result<Unit>
    fun createIdentity(address: String, context: Context? = null, includeDeviceInfo: Boolean = false): Result<Unit>
}

/**
 * Current Identity authentication contract. Challenge references and security proofs are opaque
 * and must be held by the caller in memory only.
 */
interface AuthenticationChallengeGateway {
    suspend fun capabilities(): Result<AuthenticationCapabilities>
    suspend fun resolveSignIn(login: String): Result<SignInResolution>
    suspend fun beginRegistration(request: RegistrationRequest): Result<AuthenticationChallenge>
    suspend fun beginSignIn(request: SignInRequest): Result<AuthenticationChallenge>
    suspend fun challenge(reference: AuthenticationChallengeReference): Result<AuthenticationChallenge>
    suspend fun completeChallenge(
        reference: AuthenticationChallengeReference,
        code: String = "",
        useRecoveryCode: Boolean = false,
    ): Result<AuthenticationCompletion>
    suspend fun cancelChallenge(reference: AuthenticationChallengeReference): Result<AuthenticationChallenge>
    suspend fun resendChallenge(reference: AuthenticationChallengeReference): Result<AuthenticationChallenge>

    suspend fun securitySettings(): Result<SecuritySettings>
    suspend fun beginReauthentication(
        password: String,
        factor: AuthenticationFactor,
        useRecoveryCode: Boolean,
    ): Result<AuthenticationChallenge>
    suspend fun updateSecuritySettings(
        securityProof: AuthenticationChallengeReference,
        update: SecuritySettingsUpdate,
    ): Result<SecuritySettings>
    suspend fun beginTelegramBinding(securityProof: AuthenticationChallengeReference): Result<AuthenticationChallenge>
    suspend fun unlinkTelegram(
        securityProof: AuthenticationChallengeReference,
        update: SecuritySettingsUpdate,
    ): Result<SecuritySettings>
    suspend fun beginEmailBinding(
        securityProof: AuthenticationChallengeReference,
        email: String,
    ): Result<AuthenticationChallenge>
    suspend fun generateRecoveryCodes(securityProof: AuthenticationChallengeReference): Result<List<String>>
    suspend fun beginPasswordRecovery(login: String): Result<AuthenticationChallenge>
    suspend fun setRecoveredPassword(
        securityProof: AuthenticationChallengeReference,
        password: String,
    ): Result<Unit>
    suspend fun enableOtpVerification(
        factor: AuthenticationFactor,
        securityProof: AuthenticationChallengeReference,
    ): Result<OtpEnrollment>
    suspend fun confirmOtpVerification(
        code: String,
        securityProof: AuthenticationChallengeReference,
    ): Result<List<String>>
    suspend fun disableOtpVerification(
        factor: AuthenticationFactor,
        securityProof: AuthenticationChallengeReference,
    ): Result<Unit>
}

interface UserProfileGateway {
    suspend fun currentUser(): Result<UserProfile>
    suspend fun user(userId: Long): Result<UserProfile>
    suspend fun setFirebaseToken(token: String, registrationId: String): Result<Unit>
    suspend fun changeName(firstName: String, lastName: String): Result<Unit>
    suspend fun changeBio(bio: String): Result<Unit>
    suspend fun changeUsername(username: String): Result<Unit>
    suspend fun setProfilePicture(fileId: String): Result<Unit>
    suspend fun uploadAvatar(bytes: ByteArray): Result<String>
    suspend fun getProfilePoster(): Result<String>
    suspend fun setProfilePoster(fileId: String): Result<Unit>
    suspend fun uploadProfilePoster(bytes: ByteArray): Result<String>
    suspend fun getActiveSessions(context: Context): Result<List<SessionData>>
    suspend fun renameDevice(deviceId: String, customName: String): Result<Unit>
    suspend fun removeActiveSession(deviceId: String): Result<Unit>
    suspend fun password(password: String): Result<Unit>
    suspend fun changePassword(oldPassword: String, newPassword: String): Result<Unit>
    suspend fun storageInfo(): Result<StorageInfo>
}

interface UserBadgeGateway {
    suspend fun badges(userId: Long): Result<List<UserBadgeInfo>>
    suspend fun setPrimary(badgeId: Int): Result<UserBadgeInfo?>
}

interface UserSettingsGateway {
    suspend fun notificationsEnabled(): Result<Boolean>
    suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit>
    suspend fun privacySettings(): Result<barkfluff.users.UsersApiOuterClass.PrivacySettings>
    suspend fun updatePrivacySettings(settings: barkfluff.users.UsersApiOuterClass.PrivacySettings): Result<Unit>
    suspend fun setChatMuted(chatId: String, muted: Boolean, mutedUntilEpochSeconds: Long? = null): Result<Unit>
    suspend fun mutedChats(): Result<Set<String>>
    suspend fun personalization(): Result<List<String>>
    suspend fun updatePersonalizationBackgrounds(fileIds: List<String>): Result<Unit>
    suspend fun syncedChatBackgrounds(): Result<SyncedChatBackgroundSettings>
    suspend fun setGlobalChatBackground(fileId: String): Result<Unit>
    suspend fun setChatBackground(chatId: String, fileId: String): Result<Unit>
}

interface UserDirectoryGateway {
    suspend fun search(query: String, offset: Int = 0, size: Int = 50): Result<List<UserProfile>>
    suspend fun addRecentProfile(userId: Long): Result<Unit>
    suspend fun getRecentProfiles(limit: Int = 20): Result<List<UserProfile>>
    suspend fun removeRecentProfile(userId: Long): Result<Unit>
    suspend fun clearRecentProfiles(): Result<Unit>
    suspend fun checkEmail(email: String): Result<Boolean>
    suspend fun checkUsername(username: String): Result<Boolean>
    suspend fun personChatId(userId: Long): Result<String>
    suspend fun personChatId(userUuid: String): Result<String>
    suspend fun resolveFederatedUser(fid: String): Result<FederatedUserProfile?>
    suspend fun peerDevices(userId: Long): Result<List<barkfluff.users.UsersApiOuterClass.PeerDeviceInfo>>
}

interface PresenceGateway {
    suspend fun status(userIds: List<Long>): Result<List<UserPresence>>
}

interface ChatDirectoryGateway {
    suspend fun chats(offset: Int = 0, size: Int = 50): Result<ChatPage>
    suspend fun chat(chatId: String): Result<ChatSummary>
    suspend fun members(chatId: String): Result<List<ChatMember>>
    suspend fun addMember(chatId: String, userId: Long): Result<Unit>
    suspend fun removeMember(chatId: String, userId: Long): Result<Unit>
    suspend fun createGroup(userIds: List<Long>, title: String, pictureFileId: String? = null): Result<ChatSummary>
    suspend fun updateGroup(chatId: String, title: String? = null, pictureFileId: String? = null): Result<ChatSummary>

    // Состояние чата в списке видно только вызывающему пользователю. Ноды без RPC дают
    // ChatListActionUnsupportedException. Реализации по умолчанию не нужны рабочему коду.
    suspend fun setArchived(chatId: String, archived: Boolean): Result<Unit> =
        Result.failure(ChatListActionUnsupportedException())
    suspend fun setPinned(chatId: String, pinned: Boolean): Result<Unit> =
        Result.failure(ChatListActionUnsupportedException())
    suspend fun setMarkedUnread(chatId: String, markedUnread: Boolean): Result<Unit> =
        Result.failure(ChatListActionUnsupportedException())
    /** DeleteChat для личных и приватных чатов. */
    suspend fun deleteChat(chatId: String, deleteForEveryone: Boolean): Result<Unit> =
        Result.failure(ChatListActionUnsupportedException())
    /** LeaveChat для групповых чатов. */
    suspend fun leaveChat(chatId: String): Result<Unit> =
        Result.failure(ChatListActionUnsupportedException())
}

interface MessageSearchGateway {
    suspend fun search(query: com.barkfluff.client.domain.model.MessageSearchQuery): Result<com.barkfluff.client.domain.model.MessageSearchPage>
}

interface MessageGateway {
    suspend fun loadMessages(
        chatId: String,
        fromMessageId: Long = 0L,
        offsetBefore: Int = 0,
        offsetAfter: Int = 0,
        count: Int = 30,
    ): Result<List<Shared.Message>>

    suspend fun sendMessage(
        chatId: String,
        text: String,
        fileIds: List<String> = emptyList(),
        replyToMessageId: Long = 0L,
        forwardedMessageIds: List<Long> = emptyList(),
        clientOperationId: String? = null,
        replyQuote: Shared.ReplyQuote? = null,
    ): Result<Shared.Message>

    suspend fun sendFirstFederatedMessage(
        userUuid: String,
        text: String,
        clientOperationId: String,
    ): Result<FederatedSendReceipt>

    suspend fun editMessage(messageId: Long, text: String, fileIds: List<String> = emptyList()): Result<Shared.Message>
    suspend fun deleteMessage(messageId: Long): Result<Unit>
    suspend fun markAsRead(messageIds: List<Long>): Result<Unit>
    suspend fun markChatAsReadUpTo(chatId: String, upToMessageId: Long): Result<Boolean>
    suspend fun chatInfo(chatId: String): Result<ChatInfo>
    suspend fun pinnedMessages(chatId: String, offset: Int = 0, size: Int = 50): Result<PinnedMessagePage>
    suspend fun pinMessage(chatId: String, messageId: Long): Result<Shared.PinnedMessageInfo>
    suspend fun unpinMessage(chatId: String, messageId: Long): Result<Unit>
    suspend fun unpinAllMessages(chatId: String): Result<Int>
    suspend fun attachments(
        chatId: String,
        type: Shared.MessageAttachmentType = Shared.MessageAttachmentType.MESSAGE_ATTACHMENT_TYPE_UNKNOWN,
        pageSize: Int = 100,
        fileNameQuery: String = "",
    ): Result<List<barkfluff.messages.MessagesApiOuterClass.ChatAttachmentInfo>>
}

interface ChatFolderGateway {
    suspend fun folders(): Result<List<ChatFolder>>
    suspend fun create(name: String, icon: String, iconKey: String = ""): Result<ChatFolder>
    suspend fun update(
        folderId: String,
        name: String,
        icon: String,
        chatIds: List<String>,
        iconKey: String? = null,
    ): Result<ChatFolder>
    suspend fun delete(folderId: String): Result<Unit>
    suspend fun addChat(folderId: String, chatId: String): Result<ChatFolder>
    suspend fun removeChat(folderId: String, chatId: String): Result<ChatFolder>
    suspend fun reorder(orders: List<Pair<String, Int>>): Result<Unit>
}

interface FileMediaGateway {
    suspend fun downloadUrl(fileId: String, originServer: String = ""): Result<String>
    suspend fun uploadUrl(fileType: barkfluff.files.FilesApiOuterClass.UploadFileType): Result<MediaUpload>
    suspend fun upload(bytes: ByteArray, fileType: barkfluff.files.FilesApiOuterClass.UploadFileType): Result<String>
    suspend fun upload(file: File, fileType: barkfluff.files.FilesApiOuterClass.UploadFileType): Result<String>
    suspend fun download(fileId: String, originServer: String = "", onProgress: (Int) -> Unit = {}): File?
    suspend fun downloadAuto(fileId: String, maxBytes: Long, onProgress: (Int) -> Unit = {}): File?
}

interface StickerGateway {
    /** Добавленные пользователем наборы со стикерами, недавно добавленные первыми. */
    suspend fun myPacks(): Result<List<barkfluff.files.FilesApiOuterClass.StickerPackContent>>
    suspend fun packById(packId: String): Result<barkfluff.files.FilesApiOuterClass.GetStickerPackResponse>
    suspend fun packByFile(fileId: String): Result<barkfluff.files.FilesApiOuterClass.GetStickerPackResponse>
    suspend fun packByShortName(shortName: String): Result<barkfluff.files.FilesApiOuterClass.GetStickerPackResponse>
    suspend fun addPack(packId: String): Result<Unit>
    suspend fun removePack(packId: String): Result<Unit>
}

interface RealtimeGateway {
    val newMessages: Flow<UpdatesApiOuterClass.NewMessageEvent>
    val messagesRead: Flow<UpdatesApiOuterClass.MessageReadEvent>
    val messageEdited: Flow<UpdatesApiOuterClass.MessageEditedEvent>
    val messageDeleted: Flow<UpdatesApiOuterClass.MessageDeletedEvent>
    val messagePinned: Flow<UpdatesApiOuterClass.MessagePinnedEvent>
    val messageUnpinned: Flow<UpdatesApiOuterClass.MessageUnpinnedEvent>
    val allMessagesUnpinned: Flow<UpdatesApiOuterClass.AllMessagesUnpinnedEvent>
    val onlineStatuses: Flow<OnlinerApiOuterClass.UserOnlineStatus>
    val typingEvents: Flow<OnlinerApiOuterClass.TypingEvent>
    fun resume()
    fun pause()
    fun shutdown()
    fun changeOnlineSubscription(userIds: List<Long>)
    fun changeTypingSubscription(chatIds: List<String>)
    fun sendTypingStatus(chatId: String, typing: Boolean)
}

interface CallGateway {
    suspend fun listHistory(
        filter: CallsApiOuterClass.CallHistoryFilter,
        limit: Int = 50,
    ): Result<CallsApiOuterClass.ListCallHistoryResponse>

    suspend fun initiateDirect(
        calleeUserId: Long,
        mediaType: CallsApiOuterClass.CallMediaType,
    ): Result<CallsApiOuterClass.InitiateCallResponse>

    suspend fun initiateGroup(
        chatId: String,
        mediaType: CallsApiOuterClass.CallMediaType,
    ): Result<CallsApiOuterClass.InitiateCallResponse>

    suspend fun end(callId: String): Result<Unit>
    suspend fun reject(callId: String): Result<Unit>
    suspend fun accept(callId: String): Result<CallsApiOuterClass.AcceptCallResponse>
    suspend fun join(callId: String): Result<CallsApiOuterClass.JoinCallResponse>
    suspend fun setAudioQuality(
        callId: String,
        quality: CallsApiOuterClass.CallAudioQuality,
    ): Result<Unit>
}

interface FastAuthGateway {
    suspend fun scan(fastAuthId: String): Result<FastAuthApiOuterClass.ScanFastAuthResponse>
    suspend fun accept(fastAuthId: String, confirmationCode: String): Result<Unit>
    suspend fun reject(fastAuthId: String, confirmationCode: String): Result<Unit>
}

interface PrivateChatGateway {
    suspend fun send(chatId: String, plaintext: String): Result<Unit>
}

interface SecretChatGateway {
    suspend fun send(chatId: String, plaintext: String): Result<Unit>
}

interface PrekeyGateway {
    suspend fun register(request: UsersApiOuterClass.RegisterPrekeyBundleRequest): Result<Unit>

    suspend fun replenish(request: UsersApiOuterClass.ReplenishOneTimePrekeysRequest):
        Result<UsersApiOuterClass.ReplenishOneTimePrekeysResponse>

    suspend fun rotate(request: UsersApiOuterClass.RotateSignedPrekeyRequest): Result<Unit>

    suspend fun ownStatus(): Result<UsersApiOuterClass.GetOwnPrekeyStatusResponse>
}

/** Common fake-friendly token dependency for workers and gateways. */
interface TokenAwareGateway {
    val tokenCoordinator: TokenCoordinator
}
