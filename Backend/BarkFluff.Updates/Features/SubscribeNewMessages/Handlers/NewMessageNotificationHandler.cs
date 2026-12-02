namespace BarkFluff.Updates.Features.SubscribeNewMessages.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Shared;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;
using BarkFluff.Updates.Features.SubscribeNewMessages;

using MediatR;

using Microsoft.Extensions.Logging;

using System.Threading;
using System.Threading.Tasks;

public class NewMessageNotificationHandler : INotificationHandler<NewMessageNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<NewMessageNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public NewMessageNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<NewMessageNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(NewMessageNotification notification, CancellationToken cancellationToken)
    {
        var message = notification.Message;

        _logger.LogDebug("Processing new message notification for chat {ChatId} with {MemberCount} members",
            notification.ChatId, notification.Members.Count);

        var targets = notification.Members
            .SelectMany(memberId => _subscriptionsManager.GetUserStreams(memberId)
                .Select(subscription => (MemberId: memberId, Subscription: subscription)))
            .ToList();

        await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new NewMessageEvent
            {
                Message = message,
                ChatId = notification.ChatId.ToString()
            }, cancellationToken),
            _ =>
            {
                _metrics.Increment("new_messages_broadcast");
                _metrics.Increment("events_broadcast"); // обратная совместимость
                if (notification.LocalOriginAt is { } origin)
                    _metrics.ObserveDurationMilliseconds(
                        "updates_new_message_origin_to_stream_write_ms",
                        (long)(DateTimeOffset.UtcNow - origin).TotalMilliseconds);
            },
            (target, exception) =>
            {
                _metrics.Increment("new_messages_broadcast_errors");
                _metrics.Increment("events_broadcast_errors");
                _logger.LogWarning(exception, "Failed to send message {MessageId} to user {UserId} stream",
                    message.Id, target.MemberId);
            },
            cancellationToken);
    }
}
