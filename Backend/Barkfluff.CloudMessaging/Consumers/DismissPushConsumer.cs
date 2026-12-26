using Barkfluff.CloudMessaging.Services;

using BarkFluff.Proto.Users;
using BarkFluff.Shared.Queue.Messages;

using MassTransit;

namespace Barkfluff.CloudMessaging.Consumers;

/// <summary>
/// Consumer для команды dismiss: убирает push-нотификацию чата
/// на всех FCM-устройствах указанного пользователя.
/// </summary>
public class DismissPushConsumer : IConsumer<DismissPushEvent>
{
    private readonly UsersServerApi.UsersServerApiClient _usersClient;
    private readonly FirebaseService _firebaseService;
    private readonly ILogger<DismissPushConsumer> _logger;

    public DismissPushConsumer(
        UsersServerApi.UsersServerApiClient usersClient,
        FirebaseService firebaseService,
        ILogger<DismissPushConsumer> logger)
    {
        _usersClient = usersClient;
        _firebaseService = firebaseService;
        _logger = logger;
    }

    public async Task Consume(ConsumeContext<DismissPushEvent> context)
    {
        var message = context.Message;

        _logger.LogDebug(
            "Обработка dismiss push. UserId={UserId}, ChatId={ChatId}",
            message.UserId,
            message.ChatId);

        try
        {
            var tokensResponse = await _usersClient.GetDevicesWithFirebaseTokensAsync(
                new GetDevicesWithFirebaseTokensRequest
                {
                    UserIds = { message.UserId }
                },
                cancellationToken: context.CancellationToken);

            var devices = PushDevices.Unambiguous(tokensResponse.Tokens)
                .Where(t => t.UserId == message.UserId)
                .DistinctBy(t => t.FirebaseToken)
                .ToList();
            var androidTokens = devices.Where(t => t.PushPlatform != PushPlatform.Web).ToList();
            var webTokens = devices.Where(t => t.PushPlatform == PushPlatform.Web).Select(t => t.FirebaseToken).ToList();

            if (androidTokens.Count == 0 && webTokens.Count == 0)
            {
                _logger.LogDebug(
                    "Нет устройств с Firebase токенами для UserId={UserId}, dismiss пропущен",
                    message.UserId);
                return;
            }

            if (androidTokens.Count > 0)
            {
                await _firebaseService.SendDismissBatchAsync(
                    androidTokens,
                    message.ChatId.ToString(),
                    context.CancellationToken,
                    message.MessageId,
                    message.ExactMessageIds is { Count: > 0 } ? message.ExactMessageIds : null,
                    message.UserId);
            }

            if (webTokens.Count > 0)
            {
                await _firebaseService.SendWebDismissBatchAsync(
                    webTokens,
                    message.ChatId.ToString(),
                    context.CancellationToken,
                    message.MessageId,
                    message.ExactMessageIds,
                    message.UserId);
            }
        }
        catch (Exception ex)
        {
            // best-effort: не пробрасываем, иначе MassTransit будет ретраить бесполезно
            _logger.LogError(
                "Ошибка при обработке dismiss push. ErrorType={ErrorType}, UserId={UserId}, ChatId={ChatId}",
                ex.GetType().Name,
                message.UserId,
                message.ChatId);
        }
    }
}
