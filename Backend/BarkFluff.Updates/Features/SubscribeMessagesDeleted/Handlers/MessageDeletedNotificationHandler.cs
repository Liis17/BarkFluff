namespace BarkFluff.Updates.Features.SubscribeMessagesDeleted.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;
using BarkFluff.Updates.Features.SubscribeMessagesDeleted;

using MediatR;

using Microsoft.Extensions.Logging;

using System.Threading;
using System.Threading.Tasks;

public class MessageDeletedNotificationHandler : INotificationHandler<MessageDeletedNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<MessageDeletedNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public MessageDeletedNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<MessageDeletedNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(MessageDeletedNotification notification, CancellationToken cancellationToken)
    {
        _logger.LogDebug("Processing message-deleted notification for chat {ChatId} with {MemberCount} members",
            notification.ChatId, notification.Members.Count);

        var targets = notification.Members
            .SelectMany(memberId => _subscriptionsManager.GetUserStreams(memberId)
                .Select(subscription => (MemberId: memberId, Subscription: subscription)));

        await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new MessageDeletedEvent
            {
                MessageId = notification.MessageId,
                ChatId = notification.ChatId.ToString()
            }, cancellationToken),
            target =>
            {
                _metrics.Increment("messages_deleted_broadcast");
                _logger.LogDebug("Successfully sent deleted message {MessageId} to user {UserId}",
                    notification.MessageId, target.MemberId);
            },
            (target, exception) =>
            {
                _metrics.Increment("messages_deleted_broadcast_errors");
                _logger.LogWarning(exception, "Failed to send deleted message {MessageId} to user {UserId} stream",
                    notification.MessageId, target.MemberId);
            },
            cancellationToken);
    }
}
