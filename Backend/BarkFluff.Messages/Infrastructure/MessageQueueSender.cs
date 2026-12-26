namespace BarkFluff.Messages.Infrastructure;

using Domain;

using Google.Protobuf;

using Mapping;

using MassTransit;

using Persistence.Services;
using Proto.Files;

using Shared.Queue.Federation;
using Shared.Queue.Messages;

public class MessageQueueSender
{
    private readonly IPublishEndpoint _publishEndpoint;
    private readonly bool _reliablePushEnabled;
    private readonly bool _notificationOutboxEnabled;

    public MessageQueueSender(
        IPublishEndpoint publishEndpoint,
        Microsoft.Extensions.Configuration.IConfiguration? configuration = null)
    {
        _publishEndpoint = publishEndpoint;
        _notificationOutboxEnabled = configuration?.GetValue<bool>("Messages:NotificationOutboxEnabled") == true;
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

    public Task SaveEditedAsync(MessagesStorage storage, Message message, List<long> chatMembers,
        Dictionary<string, UploadFileInfo>? filesInfoMap, CancellationToken cancellationToken,
        List<FederatedParticipant>? remoteParticipants = null,
        List<FederatedFileRefInfo>? federatedAttachments = null, Guid eventId = default) =>
        SaveChangeAsync(storage, MessageOutboxEventKind.MessageEdited, message.Id, eventId,
            id => new MessageEditedEvent
            {
                EventId = id,
                ChatId = message.ChatId,
                ChatMembers = chatMembers,
                Message = (filesInfoMap is null ? message.ToGrpc() : message.ToGrpc(filesInfoMap)).ToByteArray(),
                IsFederated = message.FederatedId.HasValue,
                FederatedId = message.FederatedId,
                SenderUuid = message.SenderUuid,
                RemoteParticipants = remoteParticipants ?? [],
                LastChangeAt = message.FederatedId.HasValue ? message.LastChangeAt : null,
                FederatedAttachments = federatedAttachments
            }, cancellationToken);

    public Task SaveDeletedAsync(MessagesStorage storage, Message message, List<long> chatMembers,
        CancellationToken cancellationToken, List<FederatedParticipant>? remoteParticipants = null,
        Guid eventId = default) =>
        SaveChangeAsync(storage, MessageOutboxEventKind.MessageDeleted, message.Id, eventId,
            id => new MessageDeletedEvent
            {
                EventId = id,
                HistoryRevision = message.HistoryRevision,
                ChatId = message.ChatId,
                ChatMembers = chatMembers,
                MessageId = message.Id,
                IsFederated = message.FederatedId.HasValue,
                FederatedId = message.FederatedId,
                RemoteParticipants = remoteParticipants ?? [],
                LastChangeAt = message.FederatedId.HasValue ? message.LastChangeAt : null
            }, cancellationToken);

    public Task SaveChatHiddenAsync(MessagesStorage storage, Guid chatId, List<long> chatMembers,
        bool contentWiped, DateTime hiddenAt, CancellationToken cancellationToken) =>
        SaveChangeAsync(storage, MessageOutboxEventKind.ChatHidden, 0, Guid.Empty,
            _ => new ChatHiddenEvent
            {
                ChatId = chatId, ChatMembers = chatMembers, ContentWiped = contentWiped, HiddenAt = hiddenAt
            }, cancellationToken);

    private async Task SaveChangeAsync<T>(MessagesStorage storage, MessageOutboxEventKind kind, long messageId,
        Guid eventId, Func<Guid, T> create, CancellationToken cancellationToken) where T : class
    {
        if (eventId == Guid.Empty) eventId = Guid.NewGuid();
        if (_notificationOutboxEnabled)
        {
            await storage.SaveWithNotificationAsync(kind, messageId, eventId, () => create(eventId), cancellationToken);
            return;
        }

        await storage.SaveChangesAsync(cancellationToken);
        // The write is committed. A cancelled client RPC must not interrupt publication.
        using var publishTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        await _publishEndpoint.Publish(create(eventId), publishTimeout.Token);
    }

    public Task PublishOutbox<T>(T message, Guid eventId, CancellationToken cancellationToken) where T : class =>
        _publishEndpoint.Publish(message, publishContext => publishContext.MessageId = eventId, cancellationToken);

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
}
