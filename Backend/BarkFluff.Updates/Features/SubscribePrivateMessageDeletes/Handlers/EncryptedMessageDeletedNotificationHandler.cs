namespace BarkFluff.Updates.Features.SubscribePrivateMessageDeletes.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;

using MediatR;

public class EncryptedMessageDeletedNotificationHandler : INotificationHandler<EncryptedMessageDeletedNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<EncryptedMessageDeletedNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public EncryptedMessageDeletedNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<EncryptedMessageDeletedNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(EncryptedMessageDeletedNotification notification, CancellationToken cancellationToken)
    {
        var targets = notification.Members
            .SelectMany(memberId => _subscriptionsManager.GetUserStreams(memberId)
                .Select(subscription => (MemberId: memberId, Subscription: subscription)));

        await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new EncryptedMessageDeletedEvent
            {
                ChatId = notification.ChatId.ToString(),
                MessageId = notification.MessageId
            }, cancellationToken),
            _ => _metrics.Increment("private_messages_deleted_broadcast"),
            (target, exception) =>
            {
                _metrics.Increment("private_messages_deleted_broadcast_errors");
                _logger.LogWarning(exception,
                    "Не удалось отправить delete-событие шифрованного сообщения {MessageId} пользователю {UserId}",
                    notification.MessageId, target.MemberId);
            },
            cancellationToken);
    }
}
