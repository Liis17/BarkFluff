package com.barkfluff.client.domain.model

import barkfluff.shared.Shared
import com.barkfluff.client.data.ClientColors
import com.barkfluff.client.grpc.GrpcApiTransport
import barkfluff.messages.MessagesApiOuterClass

/** Stable domain names; gRPC generated messages stay below the gateway boundary. */
data class AuthSession(
    val accessToken: String,
    val accessTokenExpiration: Long,
    val refreshToken: String,
    val refreshTokenExpiration: Long,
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
    val filesMediaEndpoint: String = "",
)

data class UserProfile(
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
    val accountStatus: AccountStatus = AccountStatus.ACTIVE,
    val isBot: Boolean = false,
)

data class FederatedUserProfile(
    val uuid: String,
    val username: String,
    val serverName: String,
    val firstName: String,
    val lastName: String,
    val bio: String,
    val avatarUrl: String,
    val localUserId: Long = 0,
) {
    val displayName: String
        get() = "$firstName $lastName".trim().ifBlank { "@$username" }
}

data class FederatedSendReceipt(val message: Shared.Message, val chatId: String)

enum class FederatedChatStatus { UNSPECIFIED, ACTIVE, REJECTED }

data class ChatSummary(
    val id: String,
    val title: String,
    val picture: String,
    val pictureFileId: String = "",
    val picturePreviewFileId: String = "",
    val isGroupChat: Boolean,
    val lastMessage: LastMessageSummary?,
    val memberIds: List<Long>,
    val countUnread: Long,
    val firstUnreadMessageId: Long,
    val chatType: barkfluff.shared.Shared.ChatType = barkfluff.shared.Shared.ChatType.CHAT_TYPE_REGULAR,
    val lastActivityAt: Long = lastMessage?.sentAt ?: 0L,
    val privateInviteState: barkfluff.shared.Shared.PrivateChatInviteState =
        barkfluff.shared.Shared.PrivateChatInviteState.PRIVATE_CHAT_INVITE_STATE_ACCEPTED,
    val privateInviterUserId: Long = 0L,
    val hasDraft: Boolean = false,
    /** E2E handshake material used only by the private-chat controller. */
    val kdfSalt: ByteArray = byteArrayOf(),
    val passphraseVerifier: ByteArray = byteArrayOf(),
    val remotePeerUuid: String = "",
    val remotePeerServerName: String = "",
    val isFederated: Boolean = false,
    val federatedStatus: FederatedChatStatus = FederatedChatStatus.UNSPECIFIED,
    /** Состояние чата в списке текущего пользователя: видно только ему. */
    val archived: Boolean = false,
    val pinned: Boolean = false,
    val pinnedAt: Long = 0L,
    val markedUnread: Boolean = false,
    /** Уведомления чата отключены текущим пользователем (по данным сервера на момент чтения). */
    val muted: Boolean = false,
    /** До какого времени отключены уведомления, мс; 0 — не задано (навсегда, если [muted]). */
    val mutedUntil: Long = 0L,
)

data class LastMessageSummary(
    val id: Long,
    val senderId: Long,
    val text: String,
    val sentAt: Long,
    val readBy: List<Long>,
    val senderUuid: String = "",
)

data class ChatPage(val chats: List<ChatSummary>, val totalCount: Int)

data class ChatInfo(
    val chatId: String,
    val title: String,
    val pictureFileId: String,
    val isGroupChat: Boolean,
    val lastMessageId: Long,
    val firstUnreadMessageId: Long,
    val countUnread: Long,
    val memberIds: List<Long>,
    val muted: Boolean = false,
    val isFederated: Boolean = false,
    val federatedStatus: FederatedChatStatus = FederatedChatStatus.UNSPECIFIED,
    val remotePeerUuid: String = "",
    val remotePeerServerName: String = "",
)

data class ChatMember(
    val userId: Long,
    val firstName: String,
    val lastName: String,
    val userUuid: String = "",
    val serverName: String = "",
)

data class UserPresence(
    val userId: Long,
    val isOnline: Boolean,
    val lastSeenEpochMillis: Long,
)

data class ChatFolder(
    val folderId: String,
    val folderName: String,
    val folderIcon: String,
    val chatIds: List<String>,
    val sortOrder: Int,
    /** Имя векторной иконки из пака Icons/; пусто — иконка не задана или папка создана старым клиентом. */
    val folderIconKey: String = "",
)

data class MediaUpload(
    val url: String,
    val fileId: String,
)

data class PinnedMessagePage(
    val messages: List<barkfluff.shared.Shared.PinnedMessageInfo>,
    val totalCount: Int,
)

