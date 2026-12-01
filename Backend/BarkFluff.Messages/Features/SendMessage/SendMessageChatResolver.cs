using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Features.Shared;
using BarkFluff.Messages.Infrastructure;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;
using BarkFluff.Shared.Queue.Federation;
using Grpc.Core;
using Microsoft.Extensions.Logging;

namespace BarkFluff.Messages.Features.SendMessage;

internal sealed class SendMessageChatResolver(
    ChatsStorage chatsStorage,
    UsersServerApi.UsersServerApiClient usersServerApiClient,
    UserAccountStatusCache userAccountStatusCache,
    ChatCache chatCache,
    MetricsCollector metrics,
    ILogger<SendMessageCommandHandler> logger)
{
    public async Task<ResolvedSendMessageChat> ResolveAsync(
        SendMessageCommand request,
        long senderId,
        Guid federatedId,
        CancellationToken cancellationToken)
    {
        Guid? chatId = request.ChatId;
        var isFederated = false;
        var senderUuid = Guid.Empty;
        List<FederatedParticipant> remoteParticipants = new();
        var isFirstMessageInFedChat = false;
        Guid? fedInitiatorUuid = null;
        Guid? fedInviteeUuid = null;
        string? senderFid = null;
        FederatedChatCreation? pendingFederatedChat = null;

        if (chatId is null && request.UserId is null && request.UserUuid is null)
        {
            logger.LogWarning(
                "Не указан ни ChatId, ни UserId, ни UserUuid для отправки сообщения от пользователя {UserId}",
                senderId);
            throw new SourceForSendMessageNotSetException();
        }

        // fed-ветка: отправка по UUID remote-получателя.
        if (chatId is null && request.UserUuid is not null)
        {
            var targetUuid = request.UserUuid.Value;

            // Резолв: это локальный пользователь → ordinary personal чат; remote → fed-DM.
            var byUuidResp = await usersServerApiClient.GetUsersByUuidAsync(
                new GetUsersByUuidRequest { Uuids = { targetUuid.ToString() } },
                cancellationToken: cancellationToken);
            var target = byUuidResp.Users.FirstOrDefault();
            if (target is null || !target.Found)
                throw new RemoteUserNotResolvedException();

            if (!target.IsRemote)
            {
                // Локальный получатель с известным numeric id → переиспользуем обычный путь ниже.
                request.UserId = target.UserId;
                request.UserUuid = null;
            }
            else
            {
                if (string.IsNullOrEmpty(target.ServerName))
                    throw new RemoteUserNotResolvedException();

                // Свой UUID — из Users.GetById (локальный профиль отправителя).
                var selfResp = await usersServerApiClient.GetByIdAsync(
                    new GetByIdRequest { UserId = senderId },
                    cancellationToken: cancellationToken);
                if (!Guid.TryParse(selfResp.User.Uuid, out senderUuid) || senderUuid == Guid.Empty)
                    throw new RemoteUserNotResolvedException();

                senderFid = $"@{selfResp.User.Username}:{target.ServerName}";

                var (uuidLow, uuidHigh) = Features.Federation.FederatedUuidPair.Normalize(senderUuid, targetUuid);

                var existing = await chatsStorage.FindActiveFederatedChatByUuidPairAsync(
                    uuidLow,
                    uuidHigh,
                    cancellationToken);
                if (existing is not null)
                {
                    chatId = existing.Id;
                }
                else
                {
                    chatId = Guid.NewGuid();
                    pendingFederatedChat = new FederatedChatCreation(
                        senderId,
                        senderUuid,
                        targetUuid,
                        target.ServerName,
                        uuidLow,
                        uuidHigh);
                }

                isFederated = true;
                remoteParticipants =
                [
                    new() { Uuid = targetUuid, ServerName = target.ServerName },
                ];
            }
        }

        if (chatId != null && pendingFederatedChat is null)
        {
            logger.LogDebug("Проверка доступа пользователя {UserId} к чату {ChatId}", senderId, chatId.Value);

            var chat = await chatsStorage.GetChatForUser(
                chatId.Value,
                senderId,
                cancellationToken);

            if (chat is null)
            {
                logger.LogWarning(
                    "Пользователь {UserId} не имеет доступа к чату {ChatId}",
                    senderId,
                    chatId.Value);
                throw new NoAccessToChatException();
            }

            if (chat is { Type: ChatType.Regular, IsGroupChat: false, IsFederated: false })
            {
                var peerId = chat.Members?.FirstOrDefault(member => member.UserId != senderId)?.UserId;
                if (peerId.HasValue)
                {
                    UserAccountStatusGuard.EnsureActive(await userAccountStatusCache.GetStatusAsync(
                        peerId.Value, usersServerApiClient, cancellationToken));
                }
            }

            // Fed-чат, отклонённый partner-нодой (privacy DenyFederatedDm, этап 2.5) — понятная
            // ошибка вместо тихой отправки в чат, который вторая сторона никогда не увидит.
            var federatedStatus = await chatsStorage.GetFederatedStatusAsync(
                chatId.Value,
                cancellationToken);
            if (federatedStatus == FederatedStatus.Rejected)
            {
                logger.LogWarning(
                    "Попытка отправки в отклонённый fed-чат {ChatId} пользователем {UserId}",
                    chatId.Value, senderId);
                throw new FederatedDmRejectedException();
            }
        }

        if (chatId is null)
        {
            logger.LogDebug(
                "Создание или получение личного чата между пользователями {UserId} и {TargetUserId}",
                senderId,
                request.UserId);

            // Получаем пользователя по ID
            var personRepose = await usersServerApiClient.GetByIdAsync(
                new GetByIdRequest { UserId = request.UserId!.Value },
                cancellationToken: cancellationToken);
            UserAccountStatusGuard.EnsureActive(personRepose.User.AccountStatus);

            var chatIdWithPerson = await chatsStorage.GetUserChatIdWithPerson(
                personRepose.User.Id,
                senderId,
                cancellationToken);

            if (chatIdWithPerson is null && request.SenderId is not null && !request.AllowChatCreation)
            {
                // Серверный путь (боты): чат должен уже существовать — бот не пишет первым.
                logger.LogWarning(
                    "Серверная отправка от {SenderId} пользователю {TargetUserId} отклонена: личного чата не существует",
                    senderId,
                    request.UserId);
                throw new NoAccessToChatException();
            }

            if (chatIdWithPerson is null)
            {
                logger.LogInformation(
                    "Создание нового личного чата между пользователями {UserId} и {TargetUserId}",
                    senderId,
                    personRepose.User.Id);

                var createdChat = await chatsStorage.CreatePersonChat(
                    senderId,
                    personRepose.User.Id,
                    cancellationToken);

                chatId = createdChat.Id;

                var userResponse = await usersServerApiClient.GetByIdAsync(
                    new GetByIdRequest { UserId = senderId },
                    cancellationToken: cancellationToken);

                // Кэшируем аватарочки и имена
                await chatCache.SetChatName(chatId.Value, senderId, $"{personRepose.User.FirstName} {personRepose.User.LastName}");
                await chatCache.SetChatName(chatId.Value, personRepose.User.Id, $"{userResponse.User.FirstName} {userResponse.User.LastName}");

                await chatCache.SetChatImage(chatId.Value, senderId, personRepose.User.ProfilePicture);
                await chatCache.SetChatImage(chatId.Value, personRepose.User.Id, userResponse.User.ProfilePicture);

                metrics.Increment("chats_created_person");

                logger.LogInformation(
                    "Личный чат {ChatId} создан между пользователями {UserId} и {TargetUserId}",
                    chatId.Value,
                    senderId,
                    personRepose.User.Id);
            }
            else
            {
                chatId = chatIdWithPerson;
                logger.LogDebug(
                    "Используется существующий личный чат {ChatId}",
                    chatId.Value);
            }
        }

        return new ResolvedSendMessageChat(
            chatId!.Value,
            isFederated,
            federatedId,
            senderUuid,
            remoteParticipants,
            isFirstMessageInFedChat,
            fedInitiatorUuid,
            fedInviteeUuid,
            senderFid,
            pendingFederatedChat);
    }

    public async Task<(ResolvedSendMessageChat Chat, List<ChatMember> Members, bool Created)> PersistPendingFederatedChatAsync(
        ResolvedSendMessageChat chat,
        CancellationToken cancellationToken)
    {
        var pending = chat.PendingFederatedChat
            ?? throw new InvalidOperationException("Federated chat creation is not pending.");

        var persistedChat = await chatsStorage.CreateFederatedChatAsync(
            chat.ChatId,
            pending.LocalUserId,
            pending.LocalUserUuid,
            pending.RemoteUuid,
            pending.RemoteServerName,
            pending.UuidLow,
            pending.UuidHigh,
            cancellationToken);
        var created = persistedChat.Id == chat.ChatId;
        var persistedContext = chat with
        {
            ChatId = persistedChat.Id,
            IsFirstMessageInFedChat = created,
            FedInitiatorUuid = created ? pending.LocalUserUuid : null,
            FedInviteeUuid = created ? pending.RemoteUuid : null,
            PendingFederatedChat = null,
        };
        var members = await chatsStorage.GetChatMembers(
            persistedChat.Id,
            0,
            int.MaxValue,
            cancellationToken);

        return (persistedContext, members, created);
    }

    public async Task<(ResolvedSendMessageChat Chat, List<ChatMember> Members)> LoadMembersAsync(
        ResolvedSendMessageChat chat,
        long senderId,
        CancellationToken cancellationToken)
    {
        logger.LogDebug("Получение списка участников чата {ChatId}", chat.ChatId);

        var members = await chatsStorage.GetChatMembers(
            chat.ChatId,
            0,
            int.MaxValue,
            cancellationToken);

        // Отправка последующих сообщений в уже существующий fed-DM через chat_id (docs/rearch/05,
        // «Отправка последующих сообщений»): признак федеративности берём из состава участников —
        // remote-участник (UserId=NULL, ServerName задан) есть только у fed-чатов. Ветка выше
        // (request.UserUuid) покрывает только первое сообщение/явную адресацию по uuid.
        if (!chat.IsFederated)
        {
            var remoteMembers = members.RemoteParticipants();
            if (remoteMembers.Count > 0)
            {
                var senderUuid = members.FirstOrDefault(m => m.UserId == senderId)?.UserUuid ?? Guid.Empty;

                // senderFid для этой ветки не резолвится выше (та ветка — только для нового fed-чата
                // через UserUuid) — без него удалённая нода получает пустой Sender.Username на каждое
                // сообщение после первого в чате.
                var selfResp = await usersServerApiClient.GetByIdAsync(
                    new GetByIdRequest { UserId = senderId },
                    cancellationToken: cancellationToken);
                var senderFid = $"@{selfResp.User.Username}:{remoteMembers[0].ServerName}";

                return (chat with
                {
                    IsFederated = true,
                    SenderUuid = senderUuid,
                    RemoteParticipants = remoteMembers,
                    SenderFid = senderFid
                }, members);
            }
        }

        return (chat, members);
    }

    public async Task EnsureOperationTargetMatchesAsync(
        Message existing,
        long senderId,
        Guid? requestedChatId,
        long? requestedUserId,
        Guid? requestedUserUuid,
        CancellationToken cancellationToken)
    {
        if (requestedChatId is { } chatId)
        {
            if (existing.ChatId == chatId) return;
            throw OperationTargetConflict();
        }

        var chat = await chatsStorage.GetChat(existing.ChatId, cancellationToken);
        if (existing.SenderId != senderId ||
            chat is not { IsGroupChat: false, Type: ChatType.Regular, Members: { Count: 2 } members } ||
            !members.Any(member => member.UserId == senderId))
        {
            throw OperationTargetConflict();
        }

        // В личном self-чате обе записи участника принадлежат отправителю. В остальных чатах
        // получатель — второй участник, в том числе участник федеративного чата по UUID.
        var recipient = members.FirstOrDefault(member => member.UserId != senderId) ?? members[0];
        if (requestedUserUuid is { } userUuid)
        {
            if (recipient.UserUuid == userUuid) return;
            if (recipient.UserId is not { } recipientId) throw OperationTargetConflict();

            // UUID может разрешаться в локальную учётную запись, которой ещё нет в ChatMember.UserUuid.
            var users = await usersServerApiClient.GetUsersByUuidAsync(
                new GetUsersByUuidRequest { Uuids = { userUuid.ToString() } },
                cancellationToken: cancellationToken);
            var target = users.Users.FirstOrDefault(user => user.Found);
            if (target is { IsRemote: false, UserId: > 0 } && target.UserId == recipientId) return;
        }
        else if (requestedUserId is { } userId && recipient.UserId == userId)
        {
            return;
        }

        throw OperationTargetConflict();
    }

    private static RpcException OperationTargetConflict() => new(
        new Status(StatusCode.AlreadyExists, "Client operation ID is already used for another destination."));
}

internal sealed record ResolvedSendMessageChat(
    Guid ChatId,
    bool IsFederated,
    Guid FederatedId,
    Guid SenderUuid,
    List<FederatedParticipant> RemoteParticipants,
    bool IsFirstMessageInFedChat,
    Guid? FedInitiatorUuid,
    Guid? FedInviteeUuid,
    string? SenderFid,
    FederatedChatCreation? PendingFederatedChat);

internal sealed record FederatedChatCreation(
    long LocalUserId,
    Guid LocalUserUuid,
    Guid RemoteUuid,
    string RemoteServerName,
    Guid UuidLow,
    Guid UuidHigh);
