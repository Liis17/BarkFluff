namespace BarkFluff.Messages.Infrastructure;

using Domain;

using Google.Protobuf;

using Mapping;

using MassTransit;

using Proto.Files;

using Shared.Queue.Federation;
using Shared.Queue.Messages;

public class MessageQueueSender
{
    private readonly IPublishEndpoint _publishEndpoint;
    private readonly bool _reliablePushEnabled;

    public MessageQueueSender(
        IPublishEndpoint publishEndpoint,
        Microsoft.Extensions.Configuration.IConfiguration? configuration = null)
    {
        _publishEndpoint = publishEndpoint;
        _reliablePushEnabled = bool.TryParse(configuration?["Messages:ReliablePushEnabled"], out var enabled) && enabled;
    }

    public async Task SendMessage(Message message, Guid chatId, List<long> chatMembers, Dictionary<string, UploadFileInfo>? filesInfoMap = null)
    {
        await _publishEndpoint.Publish(CreateMessageEvent(message, chatId, chatMembers, filesInfoMap));
    }

    public NewMessageEvent CreateMessageEvent(
        Message message,
        Guid chatId,
        List<long> chatMembers,
        Dictionary<string, UploadFileInfo>? filesInfoMap = null)
    {
        return new NewMessageEvent
        {
            EventId = Guid.NewGuid(),
            PushDeliveryVersion = _reliablePushEnabled ? 1 : 0,
            LocalOriginAt = DateTimeOffset.UtcNow,
            ChatId = chatId,
            ChatMembers = chatMembers,
            Message = message.ToGrpc(filesInfoMap).ToByteArray()
        };
    }

    /// <summary>
    /// Публикация импортированного fed-сообщения (этап 2.3). Заполняет федеративные поля:
    /// Updates/CloudMessaging стримят/пушат только локальным получателям, на удалённую ноду сообщение
    /// не пересылается (оно пришло оттуда). SenderDisplayName/FID — этап 2.8.
    /// </summary>
    public async Task SendImportedMessage(
        Message message,
        Guid chatId,
        List<long> localChatMembers,
        Guid senderUuid,
        string senderUsername,
        string senderServerName,
        string ownServerName,
        DateTimeOffset? lastChangeAt = null)
    {
        var newMessageEvent = new NewMessageEvent
        {
            EventId = Guid.NewGuid(),
            PushDeliveryVersion = _reliablePushEnabled ? 1 : 0,
            LocalOriginAt = DateTimeOffset.UtcNow,
            ChatId = chatId,
            ChatMembers = localChatMembers,
            Message = message.ToGrpc().ToByteArray(),
            IsFederated = true,
            SenderUuid = senderUuid,
            SenderFid = $"@{senderUsername}:{senderServerName}",
            // RemoteParticipants для импортированного сообщения не нужен (отправлять никуда не надо),
            // но без них консюмер Federation просто не войдёт вpublish-ветку — что и требуется.
            RemoteParticipants = new List<FederatedParticipant>(),
            LastChangeAt = lastChangeAt,
        };

        await _publishEndpoint.Publish(newMessageEvent);
    }

    /// <summary>
    /// Публикация исходящего fed-сообщения (этап 2.3): локальная рассылка + федеративные поля
    /// для консюмера Federation (→ outbox → нода-партнёр).
    /// </summary>
    public async Task SendFederatedMessage(
        Message message,
        Guid chatId,
        List<long> localChatMembers,
        Dictionary<string, UploadFileInfo>? filesInfoMap,
        Guid federatedId,
        Guid senderUuid,
        List<FederatedParticipant> remoteParticipants,
        bool isFirstMessageInChat,
        Guid? initiatorUuid,
        Guid? inviteeUuid,
        string? senderFid,
        DateTimeOffset? lastChangeAt = null,
        List<FederatedFileRefInfo>? federatedAttachments = null,
        Guid? replyToFederatedMessageId = null)
    {
        await _publishEndpoint.Publish(CreateFederatedMessageEvent(
            message, chatId, localChatMembers, filesInfoMap, federatedId, senderUuid,
            remoteParticipants, isFirstMessageInChat, initiatorUuid, inviteeUuid,
            senderFid, lastChangeAt, federatedAttachments, replyToFederatedMessageId));
    }

    public NewMessageEvent CreateFederatedMessageEvent(
        Message message,
        Guid chatId,
        List<long> localChatMembers,
        Dictionary<string, UploadFileInfo>? filesInfoMap,
        Guid federatedId,
        Guid senderUuid,
        List<FederatedParticipant> remoteParticipants,
        bool isFirstMessageInChat,
        Guid? initiatorUuid,
        Guid? inviteeUuid,
        string? senderFid,
        DateTimeOffset? lastChangeAt = null,
        List<FederatedFileRefInfo>? federatedAttachments = null,
        Guid? replyToFederatedMessageId = null)
    {
        return new NewMessageEvent
        {
            EventId = Guid.NewGuid(),
            PushDeliveryVersion = _reliablePushEnabled ? 1 : 0,
            LocalOriginAt = DateTimeOffset.UtcNow,
            ReplyToFederatedMessageId = replyToFederatedMessageId,
            ChatId = chatId,
            ChatMembers = localChatMembers,
            Message = message.ToGrpc(filesInfoMap).ToByteArray(),
            IsFederated = true,
            FederatedId = federatedId,
            SenderUuid = senderUuid,
            RemoteParticipants = remoteParticipants,
            IsFirstMessageInChat = isFirstMessageInChat,
            InitiatorUuid = initiatorUuid,
            InviteeUuid = inviteeUuid,
            SenderFid = senderFid,
            LastChangeAt = lastChangeAt,
            // Снапшот метаданных вложений (этап 3.1) — байты остаются у нас.
            FederatedAttachments = federatedAttachments,
        };
    }

