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
    private readonly FirebaseService _firebaseService;
    private readonly ILogger<PushNotificationConsumer> _logger;

    public PushNotificationConsumer(
        UsersServerApi.UsersServerApiClient usersClient,
        MessagesApi.MessagesApiClient messagesClient,
        FirebaseService firebaseService,
        ILogger<PushNotificationConsumer> logger)
    {
        _usersClient = usersClient;
        _messagesClient = messagesClient;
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
            // Параллельно получаем данные отправителя и чата
            var senderCall = _usersClient.GetByIdAsync(
                new GetByIdRequest { UserId = message.SenderId });

            var chatInfoCall = _messagesClient.GetChatInfoAsync(
                new GetChatInfoRequest { ChatId = message.ChatId.ToString() });

            await System.Threading.Tasks.Task.WhenAll(senderCall.ResponseAsync, chatInfoCall.ResponseAsync);

            var senderResponse = senderCall.ResponseAsync.Result;
            var chatInfoResponse = chatInfoCall.ResponseAsync.Result;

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

            // Получаем FCM токены устройств получателей
            var tokensResponse = await _usersClient.GetDevicesWithFirebaseTokensAsync(
                new GetDevicesWithFirebaseTokensRequest
                {
                    UserIds = { message.RecipientUserIds },
                    ChatId = message.ChatId.ToString() // исключаем получателей, замьютивших этот чат
                },
                cancellationToken: context.CancellationToken);

            if (tokensResponse.Tokens.Count == 0)
            {
                _logger.LogDebug("Нет устройств с Firebase токенами у получателей");
                return;
            }

            var androidTokens = tokensResponse.Tokens
                .Where(t => t.PushPlatform != PushPlatform.Web)
                .Select(t => t.FirebaseToken)
                .Where(t => !string.IsNullOrEmpty(t))
                .ToList();

            var webTokenGroups = tokensResponse.Tokens
                .Where(t => t.PushPlatform == PushPlatform.Web)
                .Where(t => !string.IsNullOrEmpty(t.FirebaseToken))
                .GroupBy(t => t.UserId)
                .ToList();

            if (androidTokens.Count > 0)
            {
                await _firebaseService.SendNotificationBatchAsync(
                    androidTokens, senderName, message.MessageText ?? string.Empty, message.ChatId.ToString(),
                    message.SenderId, message.MessageId, senderAvatarUrl, chatTitle, chatAvatarUrl, isGroupChat,
                    message.ContentType, message.ImagePreviewUrl, message.AttachmentCount, context.CancellationToken);
            }

            var webDeviceCount = 0;
            foreach (var webTokenGroup in webTokenGroups)
            {
                var webTokens = webTokenGroup.Select(token => token.FirebaseToken).Distinct(StringComparer.Ordinal).ToList();
                webDeviceCount += webTokens.Count;
                await _firebaseService.SendWebNotificationBatchAsync(
                    webTokens, senderName, message.ChatId.ToString(), message.SenderId, message.MessageId,
                    senderAvatarUrl, context.CancellationToken, webTokenGroup.Key);
            }

            _logger.LogInformation(
                "Push-уведомления отправлены. Отправитель: {SenderName}, Устройств: {Count}, IsGroupChat: {IsGroupChat}",
                senderName,
                androidTokens.Count + webDeviceCount,
                isGroupChat);
        }
        catch (Exception ex)
        {
            // Логируем и не пробрасываем — иначе MassTransit будет ретраить, а мы хотим
            // чтобы сообщение считалось обработанным даже при ошибке отправки push.
            _logger.LogError(
                ex,
                "Ошибка при обработке push-уведомления. ChatId: {ChatId}, MessageId: {MessageId}",
                message.ChatId,
                message.MessageId);
        }
    }
}
