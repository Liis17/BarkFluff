using BarkFluff.Messages.Domain;
using BarkFluff.Messages.Persistence.Services;
using BarkFluff.Proto.Files;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Exceptions.Messages;
using Microsoft.Extensions.Logging;

namespace BarkFluff.Messages.Features.SendMessage;

internal sealed class SendMessageContentPreparer(
    MessagesStorage messagesStorage,
    ChatsStorage chatsStorage,
    UsersServerApi.UsersServerApiClient usersServerApiClient,
    FilesServerApi.FilesServerApiClient filesServerApiClient,
    ILogger<SendMessageCommandHandler> logger)
{
    private static readonly Dictionary<UploadFileType, MessageAttachmentType> AttachmentMap = new()
    {
        { UploadFileType.MessageAttachmentImage, MessageAttachmentType.Image },
        { UploadFileType.MessageAttachmentDocument, MessageAttachmentType.Document },
        { UploadFileType.MessageAttachmentGif, MessageAttachmentType.Gif },
        { UploadFileType.MessageAttachmentVideo, MessageAttachmentType.Video },
        { UploadFileType.MessageAttachmentAudio, MessageAttachmentType.Audio },
        { UploadFileType.MessageAttachmentVoice, MessageAttachmentType.Voice },
        { UploadFileType.MessageAttachmentSticker, MessageAttachmentType.Sticker }
    };

    public async Task<PreparedSendMessageContent> PrepareAsync(
        OutgoingMessage outgoingMessage,
        Guid chatId,
        long senderId,
        CancellationToken cancellationToken)
    {
        var replyQuote = await ValidateReplyAsync(outgoingMessage, chatId, cancellationToken);

        var (attachments, filesInfoMap) = await PrepareAttachmentsAsync(
            outgoingMessage,
            senderId,
            cancellationToken);
        var forwardedMessageCount = await AppendForwardedMessagesAsync(
            outgoingMessage,
            senderId,
            attachments,
            filesInfoMap,
            cancellationToken);

        return new PreparedSendMessageContent(attachments, filesInfoMap, forwardedMessageCount, replyQuote);
    }

    private async Task<ReplyQuote?> ValidateReplyAsync(
        OutgoingMessage outgoingMessage,
        Guid chatId,
        CancellationToken cancellationToken)
    {
        // Отвечать можно только на сообщение этого же чата — то же правило, что при сохранении
        // черновика. Проверка идёт после того, как chatId окончательно определён (личный чат мог
        // быть создан выше), иначе reply в новый чат сравнивался бы с пустым chatId.
        if (outgoingMessage.ReplyToMessageId is { } replyToMessageId)
        {
            var target = await Features.Shared.ReplyTargetValidator.ValidateAsync(
                messagesStorage,
                chatId,
                replyToMessageId,
                cancellationToken);

            logger.LogDebug(
                "Сообщение является ответом на {ReplyToMessageId} в чате {ChatId}",
                replyToMessageId,
                chatId);

            if (outgoingMessage.ReplyQuote is { } quote)
                return Features.Shared.ReplyQuoteMatcher.Match(target.Content?.Text, quote);
        }

        return null;
    }

    private async Task<(List<MessageAttachment> Attachments, Dictionary<string, UploadFileInfo> FilesInfoMap)>
        PrepareAttachmentsAsync(
            OutgoingMessage outgoingMessage,
            long senderId,
            CancellationToken cancellationToken)
    {
        var attachments = new List<MessageAttachment>();
        var filesInfoMap = new Dictionary<string, UploadFileInfo>();

        if (outgoingMessage.FileIds != null && outgoingMessage.FileIds.Any())
        {
            logger.LogDebug(
                "Обработка {FileCount} вложений для сообщения",
                outgoingMessage.FileIds.Count());

            var filesInfo = await filesServerApiClient.GetFilesDataAsync(
                new GetFilesDataRequest { FileIds = { outgoingMessage.FileIds.Select(x => x.ToString()) } },
                cancellationToken: cancellationToken);

            if (filesInfo.FilesInfos.Any(x => !AttachmentMap.ContainsKey(x.Type)))
            {
                logger.LogWarning(
                    "Обнаружены неподдерживаемые типы файлов в сообщении от пользователя {UserId}",
                    senderId);
                throw new FileNotSupportedException();
            }

            filesInfoMap = filesInfo.FilesInfos.ToDictionary(f => f.Id, f => f);

            attachments = filesInfo.FilesInfos.Select(x => new MessageAttachment
            {
                FileId = x.Id,
                FileSize = x.FileSize,
                FileName = x.FileName,
                PreviewUrl = x.PreviewUrl,
                PreviewFileId = x.PreviewFileId,
                Type = AttachmentMap[x.Type],
                VoiceWaveform = x.Type == UploadFileType.MessageAttachmentVoice && Guid.TryParse(x.Id, out var id)
                    ? outgoingMessage.VoiceWaveforms?.GetValueOrDefault(id)
                    : null
            }).ToList();

            logger.LogDebug(
                "Добавлено {AttachmentCount} вложений к сообщению",
                attachments.Count);
        }

        return (attachments, filesInfoMap);
    }

    private async Task<int> AppendForwardedMessagesAsync(
        OutgoingMessage outgoingMessage,
        long senderId,
        List<MessageAttachment> attachments,
        Dictionary<string, UploadFileInfo> filesInfoMap,
        CancellationToken cancellationToken)
    {
        var forwardedMessageCount = 0;
        if (outgoingMessage.ForwardedMessageIds is { Count: > 0 } forwardSourceIds)
        {
            forwardedMessageCount = forwardSourceIds.Count;
            logger.LogDebug(
                "Обработка {ForwardCount} пересланных сообщений от пользователя {UserId}",
                forwardSourceIds.Count,
                senderId);

            var originalMessages = await messagesStorage.GetMessagesByIds(
                forwardSourceIds,
                cancellationToken);
            var originalsById = originalMessages.ToDictionary(m => m.Id);

            if (forwardSourceIds.Any(id => !originalsById.ContainsKey(id)))
            {
                logger.LogWarning(
                    "Часть оригинальных сообщений для пересылки не найдена (запрошено {RequestedCount}, найдено {FoundCount})",
                    forwardSourceIds.Count,
                    originalsById.Count);
                throw new MessageNotFoundException();
            }

            // Доступ проверяем по уникальным чатам, а не по каждому сообщению: пересылка пачки из
            // одного чата иначе давала бы N одинаковых запросов.
            foreach (var sourceChatId in originalMessages.Select(m => m.ChatId).Distinct())
            {
                if (!await chatsStorage.CheckAccessToChat(sourceChatId, senderId, cancellationToken))
                {
                    logger.LogWarning(
                        "Пользователь {UserId} не имеет доступа к чату {ChatId} оригинального сообщения",
                        senderId,
                        sourceChatId);
                    throw new NoAccessToChatException();
                }
            }

            var authorNames = await ResolveForwardAuthorNamesAsync(originalMessages, cancellationToken);

            // Один GetFilesData на вложения всех пересылаемых сообщений разом.
            var forwardedAttachmentsBySource = new Dictionary<long, List<ForwardedMessageAttachment>>();
            var allForwardedFileIds = new List<string>();

            foreach (var original in originalMessages)
            {
                var forwardedAttachments = original.Content?.Attachments?
                    .Where(a => a.Type != MessageAttachmentType.ForwardedMessage)
                    .Select(a => new ForwardedMessageAttachment
                    {
                        Type = a.Type,
                        FileId = a.FileId ?? string.Empty,
                        PreviewUrl = a.PreviewUrl,
                        FileSize = a.FileSize,
                        VoiceWaveform = a.VoiceWaveform,
                        // Форвард fed-вложения сохраняет origin: иначе проверка доступа (3.3)
                        // не сможет точно сопоставить файл с нодой-владельцем.
                        OriginServer = a.OriginServer
                    })
                    .ToList();

                if (forwardedAttachments is not null)
                {
                    forwardedAttachmentsBySource[original.Id] = forwardedAttachments;
                    allForwardedFileIds.AddRange(forwardedAttachments
                        .Where(fa => !string.IsNullOrEmpty(fa.FileId))
                        .Select(fa => fa.FileId));
                }
            }

            if (allForwardedFileIds.Count > 0)
            {
                var forwardedFilesInfo = await filesServerApiClient.GetFilesDataAsync(
                    new GetFilesDataRequest { FileIds = { allForwardedFileIds.Distinct() } },
                    cancellationToken: cancellationToken);

                foreach (var fi in forwardedFilesInfo.FilesInfos)
                {
                    filesInfoMap.TryAdd(fi.Id, fi);
                }
            }

            // Порядок задаёт клиент, а не выдача БД: ForwardedOrder — то, в каком виде пользователь
            // видел пересылку при отправке.
            for (var order = 0; order < forwardSourceIds.Count; order++)
            {
                var original = originalsById[forwardSourceIds[order]];

                attachments.Add(new MessageAttachment
                {
                    Type = MessageAttachmentType.ForwardedMessage,
                    FileId = string.Empty,
                    ForwardedAuthorName = authorNames.GetValueOrDefault(original.Id, string.Empty),
                    ForwardedOriginalMessageId = original.Id,
                    ForwardedText = original.Content?.Text,
                    ForwardedAttachments = forwardedAttachmentsBySource.GetValueOrDefault(original.Id),
                    ForwardedOriginalChatId = original.ChatId,
                    ForwardedOriginalSenderId = original.SenderId,
                    ForwardedOriginalSentAt = original.SentAt,
                    ForwardedOrder = order
                });
            }

            logger.LogInformation(
                "Добавлено {ForwardCount} пересланных сообщений",
                forwardSourceIds.Count);
        }

        return forwardedMessageCount;
    }

    /// <summary>
    /// Имена авторов пересылаемых сообщений: два батч-вызова (локальные и remote) вместо запроса
    /// на каждое сообщение. До пересылки пачками разница была незаметна — с ней это был бы N+1.
    /// </summary>
    private async Task<Dictionary<long, string>> ResolveForwardAuthorNamesAsync(
        List<Message> originals,
        CancellationToken cancellationToken)
    {
        var names = new Dictionary<long, string>();

        var localSenderIds = originals
            .Where(m => m.SenderId.HasValue)
            .Select(m => m.SenderId!.Value)
            .Distinct()
            .ToList();

        var localNamesById = new Dictionary<long, string>();
        if (localSenderIds.Count > 0)
        {
            var usersResponse = await usersServerApiClient.ListByIdsAsync(
                new ListByIdsRequest { Ids = { localSenderIds } },
                cancellationToken: cancellationToken);

            foreach (var user in usersResponse.Users)
                localNamesById[user.Id] = $"{user.FirstName} {user.LastName}";
        }

        // fed-авторы (SenderId = NULL) живут в RemoteUsers — отдельный батч по UUID.
        var remoteUuids = originals
            .Where(m => m.SenderId is null && m.SenderUuid.HasValue)
            .Select(m => m.SenderUuid!.Value.ToString())
            .Distinct()
            .ToList();

        var remoteNamesByUuid = new Dictionary<string, string>();
        if (remoteUuids.Count > 0)
        {
            var remoteResponse = await usersServerApiClient.GetUsersByUuidAsync(
                new GetUsersByUuidRequest { Uuids = { remoteUuids } },
                cancellationToken: cancellationToken);

            foreach (var profile in remoteResponse.Users)
            {
                remoteNamesByUuid[profile.Uuid] = profile.Found
                    ? $"{profile.FirstName} {profile.LastName}".Trim()
                    : profile.Username ?? string.Empty;
            }
        }

        foreach (var original in originals)
        {
            names[original.Id] = original.SenderId is { } senderId
                ? localNamesById.GetValueOrDefault(senderId, string.Empty)
                : original.SenderUuid is { } uuid
                    ? remoteNamesByUuid.GetValueOrDefault(uuid.ToString(), string.Empty)
                    : string.Empty;
        }

        return names;
    }
}

internal sealed record PreparedSendMessageContent(
    List<MessageAttachment> Attachments,
    Dictionary<string, UploadFileInfo> FilesInfoMap,
    int ForwardedMessageCount,
    ReplyQuote? ReplyQuote);
