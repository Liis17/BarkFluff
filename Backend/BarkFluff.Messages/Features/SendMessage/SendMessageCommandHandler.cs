using BarkFluff.GrpcServer.Metrics;
using BarkFluff.GrpcServer.XAuth;
using BarkFluff.Messages.Features.SessionActivity;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Mapping;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;

using MediatR;

using Message = BarkFluff.Messages.Domain.Message;
using MessageContent = BarkFluff.Messages.Domain.MessageContent;
using MessageContentType = BarkFluff.Messages.Domain.MessageContentType;

namespace BarkFluff.Messages.Features.SendMessage;

using Infrastructure;

public class SendMessageCommandHandler : IRequestHandler<SendMessageCommand, SendMessageResponse>
{
    private const int MaxTextLength = 4096;
    private const int MaxAttachmentsPerMessage = 10;
    private const int MaxForwardedMessages = 20;

    private readonly ISessionActivity? _activity;
    private readonly UserContext _userContext;
    private readonly MessagesStorage _messagesStorage;
    private readonly MessageQueueSender _messageQueueSender;
    private readonly IConfiguration _configuration;
    private readonly MetricsCollector _metrics;
    private readonly ReplyPreviewResolver _replyPreviewResolver;
    private readonly ILogger<SendMessageCommandHandler> _logger;
    private readonly SendMessageChatResolver _chatResolver;
    private readonly SendMessageContentPreparer _contentPreparer;

    public SendMessageCommandHandler(ChatsStorage chatsStorage, UsersServerApi.UsersServerApiClient usersServerApiClient,
        UserContext userContext, FilesServerApi.FilesServerApiClient filesServerApiClient, ChatCache chatCache, MessagesStorage messagesStorage,
        MessageQueueSender messageQueueSender, IConfiguration configuration, MetricsCollector metrics,
        ReplyPreviewResolver replyPreviewResolver, UserAccountStatusCache userAccountStatusCache,
        ILogger<SendMessageCommandHandler> logger,
        ISessionActivity? activity = null)
    {
        _replyPreviewResolver = replyPreviewResolver;
        _userContext = userContext;
        _activity = activity;
        _messagesStorage = messagesStorage;
        _messageQueueSender = messageQueueSender;
        _configuration = configuration;
        _metrics = metrics;
        _logger = logger;
        _chatResolver = new SendMessageChatResolver(
            chatsStorage,
            usersServerApiClient,
            userAccountStatusCache,
            chatCache,
            metrics,
            logger);
        _contentPreparer = new SendMessageContentPreparer(
            messagesStorage,
            chatsStorage,
            usersServerApiClient,
            filesServerApiClient,
            logger);
    }

