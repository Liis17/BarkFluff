namespace BarkFluff.Updates.Features.SubscribePrivateMessageEdits.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;

using MediatR;

public class EncryptedMessageEditedNotificationHandler : INotificationHandler<EncryptedMessageEditedNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<EncryptedMessageEditedNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public EncryptedMessageEditedNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<EncryptedMessageEditedNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(EncryptedMessageEditedNotification notification, CancellationToken cancellationToken)
    {
        var targets = notification.Members
            .SelectMany(memberId => _subscriptionsManager.GetUserStreams(memberId)
                .Select(subscription => (MemberId: memberId, Subscription: subscription)));

        await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new EncryptedMessageEditedEvent
            {
                ChatId = notification.ChatId.ToString(),
                Message = notification.Message
            }, cancellationToken),
            _ => _metrics.Increment("private_messages_edited_broadcast"),
            (target, exception) =>
            {
                _metrics.Increment("private_messages_edited_broadcast_errors");
                _logger.LogWarning(exception,
                    "Не удалось отправить edit-событие шифрованного сообщения {MessageId} пользователю {UserId}",
                    notification.Message.Id, target.MemberId);
            },
            cancellationToken);
    }
}