/** Mapping helpers remain in the production adapter, not in UI code. */
internal fun GrpcApiTransport.ServerInfo.toDomain() = ServerInfo(
    name = name,
    description = description,
    color = color,
    identityEndpoint = identityEndpoint,
    usersEndpoint = usersEndpoint,
    filesEndpoint = filesEndpoint,
    messagesEndpoint = messagesEndpoint,
    updatesEndpoint = updatesEndpoint,
    onlinerEndpoint = onlinerEndpoint,
    fastAuthEndpoint = fastAuthEndpoint,
    callsEndpoint = callsEndpoint,
    livekitUrl = livekitUrl,
    filesMediaEndpoint = filesMediaEndpoint,
)

internal fun GrpcApiTransport.UserData.toDomain() = UserProfile(
    userId = userId,
    username = username,
    firstName = firstName,
    lastName = lastName,
    bio = bio,
    profilePictureUrl = profilePictureUrl,
    profilePicturePreviewUrl = profilePicturePreviewUrl,
    profilePictureFileId = profilePictureFileId,
    profilePicturePreviewFileId = profilePicturePreviewFileId,
    profilePosterFileId = profilePosterFileId,
    registrationDate = registrationDate,
    accountStatus = accountStatus.toDomain(),
    isBot = isBot,
)

internal fun GrpcApiTransport.ChatData.toDomain() = ChatSummary(
    id = id,
    title = title,
    picture = picture,
    pictureFileId = pictureFileId,
    picturePreviewFileId = picturePreviewFileId,
    isGroupChat = isGroupChat,
    lastMessage = lastMessage?.let {
        LastMessageSummary(it.id, it.senderId, it.text, it.sentAt, it.readBy, it.senderUuid)
    },
    memberIds = memberIds,
    countUnread = countUnread,
    firstUnreadMessageId = firstUnreadMessageId,
    chatType = chatType,
    lastActivityAt = lastActivityAt,
    privateInviteState = privateInviteState,
    privateInviterUserId = privateInviterUserId,
    hasDraft = hasDraft,
    remotePeerUuid = remotePeerUuid,
    remotePeerServerName = remotePeerServerName,
    isFederated = isFederated,
    federatedStatus = federatedStatus.toFederatedChatStatus(),
    archived = archived,
    pinned = pinned,
    pinnedAt = pinnedAt,
    markedUnread = markedUnread,
    muted = muted,
    mutedUntil = mutedUntil,
)

internal fun GrpcApiTransport.ChatFolder.toDomain() = ChatFolder(
    folderId = folderId,
    folderName = folderName,
    folderIcon = folderIcon,
    chatIds = chatIds,
    sortOrder = sortOrder,
    folderIconKey = folderIconKey,
)

private fun com.google.protobuf.Timestamp.toEpochMillis(): Long = seconds * 1000L + nanos / 1_000_000L

internal fun MessagesApiOuterClass.Chat.toDomain() = ChatSummary(
    id = id,
    title = title,
    picture = picture,
    pictureFileId = "",
    picturePreviewFileId = "",
    isGroupChat = isGroupChat,
    lastMessage = if (hasLastMessage()) {
        lastMessage.let { message ->
            LastMessageSummary(
                id = message.id,
                senderId = message.senderId,
                text = message.content?.text.orEmpty(),
                sentAt = message.sentAt.seconds * 1000,
                readBy = message.readByList,
                senderUuid = message.senderUuid,
            )
        }
    } else null,
    memberIds = membersList.map { it.userId }.filter { it > 0L },
    countUnread = countUnread,
    firstUnreadMessageId = firstUnreadMessageId,
    chatType = chatType,
    lastActivityAt = lastActivityAt.seconds * 1000,
    privateInviteState = privateInviteState,
    privateInviterUserId = privateInviterUserId,
    hasDraft = hasDraft,
    kdfSalt = kdfSalt.toByteArray(),
    passphraseVerifier = passphraseVerifier.toByteArray(),
    remotePeerUuid = membersList.firstOrNull { it.userId <= 0L && it.userUuid.isNotBlank() }?.userUuid.orEmpty(),
    remotePeerServerName = membersList.firstOrNull { it.userId <= 0L && it.userUuid.isNotBlank() }?.serverName.orEmpty(),
    isFederated = isFederated,
    federatedStatus = federatedStatus.number.toFederatedChatStatus(),
    archived = archived,
    pinned = pinned,
    pinnedAt = if (pinned) pinnedAt.toEpochMillis() else 0L,
    markedUnread = markedUnread,
    muted = muted,
    mutedUntil = if (muted && hasMutedUntil()) mutedUntil.toEpochMillis() else 0L,
)

internal fun Int.toFederatedChatStatus(): FederatedChatStatus = when (this) {
    1 -> FederatedChatStatus.ACTIVE
    2 -> FederatedChatStatus.REJECTED
    else -> FederatedChatStatus.UNSPECIFIED
}