    public Task PublishOutbox(NewMessageEvent message, CancellationToken cancellationToken)
    {
        return _publishEndpoint.Publish(message, publishContext => publishContext.MessageId = message.EventId,
            cancellationToken);
    }

    public Task PublishReadOutbox(MessageReadEvent message, Guid eventId, CancellationToken cancellationToken)
    {
        return _publishEndpoint.Publish(message, publishContext => publishContext.MessageId = eventId,
            cancellationToken);
    }

    /// <summary>
    /// Публикация правки (этап 2.4). Федеративные поля заполняются как для исходящего пути (локальная
    /// правка в fed-чате → remoteParticipants непустой, консюмер Federation положит в outbox), так и для
    /// входящего apply-пути (правка пришла с другой ноды → remoteParticipants=[] осознанно пусто,
    /// консюмер Federation её пропустит — переотправлять её обратно не нужно).
    /// </summary>
    public async Task SendEdited(
        Message message,
        Guid chatId,
        List<long> chatMembers,
        Dictionary<string, UploadFileInfo>? filesInfoMap = null,
        bool isFederated = false,
        Guid? federatedId = null,
        Guid? senderUuid = null,
        List<FederatedParticipant>? remoteParticipants = null,
        DateTimeOffset? lastChangeAt = null,
        List<FederatedFileRefInfo>? federatedAttachments = null)
    {
        var editedEvent = new MessageEditedEvent()
        {
            ChatId = chatId,
            ChatMembers = chatMembers,
            Message = message.ToGrpc(filesInfoMap).ToByteArray(),
            IsFederated = isFederated,
            FederatedId = federatedId,
            SenderUuid = senderUuid,
            RemoteParticipants = remoteParticipants ?? new List<FederatedParticipant>(),
            LastChangeAt = lastChangeAt,
            // При правке список пересоздаётся целиком (docs/rearch/05-chat-replication.md).
            FederatedAttachments = federatedAttachments,
        };

        await _publishEndpoint.Publish(editedEvent);
    }

    /// <summary>Публикация удаления (этап 2.4) — см. SendEdited про исходящий/входящий путь.</summary>
    public async Task SendDeleted(
        Guid chatId,
        long messageId,
        List<long> chatMembers,
        bool isFederated = false,
        Guid? federatedId = null,
        List<FederatedParticipant>? remoteParticipants = null,
        DateTimeOffset? lastChangeAt = null)
    {
        var deletedEvent = new MessageDeletedEvent()
        {
            ChatId = chatId,
            ChatMembers = chatMembers,
            MessageId = messageId,
            IsFederated = isFederated,
            FederatedId = federatedId,
            RemoteParticipants = remoteParticipants ?? new List<FederatedParticipant>(),
            LastChangeAt = lastChangeAt,
        };

        await _publishEndpoint.Publish(deletedEvent);
    }

    public async Task SendPinned(Guid chatId, long messageId, long pinnerUserId, DateTime pinnedAt, List<long> chatMembers)
    {
        var pinnedEvent = new MessagePinnedEvent()
        {
            ChatId = chatId,
            ChatMembers = chatMembers,
            MessageId = messageId,
            PinnerUserId = pinnerUserId,
            PinnedAt = pinnedAt
        };

        await _publishEndpoint.Publish(pinnedEvent);
    }

    public async Task SendUnpinned(Guid chatId, long messageId, List<long> chatMembers)
    {
        var unpinnedEvent = new MessageUnpinnedEvent()
        {
            ChatId = chatId,
            ChatMembers = chatMembers,
            MessageId = messageId
        };

        await _publishEndpoint.Publish(unpinnedEvent);
    }

    public async Task SendAllUnpinned(Guid chatId, List<long> chatMembers)
    {
        var allUnpinnedEvent = new AllMessagesUnpinnedEvent()
        {
            ChatId = chatId,
            ChatMembers = chatMembers
        };

        await _publishEndpoint.Publish(allUnpinnedEvent);
    }

    /// <summary>DeleteChat: скрытие чата у одного или обоих участников (см. ChatHiddenEvent).</summary>
    public async Task SendChatHidden(Guid chatId, List<long> chatMembers, bool contentWiped)
    {
        var hiddenEvent = new ChatHiddenEvent
        {
            ChatId = chatId,
            ChatMembers = chatMembers,
            ContentWiped = contentWiped
        };

        await _publishEndpoint.Publish(hiddenEvent);
    }

    /// <summary>Архив, закрепление или отметка «непрочитанный» чата для одного пользователя (см. ChatListStateChangedEvent).</summary>
    public async Task SendChatListStateChanged(
        long userId,
        Guid chatId,
        bool archived,
        DateTime? pinnedAt,
        bool markedUnread)
    {
        await _publishEndpoint.Publish(new ChatListStateChangedEvent
        {
            UserId = userId,
            ChatId = chatId,
            Archived = archived,
            Pinned = pinnedAt is not null,
            PinnedAt = pinnedAt,
            MarkedUnread = markedUnread
        });
    }
}
