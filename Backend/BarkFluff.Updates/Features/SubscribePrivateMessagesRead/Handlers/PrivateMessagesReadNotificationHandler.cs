namespace BarkFluff.Updates.Features.SubscribePrivateMessagesRead.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;

using MediatR;

public class PrivateMessagesReadNotificationHandler : INotificationHandler<PrivateMessagesReadNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<PrivateMessagesReadNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public PrivateMessagesReadNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<PrivateMessagesReadNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(PrivateMessagesReadNotification notification, CancellationToken cancellationToken)
    {
        var targets = notification.Members
            .SelectMany(memberId => _subscriptionsManager.GetUserStreams(memberId)
                .Select(subscription => (MemberId: memberId, Subscription: subscription)));

        await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new PrivateMessagesReadEvent
            {
                ChatId = notification.ChatId.ToString(),
                UserId = notification.UserId,
                LastReadMessageId = notification.LastReadMessageId,
            }, cancellationToken),
            _ => _metrics.Increment("private_messages_read_broadcast"),
            (target, exception) =>
            {
                _metrics.Increment("private_messages_read_broadcast_errors");
                _logger.LogWarning(exception,
                    "Не удалось отправить read-state приватного чата {ChatId} пользователю {UserId}",
                    notification.ChatId, target.MemberId);
            },
            cancellationToken);
    }
}
