namespace BarkFluff.Updates.Features.SubscribeMessagesPinned.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;
using BarkFluff.Updates.Features.SubscribeMessagesPinned;

using Google.Protobuf.WellKnownTypes;

using MediatR;

using Microsoft.Extensions.Logging;

using System.Threading;
using System.Threading.Tasks;

public class MessagePinnedNotificationHandler : INotificationHandler<MessagePinnedNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<MessagePinnedNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public MessagePinnedNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<MessagePinnedNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(MessagePinnedNotification notification, CancellationToken cancellationToken)
    {
        _logger.LogDebug("Processing message-pinned notification for chat {ChatId} with {MemberCount} members",
            notification.ChatId, notification.Members.Count);

        var targets = notification.Members
            .SelectMany(memberId => _subscriptionsManager.GetUserStreams(memberId)
                .Select(subscription => (MemberId: memberId, Subscription: subscription)));

        await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new MessagePinnedEvent
            {
                ChatId = notification.ChatId.ToString(),
                MessageId = notification.MessageId,
                PinnerUserId = notification.PinnerUserId,
                PinnedAt = Timestamp.FromDateTime(DateTime.SpecifyKind(notification.PinnedAt, DateTimeKind.Utc))
            }, cancellationToken),
            target =>
            {
                _metrics.Increment("messages_pinned_broadcast");
                _logger.LogDebug("Successfully sent pinned message {MessageId} to user {UserId}",
                    notification.MessageId, target.MemberId);
            },
            (target, exception) =>
            {
                _metrics.Increment("messages_pinned_broadcast_errors");
                _logger.LogWarning(exception, "Failed to send pinned message {MessageId} to user {UserId} stream",
                    notification.MessageId, target.MemberId);
            },
            cancellationToken);
    }
}
