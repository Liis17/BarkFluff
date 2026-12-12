namespace BarkFluff.Updates.Features.SubscribePrivateMessages.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;

using MediatR;

public class NewEncryptedMessageNotificationHandler : INotificationHandler<NewEncryptedMessageNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<NewEncryptedMessageNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public NewEncryptedMessageNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<NewEncryptedMessageNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(NewEncryptedMessageNotification notification, CancellationToken cancellationToken)
    {
        var targets = notification.Members
            .SelectMany(memberId => _subscriptionsManager.GetUserStreams(memberId)
                .Select(subscription => (MemberId: memberId, Subscription: subscription)));

        await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new NewEncryptedMessageEvent
            {
                ChatId = notification.ChatId.ToString(),
                Message = notification.Message
            }, cancellationToken),
            _ => _metrics.Increment("private_messages_broadcast"),
            (target, exception) =>
            {
                _metrics.Increment("private_messages_broadcast_errors");
                _logger.LogWarning(exception,
                    "Не удалось отправить шифрованное сообщение {MessageId} пользователю {UserId}",
                    notification.Message.Id, target.MemberId);
            },
            cancellationToken);
    }
}