    public async Task<SendMessageResponse> Handle(SendMessageCommand request, CancellationToken cancellationToken)
    {
        // Серверный путь (SendMessageServer от сервиса Bots) передаёт отправителя явно, клиентский — из токена.
        var senderId = request.SenderId ?? _userContext.UserId;
        var requestedTarget = (ChatId: request.ChatId, UserId: request.UserId, UserUuid: request.UserUuid);

        if (request.ClientOperationId is { } clientOperationId)
        {
            var existing = await _messagesStorage.GetByClientOperationIdAsync(
                senderId,
                clientOperationId,
                cancellationToken);
            if (existing is not null)
            {
                await _chatResolver.EnsureOperationTargetMatchesAsync(
                    existing,
                    senderId,
                    requestedTarget.ChatId,
                    requestedTarget.UserId,
                    requestedTarget.UserUuid,
                    cancellationToken);
                return new SendMessageResponse
                {
                    Message = existing.ToGrpc(),
                    ChatId = existing.ChatId.ToString(),
                };
            }
        }

        _logger.LogInformation(
            "Начало отправки сообщения от пользователя {UserId} в чат {ChatId} или пользователю {TargetUserId}",
            senderId,
            request.ChatId,
            request.UserId
        );

        // Ответ содержимым не является: reply без текста и вложений — пустое сообщение.
        // Пересылка содержимым является, поэтому учитывается наравне с текстом и файлами.
        if (request.Message is null ||
            request.Message.Text is null &&
            request.Message.FileIds is null &&
            request.Message.ForwardedMessageIds is null)
        {
            _logger.LogWarning(
                "Попытка отправки пустого сообщения от пользователя {UserId}",
                senderId
            );
            throw new MessageNotContainContextException();
        }

        if (request.Message.ForwardedMessageIds is { Count: > MaxForwardedMessages } forwardedIds)
        {
            _logger.LogWarning(
                "Сообщение от пользователя {UserId} пересылает {ForwardCount} сообщений (лимит: {MaxForwarded})",
                senderId,
                forwardedIds.Count,
                MaxForwardedMessages
            );
            throw new TooManyForwardedMessagesException();
        }

        if (request.Message.Text is { Length: > MaxTextLength })
        {
            _logger.LogWarning(
                "Текст сообщения от пользователя {UserId} превышает лимит {MaxTextLength} символов: {ActualLength}",
                senderId,
                MaxTextLength,
                request.Message.Text.Length
            );
            throw new MessageTextTooLongException();
        }

        ReplyQuoteMatcher.EnsureValid(request.Message.ReplyQuote, request.Message.ReplyToMessageId);

        if (request.Message.FileIds is { } fileIds && fileIds.Count > MaxAttachmentsPerMessage)
        {
            _logger.LogWarning(
                "Сообщение от пользователя {UserId} содержит {AttachmentCount} вложений (лимит: {MaxAttachments})",
                senderId,
                fileIds.Count,
                MaxAttachmentsPerMessage
            );
            throw new TooManyAttachmentsException();
        }

        var chatContext = await _chatResolver.ResolveAsync(
            request,
            senderId,
            Guid.NewGuid(),
            cancellationToken);
        var chatId = chatContext.ChatId;
        var resolvedChat = chatContext;
        List<BarkFluff.Messages.Domain.ChatMember> members = [];

        var preparedContent = await _contentPreparer.PrepareAsync(
            request.Message!,
            chatId,
            senderId,
            cancellationToken);
        var attachments = preparedContent.Attachments;
        var filesInfoMap = preparedContent.FilesInfoMap;
        var forwardedMessageCount = preparedContent.ForwardedMessageCount;

        if (resolvedChat.PendingFederatedChat is null)
            (resolvedChat, members) = await _chatResolver.LoadMembersAsync(chatContext, senderId, cancellationToken);

        var isFederated = resolvedChat.IsFederated;
        chatId = resolvedChat.ChatId;

        var message = new Message
        {
            ChatId = chatId,
            Content = new MessageContent()
            {
                Attachments = attachments,
                Text = request.Message.Text
            },
            ReadBy = [senderId],
            SenderId = senderId,
            ClientOperationId = request.ClientOperationId,
            SentAt = DateTime.UtcNow,
            Type = MessageContentType.Generic,
            ReplyToMessageId = request.Message.ReplyToMessageId,
            ReplyQuoteText = preparedContent.ReplyQuote?.Text,
            ReplyQuoteOffset = preparedContent.ReplyQuote?.Offset
        };

        if (isFederated)
        {
            // FederatedId / SenderUuid / LastChangeAt для fed-сообщения.
            message.FederatedId = resolvedChat.FederatedId;
            message.SenderUuid = resolvedChat.SenderUuid;
        }

        _logger.LogDebug(
            "Сохранение сообщения в БД. Чат: {ChatId}, Участников: {MemberCount}",
            chatId,
            members.Count
        );

        Guid? replyToFederatedMessageId = null;
        if (isFederated && message.ReplyToMessageId is { } replyTargetId)
        {
            var replyTarget = await _messagesStorage.GetMessageById(replyTargetId, cancellationToken);
            replyToFederatedMessageId = replyTarget?.FederatedId;
        }

        Func<Message, BarkFluff.Shared.Queue.Messages.NewMessageEvent> eventFactory;
        if (isFederated)
        {
            eventFactory = savedMessage => _messageQueueSender.CreateFederatedMessageEvent(
                savedMessage,
                chatId,
                members.LocalUserIds(),
                filesInfoMap,
                resolvedChat.FederatedId,
                resolvedChat.SenderUuid,
                resolvedChat.RemoteParticipants,
                resolvedChat.IsFirstMessageInFedChat,
                resolvedChat.FedInitiatorUuid,
                resolvedChat.FedInviteeUuid,
                resolvedChat.SenderFid,
                lastChangeAt: savedMessage.LastChangeAt,
                federatedAttachments: Features.Federation.FederatedAttachmentMapper.Build(
                    savedMessage.Content?.Attachments,
                    filesInfoMap,
                    _configuration["Federation:ServerName"] ?? string.Empty),
                replyToFederatedMessageId: replyToFederatedMessageId);
        }
        else
        {
            eventFactory = savedMessage => _messageQueueSender.CreateMessageEvent(
                savedMessage,
                chatId,
                members.LocalUserIds(),
                filesInfoMap);
        }

        var createdFederatedChat = false;
        Func<CancellationToken, Task>? prepareInTransaction = null;
        if (resolvedChat.PendingFederatedChat is not null)
        {
            prepareInTransaction = async transactionCancellationToken =>
            {
                var persisted = await _chatResolver.PersistPendingFederatedChatAsync(
                    chatContext,
                    transactionCancellationToken);
                resolvedChat = persisted.Chat;
                members = persisted.Members;
                createdFederatedChat = persisted.Created;
                chatId = resolvedChat.ChatId;
                message.ChatId = chatId;
            };
        }

        var saveResult = await _messagesStorage.AddMessageWithOutboxAsync(
            message,
            eventFactory,
            cancellationToken,
            prepareInTransaction);
        message = saveResult.Message;
        chatId = message.ChatId;

        if (saveResult.Created && createdFederatedChat)
        {
            _metrics.Increment("chats_created_federated");
            _logger.LogInformation("Создан fed-чат {ChatId} между {SenderUuid} и {TargetUuid}",
                chatId, resolvedChat.SenderUuid, resolvedChat.FedInviteeUuid);
        }

        _logger.LogInformation(
            "Сообщение {MessageId} сохранено в чат {ChatId} и поставлено в outbox для {MemberCount} участников",
            message.Id,
            chatId,
            members.Count
        );

        if (!saveResult.Created)
        {
            await _chatResolver.EnsureOperationTargetMatchesAsync(
                message,
                senderId,
                requestedTarget.ChatId,
                requestedTarget.UserId,
                requestedTarget.UserUuid,
                cancellationToken);
            return new SendMessageResponse
            {
                Message = message.ToGrpc(filesInfoMap),
                ChatId = message.ChatId.ToString(),
            };
        }

        if (request.SenderId is null) _activity?.Record(_userContext);
        if (forwardedMessageCount > 0)
            _metrics.Add("messages_forwarded", forwardedMessageCount);
        _metrics.Increment("messages_sent");
        if (!string.IsNullOrEmpty(request.Message.Text))
            _metrics.Increment("messages_sent_with_text");
        if (attachments.Count > 0)
        {
            _metrics.Increment("messages_sent_with_attachments");
            _metrics.Add("attachments_total", attachments.Count);
        }
        _metrics.Set("last_message_sent_unix", DateTimeOffset.UtcNow.ToUnixTimeSeconds());

        _logger.LogInformation(
            "Сообщение {MessageId} успешно отправлено в чат {ChatId} от пользователя {UserId}",
            message.Id,
            chatId,
            senderId
        );

        // Отправитель должен увидеть свою цитату сразу, не дожидаясь перезагрузки истории.
        var replyPreviews = await _replyPreviewResolver.ResolveAsync([message], cancellationToken);

        return new SendMessageResponse
        {
            Message = message.ToGrpc(filesInfoMap, replyPreviews: replyPreviews),
            ChatId = message.ChatId.ToString(),
        };
    }

}
