using Barkfluff.CloudMessaging.Services;

using BarkFluff.Proto.Messages;
using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;

using MassTransit;

namespace Barkfluff.CloudMessaging.Consumers;

/// <summary>
/// Consumer для обработки событий push-уведомлений из RabbitMQ.
/// </summary>
public class PushNotificationConsumer : IConsumer<PushNotificationEvent>
{
    private readonly UsersServerApi.UsersServerApiClient _usersClient;
    private readonly MessagesApi.MessagesApiClient _messagesClient;
    private readonly NotificationSnapshots _snapshots;
    private readonly FirebaseService _firebaseService;
    private readonly ILogger<PushNotificationConsumer> _logger;

    public PushNotificationConsumer(
        UsersServerApi.UsersServerApiClient usersClient,
        MessagesApi.MessagesApiClient messagesClient,
        NotificationSnapshots snapshots,
        FirebaseService firebaseService,
        ILogger<PushNotificationConsumer> logger)
    {
        _usersClient = usersClient;
        _messagesClient = messagesClient;
        _snapshots = snapshots;
        _firebaseService = firebaseService;
        _logger = logger;
    }

    public async Task Consume(ConsumeContext<PushNotificationEvent> context)
    {
        var message = context.Message;

        _logger.LogInformation(
            "Обработка push-уведомления. ChatId: {ChatId}, MessageId: {MessageId}, Recipients: {Count}",
            message.ChatId,
            message.MessageId,
            message.RecipientUserIds.Count);

        if (message.RecipientUserIds.Count == 0)
        {
            _logger.LogWarning("Нет получателей для push-уведомления");
            return;
        }

        try
        {
            // У импортированного сообщения нет локального пользователя-отправителя.
            var senderTask = message.SenderId > 0
                ? _usersClient.GetByIdAsync(new GetByIdRequest { UserId = message.SenderId },
                    deadline: DateTime.UtcNow.AddSeconds(10), cancellationToken: context.CancellationToken).ResponseAsync
                : Task.FromResult(new GetByIdResponse());

            var chatInfoCall = _messagesClient.GetChatInfoAsync(
                new GetChatInfoRequest { ChatId = message.ChatId.ToString() },
                deadline: DateTime.UtcNow.AddSeconds(10), cancellationToken: context.CancellationToken);

            await Task.WhenAll(senderTask, chatInfoCall.ResponseAsync);

            var senderResponse = await senderTask;
            var chatInfoResponse = await chatInfoCall.ResponseAsync;

            var senderName = senderResponse.User != null
                ? $"{senderResponse.User.FirstName} {senderResponse.User.LastName}".Trim()
                : "";
            if (string.IsNullOrWhiteSpace(senderName))
            {
                senderName = senderResponse.User?.Username ?? "Unknown";
            }

            var senderAvatarUrl = senderResponse.User?.ProfilePicturePreview ?? string.Empty;

            var isGroupChat = chatInfoResponse.IsGroupChat;
            var chatTitle = chatInfoResponse.Title ?? string.Empty;
            var chatAvatarUrl = chatInfoResponse.Picture ?? string.Empty;

            var chatId = message.ChatId.ToString();
            foreach (var audience in message.RecipientUserIds.Where(id => id > 0 && id != message.SenderId).Distinct().Chunk(500))
            {
                var devices = await _usersClient.GetDevicesWithFirebaseTokensAsync(
                    new GetDevicesWithFirebaseTokensRequest { UserIds = { audience }, ChatId = chatId },
                    deadline: DateTime.UtcNow.AddSeconds(10), cancellationToken: context.CancellationToken);
                var targets = PushDevices.Unambiguous(devices.Tokens)
                    .Where(t => audience.Contains(t.UserId))
                    .DistinctBy(t => t.FirebaseToken);
                foreach (var batch in targets.Chunk(500))
                {
                    var snapshot = await _snapshots.GetAsync(chatId, message.MessageId,
                        batch.Select(t => t.UserId), context.CancellationToken);
                    var eligible = batch.Where(t => snapshot == null || snapshot.EligibleUserIds.Contains(t.UserId)).ToList();
                    var android = eligible.Where(t => t.PushPlatform != PushPlatform.Web).ToList();
                    if (android.Count > 0)
                    {
                        var content = snapshot?.Message is { } current
                            ? ChatPushContent.From(current, snapshot.AttachmentCount)
                            : ChatPushContent.From(message);
                        await _firebaseService.SendNotificationBatchAsync(
                            android, senderName, content, chatId, message.SenderId, message.MessageId,
                            senderAvatarUrl, chatTitle, chatAvatarUrl, isGroupChat, context.CancellationToken);
                    }

                    foreach (var web in eligible.Where(t => t.PushPlatform == PushPlatform.Web).GroupBy(t => t.UserId))
                    {
                        await _firebaseService.SendWebNotificationBatchAsync(
                            web.Select(t => t.FirebaseToken).ToList(), senderName, chatId, message.SenderId,
                            message.MessageId, senderAvatarUrl, context.CancellationToken, web.Key);
                    }
                }
            }
        }
        catch (Exception ex) when (!context.CancellationToken.IsCancellationRequested)
        {
            // Legacy delivery is best effort. Never retry with content from an unverified event.
            _logger.LogError("Push failed. ErrorType={ErrorType}, ChatId={ChatId}, MessageId={MessageId}",
                ex.GetType().Name, message.ChatId, message.MessageId);
        }
    }
}
