namespace BarkFluff.Updates.Features.SubscribeChatHidden.Handlers;

using BarkFluff.GrpcServer.Metrics;
using BarkFluff.Proto.Updates;
using BarkFluff.Updates.Features.Shared;
using BarkFluff.Updates.Features.SubscribeChatHidden;

using MediatR;

using Microsoft.Extensions.Logging;

using System.Threading;
using System.Threading.Tasks;

public class ChatHiddenNotificationHandler : INotificationHandler<ChatHiddenNotification>
{
    private readonly StreamSubscriptionsManager _subscriptionsManager;
    private readonly ILogger<ChatHiddenNotificationHandler> _logger;
    private readonly MetricsCollector _metrics;

    public ChatHiddenNotificationHandler(
        StreamSubscriptionsManager subscriptionsManager,
        ILogger<ChatHiddenNotificationHandler> logger,
        MetricsCollector metrics)
    {
        _subscriptionsManager = subscriptionsManager;
        _logger = logger;
        _metrics = metrics;
    }

    public async Task Handle(ChatHiddenNotification notification, CancellationToken cancellationToken)
    {
        _logger.LogDebug("Processing chat-hidden notification for chat {ChatId} with {MemberCount} members",
            notification.ChatId, notification.Members.Count);

        var targets = notification.Members
            .SelectMany(memberId => _subscriptionsManager.GetUserStreams(memberId)
                .Select(subscription => (MemberId: memberId, Subscription: subscription)));

        await StreamBroadcast.SendAsync(
            targets,
            target => target.Subscription,
            target => target.Subscription.WriteAsync(new ChatHiddenEvent
            {
                ChatId = notification.ChatId.ToString(),
                ContentWiped = notification.ContentWiped,
                HiddenAt = notification.HiddenAt is { } hiddenAt
                    ? Google.Protobuf.WellKnownTypes.Timestamp.FromDateTime(DateTime.SpecifyKind(hiddenAt, DateTimeKind.Utc))
                    : null
            }, cancellationToken),
            target =>
            {
                _metrics.Increment("chats_hidden_broadcast");
                _logger.LogDebug("Successfully sent chat-hidden {ChatId} to user {UserId}",
                    notification.ChatId, target.MemberId);
            },
            (target, exception) =>
            {
                _metrics.Increment("chats_hidden_broadcast_errors");
                _logger.LogWarning(exception, "Failed to send chat-hidden {ChatId} to user {UserId} stream",
                    notification.ChatId, target.MemberId);
            },
            cancellationToken);
    }
}
